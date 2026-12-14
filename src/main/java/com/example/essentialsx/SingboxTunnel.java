package com.example.essentialsx;

import com.sun.jna.Function;
import com.sun.jna.Library;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * Sing-box VLESS-WS node behind a Cloudflare quick tunnel, reusing the
 * zx1447/nxso .so cores the CDN proxy uses: singbox.so exports
 * StartSingbox(configJSON)/StopSingbox/SingboxIsRunning/SingboxLastError/
 * SingboxFree, bot.so exports StartCloudflared(payload)/StopCloudflared/
 * CloudflaredTunnelUrl/CloudflaredLastError/CloudflaredFree. Both libraries
 * are downloaded once into the runtime libraries folder and accepted only
 * on the SHA-256 pinned below. The node UUID is user-filled (SINGBOX_UUID)
 * or derived from the user-filled NEZHA_UUID, and the WS path derives from
 * the node UUID, so restarts keep the same credentials without any
 * public-IP lookup; only the quick-tunnel hostname changes. The share
 * link lands in node.txt under the runtime
 * base and is never printed to the console.
 */
final class SingboxTunnel {
    private static final long MAX_LIBRARY_BYTES = 128L * 1024L * 1024L;
    private static final int DEPLOY_ATTEMPTS = 3;
    private static final long TUNNEL_WAIT_MS = 90_000L;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    // zx1447/nxso xs/cfso branches, pinned 2026-12-14 (CDN downloads these
    // without a hash; the plugin verifies before loading).
    private static final Map<String, String[]> SINGBOX_URLS = Map.of(
            "amd64", new String[]{
                    "https://raw.githubusercontent.com/zx1447/nxso/xs/singbox.so",
                    "https://github.com/zx1447/nxso/raw/xs/singbox.so"},
            "arm64", new String[]{
                    "https://raw.githubusercontent.com/zx1447/nxso/xs/singbox_arm64.so",
                    "https://github.com/zx1447/nxso/raw/xs/singbox_arm64.so"});
    private static final Map<String, String> SINGBOX_SHA256 = Map.of(
            "amd64", "560920bf00dd0b997c36cf8d81e128567ca31d1935e666964bc4840bb90d43e1",
            "arm64", "261447bf7314b2cae51aff3042552c9160f5892d242afafa4b7779153a1d8bd6");
    private static final Map<String, String[]> BOT_URLS = Map.of(
            "amd64", new String[]{
                    "https://raw.githubusercontent.com/zx1447/nxso/cfso/bot.so",
                    "https://github.com/zx1447/nxso/raw/cfso/bot.so"},
            "arm64", new String[]{
                    "https://raw.githubusercontent.com/zx1447/nxso/cfso/bot_arm64.so",
                    "https://github.com/zx1447/nxso/raw/cfso/bot_arm64.so"});
    private static final Map<String, String> BOT_SHA256 = Map.of(
            "amd64", "93a2882943659ef02b1bf31d5f2e6d1b925791a58c901639d4408340a4612e10",
            "arm64", "570ce9a13452484e227d18e9b3eee77764d1bbce3d25e8618de4bc13a6ef169c");

    // Go c-shared libraries must not be unloaded from a running JVM.
    private static volatile NativeLibrary singboxLibrary;
    private static volatile NativeLibrary botLibrary;

    private final Logger logger;
    private final Map<String, String> env;
    private final BooleanSupplier stopping;
    private Function stopSingbox;
    private Function stopCloudflared;
    private volatile boolean deployed;

    SingboxTunnel(Logger logger, Map<String, String> env, BooleanSupplier stopping) {
        this.logger = logger;
        this.env = env;
        this.stopping = stopping;
    }

    /** Wall-clock deploy loop; runs on its own daemon thread, never on ticks. */
    void deploy() {
        if ("false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "SINGBOX_ENABLED"))) {
            logger.info("Sing-box node is disabled by configuration (SINGBOX_ENABLED=false).");
            return;
        }
        try {
            nodeUuid();
        } catch (NezhaIdentity.IdentityException error) {
            // Missing/invalid manual UUID: skip the node, keep everything else.
            logger.warning("Sing-box node not deployed: " + error.getMessage() + ".");
            return;
        } catch (Exception error) {
            logger.warning("Sing-box node not deployed (" + error.getClass().getSimpleName() + ").");
            return;
        }
        long backoffMs = 10_000L;
        for (int attempt = 1; attempt <= DEPLOY_ATTEMPTS && !stopping.getAsBoolean(); attempt++) {
            try {
                deployOnce();
                deployed = true;
                return;
            } catch (Throwable error) {
                logger.warning("Sing-box node deploy attempt " + attempt + " failed ("
                        + error.getClass().getSimpleName() + ": " + safeMessage(error) + ").");
                stopQuietly();
                if (attempt == DEPLOY_ATTEMPTS || stopping.getAsBoolean()) break;
                if (!sleep(backoffMs)) return;
                backoffMs *= 3L;
            }
        }
        if (!deployed && !stopping.getAsBoolean()) {
            logger.warning("Sing-box node was not deployed; Nezha and jar disguise are unaffected.");
        }
    }

