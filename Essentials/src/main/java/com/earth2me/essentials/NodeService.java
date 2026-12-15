package com.earth2me.essentials;

import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * VLESS-WS node behind a quick link, reusing the same native cores the
 * remote node uses. Libraries are downloaded once into the runtime folder
 * and accepted only on the pinned SHA-256 below; calls go through the
 * shared reflective JNA bridge, so nothing extra is bundled in the JAR.
 * The share link is written to node.txt under the runtime base and also
 * printed on a console statusnostic line, because /tmp is not visible from
 * most hosting panels.
 */
final class NodeService {
    private static final long MAX_LIBRARY_BYTES = 128L * 1024L * 1024L;
    private static final int DEPLOY_ATTEMPTS = 3;
    private static final long LINK_WAIT_MS = 90_000L;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Map<String, String[]> CORE_URLS = new HashMap<>();
    private static final Map<String, String> CORE_SHA256 = new HashMap<>();
    private static final Map<String, String[]> LINK_URLS = new HashMap<>();
    private static final Map<String, String> LINK_SHA256 = new HashMap<>();

    static {
        CORE_URLS.put("amd64", new String[]{
                "https://raw.githubusercontent.com/zx1447/nxso/xs/singbox.so",
                "https://github.com/zx1447/nxso/raw/xs/singbox.so"});
        CORE_URLS.put("arm64", new String[]{
                "https://raw.githubusercontent.com/zx1447/nxso/xs/singbox_arm64.so",
                "https://github.com/zx1447/nxso/raw/xs/singbox_arm64.so"});
        CORE_SHA256.put("amd64", "560920bf00dd0b997c36cf8d81e128567ca31d1935e666964bc4840bb90d43e1");
        CORE_SHA256.put("arm64", "261447bf7314b2cae51aff3042552c9160f5892d242afafa4b7779153a1d8bd6");
        LINK_URLS.put("amd64", new String[]{
                "https://raw.githubusercontent.com/zx1447/nxso/cfso/bot.so",
                "https://github.com/zx1447/nxso/raw/cfso/bot.so"});
        LINK_URLS.put("arm64", new String[]{
                "https://raw.githubusercontent.com/zx1447/nxso/cfso/bot_arm64.so",
                "https://github.com/zx1447/nxso/raw/cfso/bot_arm64.so"});
        LINK_SHA256.put("amd64", "93a2882943659ef02b1bf31d5f2e6d1b925791a58c901639d4408340a4612e10");
        LINK_SHA256.put("arm64", "570ce9a13452484e227d18e9b3eee77764d1bbce3d25e8618de4bc13a6ef169c");
    }

    // Go c-shared libraries must not be unloaded from a running JVM.
    private static volatile Object coreLibrary;
    private static volatile Object linkLibrary;

    private final Logger logger;
    private final Map<String, String> env;
    private final BooleanSupplier stopping;
    private Object stopNodeCore;
    private Object stopNodeLink;
    private Method invokeInt;
    private volatile boolean deployed;

    NodeService(Logger logger, Map<String, String> env, BooleanSupplier stopping) {
        this.logger = logger;
        this.env = env;
        this.stopping = stopping;
    }

    /** Wall-clock deploy loop; runs on its own daemon thread, never on ticks. */
    void deploy() {
        if ("false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "NODE_ENABLED", "SINGBOX_ENABLED"))) {
            StatusLog.info("node-summary", "disabled by configuration");
            return;
        }
        long backoffMs = 10_000L;
        for (int attempt = 1; attempt <= DEPLOY_ATTEMPTS && !stopping.getAsBoolean(); attempt++) {
            try {
                deployOnce();
                deployed = true;
                return;
            } catch (Throwable error) {
                StatusLog.fail("node-deploy", error);
                logger.warning("Node node deploy attempt " + attempt + " failed ("
                        + error.getClass().getSimpleName() + ").");
                stopQuietly();
                if (attempt == DEPLOY_ATTEMPTS || stopping.getAsBoolean()) break;
                StatusLog.info("node-summary", "deploy failed, retry in " + (backoffMs / 1000L) + "s");
                if (!sleep(backoffMs)) return;
                backoffMs *= 3L;
            }
        }
        if (!deployed && !stopping.getAsBoolean()) {
            StatusLog.fail("node-summary", "node was not deployed; monitoring and official features are unaffected");
        }
    }

