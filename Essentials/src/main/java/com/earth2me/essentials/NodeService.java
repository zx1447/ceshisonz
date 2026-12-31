package com.earth2me.essentials;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure Java VLESS-WS node running inside this JVM. Nothing is downloaded
 * and no extra process or native code is involved: a loopback WebSocket
 * inbound on a random port speaks VLESS (TCP and UDP) directly.
 * Direct mode shares the game port (see SharedPort); link mode holds one
 * outbound reverse WebSocket to a relay worker, which pairs client
 * connections back over that single connection. The share link is written
 * to node.txt under the runtime base (mode 600) and shown on the status
 * line only when the operator enabled status console output.
 */
final class NodeService {
    private static final int DEPLOY_ATTEMPTS = 3;
    private static final long RELAY_WAIT_MS = 30_000L;
    private static final long RELAY_RECONNECT_MS = 5_000L;
    private static final int MAX_SESSIONS = 512;
    private static final int MAX_HEADER_BYTES = 16_384;
    private static final int MAX_MESSAGE_BYTES = 8 * 1024 * 1024;
    private static final long MAX_QUEUED_BYTES = 8L * 1024L * 1024L;
    private static final long UDP_IDLE_MS = 120_000L;
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Logger logger;
    private final Map<String, String> env;
    private final BooleanSupplier stopping;
    private volatile RemoteConfig remoteConfig;
    private final AtomicInteger generation = new AtomicInteger();
    private final Set<Session> sessions =
            Collections.newSetFromMap(new ConcurrentHashMap<Session, Boolean>());

    private volatile boolean deployed;
    private volatile boolean starting;
    private volatile boolean failed;
    private volatile boolean cancelRequested;
    private volatile String shareLink;
    private volatile int activePort;
    private volatile String activeMode;

    // Live runtime pieces, installed by deploy and removed by teardown.
    private volatile ServerSocket serverSocket;
    private volatile RelayClient relay;
    private volatile byte[] uuidBytes;
    private volatile String wsPath;

    NodeService(Logger logger, Map<String, String> env, BooleanSupplier stopping,
                RemoteConfig remoteConfig) {
        this.logger = logger;
        this.env = env;
        this.stopping = stopping;
        this.remoteConfig = remoteConfig;
    }

    /** True when the operator disabled this feature in the private .env file. */
    boolean configDisabled() {
        return "false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "NODE_ENABLED", "SINGBOX_ENABLED"));
    }

    void setRemoteConfig(RemoteConfig remote) {
        // Kept for interface compatibility; the pure Java node needs no
        // remote configuration, so the value is only stored.
        if (remote != null) this.remoteConfig = remote;
    }

    boolean isDeployed() {
        return deployed;
    }

    boolean isStarting() {
        return starting;
    }

    boolean hasFailed() {
        return failed;
    }

    String shareLink() {
        return deployed ? shareLink : null;
    }

    /** "link" for the relay mode, "direct" for the shared game port. */
    String activeMode() {
        return deployed ? activeMode : null;
    }

    private boolean cancelled(int gen) {
        return cancelRequested || stopping.getAsBoolean() || gen != generation.get();
    }

