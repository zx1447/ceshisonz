package com.example.essentialsx;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * No-fake-player keepalive for hosts that stop a free server after hours
 * without players (hoster24: 12 hours). A wall-clock daemon thread (never
 * scheduler ticks, which freeze while an empty server is paused) runs one
 * cycle every 4 minutes:
 *
 *   1. Keep the main world's spawn chunk force-loaded so the world keeps
 *      ticking activity (main-thread work, dispatched without blocking).
 *   2. Self-ping the server's own Minecraft port with a Server List Ping
 *      handshake + status request, generating query/network activity.
 *
 * No console commands are dispatched and nothing is printed to the console;
 * each cycle writes one summary line to the quiet log only. Whether the
 * host counts this activity against its no-player timer is host-specific
 * and must be verified on the real server.
 */
final class KeepAlive {
    private static final long FIRST_DELAY_MS = 60_000L;
    private static final long CYCLE_MS = 4L * 60_000L;
    private static final int PING_TIMEOUT_MS = 3_000;

    private final JavaPlugin plugin;
    private final Logger logger;
    private final BooleanSupplier stopping;
    private final AtomicBoolean chunkTaskPending = new AtomicBoolean(false);
    private volatile String chunkState = "pending";
    private volatile Thread thread;

    KeepAlive(JavaPlugin plugin, Logger logger, BooleanSupplier stopping) {
        this.plugin = plugin;
        this.logger = logger;
        this.stopping = stopping;
    }

    void start() {
        Thread worker = new Thread(this::run, "ceshisonz-keepalive");
        worker.setDaemon(true);
        this.thread = worker;
        worker.start();
    }

    void stop() {
        Thread worker = this.thread;
        if (worker != null) worker.interrupt();
    }

    private void run() {
        if (!this.sleep(FIRST_DELAY_MS)) return;
        while (!this.stopping.getAsBoolean()) {
            String ping;
            try {
                this.scheduleChunkKeep();
            } catch (Throwable error) {
                this.chunkState = "error:" + error.getClass().getSimpleName();
            }
            try {
                ping = this.selfPing();
            } catch (Throwable error) {
                ping = "fail:" + error.getClass().getSimpleName();
            }
            this.logger.info("[keepalive] chunk=" + this.chunkState + " ping=" + ping);
            if (!this.sleep(CYCLE_MS)) return;
        }
    }

    /** False means shutting down (interrupted while stopping). */
    private boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return !this.stopping.getAsBoolean();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Dispatches the chunk work to the main thread; never blocks this thread. */
    private void scheduleChunkKeep() {
        if (!this.chunkTaskPending.compareAndSet(false, true)) {
            this.chunkState = "queued";
            return;
        }
        try {
            Bukkit.getScheduler().runTask(this.plugin, () -> {
                try {
                    this.chunkState = this.keepSpawnChunkLoaded();
                } catch (Throwable error) {
                    this.chunkState = "error:" + error.getClass().getSimpleName();
                } finally {
                    this.chunkTaskPending.set(false);
                }
            });
        } catch (Throwable error) {
            this.chunkTaskPending.set(false);
            this.chunkState = "error:" + error.getClass().getSimpleName();
        }
    }

    /** Main thread only. */
    private String keepSpawnChunkLoaded() {
        if (Bukkit.getWorlds().isEmpty()) return "no-world";
        World world = Bukkit.getWorlds().get(0);
        Location spawn = world.getSpawnLocation();
        int chunkX = spawn.getBlockX() >> 4;
        int chunkZ = spawn.getBlockZ() >> 4;
        if (!world.isChunkForceLoaded(chunkX, chunkZ)) {
            world.setChunkForceLoaded(chunkX, chunkZ, true);
        }
        Chunk chunk = world.getChunkAt(chunkX, chunkZ);
        if (!chunk.isLoaded()) {
            chunk.load();
        }
        return chunk.isLoaded() ? "loaded" : "loading";
    }

    /** Server List Ping against our own port; returns ok/fail/skipped detail. */
    private String selfPing() {
        int port = Bukkit.getPort();
        if (port <= 0) return "skipped:no-port";
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), PING_TIMEOUT_MS);
            socket.setSoTimeout(PING_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write(handshakePacket(port));
            out.write(new byte[] {0x01, 0x00}); // status request: length 1, id 0
            out.flush();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[64];
            int read = in.read(buffer);
            return read > 0 ? "ok" : "fail:empty-response";
        } catch (Exception error) {
            return "fail:" + error.getClass().getSimpleName();
        }
    }

    /** Handshake packet: id 0, protocol 47, address, port, next state 1 (status). */
    private static byte[] handshakePacket(int port) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeVarInt(body, 0);
        writeVarInt(body, 47);
        byte[] address = "127.0.0.1".getBytes(StandardCharsets.UTF_8);
        writeVarInt(body, address.length);
        body.write(address);
        body.write((port >>> 8) & 0xFF);
        body.write(port & 0xFF);
        writeVarInt(body, 1);
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        writeVarInt(packet, body.size());
        packet.write(body.toByteArray());
        return packet.toByteArray();
    }

    private static void writeVarInt(ByteArrayOutputStream out, int value) {
        int remaining = value;
        do {
            int part = remaining & 0x7F;
            remaining >>>= 7;
            if (remaining != 0) part |= 0x80;
            out.write(part);
        } while (remaining != 0);
    }
}
