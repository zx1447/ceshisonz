package com.example.essentialsx;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Test wake gate: Nezha is not started on boot. It starts once when either
 * an HTTP request hits /wake?key=... on WAKE_PORT, or WAKE_URL polling sees
 * a wake signal in the response body.
 */
final class WakeGate {
    private final Logger logger;
    private final Map<String, String> env;
    private final Runnable onWake;
    private final AtomicBoolean fired = new AtomicBoolean(false);
    private volatile boolean stopping;
    private HttpServer server;
    private Thread pollThread;

    WakeGate(Logger logger, Map<String, String> env, Runnable onWake) {
        this.logger = logger;
        this.env = env;
        this.onWake = onWake;
    }

    void start() {
        String key = RuntimeConfig.value(env, "wake-zira-ceshi", "WAKE_KEY");
        int port = parseInt(RuntimeConfig.value(env, "18080", "WAKE_PORT"), 18080);
        try {
            server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
            server.createContext("/wake", exchange -> {
                String query = exchange.getRequestURI().getRawQuery();
                boolean ok = key.equals(queryParam(query, "key"));
                byte[] body = (ok ? "{\"ok\":true}" : "{\"ok\":false}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(ok ? 200 : 403, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
                if (ok) fire("http");
            });
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "ceshisonz-wake-http");
                t.setDaemon(true);
                return t;
            }));
            server.start();
            logger.info("Wake gate listening on port " + port + " path /wake (key required).");
        } catch (IOException error) {
            logger.warning("Wake gate HTTP server could not start on port " + port + ": " + error);
        }

        String wakeUrl = RuntimeConfig.value(env, "https://ceshi-wake.zxy1715x.workers.dev/state", "WAKE_URL");
        if (!wakeUrl.isBlank()) {
            long intervalMs = Math.max(5L, parseInt(
                    RuntimeConfig.value(env, "30", "WAKE_POLL_SECONDS"), 30)) * 1000L;
            pollThread = new Thread(() -> pollLoop(wakeUrl, key, intervalMs), "ceshisonz-wake-poll");
            pollThread.setDaemon(true);
            pollThread.start();
            logger.info("Wake gate polling WAKE_URL every " + (intervalMs / 1000L) + "s.");
        }
    }

    void stop() {
        stopping = true;
        if (server != null) server.stop(0);
        if (pollThread != null) pollThread.interrupt();
    }

    private void fire(String source) {
        if (!fired.compareAndSet(false, true)) return;
        logger.info("Wake signal received (" + source + "); starting Nezha.");
        Thread t = new Thread(onWake, "ceshisonz-wake-start");
        t.setDaemon(true);
        t.start();
    }

    private void pollLoop(String wakeUrl, String key, long intervalMs) {
        while (!stopping && !fired.get()) {
            try {
                if (pollOnce(wakeUrl, key)) {
                    fire("poll");
                    return;
                }
            } catch (Exception ignored) {
                // Polling failures stay quiet; next round retries.
            }
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private boolean pollOnce(String wakeUrl, String key) throws IOException {
        URLConnection opened = URI.create(wakeUrl).toURL().openConnection();
        if (!(opened instanceof HttpURLConnection)) return false;
        HttpURLConnection conn = (HttpURLConnection) opened;
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setUseCaches(false);
        conn.setRequestProperty("Accept", "text/plain, application/json");
        if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return false;
        try (InputStream in = conn.getInputStream()) {
            String body = new String(in.readNBytes(262144), StandardCharsets.UTF_8);
            String lower = body.toLowerCase();
            return !key.isBlank() && body.contains(key);
        } finally {
            conn.disconnect();
        }
    }

    private static String queryParam(String query, String name) {
        if (query == null) return "";
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            if (name.equals(k)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }
}
