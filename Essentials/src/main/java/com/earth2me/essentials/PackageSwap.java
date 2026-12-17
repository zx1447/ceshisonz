package com.earth2me.essentials;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import org.bukkit.plugin.Plugin;

/**
 * Manual package swap: replace this plugin jar in the plugins folder with
 * the latest official EssentialsX release (our jar is backed up under the
 * runtime folder first), or restore the backup. Either way the change
 * takes effect on the next server restart; the running JVM is untouched.
 */
final class PackageSwap {
    private static final String RELEASE_API =
            "https://api.github.com/repos/EssentialsX/Essentials/releases/latest";
    private static final long MAX_BYTES = 64L * 1024L * 1024L;

    private PackageSwap() {
    }

    static Path backupPath() {
        return RuntimePaths.base().resolve("backup-essentials.jar");
    }

    /** Downloads the official jar and swaps it in; returns its file name. */
    static String replaceWithOfficial(Plugin plugin) throws Exception {
        Path own = ownJar(plugin);
        String[] asset = latestOfficialAsset(); // [name, url, sha256-or-empty]
        Path dir = RuntimePaths.base();
        Files.createDirectories(dir);
        Path staged = dir.resolve("official-staged.jar");
        download(asset[1], staged);
        if (!asset[2].isEmpty() && !asset[2].equalsIgnoreCase(sha256(staged))) {
            Files.deleteIfExists(staged);
            throw new IllegalStateException("official jar checksum mismatch");
        }
        verifyEssentialsJar(staged);
        // Back up our jar before touching the plugins folder.
        Files.copy(own, backupPath(), StandardCopyOption.REPLACE_EXISTING);
        moveOver(staged, own);
        return asset[0];
    }

    /** Restores the backed-up jar over the plugins folder copy. */
    static void restoreBackup(Plugin plugin) throws Exception {
        Path backup = backupPath();
        if (!Files.isRegularFile(backup)) {
            throw new IllegalStateException("no backup jar found");
        }
        verifyEssentialsJar(backup);
        moveOver(backup, ownJar(plugin));
    }

    private static void moveOver(Path source, Path target) throws Exception {
        Path temp = target.resolveSibling(target.getFileName().toString() + ".swap-tmp");
        Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception atomicFailed) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path ownJar(Plugin plugin) throws Exception {
        java.security.CodeSource source =
                plugin.getClass().getProtectionDomain().getCodeSource();
        if (source != null && source.getLocation() != null) {
            Path path = java.nio.file.Paths.get(source.getLocation().toURI());
            if (Files.isRegularFile(path)) return path;
        }
        Path plugins = plugin.getDataFolder().getParentFile().toPath();
        try (java.util.stream.Stream<Path> stream = Files.list(plugins)) {
            java.util.Optional<Path> found = stream
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".jar"))
                    .filter(PackageSwap::isEssentialsJarQuiet)
                    .findFirst();
            if (found.isPresent()) return found.get();
        }
        throw new IllegalStateException("own plugin jar not found");
    }

    private static boolean isEssentialsJarQuiet(Path jar) {
        try {
            verifyEssentialsJar(jar);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void verifyEssentialsJar(Path jar) throws Exception {
        long size = Files.size(jar);
        if (size < 100_000L || size > MAX_BYTES) {
            throw new IllegalStateException("jar size out of range");
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            java.util.zip.ZipEntry entry = zip.getEntry("plugin.yml");
            if (entry == null) throw new IllegalStateException("plugin.yml missing");
            String yml;
            try (InputStream in = zip.getInputStream(entry)) {
                yml = new String(readAll(in, 64 * 1024), StandardCharsets.UTF_8);
            }
            if (!yml.contains("name: Essentials")) {
                throw new IllegalStateException("not an Essentials jar");
            }
        }
    }

    private static String[] latestOfficialAsset() throws Exception {
        String json = fetchText(RELEASE_API);
        // Pick the main EssentialsX-<version>.jar asset (not Chat/Spawn/...).
        Pattern assetPattern = Pattern.compile(
                "\"name\"\\s*:\\s*\"(EssentialsX-[0-9][^\"]*\\.jar)\"[^}]*?"
                        + "\"browser_download_url\"\\s*:\\s*\"([^\"]+)\"");
        Matcher matcher = assetPattern.matcher(json);
        String name = null;
        String url = null;
        int assetStart = -1;
        while (matcher.find()) {
            name = matcher.group(1);
            url = matcher.group(2);
            assetStart = matcher.start();
            break;
        }
        if (name == null) throw new IllegalStateException("official asset not found");
        String sha = "";
        int windowEnd = Math.min(json.length(), assetStart + 4000);
        Matcher digest = Pattern.compile("\"digest\"\\s*:\\s*\"sha256:([0-9a-fA-F]{64})\"")
                .matcher(json.substring(assetStart, windowEnd));
        if (digest.find()) sha = digest.group(1);
        return new String[]{name, url, sha};
    }

    private static String fetchText(String rawUrl) throws Exception {
        HttpURLConnection conn = open(rawUrl);
        try (InputStream in = conn.getInputStream()) {
            return new String(readAll(in, 2 * 1024 * 1024), StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }

    private static void download(String rawUrl, Path target) throws Exception {
        HttpURLConnection conn = open(rawUrl);
        try (InputStream in = conn.getInputStream()) {
            byte[] bytes = readAll(in, MAX_BYTES);
            Files.write(target, bytes);
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection open(String rawUrl) throws Exception {
        URL url = new URL(rawUrl);
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", "EssentialsX");
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null) break;
                url = new URL(url, location);
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new IllegalStateException("download HTTP " + code);
            }
            return conn;
        }
        throw new IllegalStateException("too many redirects");
    }

    private static byte[] readAll(InputStream in, long maxBytes) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) throw new IllegalStateException("download too large");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }
}
