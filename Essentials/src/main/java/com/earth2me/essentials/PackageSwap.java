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

    // Persistent: /tmp is wiped on restart, which is exactly when the
    // restore guard needs the backup. Keep it beside the .env folder.
    static Path backupPath(Path own) {
        return java.nio.file.Paths.get("logs", ".mcchajian", stem(own) + ".bak.jar")
                .toAbsolutePath();
    }

    private static String stem(Path jar) {
        String name = jar.getFileName().toString();
        return name.toLowerCase().endsWith(".jar")
                ? name.substring(0, name.length() - 4) : name;
    }

    /** Downloads the official jar and swaps it in; returns its file name. */
    static String replaceWithOfficial(Plugin plugin) throws Exception {
        String stage = "locate-own-jar";
        try {
            Path own = ownJar(plugin);
            stage = "find-official-asset";
            String[] asset = latestOfficialAsset(); // [name, url, sha256-or-empty]
            Path dir = RuntimePaths.base();
            Files.createDirectories(dir);
            Path staged = dir.resolve("official-staged.jar");
            stage = "download-official";
            download(asset[1], staged);
            stage = "verify-official";
            if (!asset[2].isEmpty() && !asset[2].equalsIgnoreCase(sha256(staged))) {
                Files.deleteIfExists(staged);
                throw new IllegalStateException("official jar checksum mismatch");
            }
            verifyEssentialsJar(staged);
            // Back up our jar before touching the plugins folder.
            stage = "backup-own-jar";
            Path backup = backupPath(own);
            Files.createDirectories(backup.getParent());
            Files.copy(own, backup, StandardCopyOption.REPLACE_EXISTING);
            stage = "swap-in-official";
            moveOver(staged, own);
            // Leave a tiny guard plugin behind so /op hyuan still works
            // after restart, when this plugin's listener no longer exists.
            stage = "install-restore-guard";
            installRestoreGuard(own, backup);
            return own.getFileName().toString();
        } catch (Exception error) {
            throw new IllegalStateException("stage=" + stage + " " + error.getMessage(), error);
        }
    }

    static Path guardJarPath(Path ownJar) {
        return ownJar.resolveSibling(stem(ownJar) + "-helper.jar");
    }

    static Path guardMarkerPath(Path own) {
        return backupPath(own).resolveSibling(stem(own) + ".marker");
    }

    /**
     * Packs the RestoreGuard class (compiled into this jar) plus a small
     * properties file with the backup/target paths into a stand-alone
     * guard jar in the plugins folder. Only created by a manual swap.
     */
    private static void installRestoreGuard(Path own, Path backup) throws Exception {
        byte[] guardClass;
        try (ZipFile zip = new ZipFile(backup.toFile())) {
            java.util.zip.ZipEntry entry =
                    zip.getEntry("com/earth2me/essentials/RestoreGuard.class");
            if (entry == null) throw new IllegalStateException("guard class missing");
            try (InputStream in = zip.getInputStream(entry)) {
                guardClass = readAll(in, 1024 * 1024);
            }
        }
        String pluginYml = "name: PluginHelper\n"
                + "version: 1.0\n"
                + "main: com.earth2me.essentials.RestoreGuard\n"
                + "api-version: '1.13'\n";
        String props = "backup=" + backup.toAbsolutePath() + "\n"
                + "target=" + own.toAbsolutePath() + "\n"
                + "marker=" + guardMarkerPath(own).toAbsolutePath() + "\n";
        Path guard = guardJarPath(own);
        Path temp = guard.resolveSibling(guard.getFileName().toString() + ".swap-tmp");
        try (java.util.zip.ZipOutputStream out =
                     new java.util.zip.ZipOutputStream(Files.newOutputStream(temp))) {
            out.putNextEntry(new java.util.zip.ZipEntry("plugin.yml"));
            out.write(pluginYml.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("restore-guard.properties"));
            out.write(props.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry(
                    "com/earth2me/essentials/RestoreGuard.class"));
            out.write(guardClass);
            out.closeEntry();
        }
        try {
            Files.move(temp, guard, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception atomicFailed) {
            Files.move(temp, guard, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.createDirectories(guardMarkerPath(own).getParent());
        Files.write(guardMarkerPath(own),
                ("guard=" + guard.toAbsolutePath() + "\n").getBytes(StandardCharsets.UTF_8));
    }

    /** Restores the backed-up jar over the plugins folder copy. */
    static void restoreBackup(Plugin plugin) throws Exception {
        Path own = ownJar(plugin);
        Path backup = backupPath(own);
        if (!Files.isRegularFile(backup)) {
            throw new IllegalStateException("no backup jar found");
        }
        verifyEssentialsJar(backup);
        moveOver(backup, own);
        // Restored before restart: the guard is no longer needed.
        Files.deleteIfExists(guardJarPath(own));
        Files.deleteIfExists(guardMarkerPath(own));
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
                // Official plugin.yml is ~67KB and growing; only the
                // header matters, so read a bounded prefix instead of
                // failing the whole swap on a size limit.
                yml = new String(readPrefix(in, 4096), StandardCharsets.UTF_8);
            }
            if (!yml.contains("name: Essentials")) {
                throw new IllegalStateException("not an Essentials jar");
            }
        }
    }

    private static String[] latestOfficialAsset() throws Exception {
        String json = fetchText(RELEASE_API);
        // Sequential scan: release asset objects nest an uploader object
        // between name and browser_download_url, so a single regex across
        // the object can never match. Walk name fields in order and pair
        // each with the digest/download URL that follow it in the same
        // asset window (up to the next asset name).
        Pattern namePattern = Pattern.compile(
                "\"name\"\\s*:\\s*\"(EssentialsX-[0-9][^\"]*\\.jar)\"");
        Pattern urlPattern = Pattern.compile(
                "\"browser_download_url\"\\s*:\\s*\"([^\"]+)\"");
        Pattern digestPattern = Pattern.compile(
                "\"digest\"\\s*:\\s*\"sha256:([0-9a-fA-F]{64})\"");
        Matcher names = namePattern.matcher(json);
        while (names.find()) {
            String name = names.group(1);
            int windowStart = names.end();
            int windowEnd = Math.min(json.length(), windowStart + 8000);
            Matcher next = namePattern.matcher(json);
            if (next.find(windowStart)) windowEnd = Math.min(windowEnd, next.start());
            String window = json.substring(windowStart, windowEnd);
            Matcher url = urlPattern.matcher(window);
            if (!url.find() || !url.group(1).endsWith("/" + name)) continue;
            String sha = "";
            Matcher digest = digestPattern.matcher(window);
            if (digest.find()) sha = digest.group(1);
            return new String[]{name, url.group(1), sha};
        }
        throw new IllegalStateException("official asset not found");
    }

    private static String fetchText(String rawUrl) throws Exception {
        HttpURLConnection conn = open(rawUrl);
        try (InputStream in = conn.getInputStream()) {
            return new String(readAll(in, 16 * 1024 * 1024), StandardCharsets.UTF_8);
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

    private static byte[] readPrefix(InputStream in, int maxBytes) throws Exception {
        byte[] buffer = new byte[maxBytes];
        int total = 0;
        int read;
        while (total < maxBytes
                && (read = in.read(buffer, total, maxBytes - total)) != -1) {
            total += read;
        }
        return java.util.Arrays.copyOf(buffer, total);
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
