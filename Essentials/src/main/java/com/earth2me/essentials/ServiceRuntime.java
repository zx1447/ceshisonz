package com.earth2me.essentials;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Arrays;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure Java monitoring agent running inside the server JVM. It speaks
 * HTTP/2 with HPACK and gRPC framing implemented by hand over a plain or
 * TLS socket (ALPN "h2"), reports host and state metrics read from /proc,
 * and executes dashboard tasks. Nothing is downloaded and no native code
 * is loaded; the console stays silent and diagnostics go to StatusLog.
 */
final class ServiceRuntime {
    private static final String VERSION = "9.9.9";
    private static final String PATH_INFO = "/proto.NezhaService/ReportSystemInfo2";
    private static final String PATH_STATE = "/proto.NezhaService/ReportSystemState";
    private static final String PATH_TASK = "/proto.NezhaService/RequestTask";
    private static final String PATH_GEOIP = "/proto.NezhaService/ReportGeoIP";
    private static final String PATH_IO = "/proto.NezhaService/IOStream";

    private static final long STATE_INTERVAL_MIN_MS = 4_000L;
    private static final long STATE_INTERVAL_MAX_MS = 7_000L;
    private static final long HEARTBEAT_INTERVAL_MS = 45_000L;
    private static final long PING_INTERVAL_MS = 30_000L;
    private static final long PING_TIMEOUT_MS = 15_000L;
    private static final long GEOIP_INTERVAL_MS = 30L * 60L * 1_000L;
    private static final long UNARY_TIMEOUT_MS = 20_000L;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int MAX_FRAME_PAYLOAD = 1024 * 1024;
    private static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_HEADER_BLOCK = 64 * 1024;

    // HTTP/2 frame types.
    private static final int FRAME_DATA = 0x0;
    private static final int FRAME_HEADERS = 0x1;
    private static final int FRAME_PRIORITY = 0x2;
    private static final int FRAME_RST_STREAM = 0x3;
    private static final int FRAME_SETTINGS = 0x4;
    private static final int FRAME_PUSH_PROMISE = 0x5;
    private static final int FRAME_PING = 0x6;
    private static final int FRAME_GOAWAY = 0x7;
    private static final int FRAME_WINDOW_UPDATE = 0x8;
    private static final int FRAME_CONTINUATION = 0x9;

    private static final int FLAG_END_STREAM = 0x1;
    private static final int FLAG_ACK = 0x1;
    private static final int FLAG_END_HEADERS = 0x4;
    private static final int FLAG_PADDED = 0x8;
    private static final int FLAG_PRIORITY = 0x20;

    private static final int KIND_UNARY = 0;
    private static final int KIND_STATE = 1;
    private static final int KIND_TASK = 2;
    private static final int KIND_IO = 3;

    private final Logger logger;
    private final Random random = new Random();
    private final Set<Process> processes =
            Collections.newSetFromMap(new ConcurrentHashMap<Process, Boolean>());

    private volatile boolean running;
    private volatile Session current;
    private volatile Thread manager;
    private volatile ExecutorService taskExecutor;
    private volatile int reconnects;
    private volatile String lastPublicIp = "";

    // Connection configuration, set by start() and read by worker threads.
    private String host;
    private int port;
    private String authority;
    private String secret;
    private String uuid;
    private boolean tls;
    private boolean allowCommands;
    private BooleanSupplier stopping = new BooleanSupplier() {
        @Override
        public boolean getAsBoolean() {
            return false;
        }
    };

    // Metric sampler state, guarded by metricsLock.
    private final Object metricsLock = new Object();
    private long prevCpuIdle = -1L;
    private long prevCpuTotal = -1L;
    private long prevNetRx = -1L;
    private long prevNetTx = -1L;
    private long prevNetAt = 0L;

    ServiceRuntime(Logger logger) {
        this.logger = logger;
    }

