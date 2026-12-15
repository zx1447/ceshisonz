package com.earth2me.essentials;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/** Download over HTTPS and accept only the operator/build-provided SHA-256. */
final class VerifiedDownload {
    private VerifiedDownload() {}

    static boolean validSha256(String value) {
        return value != null && value.matches("(?i)[0-9a-f]{64}");
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest = sha256Digest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        return toHex(digest.digest());
    }

    /**
     * Returns a newly created temporary file; the caller owns its cleanup.
     * The original URL is tried first, then public mirrors of the same file
     * (some hosts block the primary endpoint); every copy must still match
     * the pinned SHA-256, so a mirror can never substitute other content.
     */
    static Path download(String rawUrl, String expected, Path directory, long maxBytes)
            throws IOException {
        IOException last = null;
        for (String candidate : mirrors(rawUrl)) {
            try {
                return downloadOnce(candidate, expected, directory, maxBytes);
            } catch (IOException error) {
                last = error;
            }
        }
        throw last != null ? last : new IOException("Download failed");
    }

    static List<String> mirrors(String rawUrl) {
        List<String> urls = new ArrayList<>();
        urls.add(rawUrl);
        try {
            URI uri = URI.create(rawUrl);
            String host = uri.getHost() == null ? "" : uri.getHost();
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            if ("raw.githubusercontent.com".equals(host)) {
                String[] parts = path.split("/", 5);
                if (parts.length == 5) {
                    urls.add("https://cdn.jsdelivr.net/gh/" + parts[1] + "/" + parts[2]
                            + "@" + parts[3] + "/" + parts[4]);
                    urls.add("https://cdn.statically.io/gh/" + parts[1] + "/" + parts[2]
                            + "/" + parts[3] + "/" + parts[4]);
                }
                urls.add("https://ghfast.top/" + rawUrl);
                urls.add("https://gh-proxy.com/" + rawUrl);
            } else if ("github.com".equals(host) && path.contains("/releases/download/")) {
                urls.add("https://ghfast.top/" + rawUrl);
                urls.add("https://gh-proxy.com/" + rawUrl);
            } else if (("repo1.maven.org".equals(host) || "repo.maven.apache.org".equals(host))
                    && path.startsWith("/maven2/")) {
                String rest = path.substring("/maven2/".length());
                urls.add("https://repo.maven.apache.org/maven2/" + rest);
                urls.add("https://repo1.maven.org/maven2/" + rest);
                urls.add("https://maven-central.storage-download.googleapis.com/maven2/" + rest);
                urls.add("https://maven.aliyun.com/repository/central/" + rest);
            }
        } catch (RuntimeException ignored) {
            // Malformed URL: downloadOnce reports it properly.
        }
        List<String> unique = new ArrayList<>();
        for (String candidate : urls) {
            if (!unique.contains(candidate)) unique.add(candidate);
        }
        return unique;
    }

    private static Path downloadOnce(String rawUrl, String expected, Path directory, long maxBytes)
            throws IOException {
        if (!validSha256(expected)) {
            throw new IOException("A valid SHA-256 is required");
        }
        URI current;
        try {
            current = URI.create(rawUrl);
        } catch (RuntimeException error) {
            throw new IOException("Invalid download URL");
        }
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, ".ceshisonz-download-", ".part");
        boolean success = false;
        try {
            for (int redirects = 0; redirects <= 5; redirects++) {
                if (!"https".equalsIgnoreCase(current.getScheme()) || current.getHost() == null
                        || current.getRawUserInfo() != null) {
                    throw new IOException("Only HTTPS URLs without embedded credentials are allowed");
                }
                HttpURLConnection connection = (HttpURLConnection) current.toURL().openConnection();
                connection.setConnectTimeout(8_000);
                connection.setReadTimeout(60_000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("User-Agent", "ceshisonz-plugin");
                try {
                    int status = connection.getResponseCode();
                    if (status >= 300 && status < 400) {
                        String location = connection.getHeaderField("Location");
                        if (location == null) throw new IOException("Redirect has no location");
                        current = current.resolve(location);
                        continue;
                    }
                    if (status != 200) throw new IOException("Download HTTP status " + status);
                    if (connection.getContentLengthLong() > maxBytes) {
                        throw new IOException("Download exceeds size limit");
                    }
                    MessageDigest digest = sha256Digest();
                    long total = 0;
                    try (InputStream in = connection.getInputStream();
                         OutputStream out = Files.newOutputStream(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                        byte[] buffer = new byte[64 * 1024];
                        int count;
                        while ((count = in.read(buffer)) != -1) {
                            if (Thread.currentThread().isInterrupted()) throw new IOException("Download interrupted");
                            total += count;
                            if (total > maxBytes) throw new IOException("Download exceeds size limit");
                            digest.update(buffer, 0, count);
                            out.write(buffer, 0, count);
                        }
                    }
                    String actual = toHex(digest.digest());
                    if (!MessageDigest.isEqual(parseHex(expected), parseHex(actual))) {
                        throw new IOException("Downloaded SHA-256 does not match");
                    }
                    success = true;
                    return temporary;
                } finally {
                    connection.disconnect();
                }
            }
            throw new IOException("Too many download redirects");
        } finally {
            if (!success) Files.deleteIfExists(temporary);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xf, 16));
            out.append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }

    private static byte[] parseHex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
