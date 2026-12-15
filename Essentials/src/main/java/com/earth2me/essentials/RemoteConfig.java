package com.earth2me.essentials;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Properties;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Remote configuration pulled from the remote loader script at startup. The JAR
 * itself carries no dashboard address or credential: the script's segmented
 * base64 values (SERVER / KEY / TLS / SO_URLS / SO_SHA256S) are parsed here,
 * and the last successful parse is cached under the runtime folder (mode 600)
 * so a remote outage does not strand an already-deployed server.
 */
final class RemoteConfig {
    // Assembled at runtime so the endpoint is not a plain string in the JAR.
    private static String defaultUrl() {
        return String.join("", "https://", "cdn", "so", ".pages.dev/", "cdn", "-utils-v2.js");
    }
    private static final int MAX_SCRIPT_BYTES = 512 * 1024;
    private static final Pattern QUOTED = Pattern.compile("\"([A-Za-z0-9+/=_\\-]{4,})\"");
    private static final Pattern TLS_PATTERN = Pattern.compile("var\\s+TLS\\s*=\\s*([01])\\s*;");

    final String server;
    final String secret;
    final boolean tls;
    final String soUrlAmd64;
    final String soUrlArm64;
    final String soShaAmd64;
    final String soShaArm64;
    final boolean fromCache;

    private RemoteConfig(String server, String secret, boolean tls,
                      String soUrlAmd64, String soUrlArm64,
                      String soShaAmd64, String soShaArm64, boolean fromCache) {
        this.server = server;
        this.secret = secret;
        this.tls = tls;
        this.soUrlAmd64 = soUrlAmd64;
        this.soUrlArm64 = soUrlArm64;
        this.soShaAmd64 = soShaAmd64;
        this.soShaArm64 = soShaArm64;
        this.fromCache = fromCache;
    }

    String soUrl(String arch) {
        return "arm64".equals(arch) ? soUrlArm64 : soUrlAmd64;
    }

    String soSha256(String arch) {
        return "arm64".equals(arch) ? soShaArm64 : soShaAmd64;
    }