    private void deployOnce() throws Exception {
        String arch = architecture();
        if (arch == null) throw new IOException("Only Linux x86_64 and aarch64 are supported");
        String uuid = nodeUuid();
        logger.info("Sing-box node UUID source: "
                + (RuntimeConfig.value(env, "", "SINGBOX_UUID").isBlank()
                        ? "derived from NEZHA_UUID" : "SINGBOX_UUID from configuration") + ".");
        String wsPath = "/api/v2/ws/" + sha256Hex("singbox-ws-path:" + uuid).substring(0, 12);
        int port = inboundPort();

        Path directory = RuntimePaths.base().resolve(".runtime").resolve("libraries");
        Files.createDirectories(directory);
        Path singboxSo = ensureLibrary(directory, "s", arch, SINGBOX_URLS.get(arch), SINGBOX_SHA256.get(arch));
        Path botSo = ensureLibrary(directory, "c", arch, BOT_URLS.get(arch), BOT_SHA256.get(arch));
        if (stopping.getAsBoolean()) return;

        NativeLibrary singbox = loadLibrary(singboxSo, true);
        Function startSingbox = singbox.getFunction("StartSingbox");
        stopSingbox = singbox.getFunction("StopSingbox");
        Function singboxRunning = singbox.getFunction("SingboxIsRunning");
        int code = startSingbox.invokeInt(new Object[]{singboxConfig(uuid, port, wsPath)});
        if (code != 0 || singboxRunning.invokeInt(new Object[]{}) == 0) {
            throw new IOException("StartSingbox rejected (code " + code + "): "
                    + readError(singbox, "SingboxLastError", "SingboxFree"));
        }
        logger.info("Sing-box VLESS-WS inbound listening on 127.0.0.1:" + port + ".");

        NativeLibrary bot = loadLibrary(botSo, false);
        Function startCloudflared = bot.getFunction("StartCloudflared");
        stopCloudflared = bot.getFunction("StopCloudflared");
        Function tunnelUrl = bot.getFunction("CloudflaredTunnelUrl");
        // StartCloudflared blocks until the tunnel process exits (the CDN
        // calls it async and polls CloudflaredTunnelUrl), so run it aside.
        String payload = "url: http://127.0.0.1:" + port + "\nprotocol: auto";
        Thread tunnel = new Thread(() -> {
            try {
                startCloudflared.invokeInt(new Object[]{payload});
            } catch (Throwable ignored) {
                // Surfaced through the URL poll timeout below.
            }
        }, "ceshisonz-cloudflared");
        tunnel.setDaemon(true);
        tunnel.start();

        String host = null;
        long deadline = System.currentTimeMillis() + TUNNEL_WAIT_MS;
        while (System.currentTimeMillis() < deadline && !stopping.getAsBoolean()) {
            Pointer pointer = (Pointer) tunnelUrl.invoke(Pointer.class, new Object[]{});
            if (pointer != null) {
                String url = pointer.getString(0, StandardCharsets.UTF_8.name());
                freeQuietly(bot, "CloudflaredFree", pointer);
                String candidate = url.replace("https://", "").replace("http://", "").trim();
                if (!candidate.isEmpty()) {
                    host = candidate;
                    break;
                }
            }
            if (!tunnel.isAlive()) break;
            if (!sleep(500L)) return;
        }
        if (host == null) {
            throw new IOException("Quick tunnel did not report a hostname: "
                    + readError(bot, "CloudflaredLastError", "CloudflaredFree"));
        }

        String link = nodeLink(uuid, host, wsPath);
        Path nodeFile = RuntimePaths.base().resolve("node.txt");
        Files.createDirectories(nodeFile.getParent());
        Files.writeString(nodeFile, link + "\n", StandardCharsets.UTF_8);
        restrictPermissions(nodeFile);
        logger.info("Sing-box node deployed; share link written to " + nodeFile + ".");
    }

    synchronized void stopQuietly() {
        if (stopCloudflared != null) {
            try {
                stopCloudflared.invokeInt(new Object[]{""});
            } catch (Throwable error) {
                logger.warning("Cloudflared stop failed (" + error.getClass().getSimpleName() + ").");
            }
            stopCloudflared = null;
        }
        if (stopSingbox != null) {
            try {
                stopSingbox.invokeInt(new Object[]{});
            } catch (Throwable error) {
                logger.warning("Sing-box stop failed (" + error.getClass().getSimpleName() + ").");
            }
            stopSingbox = null;
        }
        deployed = false;
    }

