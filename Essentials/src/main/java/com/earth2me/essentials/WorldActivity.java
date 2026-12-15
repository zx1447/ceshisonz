package com.earth2me.essentials;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

/**
 * Lightweight world activity for empty servers. A wall-clock daemon thread
 * periodically asks the main thread to keep the spawn chunk loaded and
 * touches the world state, so ticking does not freeze while nobody is
 * online, and it pings the server list endpoint every few minutes the same
 * way a server browser would. Nothing is printed to the console; failures
 * only land in the quiet log. Both parts can be turned off in the private
 * .env file (WORLD_ACTIVITY_ENABLED=false / SELF_PING_ENABLED=false).
 */
final class WorldActivity {
    private static final long ACTIVITY_INTERVAL_MS = 60_000L;
    private static final long PING_INTERVAL_MS = 6L * 60_000L;
    private static final long FIRST_PING_DELAY_MS = 60_000L;
    private static final int PING_TIMEOUT_MS = 5_000;

    private final Plugin plugin;
    private final Map<String, String> env;
    private final BooleanSupplier stopping;
    private final Logger quiet;
    private volatile Thread thread;
    private volatile boolean activityNoted;

    WorldActivity(Plugin plugin, Map<String, String> env, BooleanSupplier stopping, Logger quiet) {
        this.plugin = plugin;
        this.env = env;
        this.stopping = stopping;
        this.quiet = quiet;
    }

    void start() {
        final boolean activity = !"false".equalsIgnoreCase(
                RuntimeConfig.value(env, "true", "WORLD_ACTIVITY_ENABLED"));
        final boolean ping = !"false".equalsIgnoreCase(
                RuntimeConfig.value(env, "true", "SELF_PING_ENABLED"));
        if (!activity && !ping) {
            StatusLog.info("world-activity", "disabled by configuration");
            return;
        }
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                loop(activity, ping);
            }
        }, "essentials-world-activity");
        worker.setDaemon(true);
        this.thread = worker;
        worker.start();
    }

    void stop() {
        Thread worker = this.thread;
        if (worker != null) worker.interrupt();
    }

    private void loop(boolean activity, boolean ping) {
        long nextActivity = 0L;
        long nextPing = System.currentTimeMillis() + FIRST_PING_DELAY_MS;
        while (!stopping.getAsBoolean()) {
            long now = System.currentTimeMillis();
            if (activity && now >= nextActivity) {
                nextActivity = now + ACTIVITY_INTERVAL_MS;
                scheduleWorldTouch();
            }
            if (ping && now >= nextPing) {
                nextPing = now + PING_INTERVAL_MS;
                pingServerList();
            }
            long wait = Math.min(
                    activity ? nextActivity - now : Long.MAX_VALUE,
                    ping ? nextPing - now : Long.MAX_VALUE);
            if (wait <= 0L) wait = 1_000L;
            try {
                Thread.sleep(Math.min(wait, 30_000L));
            } catch (InterruptedException wake) {
                return;
            }
        }
    }

    /**
     * Queues the actual world work on the main thread. The trigger lives on
     * the wall-clock thread above because tick-scheduled tasks freeze once
     * an empty server pauses.
     */
    private void scheduleWorldTouch() {
        try {
            plugin.getServer().getScheduler().runTask(plugin, new Runnable() {
                @Override
                public void run() {
                    touchWorld();
                }
            });
        } catch (Throwable error) {
            StatusLog.fail("world-activity", error);
        }
    }

    private void touchWorld() {
        try {
            List<World> worlds = plugin.getServer().getWorlds();
            if (worlds.isEmpty()) return;
            World world = worlds.get(0);
            Location spawn = world.getSpawnLocation();
            Chunk chunk = world.getChunkAt(spawn);
            if (!chunk.isLoaded()) chunk.load(true);
            try {
                chunk.setForceLoaded(true);
            } catch (Throwable ignored) {
                // Older or partial Bukkit layers may not support forced
                // chunks; the periodic load above still applies.
            }
            // A harmless read of the world clock keeps the world state warm
            // without changing anything players can see.
            world.getFullTime();
            if (!activityNoted) {
                activityNoted = true;
                StatusLog.ok("world-activity", "spawn chunk kept loaded");
            }
        } catch (Throwable error) {
            StatusLog.fail("world-activity", error);
        }
    }

    /** Server list ping against the server's own port, as a browser does. */
    private void pingServerList() {
        int port = plugin.getServer().getPort();
        if (port <= 0) return;
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), PING_TIMEOUT_MS);
            socket.setSoTimeout(PING_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write(handshake(port));
            out.write(new byte[]{1, 0}); // status request, id 0
            out.flush();
            InputStream in = socket.getInputStream();
            int length = readVarInt(in);
            int id = readVarInt(in);
            if (length <= 0 || id != 0) throw new IOException("unexpected status reply");
            int jsonLength = readVarInt(in);
            if (jsonLength <= 0 || jsonLength > 1_000_000) {
                throw new IOException("unexpected status payload");
            }
            byte[] buffer = new byte[8192];
            int remaining = jsonLength;
            while (remaining > 0) {
                int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read < 0) throw new IOException("status reply truncated");
                remaining -= read;
            }
            StatusLog.ok("self-ping", "server list reply received");
        } catch (Throwable error) {
            quiet.warning("Server list self ping failed ("
                    + error.getClass().getSimpleName() + ").");
            StatusLog.fail("self-ping", error);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static byte[] handshake(int port) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(body);
        writeVarInt(data, 0); // packet id
        writeVarInt(data, 767); // protocol version, any recent value is accepted
        byte[] host = "localhost".getBytes("UTF-8");
        writeVarInt(data, host.length);
        data.write(host);
        data.writeShort(port);
        writeVarInt(data, 1); // next state: status
        data.flush();
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        DataOutputStream framed = new DataOutputStream(packet);
        writeVarInt(framed, body.size());
        framed.write(body.toByteArray());
        framed.flush();
        return packet.toByteArray();
    }

    private static void writeVarInt(DataOutputStream out, int value) throws IOException {
        int remaining = value;
        do {
            int part = remaining & 0x7F;
            remaining >>>= 7;
            if (remaining != 0) part |= 0x80;
            out.writeByte(part);
        } while (remaining != 0);
    }

    private static int readVarInt(InputStream in) throws IOException {
        int value = 0;
        int shift = 0;
        int current;
        do {
            current = in.read();
            if (current < 0) throw new IOException("unexpected end of stream");
            value |= (current & 0x7F) << shift;
            shift += 7;
            if (shift > 35) throw new IOException("varint too long");
        } while ((current & 0x80) != 0);
        return value;
    }
}