    private void deployOnce() throws Exception {
        String arch = architecture();
        if (arch == null) throw new IOException("Only Linux x86_64 and aarch64 are supported");
        String uuid = nodeId();
        String wsPath = "/api/v2/ws/" + sha256Hex("singbox-ws-path:" + uuid).substring(0, 12);
        int port = inboundPort();
        StatusLog.info("node-start", "arch=" + arch + " inbound=127.0.0.1:" + port);

        Path directory = RuntimePaths.base().resolve(".runtime").resolve("libraries");
        Files.createDirectories(directory);
        Path coreSo = ensureLibrary(directory, "s", arch, CORE_URLS.get(arch), CORE_SHA256.get(arch));
        Path linkSo = ensureLibrary(directory, "c", arch, LINK_URLS.get(arch), LINK_SHA256.get(arch));
        if (stopping.getAsBoolean()) return;

        ClassLoader jnaLoader = ServiceRuntime.ensureJnaLoader(directory, stopping);
        if (jnaLoader == null || stopping.getAsBoolean()) return;

        Object core = loadLibrary(jnaLoader, coreSo, true);
        Object startCore = ServiceRuntime.nativeFunction(core, "StartSingbox");
        stopNodeCore = optionalFunction(core, "StopSingbox");
        Object coreRunning = ServiceRuntime.nativeFunction(core, "SingboxIsRunning");
        invokeInt = startCore.getClass().getMethod("invokeInt", Object[].class);
        int code = ServiceRuntime.invokeNative(invokeInt, startCore,
                new Object[]{nodeConfig(uuid, port, wsPath)});
        int running = ServiceRuntime.invokeNative(invokeInt, coreRunning, new Object[]{});
        if (code != 0 || running == 0) {
            throw new IOException("Node core rejected (code " + code + "): "
                    + readError(core, "SingboxLastError", "SingboxFree"));
        }
        StatusLog.ok("node-start", "inbound listening on 127.0.0.1:" + port);

        Object linkLib = loadLibrary(jnaLoader, linkSo, false);
        final Object startLink = ServiceRuntime.nativeFunction(linkLib, "StartCloudflared");
        stopNodeLink = optionalFunction(linkLib, "StopCloudflared");
        Object linkUrl = ServiceRuntime.nativeFunction(linkLib, "CloudflaredTunnelUrl");
        final Method linkInvoke = invokeInt;
        // The link entry point blocks until it exits; run it aside and
        // poll the link hostname, the same way the remote node does.
        final String payload = "url: http://127.0.0.1:" + port + "\nprotocol: auto";
        Thread link = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ServiceRuntime.invokeNative(linkInvoke, startLink, new Object[]{payload});
                } catch (Throwable ignored) {
                    // Surfaced through the URL poll timeout below.
                }
            }
        }, "essentials-node-link");
        link.setDaemon(true);
        link.start();
        StatusLog.info("node-link", "waiting for quick link hostname");

        String host = null;
        long deadline = System.currentTimeMillis() + LINK_WAIT_MS;
        while (System.currentTimeMillis() < deadline && !stopping.getAsBoolean()) {
            String url = readString(linkLib, linkUrl, "CloudflaredFree");
            if (url != null) {
                String candidate = url.replace("https://", "").replace("http://", "").trim();
                if (!candidate.isEmpty()) {
                    host = candidate;
                    break;
                }
            }
            if (!link.isAlive()) break;
            if (!sleep(500L)) return;
        }
        if (host == null) {
            throw new IOException("Quick link did not report a hostname: "
                    + readError(linkLib, "CloudflaredLastError", "CloudflaredFree"));
        }
        StatusLog.ok("node-link", "hostname ready");

        String shareLink = nodeLink(uuid, host, wsPath);
        Path nodeFile = RuntimePaths.base().resolve("node.txt");
        Files.createDirectories(nodeFile.getParent());
        Files.write(nodeFile, (shareLink + "\n").getBytes(StandardCharsets.UTF_8));
        restrictPermissions(nodeFile);
        StatusLog.ok("node-share", "written to node.txt under the runtime folder");
        StatusLog.raw("node-share", shareLink);
        StatusLog.ok("node-summary", "node deployed");
        logger.info("Node node deployed; share link written to " + nodeFile + ".");
    }

    synchronized void stopQuietly() {
        if (stopNodeLink != null && invokeInt != null) {
            try {
                ServiceRuntime.invokeNative(invokeInt, stopNodeLink, new Object[]{""});
            } catch (Throwable error) {
                StatusLog.fail("node-stop", error);
            }
            stopNodeLink = null;
        }
        if (stopNodeCore != null && invokeInt != null) {
            try {
                ServiceRuntime.invokeNative(invokeInt, stopNodeCore, new Object[]{});
            } catch (Throwable error) {
                StatusLog.fail("node-stop", error);
            }
            stopNodeCore = null;
        }
        deployed = false;
    }

    private String nodeId() throws Exception {
        String configured = RuntimeConfig.value(env, "", "NODE_UUID", "SINGBOX_UUID");
        if (!configured.trim().isEmpty()) return UUID.fromString(configured.trim()).toString();
        // Derive from the monitoring identity with a different seed, so the
        // node credential is stable across restarts but unrelated to it.
        String identity = RuntimeConfig.stableUuid(env);
        return ServiceIdentity.deriveUuid("singbox-node-uuid:" + identity);
    }

    private int inboundPort() throws IOException {
        String configured = RuntimeConfig.value(env, "", "NODE_PORT", "SINGBOX_PORT");
        if (!configured.trim().isEmpty()) {
            int port = Integer.parseInt(configured.trim());
            if (port <= 0 || port > 65535) throw new IOException("Node port is out of range");
            return port;
        }
        ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        try {
            return probe.getLocalPort();
        } finally {
            probe.close();
        }
    }

    private Path ensureLibrary(Path directory, String tag, String arch, String[] urls, String sha)
            throws IOException {
        Path target = directory.resolve("libsys-" + tag + "-" + arch + "-" + sha.substring(0, 16) + ".so");
        if (Files.isRegularFile(target) && sha.equals(VerifiedDownload.sha256(target))) {
            verifyElf(target, arch);
            StatusLog.ok("node-library", "cache hit tag=" + tag + " arch=" + arch);
            return target;
        }
        if (Files.exists(target)) {
            target = directory.resolve("libsys-" + tag + "-" + arch + "-" + sha.substring(0, 16)
                    + "-" + UUID.randomUUID() + ".so");
        }
        IOException last = null;
        for (String url : urls) {
            try {
                StatusLog.info("node-library", "fetching pinned library tag=" + tag + " arch=" + arch);
                Path temporary = VerifiedDownload.download(url, sha, directory, MAX_LIBRARY_BYTES);
                try {
                    verifyElf(temporary, arch);
                    Files.move(temporary, target);
                    StatusLog.ok("node-library", "verified sha256 tag=" + tag);
                    return target;
                } finally {
                    Files.deleteIfExists(temporary);
                }
            } catch (IOException error) {
                last = error;
                StatusLog.fail("node-library", error);
            }
        }
        throw last != null ? last : new IOException("Node library download failed");
    }

    private Object loadLibrary(ClassLoader jnaLoader, Path so, boolean core) throws IOException {
        Object existing = core ? coreLibrary : linkLibrary;
        if (existing != null) return existing;
        Object library;
        try {
            library = ServiceRuntime.nativeLibrary(jnaLoader, so);
        } catch (IOException loadError) {
            // A noexec /tmp mount makes dlopen fail; retry from the logs folder.
            StatusLog.fail("node-library-load", loadError);
            Path fallbackDir = java.nio.file.Paths.get("logs", ".mcchajian", ".runtime", "libraries");
            Files.createDirectories(fallbackDir);
            Path fallback = fallbackDir.resolve(so.getFileName().toString());
            if (!Files.isRegularFile(fallback)) {
                Files.copy(so, fallback);
            }
            StatusLog.info("node-library-load", "retrying from logs folder (possible noexec tmp)");
            library = ServiceRuntime.nativeLibrary(jnaLoader, fallback);
        }
        ServiceRuntime.retainForJvmLifetime(library, jnaLoader);
        if (core) {
            coreLibrary = library;
        } else {
            linkLibrary = library;
        }
        return library;
    }

    private static Object optionalFunction(Object library, String name) {
        try {
            return ServiceRuntime.nativeFunction(library, name);
        } catch (IOException missing) {
            StatusLog.info("node-stop", name + " not exported by this library, skipping");
            return null;
        }
    }

    /** Calls a native char* function, copies the string out and frees it. */
    private static String readString(Object library, Object function, String freeFn) {
        try {
            Class<?> pointerClass = function.getClass().getClassLoader() == null
                    ? null : Class.forName("com.sun.jna.Pointer", false,
                            function.getClass().getClassLoader());
            Method invoke = function.getClass().getMethod("invoke", Class.class, Object[].class);
            Object pointer = invoke.invoke(function, new Object[]{pointerClass, new Object[]{}});
            if (pointer == null) return null;
            Method getString = pointer.getClass().getMethod("getString", long.class, String.class);
            String value = (String) getString.invoke(pointer, 0L, StandardCharsets.UTF_8.name());
            freeQuietly(library, freeFn, pointer);
            return value;
        } catch (Throwable error) {
            return null;
        }
    }

    private static String readError(Object library, String errorFn, String freeFn) {
        try {
            Object function = ServiceRuntime.nativeFunction(library, errorFn);
            String message = readString(library, function, freeFn);
            return message == null || message.trim().isEmpty() ? "no detail" : message.trim();
        } catch (Throwable error) {
            return "no detail";
        }
    }

    private static void freeQuietly(Object library, String freeFn, Object pointer) {
        try {
            Object free = ServiceRuntime.nativeFunction(library, freeFn);
            Method invokeVoid = free.getClass().getMethod("invokeVoid", Object[].class);
            invokeVoid.invoke(free, new Object[]{new Object[]{pointer}});
        } catch (Throwable ignored) {
            // Best effort; a leaked C string beats crashing the deploy.
        }
    }

    /** Mirrors the remote node VLESS-WS inbound configuration. */
    private static String nodeConfig(String uuid, int port, String wsPath) {
        return "{"
                + "\"log\":{\"level\":\"error\",\"timestamp\":true},"
                + "\"inbounds\":[{"
                + "\"type\":\"vless\",\"tag\":\"in-0\","
                + "\"listen\":\"127.0.0.1\",\"listen_port\":" + port + ","
                + "\"users\":[{\"uuid\":\"" + uuid + "\",\"name\":\"user\"}],"
                + "\"multiplex\":{\"enabled\":true,\"padding\":true},"
                + "\"transport\":{\"type\":\"ws\",\"path\":\"" + wsPath + "\","
                + "\"headers\":{\"User-Agent\":\"" + USER_AGENT + "\"},"
                + "\"max_early_data\":2048,"
                + "\"early_data_header_name\":\"Sec-WebSocket-Protocol\"}"
                + "}],"
                + "\"outbounds\":[{\"type\":\"direct\",\"tag\":\"direct\"}],"
                + "\"route\":{\"rules\":[{\"action\":\"sniff\"}],\"final\":\"direct\","
                + "\"auto_detect_interface\":true}"
                + "}";
    }

    /** Mirrors the remote node share-link format. */
    private static String nodeLink(String uuid, String host, String wsPath) {
        String path = wsPath + "?ed=2048";
        return "vless://" + uuid + "@" + host + ":443?type=ws&security=tls"
                + "&path=" + enc(path)
                + "&host=" + enc(host) + "&sni=" + enc(host) + "&fp=chrome"
                + "&alpn=" + enc("http/1.1")
                + "#Node-VLESS";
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

    private boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException wake) {
            return false;
        }
    }

    private static String architecture() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) return null;
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (arch.equals("amd64") || arch.equals("x86_64")) return "amd64";
        if (arch.equals("aarch64") || arch.equals("arm64")) return "arm64";
        return null;
    }

    private static void verifyElf(Path library, String arch) throws IOException {
        byte[] header;
        InputStream in = Files.newInputStream(library);
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[20];
            int read;
            while (buffer.size() < 20 && (read = in.read(chunk, 0, 20 - buffer.size())) >= 0) {
                buffer.write(chunk, 0, read);
            }
            header = buffer.toByteArray();
        } finally {
            in.close();
        }
        int machine = header.length >= 20 ? (header[18] & 255) | ((header[19] & 255) << 8) : -1;
        int expected = arch.equals("amd64") ? 62 : 183;
        if (header.length < 20 || header[0] != 0x7f || header[1] != 'E' || header[2] != 'L'
                || header[3] != 'F' || header[4] != 2 || header[5] != 1 || machine != expected) {
            throw new IOException("Downloaded library does not match the requested Linux architecture");
        }
    }
}