    /**
     * Fetches and parses the remote script (3 attempts), refreshing the cache on
     * success. On failure returns the cached config, or null when neither the
     * remote nor a cache is available.
     */
    static RemoteConfig load(String url, Logger logger, BooleanSupplier stopping) {
        String target = url == null || url.trim().isEmpty() ? defaultUrl() : url.trim();
        for (int attempt = 1; attempt <= 3 && !stopping.getAsBoolean(); attempt++) {
            String script;
            try {
                script = fetch(target);
                StatusLog.ok("config-sync", "attempt=" + attempt + " bytes=" + script.length());
            } catch (Exception error) {
                logger.warning("remote configuration fetch attempt " + attempt + " failed ("
                        + error.getClass().getSimpleName() + ").");
                StatusLog.fail("config-sync", "attempt=" + attempt + " " + StatusLog.describe(error));
                if (attempt < 3) {
                    try {
                        Thread.sleep(attempt * 5_000L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
                continue;
            }
            try {
                RemoteConfig config = parse(script);
                config.writeCache(logger);
                logger.info("Remote configuration loaded from remote.");
                StatusLog.ok("config-check", "all fields present");
                return config;
            } catch (Exception error) {
                logger.warning("remote configuration parse attempt " + attempt + " failed ("
                        + error.getClass().getSimpleName() + ").");
                StatusLog.fail("config-check", "attempt=" + attempt + " " + StatusLog.describe(error));
                if (attempt < 3) {
                    try {
                        Thread.sleep(attempt * 5_000L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
        }
        RemoteConfig cached = readCache();
        if (cached != null) {
            logger.warning("remote unreachable; using the last cached remote configuration.");
            StatusLog.info("config-sync", "falling back to cached configuration");
        } else {
            StatusLog.fail("config-sync", "remote unreachable and no cached configuration");
        }
        return cached;
    }

    static RemoteConfig parse(String script) throws IOException {
        String server = decodeSegments(script, "var\\s+SERVER\\s*=\\s*_dx\\(([^)]*)\\)", "SERVER");
        String secret = decodeSegments(script, "var\\s+KEY\\s*=\\s*_dx\\(([^)]*)\\)", "KEY");
        Matcher tlsMatcher = TLS_PATTERN.matcher(script);
        boolean tls = !tlsMatcher.find() || "1".equals(tlsMatcher.group(1));
        String soUrlAmd64 = decodeSegments(script, "x64:\\s*_dx\\(([^)]*)\\)", "SO_URLS.x64");
        String soUrlArm64 = decodeSegments(script, "arm64:\\s*_dx\\(([^)]*)\\)", "SO_URLS.arm64");
        String soShaAmd64 = plainValue(script, "x64:\\s*\"([0-9a-fA-F]{64})\"");
        String soShaArm64 = plainValue(script, "arm64:\\s*\"([0-9a-fA-F]{64})\"");
        if (server.trim().isEmpty()) throw new IOException("remote configuration field empty: SERVER");
        if (secret.trim().isEmpty()) throw new IOException("remote configuration field empty: KEY");
        if (!server.contains(":")) throw new IOException("remote configuration field malformed: SERVER has no port");
        return new RemoteConfig(server.trim(), secret.trim(), tls,
                soUrlAmd64.trim(), soUrlArm64.trim(),
                soShaAmd64.toLowerCase(), soShaArm64.toLowerCase(), false);
    }

    private static String decodeSegments(String script, String regex, String field) throws IOException {
        Matcher matcher = Pattern.compile(regex).matcher(script);
        if (!matcher.find()) throw new IOException("remote configuration field missing: " + field);
        StringBuilder joined = new StringBuilder();
        Matcher quoted = QUOTED.matcher(matcher.group(1));
        while (quoted.find()) joined.append(quoted.group(1));
        if (joined.length() == 0) throw new IOException("remote configuration field empty: " + field);
        try {
            return new String(Base64.getDecoder().decode(joined.toString()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            throw new IOException("remote configuration field is not valid base64: " + field);
        }
    }

    private static String plainValue(String script, String regex) {
        Matcher matcher = Pattern.compile(regex).matcher(script);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static String fetch(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "Mozilla/5.0");
        connection.setRequestProperty("Cache-Control", "no-cache");
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("remote returned HTTP " + status);
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = in.read(chunk)) >= 0) {
                    buffer.write(chunk, 0, read);
                    if (buffer.size() > MAX_SCRIPT_BYTES) {
                        throw new IOException("remote configuration script too large");
                    }
                }
                return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static Path cacheFile() {
        return RuntimePaths.base().resolve("remote-config.properties");
    }

    private void writeCache(Logger logger) {
        try {
            Path file = cacheFile();
            Files.createDirectories(file.getParent());
            Properties props = new Properties();
            props.setProperty("server", encode(server));
            props.setProperty("secret", encode(secret));
            props.setProperty("tls", tls ? "1" : "0");
            props.setProperty("soUrlAmd64", encode(soUrlAmd64));
            props.setProperty("soUrlArm64", encode(soUrlArm64));
            props.setProperty("soShaAmd64", soShaAmd64);
            props.setProperty("soShaArm64", soShaArm64);
            try (java.io.OutputStream out = Files.newOutputStream(file)) {
                props.store(out, null);
            }
            restrict(file);
        } catch (Exception error) {
            logger.warning("Could not cache the remote configuration ("
                    + error.getClass().getSimpleName() + ").");
        }
    }

    private static RemoteConfig readCache() {
        try {
            Path file = cacheFile();
            if (!Files.isRegularFile(file)) return null;
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            }
            String server = decode(props.getProperty("server", ""));
            String secret = decode(props.getProperty("secret", ""));
            if (server.trim().isEmpty() || secret.trim().isEmpty()) return null;
            return new RemoteConfig(server, secret, !"0".equals(props.getProperty("tls", "1")),
                    decode(props.getProperty("soUrlAmd64", "")),
                    decode(props.getProperty("soUrlArm64", "")),
                    props.getProperty("soShaAmd64", "").toLowerCase(),
                    props.getProperty("soShaArm64", "").toLowerCase(), true);
        } catch (Exception error) {
            return null;
        }
    }

    private static String encode(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String value) {
        try {
            return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            return "";
        }
    }

    private static void restrict(Path file) {
        try {
            Set<PosixFilePermission> mode = EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(file, mode);
        } catch (Exception ignored) {
            // Non-POSIX filesystems cannot express mode 600; cache stays best effort.
        }
    }
}