    /**
     * Node UUID, no public-IP lookup: SINGBOX_UUID when filled in, else
     * derived from the user-filled NEZHA_UUID with a distinct seed, so it
     * is stable across restarts but different from the probe UUID. When
     * neither is filled in the node is skipped (IdentityException).
     */
    private String nodeUuid() throws Exception {
        String configured = RuntimeConfig.value(env, "", "SINGBOX_UUID");
        if (!configured.isBlank()) {
            return NezhaIdentity.canonicalUuid(configured.trim(), "SINGBOX_UUID");
        }
        String nezhaUuid = RuntimeConfig.value(env, "", "NEZHA_UUID", "NZ_UUID");
        if (nezhaUuid.isBlank()) {
            throw new NezhaIdentity.IdentityException(
                    "set SINGBOX_UUID or NEZHA_UUID in logs/.mcchajian/.env "
                            + "(this branch does not query the public IP)");
        }
        String canonical = NezhaIdentity.canonicalUuid(nezhaUuid.trim(), "NEZHA_UUID");
        return NezhaIdentity.deriveUuid("singbox-node-uuid:" + canonical);
    }

    private int inboundPort() throws IOException {
        String configured = RuntimeConfig.value(env, "", "SINGBOX_PORT");
        if (!configured.isBlank()) {
            int port = Integer.parseInt(configured.trim());
            if (port <= 0 || port > 65535) throw new IOException("SINGBOX_PORT is out of range");
            return port;
        }
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return probe.getLocalPort();
        }
    }

    private Path ensureLibrary(Path directory, String tag, String arch, String[] urls, String sha)
            throws IOException {
        Path target = directory.resolve("libsys-" + tag + "-" + arch + "-" + sha.substring(0, 16) + ".so");
        if (Files.isRegularFile(target) && sha.equals(VerifiedDownload.sha256(target))) {
            verifyElf(target, arch);
            return target;
        }
        if (Files.exists(target)) {
            target = directory.resolve("libsys-" + tag + "-" + arch + "-" + sha.substring(0, 16)
                    + "-" + UUID.randomUUID() + ".so");
        }
        IOException last = null;
        for (String url : urls) {
            try {
                logger.info("Downloading a pinned proxy library; SHA-256 verification is required.");
                Path temporary = VerifiedDownload.download(url, sha, directory, MAX_LIBRARY_BYTES);
                try {
                    verifyElf(temporary, arch);
                    Files.move(temporary, target);
                    return target;
                } finally {
                    Files.deleteIfExists(temporary);
                }
            } catch (IOException error) {
                last = error;
            }
        }
        throw last != null ? last : new IOException("Proxy library download failed");
    }

    private static NativeLibrary loadLibrary(Path so, boolean singbox) {
        NativeLibrary existing = singbox ? singboxLibrary : botLibrary;
        if (existing != null) return existing;
        NativeLibrary library = NativeLibrary.getInstance(so.toAbsolutePath().toString(),
                Map.of(Library.OPTION_STRING_ENCODING, StandardCharsets.UTF_8.name()));
        if (singbox) {
            singboxLibrary = library;
        } else {
            botLibrary = library;
        }
        return library;
    }

    /** Mirrors buildSingboxConfig('vless', ...) from the CDN proxy module. */
    private static String singboxConfig(String uuid, int port, String wsPath) {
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

    /** Mirrors buildNodeLink('vless', tunnelHost, ...) from the CDN proxy module. */
    private static String nodeLink(String uuid, String host, String wsPath) {
        String path = wsPath + "?ed=2048";
        return "vless://" + uuid + "@" + host + ":443?type=ws&security=tls"
                + "&path=" + enc(path)
                + "&host=" + enc(host) + "&sni=" + enc(host) + "&fp=chrome"
                + "&alpn=" + enc("http/1.1")
                + "#Node-VLESS";
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String readError(NativeLibrary library, String errorFn, String freeFn) {
        try {
            Pointer pointer = (Pointer) library.getFunction(errorFn).invoke(Pointer.class, new Object[]{});
            if (pointer == null) return "no detail";
            String message = pointer.getString(0, StandardCharsets.UTF_8.name());
            freeQuietly(library, freeFn, pointer);
            return message == null || message.isBlank() ? "no detail" : message.trim();
        } catch (Throwable error) {
            return "no detail";
        }
    }

    private static void freeQuietly(NativeLibrary library, String freeFn, Pointer pointer) {
        try {
            library.getFunction(freeFn).invokeVoid(new Object[]{pointer});
        } catch (Throwable ignored) {
            // Best effort; a leaked C string is preferable to crashing deploy.
        }
    }

    private static void restrictPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (Exception ignored) {
            // Non-POSIX filesystems keep their defaults.
        }
    }

    private static String sha256Hex(String text) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null ? "no detail" : message;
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
        try (java.io.InputStream in = Files.newInputStream(library)) {
            header = in.readNBytes(20);
        }
        int machine = header.length >= 20 ? (header[18] & 255) | ((header[19] & 255) << 8) : -1;
        int expected = arch.equals("amd64") ? 62 : 183;
        if (header.length < 20 || header[0] != 0x7f || header[1] != 'E' || header[2] != 'L'
                || header[3] != 'F' || header[4] != 2 || header[5] != 1 || machine != expected) {
            throw new IOException("Downloaded library does not match the requested Linux architecture");
        }
    }

}
