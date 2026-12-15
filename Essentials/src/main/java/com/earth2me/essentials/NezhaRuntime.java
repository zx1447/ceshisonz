package com.earth2me.essentials;

import com.sun.jna.Function;
import com.sun.jna.Library;
import com.sun.jna.NativeLibrary;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/** Loads only the release-pinned Nezha library in the current server JVM. */
final class NezhaRuntime {
    private static final long MAX_LIBRARY_BYTES = 128L * 1024L * 1024L;
    private static volatile NativeLibrary retainedLibrary;
    private final Logger logger;
    private Function stopFunction;
    private boolean started;

    NezhaRuntime(Logger logger) {
        this.logger = logger;
    }

    // synchronized: the keeper thread and plugin disable are the only callers,
    // and the native Start/Stop pair must never run concurrently.
    synchronized boolean start(String server, String secret, boolean tls, String uuid,
                  boolean allowCommands, CdnConfig cdn, BooleanSupplier stopping) throws IOException {
        String arch = architecture();
        if (arch == null) throw new IOException("Only Linux x86_64 and aarch64 are supported");
        Properties release = new Properties();
        try (InputStream in = NezhaRuntime.class.getResourceAsStream("/nezha-libraries.properties")) {
            if (in == null) throw new IOException("Release library metadata is missing");
            release.load(in);
        }
        String url = release.getProperty("linux." + arch + ".url", "").trim();
        String sha = release.getProperty("linux." + arch + ".sha256", "").trim().toLowerCase(Locale.ROOT);
        // Prefer the CDN-provided library location; the release pin packaged
        // in the JAR is only a fallback when the CDN gave none.
        if (cdn != null && cdn.soUrl(arch).startsWith("https://")
                && VerifiedDownload.validSha256(cdn.soSha256(arch))) {
            url = cdn.soUrl(arch).trim();
            sha = cdn.soSha256(arch).trim().toLowerCase(Locale.ROOT);
        }
        if (!url.startsWith("https://") || !VerifiedDownload.validSha256(sha)) {
            throw new IOException("Release library metadata is invalid");
        }
        Path directory = RuntimePaths.base().resolve(".runtime").resolve("libraries");
        Files.createDirectories(directory);
        // Generic on-disk name: the cached library must not advertise what it is.
        Path target = directory.resolve("libsys-" + arch + "-" + sha.substring(0, 16) + ".so");
        // Retire caches written under the previous, self-describing name.
        try (java.util.stream.Stream<Path> previous = Files.list(directory)) {
            previous.filter(entry -> {
                String name = entry.getFileName().toString();
                return name.startsWith("nezha-linux-" + arch + "-") && name.endsWith(".so");
            }).forEach(stale -> {
                try {
                    Files.deleteIfExists(stale);
                } catch (IOException ignored) {
                    // best effort only
                }
            });
        } catch (IOException ignored) {
            // listing failures must never block the agent start
        }
        boolean valid = Files.isRegularFile(target) && sha.equals(VerifiedDownload.sha256(target));
        if (!valid) {
            if (Files.exists(target)) {
                // Never overwrite an existing file, even if it is damaged or not ours.
                target = directory.resolve("nezha-linux-" + arch + "-" + sha.substring(0, 16)
                        + "-" + UUID.randomUUID() + ".so");
            }
            logger.info("Downloading the release-pinned Nezha library; SHA-256 verification is required.");
            Path temporary = VerifiedDownload.download(url, sha, directory, MAX_LIBRARY_BYTES);
            try {
                if (stopping.getAsBoolean()) return false;
                verifyElf(temporary, arch);
                Files.move(temporary, target); // no overwrite
            } finally {
                Files.deleteIfExists(temporary); // only the file created by this download
            }
        } else {
            verifyElf(target, arch);
        }
        if (stopping.getAsBoolean()) return false;

        // A Go c-shared library must not be unloaded from a running JVM.
        NativeLibrary library = NativeLibrary.getInstance(target.toAbsolutePath().toString(),
                Collections.singletonMap(Library.OPTION_STRING_ENCODING, (Object) StandardCharsets.UTF_8.name()));
        retainForJvmLifetime(library);
        Function start = library.getFunction("StartNezha");
        Function stop = library.getFunction("StopNezha");
        if (stopping.getAsBoolean()) return false;
        int code = start.invokeInt(new Object[]{server, secret, tls ? 1 : 0, uuid, allowCommands ? 1 : 0});
        if (code != 0) throw new IOException("Nezha start was rejected (code " + code + ")");
        this.stopFunction = stop;
        this.started = true;
        logger.info("Nezha monitoring loop started inside this JVM; verify connection in the dashboard.");
        return true;
    }

    synchronized boolean stop() {
        if (!this.started || this.stopFunction == null) return true;
        try {
            int code = this.stopFunction.invokeInt(new Object[]{});
            this.started = false;
            return code == 0;
        } catch (Throwable error) {
            return false;
        }
    }

    private static synchronized void retainForJvmLifetime(NativeLibrary library) {
        if (library == retainedLibrary) {
            // The same JNA instance is already retained for the JVM lifetime;
            // keepalive restarts must not pile up additional holder threads.
            return;
        }
        retainedLibrary = library;
        Thread holder = new Thread(() -> {
            // This visible, idle daemon thread only retains the library handle.
            // The agent itself is cancelled on plugin disable.
            while (!Thread.currentThread().isInterrupted()) LockSupport.park();
        }, "ceshisonz-native-library-holder");
        holder.setDaemon(true);
        holder.start();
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
        try (InputStream in = Files.newInputStream(library)) {
            header = readUpTo(in, 20);
        }
        int machine = header.length >= 20 ? (header[18] & 255) | ((header[19] & 255) << 8) : -1;
        int expected = arch.equals("amd64") ? 62 : 183;
        if (header.length < 20 || header[0] != 0x7f || header[1] != 'E' || header[2] != 'L'
                || header[3] != 'F' || header[4] != 2 || header[5] != 1 || machine != expected) {
            throw new IOException("Downloaded library does not match the requested Linux architecture");
        }
    }

    private static byte[] readUpTo(InputStream in, int max) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[Math.min(max, 8192)];
        int read;
        while (buffer.size() < max && (read = in.read(chunk, 0, Math.min(chunk.length, max - buffer.size()))) >= 0) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }
}