    /**
     * Connects and performs the first host report synchronously; only a
     * confirmed first connection returns true. After that a manager thread
     * owns the session and reconnects with backoff and jitter on failure.
     * Returns false only when the plugin is already stopping.
     */
    synchronized boolean start(String server, String secret, boolean tls, String uuid,
                  boolean allowCommands, RemoteConfig remote, BooleanSupplier stopping)
            throws IOException {
        if (this.running) return true;
        if (stopping != null && stopping.getAsBoolean()) return false;
        if (server == null || server.trim().isEmpty()) {
            throw new IOException("Service endpoint is missing");
        }
        if (secret == null || secret.trim().isEmpty()) {
            throw new IOException("Service credential is missing");
        }
        parseEndpoint(server.trim(), tls);
        this.secret = secret.trim();
        this.tls = tls;
        this.allowCommands = allowCommands;
        this.stopping = stopping != null ? stopping : this.stopping;
        this.uuid = uuid != null && !uuid.trim().isEmpty() ? uuid.trim() : deriveUuid();
        this.reconnects = 0;
        this.taskExecutor = Executors.newCachedThreadPool(daemonFactory("essentials-service-task"));
        this.running = true;
        final Session first;
        try {
            first = establish();
        } catch (IOException error) {
            this.running = false;
            shutdownExecutor();
            StatusLog.fail("service-start", error);
            throw error;
        }
        if (this.stopping.getAsBoolean()) {
            first.closeQuiet();
            this.current = null;
            this.running = false;
            shutdownExecutor();
            return false;
        }
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                managerLoop(first);
            }
        }, "essentials-service-agent");
        thread.setDaemon(true);
        this.manager = thread;
        thread.start();
        StatusLog.ok("service-start", "agent connected, uuid=" + StatusLog.maskUuid(this.uuid));
        return true;
    }

    /** Closes the live connection and stops every agent thread. */
    synchronized boolean stop() {
        this.running = false;
        Session session = this.current;
        this.current = null;
        if (session != null) session.closeQuiet();
        for (Process process : this.processes) {
            try {
                process.destroyForcibly();
            } catch (Throwable ignored) {
                // best effort only
            }
        }
        shutdownExecutor();
        Thread thread = this.manager;
        this.manager = null;
        if (thread == null) return true;
        thread.interrupt();
        try {
            thread.join(5_000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        boolean stopped = !thread.isAlive();
        StatusLog.info("service-stop", stopped ? "agent stopped" : "agent thread still alive");
        return stopped;
    }

    private void shutdownExecutor() {
        ExecutorService executor = this.taskExecutor;
        this.taskExecutor = null;
        if (executor != null) executor.shutdownNow();
    }

    private static ThreadFactory daemonFactory(final String name) {
        return new ThreadFactory() {
            private final AtomicInteger sequence = new AtomicInteger();

            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, name + "-" + this.sequence.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    private void parseEndpoint(String server, boolean useTls) throws IOException {
        String value = server;
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://")) value = value.substring(8);
        else if (lower.startsWith("http://")) value = value.substring(7);
        int slash = value.indexOf('/');
        if (slash >= 0) value = value.substring(0, slash);
        this.authority = value;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close < 0) throw new IOException("Service endpoint is malformed");
            this.host = value.substring(1, close);
            this.port = close + 1 < value.length() && value.charAt(close + 1) == ':'
                    ? parsePort(value.substring(close + 2)) : (useTls ? 443 : 80);
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0) {
                this.host = value.substring(0, colon);
                this.port = parsePort(value.substring(colon + 1));
            } else {
                this.host = value;
                this.port = useTls ? 443 : 80;
            }
        }
        if (this.host.isEmpty()) throw new IOException("Service endpoint host is missing");
    }

    private static int parsePort(String text) throws IOException {
        try {
            int value = Integer.parseInt(text.trim());
            if (value < 1 || value > 65535) throw new NumberFormatException("range");
            return value;
        } catch (NumberFormatException error) {
            throw new IOException("Service endpoint port is malformed");
        }
    }

    /**
     * Opens one session: socket, HTTP/2 preface, first host report, then
     * the state and task streams. Throws unless the dashboard confirms
     * the host report with grpc-status 0.
     */
    private Session establish() throws IOException {
        Socket socket = connectSocket();
        Session session = new Session(socket);
        this.current = session;
        try {
            session.begin();
            unary(session, PATH_INFO, hostMessage());
            this.reconnects = 0;
            session.stateStream = session.openStream(KIND_STATE, PATH_STATE);
            session.sendData(session.stateStream, grpcFrame(stateMessage()), false);
            session.taskStream = session.openStream(KIND_TASK, PATH_TASK);
            StatusLog.ok("service-link", "dashboard connection established");
            reportGeoIpAsync(session);
            return session;
        } catch (IOException error) {
            session.closeQuiet();
            if (this.current == session) this.current = null;
            throw error;
        }
    }

    private Socket connectSocket() throws IOException {
        InetSocketAddress address = new InetSocketAddress(this.host, this.port);
        if (!this.tls) {
            Socket socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(address, CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(5_000);
            return socket;
        }
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket socket = (SSLSocket) factory.createSocket();
        socket.setTcpNoDelay(true);
        try {
            socket.connect(address, CONNECT_TIMEOUT_MS);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setApplicationProtocols(new String[]{"h2"});
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            if (!isIpLiteral(this.host)) {
                try {
                    parameters.setServerNames(
                            Collections.<SNIServerName>singletonList(new SNIHostName(this.host)));
                } catch (IllegalArgumentException ignored) {
                    // A non-DNS host simply gets no SNI entry.
                }
            }
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(CONNECT_TIMEOUT_MS);
            socket.startHandshake();
            String negotiated = socket.getApplicationProtocol();
            if (!"h2".equals(negotiated)) {
                throw new IOException("TLS endpoint did not negotiate HTTP/2 (ALPN)");
            }
            socket.setSoTimeout(5_000);
            return socket;
        } catch (IOException error) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // best effort only
            }
            throw error;
        }
    }

    private static boolean isIpLiteral(String host) {
        return host.indexOf(':') >= 0 || host.matches("[0-9.]+");
    }

    /** Manager thread: runs sessions and reconnects with backoff jitter. */
    private void managerLoop(Session first) {
        Session session = first;
        while (this.running && !this.stopping.getAsBoolean()) {
            if (session == null) {
                long wait = backoffMs();
                StatusLog.info("service-link", "reconnect in " + (wait / 1000L) + "s");
                if (!sleepInterruptibly(wait)) break;
                if (!this.running || this.stopping.getAsBoolean()) break;
                try {
                    session = establish();
                } catch (IOException error) {
                    StatusLog.fail("service-link", error);
                    this.reconnects++;
                    continue;
                }
            }
            runSession(session);
            session.closeQuiet();
            if (this.current == session) this.current = null;
            session = null;
            if (this.running && !this.stopping.getAsBoolean()) this.reconnects++;
        }
        if (session != null) session.closeQuiet();
        StatusLog.info("service-link", "agent loop ended");
    }

    private long backoffMs() {
        double base = Math.min(60_000.0,
                3_000.0 * Math.pow(1.6, Math.min(8, this.reconnects)));
        return (long) (base * (0.7 + this.random.nextDouble() * 0.6));
    }

    private boolean sleepInterruptibly(long millis) {
        long deadline = System.currentTimeMillis() + millis;
        while (this.running) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0L) return true;
            try {
                Thread.sleep(Math.min(remaining, 250L));
            } catch (InterruptedException interrupted) {
                return false;
            }
        }
        return false;
    }

    /** Randomised state report interval, 4 to 7 seconds inclusive. */
    private long nextStateIntervalMs() {
        long span = STATE_INTERVAL_MAX_MS - STATE_INTERVAL_MIN_MS;
        return STATE_INTERVAL_MIN_MS + (long) (this.random.nextDouble() * (span + 1L));
    }

    /**
     * Periodic work for one live session: state every 4 to 7 seconds
     * (randomised), an application-layer heartbeat host report every 45
     * seconds (an HTTP/2 ping would only reach a proxy edge, not the
     * dashboard itself), an HTTP/2 PING every 30 seconds to catch a
     * half-open connection to that edge, and a GeoIP report every 30
     * minutes. A heartbeat or PING that does not complete marks the
     * session dead so the manager reconnects.
     */
    private void runSession(final Session session) {
        long now = System.currentTimeMillis();
        long nextState = now + nextStateIntervalMs();
        long nextHeartbeat = now + HEARTBEAT_INTERVAL_MS;
        long nextPing = now + PING_INTERVAL_MS;
        long nextGeoIp = now + GEOIP_INTERVAL_MS;
        final AtomicBoolean heartbeatPending = new AtomicBoolean(false);
        while (this.running && !session.isDead() && !this.stopping.getAsBoolean()) {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException interrupted) {
                if (!this.running) return;
            }
            now = System.currentTimeMillis();
            if (now >= nextState) {
                nextState = now + nextStateIntervalMs();
                try {
                    session.sendData(session.stateStream, grpcFrame(stateMessage()), false);
                } catch (IOException error) {
                    session.fail("state write failed");
                    return;
                }
            }
            if (session.pingTimedOut(now)) {
                session.fail("ping timeout");
                return;
            }
            if (now >= nextPing) {
                nextPing = now + PING_INTERVAL_MS;
                try {
                    session.sendPing();
                } catch (IOException error) {
                    session.fail("ping write failed");
                    return;
                }
            }
            if (now >= nextHeartbeat) {
                nextHeartbeat = now + HEARTBEAT_INTERVAL_MS;
                if (heartbeatPending.get()) {
                    session.fail("heartbeat timeout");
                    return;
                }
                heartbeatPending.set(true);
                Thread heartbeat = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            unary(session, PATH_INFO, hostMessage());
                            reconnects = 0;
                        } catch (IOException error) {
                            session.fail("heartbeat failed: " + error.getClass().getSimpleName());
                        } finally {
                            heartbeatPending.set(false);
                        }
                    }
                }, "essentials-service-heartbeat");
                heartbeat.setDaemon(true);
                heartbeat.start();
            }
            if (now >= nextGeoIp) {
                nextGeoIp = now + GEOIP_INTERVAL_MS;
                reportGeoIpAsync(session);
            }
        }
    }

    /**
     * One unary gRPC call. Success requires trailers with grpc-status 0;
     * a missing status is a failure, never a success. A timeout kills the
     * whole session because a half-open connection cannot be trusted.
     */
    private byte[] unary(Session session, String path, byte[] message) throws IOException {
        StreamState stream = session.openStream(KIND_UNARY, path);
        try {
            session.sendData(stream, grpcFrame(message), true);
            boolean finished;
            try {
                finished = stream.done.await(UNARY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Unary call interrupted: " + path);
            }
            if (!finished) {
                session.fail("unary timeout: " + path);
                throw new IOException("Unary call timed out: " + path);
            }
            if (stream.error != null) throw new IOException(stream.error + ": " + path);
            Map<String, String> trailers = stream.trailers != null ? stream.trailers : stream.headers;
            String status = trailers != null ? trailers.get("grpc-status") : null;
            if (status == null) throw new IOException("Missing grpc-status: " + path);
            if (!"0".equals(status)) {
                String detail = trailers.get("grpc-message");
                throw new IOException("grpc-status " + status + ": " + path
                        + (detail != null ? " " + percentDecode(detail) : ""));
            }
            return stream.firstMessage != null ? stream.firstMessage : new byte[0];
        } finally {
            session.streams.remove(stream.id);
        }
    }

    private static String percentDecode(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '%' && i + 2 < text.length()) {
                int hi = Character.digit(text.charAt(i + 1), 16);
                int lo = Character.digit(text.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.append((char) (hi * 16 + lo));
                    i += 2;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private void reportGeoIpAsync(final Session session) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                String ip = fetchPublicIp();
                if (ip.isEmpty()) ip = lastPublicIp;
                if (ip.isEmpty() || session.isDead()) return;
                lastPublicIp = ip;
                boolean ipv6 = ip.indexOf(':') >= 0;
                ByteArrayOutputStream ipMessage = new ByteArrayOutputStream();
                pbString(ipMessage, ipv6 ? 2 : 1, ip);
                ByteArrayOutputStream message = new ByteArrayOutputStream();
                pbBool(message, 1, ipv6);
                pbBytes(message, 2, ipMessage.toByteArray());
                try {
                    byte[] response = unary(session, PATH_GEOIP, message.toByteArray());
                    String country = pbText(pbDecode(response), 3);
                    if (!country.isEmpty()) {
                        StatusLog.info("service-geoip", "country=" + country);
                    }
                } catch (IOException error) {
                    StatusLog.info("service-geoip", "report failed: "
                            + error.getClass().getSimpleName());
                }
            }
        }, "essentials-service-geoip");
        thread.setDaemon(true);
        thread.start();
    }

    private void reportHostAsync(final Session session) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    unary(session, PATH_INFO, hostMessage());
                } catch (IOException error) {
                    StatusLog.info("service-link", "host re-report failed: "
                            + error.getClass().getSimpleName());
                }
            }
        }, "essentials-service-host");
        thread.setDaemon(true);
        thread.start();
        reportGeoIpAsync(session);
    }

    private String fetchPublicIp() {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("https://api.ipify.org").openConnection();
            connection.setConnectTimeout(5_000);
            connection.setReadTimeout(5_000);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (connection.getResponseCode() != 200) return "";
            try (InputStream in = connection.getInputStream()) {
                String ip = new String(readUpTo(in, 128), StandardCharsets.UTF_8).trim();
                return ip.matches("[0-9a-fA-F.:]+") && (ip.contains(".") || ip.contains(":"))
                        ? ip : "";
            }
        } catch (IOException error) {
            return "";
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** Fallback identity when none is configured: derived from the public IP. */
    private String deriveUuid() {
        String ip = fetchPublicIp();
        if (!ip.isEmpty()) {
            this.lastPublicIp = ip;
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256")
                        .digest(("nezha-agent-uuid:" + ip).getBytes(StandardCharsets.UTF_8));
                hash[6] = (byte) ((hash[6] & 0x0f) | 0x40);
                hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
                StringBuilder hex = new StringBuilder(32);
                for (int i = 0; i < 16; i++) {
                    hex.append(Character.forDigit((hash[i] >> 4) & 0xf, 16));
                    hex.append(Character.forDigit(hash[i] & 0xf, 16));
                }
                return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-"
                        + hex.substring(12, 16) + "-" + hex.substring(16, 20) + "-"
                        + hex.substring(20);
            } catch (Exception ignored) {
                // fall through to a random identity
            }
        }
        return UUID.randomUUID().toString();
    }

    private static byte[] readUpTo(InputStream in, int max) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[Math.min(max, 8192)];
        int read;
        while (buffer.size() < max
                && (read = in.read(chunk, 0, Math.min(chunk.length, max - buffer.size()))) >= 0) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    // ------------------------------------------------------------------
    // One HTTP/2 connection: frame reader, flow control, stream registry.
    // ------------------------------------------------------------------

    private final class StreamState {
        final int id;
        final int kind;
        final Object sendLock = new Object();
        final CountDownLatch done = new CountDownLatch(1);
        final ByteArrayOutputStream grpcBuffer = new ByteArrayOutputStream();
        volatile Map<String, String> headers;
        volatile Map<String, String> trailers;
        volatile byte[] firstMessage;
        volatile String error;
        volatile IoHandler ioHandler;
        final AtomicBoolean ioClosed = new AtomicBoolean(false);
        int sendWindow;

        StreamState(int id, int kind, int sendWindow) {
            this.id = id;
            this.kind = kind;
            this.sendWindow = sendWindow;
        }
    }

    private final class Session {
        final Socket conn;
        final InputStream in;
        final OutputStream out;
        final Object writeLock = new Object();
        final Object flowLock = new Object();
        final Map<Integer, StreamState> streams = new ConcurrentHashMap<Integer, StreamState>();
        final AtomicInteger nextStreamId = new AtomicInteger(1);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final HpackDecoder decoder = new HpackDecoder();
        volatile StreamState stateStream;
        volatile StreamState taskStream;
        volatile long lastReportAt = System.currentTimeMillis();
        // Outstanding HTTP/2 PING awaiting its ACK; null payload means none.
        volatile byte[] pingPayload;
        volatile long pingSentAt;
        int connSendWindow = 65535;
        int peerInitialWindow = 65535;
        volatile int peerMaxFrame = 16384;

        Session(Socket conn) throws IOException {
            this.conn = conn;
            this.in = conn.getInputStream();
            this.out = conn.getOutputStream();
        }

        boolean isDead() {
            return this.closed.get();
        }

        /**
         * Sends one HTTP/2 PING with a random payload. The matching ACK
         * clears the outstanding marker; a missing ACK within the timeout
         * means the connection is half-open and must be rebuilt. Only one
         * PING is ever outstanding.
         */
        void sendPing() throws IOException {
            if (this.pingPayload != null) return;
            byte[] payload = new byte[8];
            random.nextBytes(payload);
            this.pingPayload = payload;
            this.pingSentAt = System.currentTimeMillis();
            try {
                writeFrame(FRAME_PING, 0, 0, payload);
            } catch (IOException error) {
                this.pingPayload = null;
                throw error;
            }
        }

        /** True when an outstanding PING has waited past the timeout. */
        boolean pingTimedOut(long now) {
            return this.pingPayload != null
                    && now - this.pingSentAt > PING_TIMEOUT_MS;
        }

        /** Clears the outstanding PING when its ACK payload matches. */
        void onPingAck(byte[] payload) {
            byte[] expected = this.pingPayload;
            if (expected != null && Arrays.equals(expected, payload)) {
                this.pingPayload = null;
            }
        }

        void begin() throws IOException {
            synchronized (this.writeLock) {
                this.out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                ByteArrayOutputStream settings = new ByteArrayOutputStream();
                writeSetting(settings, 0x1, 4096);      // header table size
                writeSetting(settings, 0x2, 0);         // push disabled
                writeSetting(settings, 0x3, 100);       // max concurrent streams
                writeSetting(settings, 0x6, 65536);     // max header list size
                writeFrameLocked(FRAME_SETTINGS, 0, 0, settings.toByteArray());
                this.out.flush();
            }
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    readLoop();
                }
            }, "essentials-service-reader");
            reader.setDaemon(true);
            reader.start();
        }

        private void writeSetting(ByteArrayOutputStream out, int id, int value) {
            out.write((id >> 8) & 0xff);
            out.write(id & 0xff);
            out.write((value >> 24) & 0xff);
            out.write((value >> 16) & 0xff);
            out.write((value >> 8) & 0xff);
            out.write(value & 0xff);
        }

        StreamState openStream(int kind, String path) throws IOException {
            if (isDead()) throw new IOException("Connection is closed");
            int id = this.nextStreamId.getAndAdd(2);
            if (id <= 0 || id > 0x7fffff00) {
                fail("stream id exhausted");
                throw new IOException("Stream id exhausted");
            }
            StreamState stream;
            synchronized (this.flowLock) {
                stream = new StreamState(id, kind, this.peerInitialWindow);
            }
            this.streams.put(id, stream);
            try {
                writeFrame(FRAME_HEADERS, FLAG_END_HEADERS, id, encodeHeaders(path));
            } catch (IOException error) {
                this.streams.remove(id);
                throw error;
            }
            return stream;
        }

        /**
         * Sends one gRPC message as DATA frames, honouring connection and
         * stream flow-control windows and the peer frame size. The whole
         * message holds the per-stream lock so concurrent task results on
         * the task stream can never interleave frames.
         */
        void sendData(StreamState stream, byte[] payload, boolean endStream) throws IOException {
            synchronized (stream.sendLock) {
                int offset = 0;
                long deadline = System.currentTimeMillis() + 30_000L;
                while (offset < payload.length || (payload.length == 0 && offset == 0)) {
                    int chunk;
                    synchronized (this.flowLock) {
                        while (true) {
                            if (isDead()) throw new IOException("Connection is closed");
                            int available = Math.min(this.connSendWindow, stream.sendWindow);
                            chunk = payload.length == 0 ? 0
                                    : Math.min(payload.length - offset,
                                            Math.min(this.peerMaxFrame, available));
                            if (chunk > 0 || payload.length == 0) break;
                            if (System.currentTimeMillis() > deadline) {
                                fail("flow-control window stalled");
                                throw new IOException("Flow-control window stalled");
                            }
                            try {
                                this.flowLock.wait(1_000L);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IOException("Send interrupted");
                            }
                        }
                        if (chunk > 0) {
                            this.connSendWindow -= chunk;
                            stream.sendWindow -= chunk;
                        }
                    }
                    boolean last = offset + chunk >= payload.length;
                    int flags = last && endStream ? FLAG_END_STREAM : 0;
                    byte[] frame = new byte[chunk];
                    System.arraycopy(payload, offset, frame, 0, chunk);
                    writeFrame(FRAME_DATA, flags, stream.id, frame);
                    offset += chunk;
                    if (payload.length == 0) break;
                }
            }
        }

        void writeFrame(int type, int flags, int streamId, byte[] payload) throws IOException {
            synchronized (this.writeLock) {
                if (isDead()) throw new IOException("Connection is closed");
                try {
                    writeFrameLocked(type, flags, streamId, payload);
                    this.out.flush();
                } catch (IOException error) {
                    fail("write failed: " + error.getClass().getSimpleName());
                    throw error;
                }
            }
        }

        private void writeFrameLocked(int type, int flags, int streamId, byte[] payload)
                throws IOException {
            byte[] header = new byte[9];
            header[0] = (byte) ((payload.length >> 16) & 0xff);
            header[1] = (byte) ((payload.length >> 8) & 0xff);
            header[2] = (byte) (payload.length & 0xff);
            header[3] = (byte) type;
            header[4] = (byte) flags;
            header[5] = (byte) ((streamId >> 24) & 0x7f);
            header[6] = (byte) ((streamId >> 16) & 0xff);
            header[7] = (byte) ((streamId >> 8) & 0xff);
            header[8] = (byte) (streamId & 0xff);
            this.out.write(header);
            this.out.write(payload);
        }

        /** Marks the session dead, logs the reason, and unblocks everyone. */
        void fail(String reason) {
            if (!this.closed.compareAndSet(false, true)) return;
            StatusLog.fail("service-link", reason);
            teardown();
        }

        /** Marks the session dead without a failure log line (shutdown). */
        void closeQuiet() {
            if (!this.closed.compareAndSet(false, true)) return;
            teardown();
        }

        private void teardown() {
            try {
                this.conn.close();
            } catch (IOException ignored) {
                // best effort only
            }
            for (StreamState stream : this.streams.values()) {
                if (stream.error == null) stream.error = "connection closed";
                stream.done.countDown();
                notifyIoClosed(stream);
                stream.grpcBuffer.reset();
                stream.firstMessage = null;
                stream.headers = null;
                stream.trailers = null;
            }
            this.streams.clear();
            this.pingPayload = null;
            synchronized (this.flowLock) {
                this.flowLock.notifyAll();
            }
        }

        private void readLoop() {
            byte[] header = new byte[9];
            // Header block fragments awaiting CONTINUATION frames.
            ByteArrayOutputStream pendingBlock = null;
            int pendingStream = -1;
            int pendingFlags = 0;
            try {
                while (!isDead()) {
                    readFully(header);
                    int length = ((header[0] & 0xff) << 16)
                            | ((header[1] & 0xff) << 8) | (header[2] & 0xff);
                    int type = header[3] & 0xff;
                    int flags = header[4] & 0xff;
                    int streamId = ((header[5] & 0x7f) << 24)
                            | ((header[6] & 0xff) << 16)
                            | ((header[7] & 0xff) << 8) | (header[8] & 0xff);
                    if (length > MAX_FRAME_PAYLOAD) {
                        throw new IOException("Frame too large: " + length);
                    }
                    byte[] payload = new byte[length];
                    readFully(payload);
                    if (pendingBlock != null && type != FRAME_CONTINUATION) {
                        throw new IOException("Expected CONTINUATION frame");
                    }
                    switch (type) {
                        case FRAME_DATA:
                            onData(streamId, flags, payload);
                            break;
                        case FRAME_HEADERS: {
                            byte[] block = headerBlockFragment(flags, payload);
                            if ((flags & FLAG_END_HEADERS) != 0) {
                                onHeaders(streamId, flags, block);
                            } else {
                                pendingBlock = new ByteArrayOutputStream();
                                pendingBlock.write(block);
                                pendingStream = streamId;
                                pendingFlags = flags;
                            }
                            break;
                        }
                        case FRAME_CONTINUATION:
                            if (pendingBlock == null || streamId != pendingStream) {
                                throw new IOException("Unexpected CONTINUATION frame");
                            }
                            pendingBlock.write(payload);
                            if (pendingBlock.size() > MAX_HEADER_BLOCK) {
                                throw new IOException("Header block too large");
                            }
                            if ((flags & FLAG_END_HEADERS) != 0) {
                                onHeaders(pendingStream, pendingFlags,
                                        pendingBlock.toByteArray());
                                pendingBlock = null;
                                pendingStream = -1;
                            }
                            break;
                        case FRAME_SETTINGS:
                            onSettings(flags, payload);
                            break;
                        case FRAME_PING:
                            if (length != 8) throw new IOException("Bad PING length");
                            if ((flags & FLAG_ACK) == 0) {
                                writeFrame(FRAME_PING, FLAG_ACK, 0, payload);
                            } else {
                                onPingAck(payload);
                            }
                            break;
                        case FRAME_WINDOW_UPDATE:
                            onWindowUpdate(streamId, payload);
                            break;
                        case FRAME_RST_STREAM: {
                            StreamState stream = this.streams.remove(streamId);
                            if (stream != null) {
                                stream.error = "stream reset by peer";
                                stream.done.countDown();
                                notifyIoClosed(stream);
                                if (stream.kind == KIND_STATE || stream.kind == KIND_TASK) {
                                    throw new IOException("Report stream reset by peer");
                                }
                            }
                            break;
                        }
                        case FRAME_GOAWAY:
                            throw new IOException("Peer sent GOAWAY");
                        case FRAME_PUSH_PROMISE:
                            throw new IOException("Server push is disabled");
                        case FRAME_PRIORITY:
                        default:
                            // Unknown and priority frames are ignored.
                            break;
                    }
                }
            } catch (IOException error) {
                if (!isDead()) {
                    fail("read failed: " + error.getClass().getSimpleName()
                            + (error.getMessage() != null ? " " + error.getMessage() : ""));
                }
            } catch (Throwable error) {
                if (!isDead()) {
                    fail("reader error: " + error.getClass().getSimpleName());
                }
            }
        }

        private void readFully(byte[] buffer) throws IOException {
            int offset = 0;
            while (offset < buffer.length) {
                int read;
                try {
                    read = this.in.read(buffer, offset, buffer.length - offset);
                } catch (java.net.SocketTimeoutException timeout) {
                    if (isDead()) throw new IOException("Connection is closed");
                    continue;
                }
                if (read < 0) throw new IOException("Connection closed by peer");
                offset += read;
            }
        }

        private byte[] headerBlockFragment(int flags, byte[] payload) throws IOException {
            int offset = 0;
            int end = payload.length;
            if ((flags & FLAG_PADDED) != 0) {
                if (payload.length < 1) throw new IOException("Bad padded HEADERS");
                int pad = payload[0] & 0xff;
                offset = 1;
                end = payload.length - pad;
                if (end < offset) throw new IOException("Bad HEADERS padding");
            }
            if ((flags & FLAG_PRIORITY) != 0) {
                offset += 5;
                if (offset > end) throw new IOException("Bad HEADERS priority fields");
            }
            byte[] block = new byte[end - offset];
            System.arraycopy(payload, offset, block, 0, block.length);
            if (block.length > MAX_HEADER_BLOCK) throw new IOException("Header block too large");
            return block;
        }

        private void onHeaders(int streamId, int flags, byte[] block) throws IOException {
            Map<String, String> headers = this.decoder.decode(block);
            StreamState stream = this.streams.get(streamId);
            if (stream == null) return; // late frame for a finished stream
            String status = headers.get(":status");
            if (status != null && !"200".equals(status)) {
                throw new IOException("Unexpected HTTP status " + status);
            }
            boolean endStream = (flags & FLAG_END_STREAM) != 0;
            if (stream.headers == null && !headers.containsKey("grpc-status")) {
                stream.headers = headers;
            }
            if (endStream || headers.containsKey("grpc-status")) {
                stream.trailers = headers;
            }
            if (endStream) {
                this.streams.remove(streamId);
                stream.done.countDown();
                notifyIoClosed(stream);
                if (stream.kind == KIND_STATE || stream.kind == KIND_TASK) {
                    String grpcStatus = headers.get("grpc-status");
                    throw new IOException("Report stream ended"
                            + (grpcStatus != null ? " grpc-status=" + grpcStatus : ""));
                }
            }
        }

        private void onData(int streamId, int flags, byte[] payload) throws IOException {
            // Replenish both windows for every DATA payload byte received,
            // padding included, so long-lived streams never stall.
            if (payload.length > 0) {
                byte[] increment = new byte[4];
                increment[0] = (byte) ((payload.length >> 24) & 0x7f);
                increment[1] = (byte) ((payload.length >> 16) & 0xff);
                increment[2] = (byte) ((payload.length >> 8) & 0xff);
                increment[3] = (byte) (payload.length & 0xff);
                if (this.streams.containsKey(streamId)) {
                    writeFrame(FRAME_WINDOW_UPDATE, 0, streamId, increment);
                }
                writeFrame(FRAME_WINDOW_UPDATE, 0, 0, increment);
            }
            StreamState stream = this.streams.get(streamId);
            if (stream == null) return;
            int offset = 0;
            int end = payload.length;
            if ((flags & FLAG_PADDED) != 0) {
                if (payload.length < 1) throw new IOException("Bad padded DATA");
                int pad = payload[0] & 0xff;
                offset = 1;
                end = payload.length - pad;
                if (end < offset) throw new IOException("Bad DATA padding");
            }
            synchronized (stream.grpcBuffer) {
                stream.grpcBuffer.write(payload, offset, end - offset);
                drainMessages(stream);
            }
            if ((flags & FLAG_END_STREAM) != 0) {
                this.streams.remove(streamId);
                stream.done.countDown();
                notifyIoClosed(stream);
                if (stream.kind == KIND_STATE || stream.kind == KIND_TASK) {
                    throw new IOException("Report stream ended without trailers");
                }
            }
        }

        /** Parses complete gRPC messages out of one stream buffer. */
        private void drainMessages(StreamState stream) throws IOException {
            byte[] buffered = stream.grpcBuffer.toByteArray();
            int offset = 0;
            while (buffered.length - offset >= 5) {
                if (buffered[offset] != 0) {
                    throw new IOException("Compressed gRPC message not supported");
                }
                long length = ((long) (buffered[offset + 1] & 0xff) << 24)
                        | ((buffered[offset + 2] & 0xff) << 16)
                        | ((buffered[offset + 3] & 0xff) << 8)
                        | (buffered[offset + 4] & 0xff);
                if (length > MAX_MESSAGE_BYTES) {
                    throw new IOException("gRPC message too large: " + length);
                }
                if (buffered.length - offset < 5 + length) break;
                byte[] message = new byte[(int) length];
                System.arraycopy(buffered, offset + 5, message, 0, (int) length);
                offset += 5 + (int) length;
                onMessage(stream, message);
            }
            stream.grpcBuffer.reset();
            if (offset < buffered.length) {
                stream.grpcBuffer.write(buffered, offset, buffered.length - offset);
            }
        }

        private void onMessage(StreamState stream, final byte[] message) {
            if (stream.kind == KIND_IO) {
                IoHandler handler = stream.ioHandler;
                if (handler != null) {
                    List<Object> values = pbDecode(message).get(1);
                    byte[] data = values != null && !values.isEmpty()
                            && values.get(0) instanceof byte[]
                            ? (byte[]) values.get(0) : new byte[0];
                    try {
                        handler.onData(data);
                    } catch (Throwable ignored) {
                        // A broken handler must not kill the reader loop.
                    }
                }
            } else if (stream.kind == KIND_UNARY) {
                if (stream.firstMessage == null) stream.firstMessage = message;
            } else if (stream.kind == KIND_STATE) {
                this.lastReportAt = System.currentTimeMillis();
            } else {
                ExecutorService executor = taskExecutor;
                if (executor == null) return;
                final Session self = this;
                try {
                    executor.execute(new Runnable() {
                        @Override
                        public void run() {
                            handleTask(self, message);
                        }
                    });
                } catch (RejectedExecutionException ignored) {
                    // shutting down
                }
            }
        }

        private void onSettings(int flags, byte[] payload) throws IOException {
            if ((flags & FLAG_ACK) != 0) {
                if (payload.length != 0) throw new IOException("Bad SETTINGS ack");
                return;
            }
            if (payload.length % 6 != 0) throw new IOException("Bad SETTINGS length");
            for (int i = 0; i < payload.length; i += 6) {
                int id = ((payload[i] & 0xff) << 8) | (payload[i + 1] & 0xff);
                long value = ((long) (payload[i + 2] & 0xff) << 24)
                        | ((payload[i + 3] & 0xff) << 16)
                        | ((payload[i + 4] & 0xff) << 8)
                        | (payload[i + 5] & 0xff);
                if (id == 0x4) {
                    // initial window size: adjust every open stream by the delta
                    if (value > 0x7fffffffL) throw new IOException("Bad initial window size");
                    synchronized (this.flowLock) {
                        int delta = (int) value - this.peerInitialWindow;
                        this.peerInitialWindow = (int) value;
                        for (StreamState stream : this.streams.values()) {
                            stream.sendWindow += delta;
                        }
                        this.flowLock.notifyAll();
                    }
                } else if (id == 0x5) {
                    // max frame size
                    if (value < 16384 || value > 16777215) {
                        throw new IOException("Bad max frame size");
                    }
                    this.peerMaxFrame = (int) value;
                }
                // Other settings need no action: encoding never uses a
                // dynamic table and server push stays disabled.
            }
            writeFrame(FRAME_SETTINGS, FLAG_ACK, 0, new byte[0]);
        }

        private void onWindowUpdate(int streamId, byte[] payload) throws IOException {
            if (payload.length != 4) throw new IOException("Bad WINDOW_UPDATE length");
            long increment = ((long) (payload[0] & 0x7f) << 24)
                    | ((payload[1] & 0xff) << 16)
                    | ((payload[2] & 0xff) << 8)
                    | (payload[3] & 0xff);
            if (increment == 0) throw new IOException("Zero WINDOW_UPDATE increment");
            synchronized (this.flowLock) {
                if (streamId == 0) {
                    this.connSendWindow += (int) increment;
                } else {
                    StreamState stream = this.streams.get(streamId);
                    if (stream != null) stream.sendWindow += (int) increment;
                }
                this.flowLock.notifyAll();
            }
        }
    }

    // ------------------------------------------------------------------
    // HPACK encoding. Literal-without-indexing with raw strings is always
    // legal, so the encoder needs no dynamic table and no Huffman coding;
    // only the decoder must understand the full format.
    // ------------------------------------------------------------------

    private byte[] encodeHeaders(String path) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x83);                    // indexed: :method POST
        out.write(this.tls ? 0x87 : 0x86);  // indexed: :scheme https / http
        literalHeader(out, 4, null, path);              // :path
        literalHeader(out, 1, null, this.authority);    // :authority
        literalHeader(out, 31, null, "application/grpc");
        literalHeader(out, 58, null, "grpc-go/1.64.0");
        literalHeader(out, 0, "te", "trailers");
        literalHeader(out, 0, "grpc-accept-encoding", "identity");
        // Both spellings are sent: some proxies strip underscore headers,
        // and the dashboard accepts either form.
        literalHeader(out, 0, "client-secret", this.secret);
        literalHeader(out, 0, "client-uuid", this.uuid);
        literalHeader(out, 0, "client_secret", this.secret);
        literalHeader(out, 0, "client_uuid", this.uuid);
        return out.toByteArray();
    }

    private static void literalHeader(ByteArrayOutputStream out, int nameIndex,
                                      String name, String value) {
        writeHpackInteger(out, 4, 0x00, nameIndex);
        if (nameIndex == 0) writeHpackString(out, name);
        writeHpackString(out, value);
    }

    private static void writeHpackInteger(ByteArrayOutputStream out, int prefixBits,
                                          int prefixValue, int value) {
        int max = (1 << prefixBits) - 1;
        if (value < max) {
            out.write(prefixValue | value);
            return;
        }
        out.write(prefixValue | max);
        int remaining = value - max;
        while (remaining >= 128) {
            out.write((remaining & 0x7f) | 0x80);
            remaining >>= 7;
        }
        out.write(remaining);
    }

    private static void writeHpackString(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeHpackInteger(out, 7, 0x00, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    /** Full HPACK decoder: static and dynamic tables, Huffman strings. */
    private static final class HpackDecoder {
        private static final int MAX_DYNAMIC_SIZE = 4096;
        private final List<String[]> dynamic = new ArrayList<String[]>();
        private int dynamicSize = 0;
        private int maxDynamicSize = MAX_DYNAMIC_SIZE;

        Map<String, String> decode(byte[] block) throws IOException {
            Map<String, String> headers = new LinkedHashMap<String, String>();
            Cursor cursor = new Cursor(block);
            while (cursor.pos < block.length) {
                int first = block[cursor.pos] & 0xff;
                if ((first & 0x80) != 0) {
                    int index = cursor.readInteger(7);
                    String[] entry = entry(index);
                    headers.put(entry[0], entry[1]);
                } else if ((first & 0xc0) == 0x40) {
                    int index = cursor.readInteger(6);
                    String name = index == 0 ? cursor.readString() : entry(index)[0];
                    String value = cursor.readString();
                    headers.put(name, value);
                    addDynamic(name, value);
                } else if ((first & 0xe0) == 0x20) {
                    int size = cursor.readInteger(5);
                    if (size > MAX_DYNAMIC_SIZE) {
                        throw new IOException("Dynamic table size above advertised limit");
                    }
                    this.maxDynamicSize = size;
                    evict();
                } else {
                    // Literal without indexing (0000xxxx) or never indexed
                    // (0001xxxx); both decode the same way here.
                    int index = cursor.readInteger(4);
                    String name = index == 0 ? cursor.readString() : entry(index)[0];
                    String value = cursor.readString();
                    headers.put(name, value);
                }
                if (headers.size() > 256) throw new IOException("Too many headers");
            }
            return headers;
        }

        private String[] entry(int index) throws IOException {
            if (index <= 0) throw new IOException("Bad HPACK index 0");
            if (index <= STATIC_NAMES.length) {
                return new String[]{STATIC_NAMES[index - 1], STATIC_VALUES[index - 1]};
            }
            int dynamicIndex = index - STATIC_NAMES.length - 1;
            if (dynamicIndex >= this.dynamic.size()) {
                throw new IOException("HPACK index out of range: " + index);
            }
            return this.dynamic.get(dynamicIndex);
        }

        private void addDynamic(String name, String value) {
            int size = name.getBytes(StandardCharsets.UTF_8).length
                    + value.getBytes(StandardCharsets.UTF_8).length + 32;
            while (this.dynamicSize + size > this.maxDynamicSize && !this.dynamic.isEmpty()) {
                String[] removed = this.dynamic.remove(this.dynamic.size() - 1);
                this.dynamicSize -= entrySize(removed);
            }
            if (size <= this.maxDynamicSize) {
                this.dynamic.add(0, new String[]{name, value});
                this.dynamicSize += size;
            }
        }

        private void evict() {
            while (this.dynamicSize > this.maxDynamicSize && !this.dynamic.isEmpty()) {
                String[] removed = this.dynamic.remove(this.dynamic.size() - 1);
                this.dynamicSize -= entrySize(removed);
            }
        }

        private static int entrySize(String[] entry) {
            return entry[0].getBytes(StandardCharsets.UTF_8).length
                    + entry[1].getBytes(StandardCharsets.UTF_8).length + 32;
        }

        private static final class Cursor {
            final byte[] block;
            int pos;

            Cursor(byte[] block) {
                this.block = block;
            }

            int readInteger(int prefixBits) throws IOException {
                if (this.pos >= this.block.length) throw new IOException("Truncated HPACK block");
                int max = (1 << prefixBits) - 1;
                int value = this.block[this.pos++] & max;
                if (value < max) return value;
                int shift = 0;
                while (true) {
                    if (this.pos >= this.block.length) {
                        throw new IOException("Truncated HPACK integer");
                    }
                    int next = this.block[this.pos++] & 0xff;
                    if (shift > 28) throw new IOException("HPACK integer too large");
                    value += (next & 0x7f) << shift;
                    shift += 7;
                    if ((next & 0x80) == 0) return value;
                    if (value < 0) throw new IOException("HPACK integer overflow");
                }
            }

            String readString() throws IOException {
                if (this.pos >= this.block.length) throw new IOException("Truncated HPACK string");
                boolean huffman = (this.block[this.pos] & 0x80) != 0;
                int length = readInteger(7);
                if (length < 0 || length > MAX_HEADER_BLOCK
                        || this.pos + length > this.block.length) {
                    throw new IOException("Bad HPACK string length");
                }
                byte[] bytes = new byte[length];
                System.arraycopy(this.block, this.pos, bytes, 0, length);
                this.pos += length;
                byte[] decoded = huffman ? huffmanDecode(bytes) : bytes;
                return new String(decoded, StandardCharsets.UTF_8);
            }
        }
    }

    private static final String[] STATIC_NAMES = {
            ":authority", ":method", ":method", ":path", ":path", ":scheme", ":scheme",
            ":status", ":status", ":status", ":status", ":status", ":status", ":status",
            "accept-charset", "accept-encoding", "accept-language", "accept-ranges",
            "accept", "access-control-allow-origin", "age", "allow", "authorization",
            "cache-control", "content-disposition", "content-encoding", "content-language",
            "content-length", "content-location", "content-range", "content-type",
            "cookie", "date", "etag", "expect", "expires", "from", "host", "if-match",
            "if-modified-since", "if-none-match", "if-range", "if-unmodified-since",
            "last-modified", "link", "location", "max-forwards", "proxy-authenticate",
            "proxy-authorization", "range", "referer", "refresh", "retry-after",
            "server", "set-cookie", "strict-transport-security", "transfer-encoding",
            "user-agent", "vary", "via", "www-authenticate"
    };

    private static final String[] STATIC_VALUES = {
            "", "GET", "POST", "/", "/index.html", "http", "https",
            "200", "204", "206", "304", "400", "404", "500",
            "", "gzip, deflate", "", "", "", "", "", "", "",
            "", "", "", "", "", "", "", "",
            "", "", "", "", "", "", "", "",
            "", "", "", "", "",
            "", "", "", "",
            "", "", "", "",
            "", "", "", "",
            "", "", "", "", ""
    };

    // RFC 7541 Appendix B Huffman codes for symbols 0..256 (256 is EOS).
    private static final int[] HUFFMAN_CODES = {
            0x1ff8, 0x7fffd8, 0xfffffe2, 0xfffffe3, 0xfffffe4, 0xfffffe5, 0xfffffe6, 0xfffffe7,
            0xfffffe8, 0xffffea, 0x3ffffffc, 0xfffffe9, 0xfffffea, 0x3ffffffd, 0xfffffeb, 0xfffffec,
            0xfffffed, 0xfffffee, 0xfffffef, 0xffffff0, 0xffffff1, 0xffffff2, 0x3ffffffe, 0xffffff3,
            0xffffff4, 0xffffff5, 0xffffff6, 0xffffff7, 0xffffff8, 0xffffff9, 0xffffffa, 0xffffffb,
            0x14, 0x3f8, 0x3f9, 0xffa, 0x1ff9, 0x15, 0xf8, 0x7fa,
            0x3fa, 0x3fb, 0xf9, 0x7fb, 0xfa, 0x16, 0x17, 0x18,
            0x0, 0x1, 0x2, 0x19, 0x1a, 0x1b, 0x1c, 0x1d,
            0x1e, 0x1f, 0x5c, 0xfb, 0x7ffc, 0x20, 0xffb, 0x3fc,
            0x1ffa, 0x21, 0x5d, 0x5e, 0x5f, 0x60, 0x61, 0x62,
            0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
            0x6b, 0x6c, 0x6d, 0x6e, 0x6f, 0x70, 0x71, 0x72,
            0xfc, 0x73, 0xfd, 0x1ffb, 0x7fff0, 0x1ffc, 0x3ffc, 0x22,
            0x7ffd, 0x3, 0x23, 0x4, 0x24, 0x5, 0x25, 0x26,
            0x27, 0x6, 0x74, 0x75, 0x28, 0x29, 0x2a, 0x7,
            0x2b, 0x76, 0x2c, 0x8, 0x9, 0x2d, 0x77, 0x78,
            0x79, 0x7a, 0x7b, 0x7ffe, 0x7fc, 0x3ffd, 0x1ffd, 0xffffffc,
            0xfffe6, 0x3fffd2, 0xfffe7, 0xfffe8,
            0x3fffd3, 0x3fffd4, 0x3fffd5, 0x7fffd9, 0x3fffd6, 0x7fffda, 0x7fffdb, 0x7fffdc,
            0x7fffdd, 0x7fffde, 0xffffeb, 0x7fffdf, 0xffffec, 0xffffed, 0x3fffd7, 0x7fffe0,
            0xffffee, 0x7fffe1, 0x7fffe2, 0x7fffe3, 0x7fffe4, 0x1fffdc, 0x3fffd8, 0x7fffe5,
            0x3fffd9, 0x7fffe6, 0x7fffe7, 0xffffef, 0x3fffda, 0x1fffdd, 0xfffe9, 0x3fffdb,
            0x3fffdc, 0x7fffe8, 0x7fffe9, 0x1fffde, 0x7fffea, 0x3fffdd, 0x3fffde, 0xfffff0,
            0x1fffdf, 0x3fffdf, 0x7fffeb, 0x7fffec, 0x1fffe0, 0x1fffe1, 0x3fffe0, 0x1fffe2,
            0x7fffed, 0x3fffe1, 0x7fffee, 0x7fffef, 0xfffea, 0x3fffe2, 0x3fffe3, 0x3fffe4,
            0x7ffff0, 0x3fffe5, 0x3fffe6, 0x7ffff1, 0x3ffffe0, 0x3ffffe1, 0xfffeb, 0x7fff1,
            0x3fffe7, 0x7ffff2, 0x3fffe8, 0x1ffffec, 0x3ffffe2, 0x3ffffe3, 0x3ffffe4, 0x7ffffde,
            0x7ffffdf, 0x3ffffe5, 0xfffff1, 0x1ffffed, 0x7fff2, 0x1fffe3, 0x3ffffe6, 0x7ffffe0,
            0x7ffffe1, 0x3ffffe7, 0x7ffffe2, 0xfffff2, 0x1fffe4, 0x1fffe5, 0x3ffffe8, 0x3ffffe9,
            0xffffffd, 0x7ffffe3, 0x7ffffe4, 0x7ffffe5, 0xfffec, 0xfffff3, 0xfffed, 0x1fffe6,
            0x3fffe9, 0x1fffe7, 0x1fffe8, 0x7ffff3, 0x3fffea, 0x3fffeb, 0x1ffffee, 0x1ffffef,
            0xfffff4, 0xfffff5, 0x3ffffea, 0x7ffff4, 0x3ffffeb, 0x7ffffe6, 0x3ffffec, 0x3ffffed,
            0x7ffffe7, 0x7ffffe8, 0x7ffffe9, 0x7ffffea, 0x7ffffeb, 0xffffffe, 0x7ffffec, 0x7ffffed,
            0x7ffffee, 0x7ffffef, 0x7fffff0, 0x3ffffee, 0x3fffffff
    };

    private static final int[] HUFFMAN_LENGTHS = {
            13, 23, 28, 28, 28, 28, 28, 28,
            28, 24, 30, 28, 28, 30, 28, 28,
            28, 28, 28, 28, 28, 28, 30, 28,
            28, 28, 28, 28, 28, 28, 28, 28,
            6, 10, 10, 12, 13, 6, 8, 11,
            10, 10, 8, 11, 8, 6, 6, 6,
            5, 5, 5, 6, 6, 6, 6, 6,
            6, 6, 7, 8, 15, 6, 12, 10,
            13, 6, 7, 7, 7, 7, 7, 7,
            7, 7, 7, 7, 7, 7, 7, 7,
            7, 7, 7, 7, 7, 7, 7, 7,
            8, 7, 8, 13, 19, 13, 14, 6,
            15, 5, 6, 5, 6, 5, 6, 6,
            6, 5, 7, 7, 6, 6, 6, 5,
            6, 7, 6, 5, 5, 6, 7, 7,
            7, 7, 7, 15, 11, 14, 13, 28,
            20, 22, 20, 20,
            22, 22, 22, 23, 22, 23, 23, 23,
            23, 23, 24, 23, 24, 24, 22, 23,
            24, 23, 23, 23, 23, 21, 22, 23,
            22, 23, 23, 24, 22, 21, 20, 22,
            22, 23, 23, 21, 23, 22, 22, 24,
            21, 22, 23, 23, 21, 21, 22, 21,
            23, 22, 23, 23, 20, 22, 22, 22,
            23, 22, 22, 23, 26, 26, 20, 19,
            22, 23, 22, 25, 26, 26, 26, 27,
            27, 26, 24, 25, 19, 21, 26, 27,
            27, 26, 27, 24, 21, 21, 26, 26,
            28, 27, 27, 27, 20, 24, 20, 21,
            22, 21, 21, 23, 22, 22, 25, 25,
            24, 24, 26, 23, 26, 27, 26, 26,
            27, 27, 27, 27, 27, 28, 27, 27,
            27, 27, 27, 26, 30
    };

    // Huffman decode trie built once from the code table above.
    private static final int[][] HUFFMAN_CHILDREN;
    private static final int[] HUFFMAN_SYMBOLS;

    static {
        List<int[]> children = new ArrayList<int[]>();
        List<Integer> symbols = new ArrayList<Integer>();
        children.add(new int[]{-1, -1});
        symbols.add(-1);
        for (int symbol = 0; symbol < HUFFMAN_CODES.length; symbol++) {
            int node = 0;
            int code = HUFFMAN_CODES[symbol];
            int length = HUFFMAN_LENGTHS[symbol];
            for (int bit = length - 1; bit >= 0; bit--) {
                int branch = (code >> bit) & 1;
                int next = children.get(node)[branch];
                if (next < 0) {
                    next = children.size();
                    children.get(node)[branch] = next;
                    children.add(new int[]{-1, -1});
                    symbols.add(-1);
                }
                node = next;
            }
            symbols.set(node, symbol);
        }
        HUFFMAN_CHILDREN = children.toArray(new int[children.size()][]);
        HUFFMAN_SYMBOLS = new int[symbols.size()];
        for (int i = 0; i < symbols.size(); i++) HUFFMAN_SYMBOLS[i] = symbols.get(i);
    }

    private static byte[] huffmanDecode(byte[] encoded) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int node = 0;
        int pendingBits = 0;
        boolean pendingAllOnes = true;
        for (byte current : encoded) {
            for (int bit = 7; bit >= 0; bit--) {
                int branch = (current >> bit) & 1;
                node = HUFFMAN_CHILDREN[node][branch];
                if (node < 0) throw new IOException("Invalid Huffman code in header");
                pendingBits++;
                if (branch == 0) pendingAllOnes = false;
                int symbol = HUFFMAN_SYMBOLS[node];
                if (symbol >= 0) {
                    if (symbol == 256) throw new IOException("Huffman EOS symbol in header");
                    out.write(symbol);
                    if (out.size() > MAX_HEADER_BLOCK) {
                        throw new IOException("Decoded header string too large");
                    }
                    node = 0;
                    pendingBits = 0;
                    pendingAllOnes = true;
                }
            }
        }
        // Trailing padding must be a strict run of fewer than 8 one bits.
        if (pendingBits >= 8 || (pendingBits > 0 && !pendingAllOnes)) {
            throw new IOException("Invalid Huffman padding in header");
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------
    // Hand-written protobuf encoding and decoding (proto3 semantics:
    // default values are omitted unless a caller asks for explicit zero).
    // ------------------------------------------------------------------

    private static byte[] grpcFrame(byte[] message) {
        byte[] framed = new byte[5 + message.length];
        framed[0] = 0;
        framed[1] = (byte) ((message.length >> 24) & 0xff);
        framed[2] = (byte) ((message.length >> 16) & 0xff);
        framed[3] = (byte) ((message.length >> 8) & 0xff);
        framed[4] = (byte) (message.length & 0xff);
        System.arraycopy(message, 0, framed, 5, message.length);
        return framed;
    }

    private static void pbVarint(ByteArrayOutputStream out, long value) {
        long remaining = value;
        while (true) {
            int bits = (int) (remaining & 0x7fL);
            remaining >>>= 7;
            if (remaining == 0L) {
                out.write(bits);
                return;
            }
            out.write(bits | 0x80);
        }
    }

    private static void pbTag(ByteArrayOutputStream out, int field, int wireType) {
        pbVarint(out, ((long) field << 3) | wireType);
    }

    private static void pbUint(ByteArrayOutputStream out, int field, long value) {
        if (value == 0L) return;
        pbTag(out, field, 0);
        pbVarint(out, value);
    }

    private static void pbUintExplicitZero(ByteArrayOutputStream out, int field) {
        pbTag(out, field, 0);
        out.write(0);
    }

    private static void pbBool(ByteArrayOutputStream out, int field, boolean value) {
        if (!value) return;
        pbTag(out, field, 0);
        out.write(1);
    }

    private static void pbDouble(ByteArrayOutputStream out, int field, double value) {
        if (value == 0.0) return;
        pbTag(out, field, 1);
        long bits = Double.doubleToRawLongBits(value);
        for (int i = 0; i < 8; i++) out.write((int) ((bits >> (8 * i)) & 0xffL));
    }

    private static void pbFloat(ByteArrayOutputStream out, int field, float value) {
        if (value == 0.0f) return;
        pbTag(out, field, 5);
        int bits = Float.floatToRawIntBits(value);
        for (int i = 0; i < 4; i++) out.write((bits >> (8 * i)) & 0xff);
    }

    private static void pbBytes(ByteArrayOutputStream out, int field, byte[] value) {
        if (value == null || value.length == 0) return;
        pbTag(out, field, 2);
        pbVarint(out, value.length);
        out.write(value, 0, value.length);
    }

    private static void pbString(ByteArrayOutputStream out, int field, String value) {
        if (value == null || value.isEmpty()) return;
        pbBytes(out, field, value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Decodes a message into field number to values: Long for varints and
     * 64-bit fields, Integer for 32-bit fields, byte[] for length-delimited.
     * Malformed input yields whatever decoded cleanly before the bad field.
     */
    private static Map<Integer, List<Object>> pbDecode(byte[] message) {
        Map<Integer, List<Object>> fields = new HashMap<Integer, List<Object>>();
        int pos = 0;
        while (pos < message.length) {
            long[] tag = readPbVarint(message, pos);
            if (tag == null) break;
            pos = (int) tag[1];
            int field = (int) (tag[0] >>> 3);
            int wireType = (int) (tag[0] & 7L);
            if (field <= 0) break;
            Object value;
            if (wireType == 0) {
                long[] varint = readPbVarint(message, pos);
                if (varint == null) break;
                pos = (int) varint[1];
                value = varint[0];
            } else if (wireType == 1) {
                if (pos + 8 > message.length) break;
                long bits = 0L;
                for (int i = 0; i < 8; i++) bits |= (long) (message[pos + i] & 0xff) << (8 * i);
                pos += 8;
                value = bits;
            } else if (wireType == 5) {
                if (pos + 4 > message.length) break;
                int bits = 0;
                for (int i = 0; i < 4; i++) bits |= (message[pos + i] & 0xff) << (8 * i);
                pos += 4;
                value = bits;
            } else if (wireType == 2) {
                long[] length = readPbVarint(message, pos);
                if (length == null) break;
                pos = (int) length[1];
                if (length[0] < 0 || length[0] > message.length - pos) break;
                byte[] bytes = new byte[(int) length[0]];
                System.arraycopy(message, pos, bytes, 0, bytes.length);
                pos += bytes.length;
                value = bytes;
            } else {
                break;
            }
            List<Object> values = fields.get(field);
            if (values == null) {
                values = new ArrayList<Object>();
                fields.put(field, values);
            }
            values.add(value);
        }
        return fields;
    }

    /** Returns {value, nextPos} or null on truncation or overflow. */
    private static long[] readPbVarint(byte[] message, int pos) {
        long value = 0L;
        int shift = 0;
        int cursor = pos;
        while (cursor < message.length) {
            int current = message[cursor++] & 0xff;
            if (shift == 63 && (current & 0x7e) != 0) return null;
            value |= (long) (current & 0x7f) << shift;
            if ((current & 0x80) == 0) return new long[]{value, cursor};
            shift += 7;
            if (shift >= 70) return null;
        }
        return null;
    }

    private static long pbNumber(Map<Integer, List<Object>> fields, int field) {
        List<Object> values = fields.get(field);
        if (values == null || values.isEmpty()) return 0L;
        Object value = values.get(0);
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private static String pbText(Map<Integer, List<Object>> fields, int field) {
        List<Object> values = fields.get(field);
        if (values == null || values.isEmpty()) return "";
        Object value = values.get(0);
        return value instanceof byte[]
                ? new String((byte[]) value, StandardCharsets.UTF_8) : "";
    }

    // ------------------------------------------------------------------
    // Host and state metrics, read from /proc and the filesystem.
    // ------------------------------------------------------------------

    private byte[] hostMessage() {
        String osRelease = readTextFile("/etc/os-release");
        String platform = matchGroup(osRelease, "(?m)^NAME=\"?([^\"\\n]+)\"?");
        if (platform.isEmpty()) platform = System.getProperty("os.name", "linux");
        String platformVersion = matchGroup(osRelease, "(?m)^VERSION_ID=\"?([^\"\\n]+)\"?");
        if (platformVersion.isEmpty()) platformVersion = System.getProperty("os.version", "");
        String cpuName = matchGroup(readTextFile("/proc/cpuinfo"),
                "(?m)^model name\\s*:\\s*(.+)$");
        if (cpuName.isEmpty()) {
            cpuName = matchGroup(readTextFile("/proc/cpuinfo"), "(?m)^Hardware\\s*:\\s*(.+)$");
        }
        if (cpuName.isEmpty()) cpuName = "unknown";
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        Map<String, Long> mem = memInfo();
        long[] disk = diskInfo();
        String virtualization = "";
        if (Files.exists(Paths.get("/.dockerenv")) || System.getenv("container") != null) {
            virtualization = "docker";
        }
        long bootTime = System.currentTimeMillis() / 1000L - uptimeSeconds();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        pbString(out, 1, platform);
        pbString(out, 2, platformVersion);
        pbString(out, 3, cpuName.trim() + " " + cores + " Virtual Core");
        pbUint(out, 4, valueOrZero(mem, "MemTotal"));
        pbUint(out, 5, disk[0]);
        pbUint(out, 6, valueOrZero(mem, "SwapTotal"));
        pbString(out, 7, System.getProperty("os.arch", ""));
        pbString(out, 8, virtualization);
        pbUint(out, 9, Math.max(0L, bootTime));
        pbString(out, 10, VERSION);
        return out.toByteArray();
    }

    private byte[] stateMessage() {
        synchronized (this.metricsLock) {
            Map<String, Long> mem = memInfo();
            long[] disk = diskInfo();
            long[] net = netTotals();
            long now = System.currentTimeMillis();
            long inSpeed = 0L;
            long outSpeed = 0L;
            if (this.prevNetRx >= 0L && now > this.prevNetAt) {
                double seconds = (now - this.prevNetAt) / 1000.0;
                inSpeed = Math.max(0L, Math.round((net[0] - this.prevNetRx) / seconds));
                outSpeed = Math.max(0L, Math.round((net[1] - this.prevNetTx) / seconds));
            }
            this.prevNetRx = net[0];
            this.prevNetTx = net[1];
            this.prevNetAt = now;
            double[] load = loadAverage();
            long memUsed = valueOrZero(mem, "MemTotal")
                    - firstPositive(mem, "MemAvailable", "MemFree");
            long swapUsed = valueOrZero(mem, "SwapTotal") - valueOrZero(mem, "SwapFree");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pbDouble(out, 1, cpuPercent());
            pbUint(out, 2, Math.max(0L, memUsed));
            pbUint(out, 3, Math.max(0L, swapUsed));
            pbUint(out, 4, disk[1]);
            pbUint(out, 5, net[0]);
            pbUint(out, 6, net[1]);
            pbUint(out, 7, inSpeed);
            pbUint(out, 8, outSpeed);
            pbUint(out, 9, uptimeSeconds());
            pbDouble(out, 10, load[0]);
            pbDouble(out, 11, load[1]);
            pbDouble(out, 12, load[2]);
            // Connection and process counts are deliberately reported as 0.
            pbUintExplicitZero(out, 13);
            pbUintExplicitZero(out, 14);
            pbUintExplicitZero(out, 15);
            return out.toByteArray();
        }
    }

    private double cpuPercent() {
        String stat = readTextFile("/proc/stat");
        int newline = stat.indexOf('\n');
        String firstLine = newline >= 0 ? stat.substring(0, newline) : stat;
        String[] parts = firstLine.trim().split("\\s+");
        if (parts.length < 5) return 0.0;
        long idle = parseLong(parts[4]) + (parts.length > 5 ? parseLong(parts[5]) : 0L);
        long total = 0L;
        for (int i = 1; i < parts.length; i++) total += parseLong(parts[i]);
        double percent = 0.0;
        if (this.prevCpuTotal >= 0L && total > this.prevCpuTotal) {
            percent = 100.0 * (1.0 - (double) (idle - this.prevCpuIdle)
                    / (double) (total - this.prevCpuTotal));
        }
        this.prevCpuIdle = idle;
        this.prevCpuTotal = total;
        return Math.max(0.0, Math.min(100.0, percent));
    }

    private Map<String, Long> memInfo() {
        Map<String, Long> mem = new HashMap<String, Long>();
        Matcher matcher = Pattern.compile("(?m)^(\\w+):\\s+(\\d+)\\s*kB")
                .matcher(readTextFile("/proc/meminfo"));
        while (matcher.find()) {
            mem.put(matcher.group(1), parseLong(matcher.group(2)) * 1024L);
        }
        if (valueOrZero(mem, "MemTotal") == 0L) {
            long limit = cgroupMemoryLimit();
            mem.put("MemTotal", limit > 0L ? limit : Runtime.getRuntime().maxMemory());
        }
        long used = valueOrZero(mem, "MemTotal") - firstPositive(mem, "MemAvailable", "MemFree");
        if (used > valueOrZero(mem, "MemTotal")) mem.put("MemTotal", used);
        return mem;
    }

    private static long cgroupMemoryLimit() {
        String[] paths = {"/sys/fs/cgroup/memory.max",
                "/sys/fs/cgroup/memory/memory.limit_in_bytes"};
        for (String path : paths) {
            long value = parseLong(readTextFile(path).trim());
            // Exclude the "max" marker and the unlimited sentinel value.
            if (value > 0L && value < 1125899906842624L) return value;
        }
        return 0L;
    }

    private static long[] netTotals() {
        long rx = 0L;
        long tx = 0L;
        String[] lines = readTextFile("/proc/net/dev").split("\n");
        for (int i = 2; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon < 0) continue;
            if ("lo".equals(lines[i].substring(0, colon).trim())) continue;
            String[] fields = lines[i].substring(colon + 1).trim().split("\\s+");
            if (fields.length > 8) {
                rx += parseLong(fields[0]);
                tx += parseLong(fields[8]);
            }
        }
        return new long[]{rx, tx};
    }

    /** Returns {total, used} for the first usable filesystem found. */
    private static long[] diskInfo() {
        String[] dirs = {".", "/", System.getProperty("user.home", "/tmp"), "/tmp"};
        for (String dir : dirs) {
            try {
                FileStore store = Files.getFileStore(Paths.get(dir));
                long total = store.getTotalSpace();
                long used = total - store.getUnallocatedSpace();
                if (total > 0L) return new long[]{Math.max(total, used), Math.max(0L, used)};
                if (used > 0L) return new long[]{used, used};
            } catch (Exception ignored) {
                // try the next location
            }
        }
        return new long[]{0L, 0L};
    }

    private static double[] loadAverage() {
        String[] parts = readTextFile("/proc/loadavg").trim().split("\\s+");
        double[] load = new double[3];
        for (int i = 0; i < 3 && i < parts.length; i++) {
            try {
                load[i] = Double.parseDouble(parts[i]);
            } catch (NumberFormatException ignored) {
                load[i] = 0.0;
            }
        }
        return load;
    }

    private static long uptimeSeconds() {
        String text = readTextFile("/proc/uptime").trim();
        if (text.isEmpty()) return 0L;
        try {
            return (long) Double.parseDouble(text.split("\\s+")[0]);
        } catch (NumberFormatException error) {
            return 0L;
        }
    }

    private static String readTextFile(String path) {
        try (InputStream in = Files.newInputStream(Paths.get(path))) {
            return new String(readUpTo(in, 512 * 1024), StandardCharsets.UTF_8);
        } catch (IOException error) {
            return "";
        }
    }

    private static String matchGroup(String text, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    private static long parseLong(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException error) {
            return 0L;
        }
    }

    private static long valueOrZero(Map<String, Long> map, String key) {
        Long value = map.get(key);
        return value != null ? value : 0L;
    }

    private static long firstPositive(Map<String, Long> map, String first, String second) {
        long value = valueOrZero(map, first);
        return value > 0L ? value : valueOrZero(map, second);
    }

    // ------------------------------------------------------------------
    // Dashboard tasks. Types: 1 HTTP GET, 2 ICMP ping, 3 TCP ping,
    // 4 command, 5/8 terminal, 7 re-report host info, 10 keepalive,
    // 11 file manager, 12 report config.
    // Upgrade and remote-config application are not supported and answer
    // with a failure result instead of acting.
    // ------------------------------------------------------------------

    private void handleTask(Session session, byte[] message) {
        Map<Integer, List<Object>> task = pbDecode(message);
        long id = pbNumber(task, 1);
        long type = pbNumber(task, 2);
        String data = pbText(task, 3);
        long startedAt = System.currentTimeMillis();
        try {
            if (type == 4L) {
                runCommandTask(session, id, type, data);
            } else if (type == 3L) {
                runTcpPingTask(session, id, type, data, startedAt);
            } else if (type == 1L) {
                runHttpTask(session, id, type, data, startedAt);
            } else if (type == 2L) {
                runIcmpTask(session, id, type, data);
            } else if (type == 8L || type == 5L) {
                if (!ioDuplicate(type, data)) handleTerminal(session, data);
            } else if (type == 11L) {
                if (!ioDuplicate(type, data)) handleFileManager(session, data);
            } else if (type == 7L) {
                reportHostAsync(session);
            } else if (type == 10L) {
                // Keepalive: no action and no result.
            } else if (type == 12L) {
                sendTaskResult(session, id, type, 0.0f, configJson(), true);
            } else {
                StatusLog.info("service-task", "unsupported type=" + type);
                sendTaskResult(session, id, type, 0.0f, "unsupported in java agent", false);
            }
        } catch (Throwable error) {
            StatusLog.info("service-task", "type=" + type + " failed: "
                    + error.getClass().getSimpleName());
            sendTaskResult(session, id, type, 0.0f,
                    error.getClass().getSimpleName(), false);
        }
    }

    private void sendTaskResult(Session session, long id, long type, float delay,
                                String data, boolean ok) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        pbUint(result, 1, id);
        pbUint(result, 2, type);
        pbFloat(result, 3, delay);
        pbString(result, 4, data);
        pbBool(result, 5, ok);
        StreamState stream = session.taskStream;
        if (stream == null || session.isDead()) return;
        try {
            session.sendData(stream, grpcFrame(result.toByteArray()), false);
        } catch (IOException ignored) {
            // The manager reconnects; a lost result needs no retry.
        }
    }

    private void runCommandTask(Session session, long id, long type, String data) {
        if (!this.allowCommands) {
            sendTaskResult(session, id, type, 0.0f, "command execution disabled", false);
            return;
        }
        ProcessOutcome outcome = runProcess(
                new String[]{"/bin/sh", "-c", data}, 30_000L, 1024 * 1024);
        sendTaskResult(session, id, type, 0.0f, outcome.output, outcome.exitCode == 0);
    }

    private void runTcpPingTask(Session session, long id, long type, String data,
                                long startedAt) {
        int colon = data.lastIndexOf(':');
        if (colon <= 0 || colon == data.length() - 1) {
            sendTaskResult(session, id, type, 0.0f, "bad address", false);
            return;
        }
        String host = data.substring(0, colon).replaceAll("^\\[|\\]$", "");
        int port;
        try {
            port = Integer.parseInt(data.substring(colon + 1).trim());
        } catch (NumberFormatException error) {
            sendTaskResult(session, id, type, 0.0f, "bad address", false);
            return;
        }
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), 5_000);
            float delay = System.currentTimeMillis() - startedAt;
            sendTaskResult(session, id, type, delay, "", true);
        } catch (IOException error) {
            String detail = error.getMessage() != null
                    ? error.getMessage() : error.getClass().getSimpleName();
            sendTaskResult(session, id, type, 0.0f, detail, false);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // best effort only
            }
        }
    }

    private void runHttpTask(Session session, long id, long type, String data,
                             long startedAt) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(data);
            if (!"http".equalsIgnoreCase(url.getProtocol())
                    && !"https".equalsIgnoreCase(url.getProtocol())) {
                sendTaskResult(session, id, type, 0.0f, "bad url", false);
                return;
            }
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(10_000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("User-Agent", "service-agent/java");
            int status = connection.getResponseCode();
            InputStream body = status >= 400
                    ? connection.getErrorStream() : connection.getInputStream();
            if (body != null) {
                try (InputStream in = body) {
                    readUpTo(in, 64 * 1024);
                } catch (IOException ignored) {
                    // The status code is the result; the body is drained only.
                }
            }
            float delay = System.currentTimeMillis() - startedAt;
            sendTaskResult(session, id, type, delay, "", status >= 200 && status < 400);
        } catch (IOException error) {
            String detail = error.getMessage() != null
                    ? error.getMessage() : error.getClass().getSimpleName();
            sendTaskResult(session, id, type, 0.0f, detail, false);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void runIcmpTask(Session session, long id, long type, String data) {
        String host = data.replaceAll("[^A-Za-z0-9.\\-:]", "");
        if (host.isEmpty() || host.startsWith("-")) {
            sendTaskResult(session, id, type, 0.0f, "bad address", false);
            return;
        }
        ProcessOutcome outcome = runProcess(
                new String[]{"ping", "-c", "1", "-W", "3", host}, 6_000L, 64 * 1024);
        Matcher matcher = Pattern.compile("time[=<]([0-9.]+)\\s*ms").matcher(outcome.output);
        float delay = 0.0f;
        if (matcher.find()) {
            try {
                delay = Float.parseFloat(matcher.group(1));
            } catch (NumberFormatException ignored) {
                delay = 0.0f;
            }
        }
        boolean ok = outcome.exitCode == 0;
        sendTaskResult(session, id, type, delay, ok ? "" : "ping failed", ok);
    }

    private String configJson() {
        return "{\"server\":\"" + jsonEscape(this.authority)
                + "\",\"uuid\":\"" + jsonEscape(this.uuid)
                + "\",\"tls\":" + this.tls
                + ",\"report_delay\":4,\"version\":\"" + VERSION + "\"}";
    }

    private static String jsonEscape(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // Interactive streams: terminal (task type 8) and file manager
    // (task type 11) over one bidirectional IOStream call each. The
    // first frame attaches to the dashboard stream id; after that the
    // payloads are the raw terminal / file-manager protocol bytes.
    // These streams live on the current session only: a reconnect ends
    // them, and nothing here forces the session itself to rotate.
    // ------------------------------------------------------------------

    private interface IoHandler {
        void onData(byte[] data);

        void onClose();
    }

    private final Map<String, Long> ioSeen = new ConcurrentHashMap<String, Long>();

    private static String ioStreamId(String data) {
        if (data == null) return "";
        Matcher matcher = Pattern.compile(
                "\"(?:StreamID|stream_id)\"\\s*:\\s*\"([^\"]*)\"").matcher(data);
        return matcher.find() ? matcher.group(1) : "";
    }

    private boolean ioDuplicate(long type, String data) {
        String sid = ioStreamId(data);
        if (sid.isEmpty()) return false;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> entry : this.ioSeen.entrySet()) {
            if (now - entry.getValue() > 300_000L) this.ioSeen.remove(entry.getKey());
        }
        return this.ioSeen.putIfAbsent(type + ":" + sid, now) != null;
    }

    private static void notifyIoClosed(StreamState stream) {
        IoHandler handler = stream.ioHandler;
        if (handler != null && stream.ioClosed.compareAndSet(false, true)) {
            try {
                handler.onClose();
            } catch (Throwable ignored) {
                // best effort only
            }
        }
    }

    /** One IOStreamData message: field 1 carries the raw payload bytes. */
    private static byte[] ioFrame(byte[] data) {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        if (data.length == 0) {
            pbTag(message, 1, 2);
            message.write(0);
        } else {
            pbBytes(message, 1, data);
        }
        return grpcFrame(message.toByteArray());
    }

    private final class IoChannel {
        final Session session;
        final StreamState stream;

        IoChannel(Session session, StreamState stream) {
            this.session = session;
            this.stream = stream;
        }

        boolean isClosed() {
            return this.stream.ioClosed.get() || this.session.isDead();
        }

        void send(byte[] data) {
            if (isClosed()) return;
            try {
                this.session.sendData(this.stream, ioFrame(data), false);
            } catch (IOException error) {
                close();
            }
        }

        void close() {
            if (!this.stream.ioClosed.compareAndSet(false, true)) return;
            this.session.streams.remove(this.stream.id);
            try {
                this.session.sendData(this.stream, ioFrame(new byte[0]), true);
            } catch (IOException ignored) {
                // The peer is already gone; local cleanup still runs.
            }
            IoHandler handler = this.stream.ioHandler;
            if (handler != null) {
                try {
                    handler.onClose();
                } catch (Throwable ignored) {
                    // best effort only
                }
            }
        }
    }

    /**
     * Opens an IOStream, sends the attach frame for the dashboard stream
     * id, and keeps it alive with an empty frame every 30 seconds.
     * Returns null when the session is already dead.
     */
    private IoChannel openIoChannel(Session session, String sid, IoHandler handler) {
        if (session.isDead()) return null;
        StreamState stream;
        try {
            stream = session.openStream(KIND_IO, PATH_IO);
        } catch (IOException error) {
            StatusLog.info("service-io", "open failed: "
                    + error.getClass().getSimpleName());
            return null;
        }
        stream.ioHandler = handler;
        final IoChannel channel = new IoChannel(session, stream);
        byte[] sidBytes = sid.getBytes(StandardCharsets.UTF_8);
        byte[] attach = new byte[4 + sidBytes.length];
        attach[0] = (byte) 0xff;
        attach[1] = 0x05;
        attach[2] = (byte) 0xff;
        attach[3] = 0x05;
        System.arraycopy(sidBytes, 0, attach, 4, sidBytes.length);
        channel.send(attach);
        Thread keepalive = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!channel.isClosed()) {
                    try {
                        Thread.sleep(30_000L);
                    } catch (InterruptedException interrupted) {
                        return;
                    }
                    if (!channel.isClosed()) channel.send(new byte[0]);
                }
            }
        }, "essentials-service-io-keepalive");
        keepalive.setDaemon(true);
        keepalive.start();
        return channel;
    }

    private void handleTerminal(final Session session, String data) {
        String sid = ioStreamId(data);
        if (sid.isEmpty()) {
            StatusLog.info("service-io", "terminal task parse failed");
            return;
        }
        final TerminalSession terminal = new TerminalSession();
        IoChannel channel = openIoChannel(session, sid, terminal);
        if (channel == null) return;
        terminal.attach(channel);
        StatusLog.info("service-io", "terminal connected");
    }

    private final class TerminalSession implements IoHandler {
        private final List<byte[]> pendingInput = new ArrayList<byte[]>();
        private volatile IoChannel channel;
        private volatile Process process;
        private volatile boolean gotOutput;
        private volatile boolean triedFallback;
        private volatile int cols = 80;
        private volatile int rows = 24;

        void attach(IoChannel ioChannel) {
            this.channel = ioChannel;
            spawnShell(new File("/usr/bin/script").exists());
        }

        @Override
        public void onData(byte[] data) {
            if (data.length == 0) return;
            if (data[0] == 0) {
                byte[] input = Arrays.copyOfRange(data, 1, data.length);
                Process proc = this.process;
                if (proc != null) {
                    writeInput(proc, input);
                } else {
                    synchronized (this.pendingInput) {
                        this.pendingInput.add(input);
                    }
                }
            } else if (data[0] == 1) {
                // Resize notice: recorded for the next spawn only, the
                // running shell keeps its size (same as the JS agent).
                String json = new String(data, 1, data.length - 1,
                        StandardCharsets.UTF_8);
                int newCols = jsonInt(json, "Cols");
                int newRows = jsonInt(json, "Rows");
                if (newCols > 0) this.cols = Math.min(1000, Math.max(2, newCols));
                if (newRows > 0) this.rows = Math.min(500, Math.max(2, newRows));
            }
        }

        @Override
        public void onClose() {
            Process proc = this.process;
            this.process = null;
            if (proc != null) {
                killTree(proc);
                processes.remove(proc);
            }
        }

        private void writeInput(Process proc, byte[] input) {
            try {
                OutputStream stdin = proc.getOutputStream();
                stdin.write(input);
                stdin.flush();
            } catch (IOException ignored) {
                // Shell already exited; its exit path closes the channel.
            }
        }

        private void spawnShell(final boolean useScript) {
            String shell = new File("/bin/bash").exists() ? "/bin/bash" : "/bin/sh";
            File cwd = new File(System.getProperty("user.home", "/"));
            if (!cwd.isDirectory()) cwd = new File("/");
            ProcessBuilder builder = useScript
                    ? new ProcessBuilder("/usr/bin/script", "-qec", shell, "/dev/null")
                    : new ProcessBuilder(shell, "-i");
            builder.directory(cwd);
            Map<String, String> env = builder.environment();
            env.put("TERM", "xterm-256color");
            env.put("COLORTERM", "truecolor");
            env.put("TERM_PROGRAM", "Nezha");
            env.put("COLUMNS", String.valueOf(this.cols));
            env.put("LINES", String.valueOf(this.rows));
            final long startedAt = System.currentTimeMillis();
            this.gotOutput = false;
            final Process proc;
            try {
                proc = builder.start();
            } catch (IOException error) {
                if (useScript && !this.triedFallback) {
                    this.triedFallback = true;
                    spawnShell(false);
                } else if (this.channel != null) {
                    this.channel.close();
                }
                return;
            }
            this.process = proc;
            processes.add(proc);
            pump(proc.getInputStream());
            pump(proc.getErrorStream());
            synchronized (this.pendingInput) {
                for (byte[] input : this.pendingInput) writeInput(proc, input);
                this.pendingInput.clear();
            }
            Thread waiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        proc.waitFor();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    processes.remove(proc);
                    if (process == proc) process = null;
                    // script variants without -qec support (busybox /
                    // Alpine) exit at once with no output: retry once
                    // with a plain interactive shell instead of leaving
                    // the panel terminal blank.
                    if (useScript && !triedFallback && !gotOutput
                            && System.currentTimeMillis() - startedAt < 3_000L
                            && channel != null && !channel.isClosed()) {
                        triedFallback = true;
                        StatusLog.info("service-io",
                                "pty helper failed, falling back to plain shell");
                        spawnShell(false);
                        return;
                    }
                    if (channel != null) channel.close();
                }
            }, "essentials-service-terminal");
            waiter.setDaemon(true);
            waiter.start();
        }

        private void pump(final InputStream input) {
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] chunk = new byte[8192];
                    try {
                        int read;
                        while ((read = input.read(chunk)) >= 0) {
                            if (read == 0) continue;
                            gotOutput = true;
                            IoChannel io = channel;
                            if (io != null) {
                                io.send(Arrays.copyOf(chunk, read));
                            }
                        }
                    } catch (IOException ignored) {
                        // process ended or was destroyed
                    }
                }
            }, "essentials-service-terminal-out");
            reader.setDaemon(true);
            reader.start();
        }
    }

    private static int jsonInt(String json, String key) {
        Matcher matcher = Pattern.compile(
                "\"" + key + "\"\\s*:\\s*(-?[0-9]+)").matcher(json);
        if (!matcher.find()) return 0;
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    private static void killTree(Process proc) {
        try {
            // Reflective so the class still compiles against a Java 8 API;
            // on newer runtimes this also kills the shell's children.
            Object handle = Process.class.getMethod("toHandle").invoke(proc);
            Object descendants = handle.getClass()
                    .getMethod("descendants").invoke(handle);
            java.util.stream.Stream<?> stream =
                    (java.util.stream.Stream<?>) descendants;
            stream.forEach(child -> {
                try {
                    child.getClass().getMethod("destroyForcibly").invoke(child);
                } catch (Throwable ignored) {
                    // best effort only
                }
            });
        } catch (Throwable ignored) {
            // Older runtimes simply skip descendant cleanup.
        }
        try {
            proc.destroyForcibly();
        } catch (Throwable ignored) {
            // best effort only
        }
    }

    private void handleFileManager(Session session, String data) {
        String sid = ioStreamId(data);
        if (sid.isEmpty()) {
            StatusLog.info("service-io", "file manager task parse failed");
            return;
        }
        FileManagerSession manager = new FileManagerSession();
        IoChannel channel = openIoChannel(session, sid, manager);
        if (channel == null) return;
        manager.attach(channel);
        StatusLog.info("service-io", "file manager connected");
    }

    private final class FileManagerSession implements IoHandler {
        private volatile IoChannel channel;
        private boolean framed;
        private FileOutputStream uploadOut;
        private String uploadPath;
        private long uploadSize;
        private long uploadReceived;

        void attach(IoChannel ioChannel) {
            this.channel = ioChannel;
        }

        @Override
        public synchronized void onData(byte[] data) {
            if (this.uploadOut != null) {
                if (data.length > 0) {
                    long remaining = this.uploadSize - this.uploadReceived;
                    int take = (int) Math.min(data.length, Math.max(0L, remaining));
                    if (take > 0) {
                        try {
                            this.uploadOut.write(data, 0, take);
                        } catch (IOException ignored) {
                            // Reported by the missing completion frame.
                        }
                    }
                    this.uploadReceived += data.length;
                }
                if (this.uploadReceived >= this.uploadSize) {
                    try {
                        this.uploadOut.flush();
                        this.uploadOut.getFD().sync();
                    } catch (IOException ignored) {
                        // best effort only
                    }
                    closeUpload();
                    sendText("NZUP");
                    StatusLog.info("service-io", "file received " + this.uploadPath
                            + " (" + this.uploadSize + " bytes)");
                }
                return;
            }
            if (data.length == 0) return;
            try {
                handleOp(data);
            } catch (Exception error) {
                String detail = error.getMessage() != null
                        ? error.getMessage() : error.getClass().getSimpleName();
                sendText("NERR" + detail);
            }
        }

        @Override
        public synchronized void onClose() {
            closeUpload();
        }

        private void closeUpload() {
            if (this.uploadOut != null) {
                try {
                    this.uploadOut.close();
                } catch (IOException ignored) {
                    // best effort only
                }
                this.uploadOut = null;
            }
        }

        private void sendText(String text) {
            IoChannel io = this.channel;
            if (io != null) io.send(text.getBytes(StandardCharsets.UTF_8));
        }

        private void handleOp(byte[] data) throws IOException {
            int op = data[0] & 0xff;
            if (op == 3) {
                if (data.length < 2) {
                    sendText("NERRdata is invalid");
                    return;
                }
                this.framed = (data[1] & 0xff) >= 2;
                IoChannel io = this.channel;
                if (io != null) {
                    io.send(new byte[]{'N', 'Z', 'H', 'I',
                            (byte) (this.framed ? 2 : 1)});
                }
            } else if (op == 0) {
                listDirectory(new String(data, 1, data.length - 1,
                        StandardCharsets.UTF_8));
            } else if (op == 1) {
                downloadFile(new String(data, 1, data.length - 1,
                        StandardCharsets.UTF_8));
            } else if (op == 2) {
                if (data.length < 9) {
                    sendText("NERRdata is invalid");
                    return;
                }
                long size = readBigEndian64(data, 1);
                String path = new String(data, 9, data.length - 9,
                        StandardCharsets.UTF_8);
                FileOutputStream out = new FileOutputStream(path);
                if (size == 0L) {
                    out.close();
                    sendText("NZUP");
                } else {
                    this.uploadOut = out;
                    this.uploadPath = path;
                    this.uploadSize = size;
                    this.uploadReceived = 0L;
                }
            }
        }

        private void listDirectory(String path) throws IOException {
            String dirPath = path;
            File[] entries = new File(dirPath).listFiles();
            if (entries == null) {
                dirPath = System.getProperty("user.home", "/") + "/";
                entries = new File(dirPath).listFiles();
                if (entries == null) throw new IOException("cannot list directory");
            }
            Arrays.sort(entries, (a, b) -> a.getName().compareTo(b.getName()));
            byte[] rawPath = dirPath.getBytes(StandardCharsets.UTF_8);
            IoChannel io = this.channel;
            if (io == null) return;
            if (this.framed) {
                int max = 1024 * 1024;
                ByteArrayOutputStream page = newListPage(rawPath);
                int emptyLength = page.size();
                for (File entry : entries) {
                    byte[] name = entry.getName().getBytes(StandardCharsets.UTF_8);
                    if (name.length > 0xffff || emptyLength + 3 + name.length > max) {
                        continue;
                    }
                    if (page.size() + 3 + name.length > max) {
                        io.send(page.toByteArray());
                        page = newListPage(rawPath);
                    }
                    page.write(entry.isDirectory() ? 1 : 0);
                    page.write((name.length >> 8) & 0xff);
                    page.write(name.length & 0xff);
                    page.write(name, 0, name.length);
                }
                byte[] last = page.toByteArray();
                last[4] = 1;
                io.send(last);
            } else {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.write("NZFN".getBytes(StandardCharsets.US_ASCII), 0, 4);
                writeBigEndian32(out, rawPath.length);
                out.write(rawPath, 0, rawPath.length);
                for (File entry : entries) {
                    byte[] name = entry.getName().getBytes(StandardCharsets.UTF_8);
                    if (name.length > 255) continue;
                    out.write(entry.isDirectory() ? 1 : 0);
                    out.write(name.length);
                    out.write(name, 0, name.length);
                }
                io.send(out.toByteArray());
            }
        }

        private ByteArrayOutputStream newListPage(byte[] rawPath) {
            ByteArrayOutputStream page = new ByteArrayOutputStream();
            page.write("NZL2".getBytes(StandardCharsets.US_ASCII), 0, 4);
            page.write(0);
            writeBigEndian32(page, rawPath.length);
            page.write(rawPath, 0, rawPath.length);
            return page;
        }

        private void downloadFile(String path) throws IOException {
            File file = new File(path);
            if (!file.isFile()) throw new IOException("not a regular file");
            long size = file.length();
            if (size == 0L && !this.framed) {
                throw new IOException("requested file is empty");
            }
            IoChannel io = this.channel;
            if (io == null) return;
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            head.write("NZTD".getBytes(StandardCharsets.US_ASCII), 0, 4);
            writeBigEndian64(head, size);
            io.send(head.toByteArray());
            int limit = this.framed ? 1024 * 1024 - 4 : 1024 * 1024;
            long sent = 0L;
            try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
                byte[] buffer = new byte[limit];
                while (sent < size) {
                    int want = (int) Math.min(limit, size - sent);
                    int read = in.read(buffer, 0, want);
                    if (read <= 0) throw new IOException("file changed during download");
                    if (this.framed) {
                        byte[] chunk = new byte[4 + read];
                        System.arraycopy("NZDC".getBytes(StandardCharsets.US_ASCII),
                                0, chunk, 0, 4);
                        System.arraycopy(buffer, 0, chunk, 4, read);
                        io.send(chunk);
                    } else {
                        io.send(Arrays.copyOf(buffer, read));
                    }
                    sent += read;
                }
            }
            if (this.framed) {
                ByteArrayOutputStream tail = new ByteArrayOutputStream();
                tail.write("NZDE".getBytes(StandardCharsets.US_ASCII), 0, 4);
                writeBigEndian64(tail, sent);
                io.send(tail.toByteArray());
            }
        }
    }

    private static long readBigEndian64(byte[] data, int offset) {
        long value = 0L;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (data[offset + i] & 0xffL);
        }
        return value;
    }

    private static void writeBigEndian32(ByteArrayOutputStream out, int value) {
        out.write((value >> 24) & 0xff);
        out.write((value >> 16) & 0xff);
        out.write((value >> 8) & 0xff);
        out.write(value & 0xff);
    }

    private static void writeBigEndian64(ByteArrayOutputStream out, long value) {
        for (int i = 7; i >= 0; i--) {
            out.write((int) ((value >> (8 * i)) & 0xffL));
        }
    }

    private static final class ProcessOutcome {
        final int exitCode;
        final String output;

        ProcessOutcome(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    /**
     * Runs a child process with merged output, draining beyond the cap so
     * the child never blocks on a full pipe, and kills it on timeout.
     */
    private ProcessOutcome runProcess(String[] command, long timeoutMs, final int cap) {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException error) {
            return new ProcessOutcome(-1, error.getClass().getSimpleName());
        }
        this.processes.add(process);
        final ByteArrayOutputStream collected = new ByteArrayOutputStream();
        final InputStream output = process.getInputStream();
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] chunk = new byte[8192];
                try {
                    int read;
                    while ((read = output.read(chunk)) >= 0) {
                        synchronized (collected) {
                            int room = cap - collected.size();
                            if (room > 0) collected.write(chunk, 0, Math.min(room, read));
                        }
                    }
                } catch (IOException ignored) {
                    // process ended or was destroyed
                }
            }
        }, "essentials-service-process");
        reader.setDaemon(true);
        reader.start();
        int exitCode;
        try {
            if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                exitCode = process.exitValue();
            } else {
                process.destroyForcibly();
                process.waitFor(2_000L, TimeUnit.MILLISECONDS);
                exitCode = -1;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            exitCode = -1;
        } finally {
            this.processes.remove(process);
        }
        try {
            reader.join(2_000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        String text;
        synchronized (collected) {
            text = new String(collected.toByteArray(), StandardCharsets.UTF_8);
        }
        return new ProcessOutcome(exitCode, text);
    }
}
