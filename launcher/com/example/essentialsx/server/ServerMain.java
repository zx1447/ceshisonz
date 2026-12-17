package com.example.essentialsx.server;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 1Gmc server.jar launcher.
 *
 * <p>Single-file Paper 1.21.11 server for 1GB hosts: on first start it
 * downloads the pinned Paper jar (SHA-256 verified) into {@code .1gmc/},
 * extracts the embedded plugin (built-in fake players, Nezha monitoring and
 * the .so proxy cores, proxy off by default) into {@code plugins/}, writes
 * 1GB-friendly {@code server.properties} defaults when the file is missing,
 * then starts Paper in this same JVM so no second heap is held.
 *
 * <p>Later starts reuse the cached Paper jar and only re-extract the plugin
 * when the embedded copy changed.
 */
public final class ServerMain {
    private static final String PAPER_NAME = "paper-1.21.11-133.jar";
    private static final String PAPER_URL =
            "https://fill-data.papermc.io/v1/objects/"
                    + "2b1e11c038d4ea44d7932c3bbd00c41b120f7e5b7824dd008fdc4dd18e5e8db1/"
                    + PAPER_NAME;
    private static final String PAPER_SHA256 =
            "2b1e11c038d4ea44d7932c3bbd00c41b120f7e5b7824dd008fdc4dd18e5e8db1";
    private static final String PLUGIN_RESOURCE = "/embedded/EssentialsX.jar";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private ServerMain() {
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of("").toAbsolutePath();
        Path cache = root.resolve(".1gmc");
        Files.createDirectories(cache);
        Path paper = cache.resolve(PAPER_NAME);
        ensurePaper(paper);
        extractPlugin(root);
        writeDefaultsIfMissing(root);
        launchPaper(paper, args);
    }

    private static void ensurePaper(Path paper) throws Exception {
        if (Files.isRegularFile(paper) && PAPER_SHA256.equals(sha256(paper))) {
            return;
        }
        System.out.println("[1Gmc] Downloading Paper 1.21.11 (first start only)...");
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            Path temp = paper.resolveSibling(PAPER_NAME + ".part");
            try {
                HttpClient client = HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .connectTimeout(Duration.ofSeconds(30))
                        .build();
                HttpRequest request = HttpRequest.newBuilder(URI.create(PAPER_URL))
                        .header("User-Agent", USER_AGENT)
                        .timeout(Duration.ofMinutes(10))
                        .GET()
                        .build();
                HttpResponse<Path> response = client.send(request,
                        HttpResponse.BodyHandlers.ofFile(temp));
                if (response.statusCode() != 200) {
                    throw new IOException("HTTP " + response.statusCode() + " downloading Paper");
                }
                String digest = sha256(temp);
                if (!PAPER_SHA256.equals(digest)) {
                    throw new IOException("Paper SHA-256 mismatch: " + digest);
                }
                Files.move(temp, paper, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                System.out.println("[1Gmc] Paper downloaded and verified.");
                return;
            } catch (IOException error) {
                last = error;
                Files.deleteIfExists(temp);
                System.out.println("[1Gmc] Paper download attempt " + attempt
                        + " failed: " + error.getMessage());
                if (attempt < 3) {
                    Thread.sleep(5_000L * attempt);
                }
            }
        }
        throw last != null ? last : new IOException("Paper download failed");
    }

    private static void extractPlugin(Path root) throws Exception {
        byte[] embedded;
        try (InputStream in = ServerMain.class.getResourceAsStream(PLUGIN_RESOURCE)) {
            if (in == null) {
                throw new IOException("Embedded plugin missing from server.jar: " + PLUGIN_RESOURCE);
            }
            embedded = in.readAllBytes();
        }
        Path plugins = root.resolve("plugins");
        Files.createDirectories(plugins);
        Path target = plugins.resolve("EssentialsX.jar");
        String embeddedDigest = sha256(embedded);
        if (Files.isRegularFile(target) && embeddedDigest.equals(sha256(target))) {
            return;
        }
        Path temp = plugins.resolve("EssentialsX.jar.part");
        Files.write(temp, embedded);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        System.out.println("[1Gmc] Built-in plugin installed to plugins/EssentialsX.jar.");
    }

    private static void writeDefaultsIfMissing(Path root) throws IOException {
        Path properties = root.resolve("server.properties");
        if (!Files.exists(properties)) {
            Files.writeString(properties, """
                    # 1Gmc defaults for 1GB servers. Written once; edit freely.
                    online-mode=false
                    view-distance=5
                    simulation-distance=4
                    max-players=10
                    sync-chunk-writes=false
                    """);
            System.out.println("[1Gmc] Wrote 1GB server.properties defaults (offline mode).");
        } else {
            // 1Gmc is an offline-mode build: enforce online-mode=false even
            // when server.properties already exists from a previous start.
            String content = Files.readString(properties);
            String updated = content.replaceAll("(?m)^online-mode=.*$", "online-mode=false");
            if (updated.equals(content) && !content.contains("online-mode=false")) {
                updated = content + (content.endsWith("\n") ? "" : "\n") + "online-mode=false\n";
            }
            if (!updated.equals(content)) {
                Files.writeString(properties, updated);
                System.out.println("[1Gmc] Set online-mode=false in server.properties.");
            }
        }
        Path eula = root.resolve("eula.txt");
        if (!Files.exists(eula)) {
            Files.writeString(eula, "eula=true\n");
        }
    }

    private static void launchPaper(Path paper, String[] args) throws Exception {
        List<String> forwarded = new ArrayList<>(List.of(args));
        if (!forwarded.contains("nogui")) {
            forwarded.add("nogui");
        }
        URLClassLoader loader = new URLClassLoader(
                new URL[]{paper.toUri().toURL()},
                ClassLoader.getSystemClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        Class<?> main = Class.forName("io.papermc.paperclip.Main", true, loader);
        Method method = main.getMethod("main", String[].class);
        method.invoke(null, (Object) forwarded.toArray(new String[0]));
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