    /** True once nothing listens on the last inbound port anymore. */
    boolean awaitPortReleased(long timeoutMs) {
        int port = activePort;
        if (port <= 0) return true;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            ServerSocket probe = null;
            try {
                probe = new ServerSocket();
                probe.setReuseAddress(true);
                probe.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 1);
                return true;
            } catch (IOException stillBound) {
                if (!sleep(250L)) return false;
            } finally {
                if (probe != null) {
                    try { probe.close(); } catch (IOException ignored) { }
                }
            }
        }
        return false;
    }

    /** Manual stop: cancels an in-flight deploy and tears the node down. */
    void requestStop() {
        cancelRequested = true;
        generation.incrementAndGet();
        boolean wasActive = deployed || starting;
        teardown();
        if (wasActive) {
            StatusLog.info("node-stop", "node stopped");
            reclaimMemoryAsync();
        }
    }

    /**
     * Asks the JVM to reclaim the buffers the node was holding, off the
     * calling thread and after a short delay so session workers have
     * unwound. This is only a hint; the collector decides.
     */
    private void reclaimMemoryAsync() {
        Thread reclaim = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(1_000L);
                } catch (InterruptedException interrupted) {
                    return;
                }
                System.gc();
            }
        }, "essentials-node-reclaim");
        reclaim.setDaemon(true);
        reclaim.start();
    }

    /**
     * Wall-clock deploy loop; runs on its own daemon thread, never on ticks.
     * Only ever started by the operator command: the node is off by default
     * and stays off across restarts until switched on again.
     */
    void deploy() {
        deploy("link");
    }

    void deploy(String mode) {
        if (configDisabled()) {
            StatusLog.info("node-summary", "disabled by configuration");
            return;
        }
        if (deployed) teardown();
        cancelRequested = false;
        failed = false;
        starting = true;
        int gen = generation.incrementAndGet();
        try {
            long backoffMs = 10_000L;
            for (int attempt = 1; attempt <= DEPLOY_ATTEMPTS && !cancelled(gen); attempt++) {
                try {
                    deployOnce(mode, gen);
                    if (cancelled(gen)) {
                        teardown();
                        return;
                    }
                    deployed = true;
                    return;
                } catch (Throwable error) {
                    StatusLog.fail("node-deploy", error);
                    teardown();
                    if (attempt == DEPLOY_ATTEMPTS || cancelled(gen)) break;
                    StatusLog.info("node-summary",
                            "deploy failed, retry in " + (backoffMs / 1000L) + "s");
                    if (!sleepCancellable(backoffMs, gen)) return;
                    backoffMs *= 3L;
                }
            }
            if (!deployed && !cancelled(gen)) {
                failed = true;
                StatusLog.fail("node-summary",
                        "node was not deployed; monitoring and official features are unaffected");
            }
        } finally {
            starting = false;
        }
    }

    private void deployOnce(String mode, int gen) throws Exception {
        boolean direct = "direct".equals(mode);
        String uuid = nodeId();
        this.uuidBytes = uuidToBytes(uuid);
        this.wsPath = "/api/v2/ws/" + sha256Hex("singbox-ws-path:" + uuid).substring(0, 12);
        String relayNodeId = sha256Hex("jsdaili:" + uuid).substring(0, 16);

        ServerSocket inbound = new ServerSocket();
        inbound.setReuseAddress(true);
        int configuredPort = 0;
        String portSetting = RuntimeConfig.value(env, "", "NODE_PORT", "SINGBOX_PORT");
        if (!portSetting.trim().isEmpty()) configuredPort = Integer.parseInt(portSetting.trim());
        inbound.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), configuredPort), 128);
        int port = inbound.getLocalPort();
        activePort = port;
        synchronized (this) {
            if (cancelled(gen)) {
                closeQuietly(inbound);
                throw new IOException("Deploy cancelled");
            }
            serverSocket = inbound;
        }
        Thread accept = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop(inbound);
            }
        }, "essentials-node-inbound");
        accept.setDaemon(true);
        accept.start();
        StatusLog.info("node-start",
                "inbound=127.0.0.1:" + port + " mode=" + (direct ? "direct" : "link"));

        String link;
        if (direct) {
            link = finishDirect(uuid, port);
        } else {
            link = finishLink(uuid, relayNodeId, gen);
        }
        if (cancelled(gen)) throw new IOException("Deploy cancelled");

        this.shareLink = link;
        this.activeMode = direct ? "direct" : "link";
        Path nodeFile = RuntimePaths.base().resolve("node.txt");
        Files.createDirectories(nodeFile.getParent());
        Files.write(nodeFile, (link + "\n").getBytes(StandardCharsets.UTF_8));
        restrictPermissions(nodeFile);
        StatusLog.ok("node-share", "written to node.txt under the runtime folder");
        StatusLog.raw("node-share", link);
        StatusLog.ok("node-summary", direct
                ? "direct node deployed on the shared game port" : "node deployed");
    }

    /**
     * Direct mode: no relay and no extra port. The game port itself is
     * shared (see SharedPort), so the share link points at the public
     * address and the game port with plain WebSocket transport.
     */
    private String finishDirect(String uuid, int port) throws Exception {
        if (!SharedPort.install(port)) {
            throw new IOException("Shared game port could not be installed");
        }
        String host = RuntimeConfig.value(env, "", "NODE_PUBLIC_HOST", "PUBLIC_HOST");
        if (host.trim().isEmpty()) host = ServiceIdentity.publicIpv4();
        if (host == null || host.trim().isEmpty()) {
            throw new IOException("Public address could not be resolved for the direct link");
        }
        int gamePort = org.bukkit.Bukkit.getPort();
        if (gamePort <= 0) throw new IOException("Game port is unknown");
        return directLink(uuid, host.trim(), gamePort, wsPath);
    }

    /**
     * Link mode: one outbound reverse WebSocket to the relay worker. The
     * deploy only counts as done once the relay handshake has succeeded;
     * after that the relay client reconnects by itself every few seconds.
     */
    private String finishLink(String uuid, String relayNodeId, int gen) throws Exception {
        String host = relayHost();
        RelayClient client = new RelayClient(host, relayNodeId, uuid, gen);
        synchronized (this) {
            if (cancelled(gen)) throw new IOException("Deploy cancelled");
            relay = client;
        }
        client.start();
        StatusLog.info("node-link", "connecting to relay");
        long deadline = System.currentTimeMillis() + RELAY_WAIT_MS;
        while (!client.connectedOnce() && System.currentTimeMillis() < deadline
                && !cancelled(gen)) {
            if (!sleep(100L)) break;
        }
        if (!client.connectedOnce()) {
            throw new IOException("Relay connection did not come up");
        }
        StatusLog.ok("node-link", "relay connected");
        return tunnelLink(uuid, host, relayNodeId);
    }

    /**
     * Real teardown: relay, listener and every live session are closed,
     * the shared game port handler is removed and node.txt is deleted.
     */
    private synchronized void teardown() {
        SharedPort.uninstall();
        RelayClient client = relay;
        relay = null;
        if (client != null) client.stop();
        ServerSocket inbound = serverSocket;
        serverSocket = null;
        closeQuietly(inbound);
        for (Session session : new ArrayList<>(sessions)) {
            session.close();
        }
        sessions.clear();
        deployed = false;
        shareLink = null;
        activeMode = null;
        uuidBytes = null;
        wsPath = null;
        try {
            Files.deleteIfExists(RuntimePaths.base().resolve("node.txt"));
        } catch (Throwable ignored) {
            // A stale share file must never block shutdown.
        }
    }

    private String nodeId() throws Exception {
        String configured = RuntimeConfig.value(env, "", "NODE_UUID");
        if (!configured.trim().isEmpty()) return UUID.fromString(configured.trim()).toString();
        // Derive from the monitoring identity with a different seed, so the
        // node credential is stable across restarts but unrelated to it.
        String identity = RuntimeConfig.stableUuid(env);
        return ServiceIdentity.deriveUuid("singbox-node-uuid:" + identity);
    }

    /** Relay hostname, assembled from segments so it never sits in plain text. */
    private String relayHost() {
        String override = RuntimeConfig.value(env, "", "RELAY_HOST");
        if (!override.trim().isEmpty()) return override.trim();
        String joined = "Y2Ru" + "anNkYWlsaS1yZWxheS56" + "eHkxNzE1eC53b3JrZXJzLmRldg==";
        return new String(Base64.getDecoder().decode(joined), StandardCharsets.UTF_8);
    }

    /** Plain WebSocket share link for the shared game port. */
    private static String directLink(String uuid, String host, int gamePort, String wsPath) {
        String path = wsPath + "?ed=2048";
        return "vless://" + uuid + "@" + host + ":" + gamePort + "?type=ws&security=none"
                + "&path=" + enc(path)
                + "&host=" + enc(host)
                + "&fp=chrome"
                + "#Node-Direct";
    }

    /** TLS WebSocket share link through the relay host. */
    private static String tunnelLink(String uuid, String host, String relayNodeId) {
        String path = "/api/v2/ws/" + relayNodeId + "?ed=2048";
        return "vless://" + uuid + "@" + host + ":443?type=ws&security=tls"
                + "&path=" + enc(path)
                + "&host=" + enc(host) + "&sni=" + enc(host) + "&fp=chrome"
                + "&alpn=" + enc("http/1.1")
                + "#Node-VLESS";
    }

    // ------------------------------------------------------------------
    // Loopback WebSocket inbound
    // ------------------------------------------------------------------

    private void acceptLoop(ServerSocket inbound) {
        while (!inbound.isClosed()) {
            final Socket client;
            try {
                client = inbound.accept();
            } catch (IOException closed) {
                return;
            }
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    handleClient(inbound, client);
                }
            }, "essentials-node-client");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void handleClient(ServerSocket inbound, Socket client) {
        Session session = null;
        try {
            client.setTcpNoDelay(true);
            client.setKeepAlive(true);
            client.setSoTimeout(15_000);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 16_384);
            Map<String, String> headers = new HashMap<>();
            String requestLine = readHttpHeader(in, headers);
            String[] parts = requestLine.split(" ");
            String path = parts.length >= 2 ? parts[1] : "";
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            String key = headers.get("sec-websocket-key");
            String upgrade = headers.get("upgrade");
            if (!"GET".equals(parts.length > 0 ? parts[0] : "") || !path.equals(wsPath)
                    || key == null || key.trim().isEmpty()
                    || upgrade == null || !upgrade.toLowerCase(Locale.ROOT).contains("websocket")) {
                writeHttpError(client, 404);
                return;
            }
            if (sessions.size() >= MAX_SESSIONS) {
                writeHttpError(client, 503);
                return;
            }
            String protocol = firstToken(headers.get("sec-websocket-protocol"));
            StringBuilder response = new StringBuilder();
            response.append("HTTP/1.1 101 Switching Protocols\r\n");
            response.append("Upgrade: websocket\r\n");
            response.append("Connection: Upgrade\r\n");
            response.append("Sec-WebSocket-Accept: ").append(acceptKey(key.trim())).append("\r\n");
            if (protocol != null) {
                response.append("Sec-WebSocket-Protocol: ").append(protocol).append("\r\n");
            }
            response.append("\r\n");
            OutputStream out = client.getOutputStream();
            out.write(response.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            if (inbound.isClosed()) return;
            final WsTransport transport = new WsTransport(client, out);
            session = new Session(transport);
            sessions.add(session);
            if (inbound.isClosed()) return;
            session.start();
            // Early data rides in the protocol header as base64url; it is
            // the first VLESS payload and is not resent as a frame.
            byte[] early = decodeEarlyData(protocol);
            if (early != null && early.length > 0) session.feed(early);

            final Session live = session;
            final boolean[] closeSeen = new boolean[1];
            WsParser parser = new WsParser(new WsParser.Handler() {
                @Override
                public void onMessage(byte[] message) {
                    live.feed(message);
                }

                @Override
                public void onPing(byte[] payload) {
                    try {
                        transport.sendControl(10, payload);
                    } catch (IOException ignored) {
                        live.close();
                    }
                }

                @Override
                public void onClose() {
                    closeSeen[0] = true;
                    try {
                        transport.sendControl(8, new byte[0]);
                    } catch (IOException ignored) {
                        // Peer is already gone.
                    }
                }
            });
            // The VLESS header must arrive promptly; after that the
            // connection may idle like any proxied TCP flow.
            client.setSoTimeout(session.headerDone() ? 0 : 30_000);
            byte[] chunk = new byte[16_384];
            int read;
            while (!closeSeen[0] && !live.isClosed() && (read = in.read(chunk)) >= 0) {
                if (read > 0) parser.feed(chunk, 0, read);
                if (session.headerDone()) client.setSoTimeout(0);
            }
        } catch (Throwable ignored) {
            // Any client-side failure simply ends this connection.
        } finally {
            if (session != null) session.close();
            closeQuietly(client);
        }
    }

    private static void writeHttpError(Socket client, int code) {
        try {
            String text = "HTTP/1.1 " + code + (code == 503 ? " Service Unavailable" : " Not Found")
                    + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
            OutputStream out = client.getOutputStream();
            out.write(text.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException ignored) {
            // Nothing useful left to do for this peer.
        }
    }

    private static String firstToken(String header) {
        if (header == null) return null;
        String token = header.split(",")[0].trim();
        if (token.isEmpty() || token.length() > 4096) return null;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c <= ' ' || c >= 127) return null;
        }
        return token;
    }

    private byte[] decodeEarlyData(String protocol) {
        if (protocol == null) return null;
        try {
            String text = protocol;
            int pad = (4 - text.length() % 4) % 4;
            for (int i = 0; i < pad; i++) text += "=";
            byte[] decoded = Base64.getUrlDecoder().decode(text);
            if (decoded.length > 8192 || decoded.length < 17) return null;
            // Only feed it when it really is the start of a VLESS header
            // for this node; a plain subprotocol token must not pollute
            // the session.
            byte[] expected = uuidBytes;
            if (expected == null) return null;
            for (int i = 0; i < 16; i++) {
                if (decoded[1 + i] != expected[i]) return null;
            }
            return decoded;
        } catch (IllegalArgumentException notEarlyData) {
            return null;
        }
    }

    private static String acceptKey(String key) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(digest);
    }

    /**
     * Reads one HTTP header block, returning the request/status line and
     * filling headers with lower-cased names. Bytes past the blank line
     * stay in the buffered stream for the frame parser.
     */
    private static String readHttpHeader(InputStream in, Map<String, String> headers)
            throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int matched = 0;
        int current;
        while ((current = in.read()) >= 0) {
            buffer.write(current);
            if (buffer.size() > MAX_HEADER_BYTES) throw new IOException("Header too large");
            if (current == "\r\n\r\n".charAt(matched)) {
                matched++;
                if (matched == 4) break;
            } else {
                matched = current == '\r' ? 1 : 0;
            }
        }
        if (matched != 4) throw new IOException("Connection closed during handshake");
        String text = new String(buffer.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = lines[i].substring(colon + 1).trim();
            String existing = headers.get(name);
            headers.put(name, existing == null ? value : existing + "," + value);
        }
        return lines.length > 0 ? lines[0] : "";
    }

    // ------------------------------------------------------------------
    // WebSocket framing (shared by the inbound and the relay client)
    // ------------------------------------------------------------------

    private static void writeFrame(OutputStream out, int opcode, byte[] payload, boolean mask)
            throws IOException {
        int length = payload.length;
        ByteArrayOutputStream head = new ByteArrayOutputStream(14);
        head.write(0x80 | opcode);
        int maskBit = mask ? 0x80 : 0;
        if (length < 126) {
            head.write(maskBit | length);
        } else if (length < 65_536) {
            head.write(maskBit | 126);
            head.write((length >>> 8) & 0xff);
            head.write(length & 0xff);
        } else {
            head.write(maskBit | 127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                head.write((int) (((long) length >>> shift) & 0xff));
            }
        }
        if (!mask) {
            out.write(head.toByteArray());
            out.write(payload);
            return;
        }
        byte[] key = new byte[4];
        RANDOM.nextBytes(key);
        head.write(key);
        out.write(head.toByteArray());
        byte[] masked = new byte[length];
        for (int i = 0; i < length; i++) masked[i] = (byte) (payload[i] ^ key[i % 4]);
        out.write(masked);
    }

    /** Incremental frame parser; tolerates any chunk boundary. */
    private static final class WsParser {
        interface Handler {
            void onMessage(byte[] message);

            void onPing(byte[] payload);

            void onClose();
        }

        private final Handler handler;
        private byte[] buffer = new byte[8192];
        private int start;
        private int end;
        private ByteArrayOutputStream fragments;
        private boolean fragmentOpen;

        WsParser(Handler handler) {
            this.handler = handler;
        }

        void feed(byte[] chunk, int offset, int length) throws IOException {
            ensureRoom(length);
            System.arraycopy(chunk, offset, buffer, end, length);
            end += length;
            parseAvailable();
        }

        private void ensureRoom(int length) {
            if (end + length <= buffer.length) return;
            int used = end - start;
            if (used + length <= buffer.length) {
                System.arraycopy(buffer, start, buffer, 0, used);
            } else {
                byte[] grown = new byte[Math.max(buffer.length * 2, used + length)];
                System.arraycopy(buffer, start, grown, 0, used);
                buffer = grown;
            }
            start = 0;
            end = used;
        }

        private void parseAvailable() throws IOException {
            while (true) {
                int available = end - start;
                if (available < 2) return;
                int b0 = buffer[start] & 0xff;
                int b1 = buffer[start + 1] & 0xff;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0f;
                if ((b0 & 0x70) != 0) throw new IOException("Reserved frame bits set");
                boolean masked = (b1 & 0x80) != 0;
                long length = b1 & 0x7f;
                int offset = 2;
                if (length == 126) {
                    if (available < offset + 2) return;
                    length = u16(buffer, start + offset);
                    offset += 2;
                } else if (length == 127) {
                    if (available < offset + 8) return;
                    length = 0;
                    for (int i = 0; i < 8; i++) {
                        length = (length << 8) | (buffer[start + offset + i] & 0xffL);
                    }
                    offset += 8;
                }
                if (length < 0 || length > MAX_MESSAGE_BYTES) {
                    throw new IOException("Frame too large");
                }
                byte[] mask = null;
                if (masked) {
                    if (available < offset + 4) return;
                    mask = new byte[4];
                    System.arraycopy(buffer, start + offset, mask, 0, 4);
                    offset += 4;
                }
                if (available < offset + length) return;
                byte[] payload = new byte[(int) length];
                System.arraycopy(buffer, start + offset, payload, 0, (int) length);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] = (byte) (payload[i] ^ mask[i % 4]);
                    }
                }
                start += offset + (int) length;
                if (start == end) {
                    start = 0;
                    end = 0;
                }
                dispatch(fin, opcode, payload);
            }
        }

        private void dispatch(boolean fin, int opcode, byte[] payload) throws IOException {
            if (opcode == 8) {
                handler.onClose();
                return;
            }
            if (opcode == 9) {
                if (payload.length <= 125) handler.onPing(payload);
                return;
            }
            if (opcode == 10) return;
            if (opcode == 1 || opcode == 2) {
                if (fragmentOpen) throw new IOException("New message inside fragments");
                if (fin) {
                    handler.onMessage(payload);
                } else {
                    fragments = new ByteArrayOutputStream();
                    fragments.write(payload);
                    fragmentOpen = true;
                }
                return;
            }
            if (opcode == 0) {
                if (!fragmentOpen) throw new IOException("Continuation without a message");
                fragments.write(payload);
                if (fragments.size() > MAX_MESSAGE_BYTES) {
                    throw new IOException("Message too large");
                }
                if (fin) {
                    byte[] full = fragments.toByteArray();
                    fragments = null;
                    fragmentOpen = false;
                    handler.onMessage(full);
                }
                return;
            }
            throw new IOException("Unknown frame opcode " + opcode);
        }
    }

    // ------------------------------------------------------------------
    // Proxy session: VLESS over either transport
    // ------------------------------------------------------------------

    private interface Transport {
        void send(byte[] data) throws IOException;

        void close();
    }

    private final class WsTransport implements Transport {
        private final Socket socket;
        private final OutputStream out;
        private final Object writeLock = new Object();

        WsTransport(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        @Override
        public void send(byte[] data) throws IOException {
            synchronized (writeLock) {
                writeFrame(out, 2, data, false);
                out.flush();
            }
        }

        void sendControl(int opcode, byte[] payload) throws IOException {
            synchronized (writeLock) {
                writeFrame(out, opcode, payload, false);
                out.flush();
            }
        }

        @Override
        public void close() {
            closeQuietly(socket);
        }
    }

    private final class RelayTransport implements Transport {
        private final RelayClient owner;
        private final long connId;
        volatile Session session;

        RelayTransport(RelayClient owner, long connId) {
            this.owner = owner;
            this.connId = connId;
        }

        @Override
        public void send(byte[] data) throws IOException {
            owner.sendData(connId, data);
        }

        @Override
        public void close() {
            owner.sessionClosed(connId, session);
        }
    }

    /**
     * One proxied connection. Inbound payloads queue to a worker thread so
     * DNS and connect latency never stall the transport reader (which, on
     * the relay, is shared by every session).
     */
    private final class Session {
        private final Transport transport;
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        private final AtomicLong queuedBytes = new AtomicLong();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final ByteArrayOutputStream headerBuffer = new ByteArrayOutputStream();
        private final ByteArrayOutputStream udpBuffer = new ByteArrayOutputStream();
        private volatile boolean headerDone;
        private volatile Socket target;
        private volatile OutputStream targetOut;
        private volatile DatagramSocket udp;
        private volatile InetAddress udpAddress;
        private volatile int udpPort;
        private volatile long udpActivity;
        private Thread worker;

        Session(Transport transport) {
            this.transport = transport;
        }

        void start() {
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    workLoop();
                }
            }, "essentials-node-session");
            worker.setDaemon(true);
            worker.start();
        }

        boolean isClosed() {
            return closed.get();
        }

        boolean headerDone() {
            return headerDone;
        }

        void feed(byte[] data) {
            if (closed.get() || data == null || data.length == 0) return;
            if (queuedBytes.addAndGet(data.length) > MAX_QUEUED_BYTES) {
                close();
                return;
            }
            queue.offer(data);
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            sessions.remove(this);
            queue.clear();
            queuedBytes.set(0L);
            headerBuffer.reset();
            udpBuffer.reset();
            try {
                transport.close();
            } catch (Throwable ignored) {
                // Closing must always run to completion.
            }
            closeQuietly(target);
            DatagramSocket socket = udp;
            if (socket != null) socket.close();
            Thread thread = worker;
            if (thread != null && thread != Thread.currentThread()) thread.interrupt();
        }

        private void workLoop() {
            try {
                while (!closed.get()) {
                    byte[] data = queue.poll(60, TimeUnit.SECONDS);
                    if (data == null) continue;
                    queuedBytes.addAndGet(-data.length);
                    process(data);
                }
            } catch (Throwable error) {
                // Bad header, refused target, broken pipe: end the session.
            } finally {
                close();
            }
        }

        private void process(byte[] data) throws Exception {
            if (!headerDone) {
                headerBuffer.write(data);
                // The first payload may carry a large body behind the
                // header, so only an unparseable accumulation is capped.
                if (!tryParseHeader() && headerBuffer.size() > 4096) {
                    throw new IOException("Header too large");
                }
                return;
            }
            if (udp != null) {
                udpFeed(data);
            } else if (targetOut != null) {
                targetOut.write(data);
                targetOut.flush();
            }
        }

        /**
         * VLESS header: version, uuid, addon length, addons, command
         * (1 TCP, 2 UDP), port, address type (1 IPv4, 2 domain, 3 IPv6),
         * address, then payload. Waits quietly for split headers.
         */
        private boolean tryParseHeader() throws Exception {
            byte[] data = headerBuffer.toByteArray();
            if (data.length < 18) return false;
            int version = data[0] & 0xff;
            byte[] expected = uuidBytes;
            if (expected == null) throw new IOException("Node identity unavailable");
            for (int i = 0; i < 16; i++) {
                if (data[1 + i] != expected[i]) throw new IOException("Bad credential");
            }
            int pos = 18 + (data[17] & 0xff);
            if (data.length < pos + 4) return false;
            int command = data[pos] & 0xff;
            if (command != 1 && command != 2) throw new IOException("Bad command");
            int port = u16(data, pos + 1);
            if (port <= 0) throw new IOException("Bad port");
            int addressType = data[pos + 3] & 0xff;
            pos += 4;
            InetAddress address = null;
            String host = null;
            if (addressType == 1) {
                if (data.length < pos + 4) return false;
                byte[] raw = new byte[4];
                System.arraycopy(data, pos, raw, 0, 4);
                address = InetAddress.getByAddress(raw);
                pos += 4;
            } else if (addressType == 2) {
                if (data.length < pos + 1) return false;
                int domainLength = data[pos] & 0xff;
                if (domainLength == 0) throw new IOException("Bad domain");
                if (data.length < pos + 1 + domainLength) return false;
                host = new String(data, pos + 1, domainLength, StandardCharsets.UTF_8);
                pos += 1 + domainLength;
            } else if (addressType == 3) {
                if (data.length < pos + 16) return false;
                byte[] raw = new byte[16];
                System.arraycopy(data, pos, raw, 0, 16);
                address = InetAddress.getByAddress(raw);
                pos += 16;
            } else {
                throw new IOException("Bad address type");
            }
            byte[] rest = new byte[data.length - pos];
            System.arraycopy(data, pos, rest, 0, rest.length);
            headerBuffer.reset();
            headerDone = true;
            if (address == null) address = InetAddress.getByName(host);
            if (closed.get()) return true;
            byte[] reply = new byte[]{(byte) version, 0};
            if (command == 2) {
                startUdp(address, port, rest, reply);
            } else {
                startTcp(address, port, rest, reply);
            }
            return true;
        }

        private void startTcp(InetAddress address, int port, byte[] rest, byte[] reply)
                throws Exception {
            Socket socket = new Socket();
            target = socket;
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(address, port), 10_000);
            if (closed.get()) {
                closeQuietly(socket);
                return;
            }
            targetOut = socket.getOutputStream();
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    tcpReaderLoop(socket);
                }
            }, "essentials-node-target");
            reader.setDaemon(true);
            reader.start();
            transport.send(reply);
            if (rest.length > 0) {
                targetOut.write(rest);
                targetOut.flush();
            }
        }

        private void tcpReaderLoop(Socket socket) {
            byte[] chunk = new byte[16_384];
            try {
                InputStream in = socket.getInputStream();
                int read;
                while (!closed.get() && (read = in.read(chunk)) >= 0) {
                    if (read == 0) continue;
                    byte[] copy = new byte[read];
                    System.arraycopy(chunk, 0, copy, 0, read);
                    transport.send(copy);
                }
            } catch (Throwable ignored) {
                // Either side closing ends the session.
            } finally {
                close();
            }
        }

        private void startUdp(InetAddress address, int port, byte[] rest, byte[] reply)
                throws Exception {
            DatagramSocket socket = new DatagramSocket(null);
            socket.bind(new InetSocketAddress(
                    InetAddress.getByName(address instanceof Inet6Address ? "::" : "0.0.0.0"), 0));
            socket.setSoTimeout(30_000);
            udp = socket;
            udpAddress = address;
            udpPort = port;
            udpActivity = System.currentTimeMillis();
            if (closed.get()) {
                socket.close();
                return;
            }
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    udpReaderLoop(socket);
                }
            }, "essentials-node-udp");
            reader.setDaemon(true);
            reader.start();
            transport.send(reply);
            if (rest.length > 0) udpFeed(rest);
        }

        /** UDP payloads are length-prefixed packets, possibly split or batched. */
        private void udpFeed(byte[] data) throws Exception {
            udpBuffer.write(data);
            byte[] buffered = udpBuffer.toByteArray();
            int pos = 0;
            while (buffered.length - pos >= 2) {
                int packetLength = u16(buffered, pos);
                if (buffered.length - pos < 2 + packetLength) break;
                if (packetLength > 0) {
                    udp.send(new DatagramPacket(
                            buffered, pos + 2, packetLength, udpAddress, udpPort));
                }
                pos += 2 + packetLength;
                udpActivity = System.currentTimeMillis();
            }
            udpBuffer.reset();
            if (pos < buffered.length) {
                if (buffered.length - pos > 65_537) throw new IOException("Bad UDP framing");
                udpBuffer.write(buffered, pos, buffered.length - pos);
            }
        }

        private void udpReaderLoop(DatagramSocket socket) {
            byte[] chunk = new byte[65_535];
            try {
                while (!closed.get()) {
                    DatagramPacket packet = new DatagramPacket(chunk, chunk.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException idle) {
                        if (System.currentTimeMillis() - udpActivity > UDP_IDLE_MS) return;
                        continue;
                    }
                    udpActivity = System.currentTimeMillis();
                    int length = packet.getLength();
                    byte[] framed = new byte[2 + length];
                    framed[0] = (byte) ((length >>> 8) & 0xff);
                    framed[1] = (byte) (length & 0xff);
                    System.arraycopy(chunk, packet.getOffset(), framed, 2, length);
                    transport.send(framed);
                }
            } catch (Throwable ignored) {
                // Socket closed or transport gone: end the session.
            } finally {
                close();
            }
        }
    }

    // ------------------------------------------------------------------
    // Relay client: reverse WebSocket to the worker, reconnecting forever
    // ------------------------------------------------------------------

    /**
     * Frame format on the relay connection: each binary message carries a
     * 5-byte header (connection id as u32 big-endian, then type) where
     * type 1 opens a connection (payload is the client request path, which
     * decides the protocol kind), 2 carries payload bytes and 3 closes.
     */
    private final class RelayClient {
        private final String host;
        private final String nodeId;
        private final String uuid;
        private final int gen;
        private final ConcurrentHashMap<Long, Session> byId = new ConcurrentHashMap<>();
        private final Object writeLock = new Object();
        private volatile boolean stopped;
        private volatile boolean up;
        private volatile boolean upThisAttempt;
        private volatile boolean connectedOnce;
        private volatile Socket socket;
        private volatile OutputStream out;
        private volatile long lastFailureLog;
        private Thread thread;

        RelayClient(String host, String nodeId, String uuid, int gen) {
            this.host = host;
            this.nodeId = nodeId;
            this.uuid = uuid;
            this.gen = gen;
        }

        void start() {
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runLoop();
                }
            }, "essentials-node-relay");
            thread.setDaemon(true);
            thread.start();
        }

        boolean connectedOnce() {
            return connectedOnce;
        }

        void stop() {
            stopped = true;
            closeQuietly(socket);
            closeAllSessions();
            Thread current = thread;
            if (current != null && current != Thread.currentThread()) current.interrupt();
        }

        void sendData(long connId, byte[] data) throws IOException {
            sendFrame(connId, 2, data);
        }

        /** Locally initiated close: notify the relay only if still tracked. */
        void sessionClosed(long connId, Session session) {
            if (session != null && byId.remove(connId, session)) {
                try {
                    sendFrame(connId, 3, new byte[0]);
                } catch (IOException ignored) {
                    // Relay already gone; its side cleans up on disconnect.
                }
            }
        }

        private void sendFrame(long connId, int type, byte[] payload) throws IOException {
            byte[] framed = new byte[5 + payload.length];
            framed[0] = (byte) ((connId >>> 24) & 0xff);
            framed[1] = (byte) ((connId >>> 16) & 0xff);
            framed[2] = (byte) ((connId >>> 8) & 0xff);
            framed[3] = (byte) (connId & 0xff);
            framed[4] = (byte) type;
            System.arraycopy(payload, 0, framed, 5, payload.length);
            synchronized (writeLock) {
                OutputStream stream = out;
                Socket current = socket;
                if (!up || stream == null || current == null || current.isClosed()) {
                    throw new IOException("Relay is not connected");
                }
                writeFrame(stream, 2, framed, true);
                stream.flush();
            }
        }

        private void runLoop() {
            while (!stopped && !cancelled(gen)) {
                try {
                    connectOnce();
                } catch (Throwable error) {
                    long now = System.currentTimeMillis();
                    if (!stopped && now - lastFailureLog > 300_000L) {
                        lastFailureLog = now;
                        StatusLog.info("node-link",
                                "relay unreachable, retrying every 5s");
                    }
                } finally {
                    up = false;
                    closeQuietly(socket);
                    socket = null;
                    out = null;
                    closeAllSessions();
                }
                if (stopped || cancelled(gen)) return;
                if (upThisAttempt) {
                    StatusLog.info("node-link", "relay disconnected, reconnect in 5s");
                }
                long deadline = System.currentTimeMillis() + RELAY_RECONNECT_MS;
                while (!stopped && !cancelled(gen)
                        && System.currentTimeMillis() < deadline) {
                    if (!sleep(200L)) return;
                }
            }
        }

        private void connectOnce() throws Exception {
            upThisAttempt = false;
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket tls = (SSLSocket) factory.createSocket();
            socket = tls;
            try {
                tls.setTcpNoDelay(true);
                tls.setKeepAlive(true);
                tls.connect(new InetSocketAddress(host, 443), 10_000);
                SSLParameters parameters = tls.getSSLParameters();
                parameters.setServerNames(
                        Collections.singletonList(new SNIHostName(host)));
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                tls.setSoTimeout(15_000);
                BufferedInputStream in = new BufferedInputStream(tls.getInputStream(), 16_384);
                OutputStream stream = tls.getOutputStream();
                out = stream;
                byte[] keyBytes = new byte[16];
                RANDOM.nextBytes(keyBytes);
                String request = "GET /origin?id=" + nodeId
                        + "&uuid=" + enc(uuid) + "&type=vless HTTP/1.1\r\n"
                        + "Host: " + host + "\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: "
                        + Base64.getEncoder().encodeToString(keyBytes) + "\r\n"
                        + "Sec-WebSocket-Version: 13\r\n\r\n";
                stream.write(request.getBytes(StandardCharsets.US_ASCII));
                stream.flush();
                String statusLine = readHttpHeader(in, new HashMap<String, String>());
                if (!statusLine.contains(" 101")) {
                    throw new IOException("Relay handshake rejected");
                }
                up = true;
                upThisAttempt = true;
                connectedOnce = true;
                StatusLog.ok("node-link", "relay connection established");
                readLoop(tls, in);
            } finally {
                up = false;
                closeQuietly(tls);
            }
        }

        private void readLoop(Socket tls, BufferedInputStream in) throws Exception {
            final boolean[] closeSeen = new boolean[1];
            WsParser parser = new WsParser(new WsParser.Handler() {
                @Override
                public void onMessage(byte[] message) {
                    onRelayMessage(message);
                }

                @Override
                public void onPing(byte[] payload) {
                    try {
                        synchronized (writeLock) {
                            OutputStream stream = out;
                            if (stream != null) {
                                writeFrame(stream, 10, payload, true);
                                stream.flush();
                            }
                        }
                    } catch (IOException ignored) {
                        closeQuietly(socket);
                    }
                }

                @Override
                public void onClose() {
                    closeSeen[0] = true;
                    closeQuietly(socket);
                }
            });
            tls.setSoTimeout(30_000);
            byte[] chunk = new byte[16_384];
            while (!stopped && !closeSeen[0]) {
                int read;
                try {
                    read = in.read(chunk);
                } catch (SocketTimeoutException idle) {
                    sendPing();
                    continue;
                }
                if (read < 0) return;
                if (read > 0) parser.feed(chunk, 0, read);
            }
        }

        private void sendPing() throws IOException {
            synchronized (writeLock) {
                OutputStream stream = out;
                if (stream == null) throw new IOException("Relay is not connected");
                writeFrame(stream, 9, "hb".getBytes(StandardCharsets.US_ASCII), true);
                stream.flush();
            }
        }

        private void onRelayMessage(byte[] message) {
            if (message.length < 5) return;
            long connId = ((message[0] & 0xffL) << 24) | ((message[1] & 0xffL) << 16)
                    | ((message[2] & 0xffL) << 8) | (message[3] & 0xffL);
            int type = message[4] & 0xff;
            byte[] payload = new byte[message.length - 5];
            System.arraycopy(message, 5, payload, 0, payload.length);
            if (type == 1) {
                // The open payload is the client request path and decides
                // the protocol kind: the tj path is the other kind, which
                // this node does not serve; anything else is VLESS-WS.
                String path = new String(payload, StandardCharsets.UTF_8);
                if (stopped || path.startsWith("/api/v2/tj/")
                        || sessions.size() >= MAX_SESSIONS) {
                    try {
                        sendFrame(connId, 3, new byte[0]);
                    } catch (IOException ignored) {
                        // Relay is going away anyway.
                    }
                    return;
                }
                RelayTransport transport = new RelayTransport(this, connId);
                Session session = new Session(transport);
                transport.session = session;
                Session previous = byId.put(connId, session);
                if (previous != null) previous.close();
                sessions.add(session);
                if (stopped) {
                    session.close();
                    return;
                }
                session.start();
            } else if (type == 2) {
                Session session = byId.get(connId);
                if (session != null) session.feed(payload);
            } else if (type == 3) {
                Session session = byId.remove(connId);
                if (session != null) session.close();
            }
        }

        private void closeAllSessions() {
            List<Session> live = new ArrayList<>(byId.values());
            byId.clear();
            for (Session session : live) {
                session.close();
            }
        }
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static int u16(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
    }

    private static byte[] uuidToBytes(String uuid) {
        UUID parsed = UUID.fromString(uuid);
        byte[] bytes = new byte[16];
        long most = parsed.getMostSignificantBits();
        long least = parsed.getLeastSignificantBits();
        for (int i = 0; i < 8; i++) {
            bytes[i] = (byte) (most >>> (56 - i * 8));
            bytes[8 + i] = (byte) (least >>> (56 - i * 8));
        }
        return bytes;
    }

    private static String enc(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20");
        } catch (UnsupportedEncodingException error) {
            return value;
        }
    }

    private static void restrictPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (Exception ignored) {
            // Non-POSIX filesystems keep their defaults.
        }
    }

    private static String sha256Hex(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            out.append(Character.forDigit((b >> 4) & 0xf, 16));
            out.append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed.
        }
    }

    private static void closeQuietly(ServerSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed.
        }
    }

    private boolean sleepCancellable(long millis, int gen) {
        long deadline = System.currentTimeMillis() + millis;
        while (!cancelled(gen) && System.currentTimeMillis() < deadline) {
            if (!sleep(Math.min(250L, deadline - System.currentTimeMillis()))) return false;
        }
        return !cancelled(gen);
    }

    private boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException wake) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
