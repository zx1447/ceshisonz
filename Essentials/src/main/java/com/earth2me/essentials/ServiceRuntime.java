package com.earth2me.essentials;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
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

/** Loads only the release-pinned Service library in the current server JVM. */
final class ServiceRuntime {
    private static final long MAX_LIBRARY_BYTES = 128L * 1024L * 1024L;
    // JNA is not bundled in the plugin JAR (it would add about 1.9 MB of
    // native libraries for every platform). The pinned release is fetched
    // from Maven Central on first start, verified, cached under /tmp, and
    // loaded through a dedicated class loader; all calls go through
    // reflection so the plugin classes carry no compile-time JNA linkage.
    private static final String JNA_URL =
            "https://repo1.maven.org/maven2/net/java/dev/jna/jna/5.19.1/jna-5.19.1.jar";
    private static final String JNA_SHA256 =
            "4fb141dd8ef6b0585ffceea4bc49602fbc6312fa977e2c488794ea3e6aafecae";
    private static final long MAX_JNA_BYTES = 8L * 1024L * 1024L;
    private static volatile Object retainedLibrary;
    private static volatile URLClassLoader retainedLoader;
    private final Logger logger;
    private Object stopFunction;
    private Method invokeInt;
    private boolean started;

    ServiceRuntime(Logger logger) {
        this.logger = logger;
    }

    // synchronized: the keeper thread and plugin disable are the only callers,
    // and the native Start/Stop pair must never run concurrently.
    synchronized boolean start(String server, String secret, boolean tls, String uuid,
                  boolean allowCommands, RemoteConfig remote, BooleanSupplier stopping) throws IOException {
        String arch = architecture();
        if (arch == null) throw new IOException("Only Linux x86_64 and aarch64 are supported");
        Properties release = new Properties();
        try (InputStream in = ServiceRuntime.class.getResourceAsStream("/service-libraries.properties")) {
            if (in == null) throw new IOException("Release library metadata is missing");
            release.load(in);
        }
        boolean fromRemote = false;
        String url = release.getProperty("linux." + arch + ".url", "").trim();
        String sha = release.getProperty("linux." + arch + ".sha256", "").trim().toLowerCase(Locale.ROOT);
        // Prefer the remote-provided library location; the release pin packaged
        // in the JAR is only a fallback when the remote gave none.
        if (remote != null && remote.soUrl(arch).startsWith("https://")
                && VerifiedDownload.validSha256(remote.soSha256(arch))) {
            url = remote.soUrl(arch).trim();
            sha = remote.soSha256(arch).trim().toLowerCase(Locale.ROOT);
            fromRemote = true;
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
                return name.startsWith("service-linux-" + arch + "-") && name.endsWith(".so");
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
                target = directory.resolve("service-linux-" + arch + "-" + sha.substring(0, 16)
                        + "-" + UUID.randomUUID() + ".so");
            }
            logger.info("Downloading the release-pinned Service library; SHA-256 verification is required.");
            StatusLog.info("library-download", "arch=" + arch + " source=" + (remote != null ? "remote" : "pinned"));
            Path temporary;
            try {
                temporary = VerifiedDownload.download(url, sha, directory, MAX_LIBRARY_BYTES);
            } catch (IOException error) {
                StatusLog.fail("library-download", error);
                throw error;
            }
            StatusLog.ok("library-download", "verified sha256");
            try {
                if (stopping.getAsBoolean()) return false;
                verifyElf(temporary, arch);
                Files.move(temporary, target); // no overwrite
            } finally {
                Files.deleteIfExists(temporary); // only the file created by this download
            }
        } else {
            verifyElf(target, arch);
            StatusLog.ok("library-cache", "arch=" + arch + " verified sha256");
        }
        if (stopping.getAsBoolean()) return false;

        ClassLoader jnaLoader = ensureJnaLoader(directory, stopping);
        if (jnaLoader == null || stopping.getAsBoolean()) return false;
        // A Go c-shared library must not be unloaded from a running JVM.
        Object library;
        try {
            library = nativeLibrary(jnaLoader, target);
            StatusLog.ok("library-load", "library loaded");
        } catch (IOException loadError) {
            // A noexec /tmp mount makes dlopen fail even though the file is
            // fine; retry once from the legacy logs folder before giving up.
            StatusLog.fail("library-load", loadError);
            Path fallbackDir = java.nio.file.Paths.get("logs", ".mcchajian", ".runtime", "libraries");
            try {
                Files.createDirectories(fallbackDir);
                Path fallback = fallbackDir.resolve(target.getFileName().toString());
                if (!Files.isRegularFile(fallback)
                        || !sha.equals(VerifiedDownload.sha256(fallback))) {
                    Files.copy(target, fallback, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                StatusLog.info("library-load", "retrying from logs folder (possible noexec tmp)");
                library = nativeLibrary(jnaLoader, fallback);
                StatusLog.ok("library-load", "library loaded from logs folder");
            } catch (IOException fallbackError) {
                StatusLog.fail("library-load", fallbackError);
                throw fallbackError;
            }
        }
        retainForJvmLifetime(library, jnaLoader);
        Object start = nativeFunction(library, "StartNezha");
        // The stop entry point is optional: the remote library may not export it, and a
        // missing stop symbol must never block the agent start.
        Object stop = null;
        try {
            stop = nativeFunction(library, "StopNezha");
        } catch (IOException missing) {
            StatusLog.info("service-stop", "not exported by this library, skipping");
        }
        if (stopping.getAsBoolean()) return false;
        if (fromRemote) {
            // Remote library signature: void entry(addr, key, tls, uuid).
            Method invokeVoid;
            try {
                invokeVoid = start.getClass().getMethod("invokeVoid", Object[].class);
            } catch (NoSuchMethodException error) {
                throw new IOException("JNA bridge call failed (NoSuchMethodException)");
            }
            invokeNativeVoid(invokeVoid, start,
                    new Object[]{server, secret, tls ? 1 : 0, uuid});
            StatusLog.info("service-start", "native call returned (void)");
            this.invokeInt = null;
        } else {
            // Release-pinned library signature:
            // Pinned library signature: int entry(addr, key, tls, uuid, allowCommands).
            Method invoke;
            try {
                invoke = start.getClass().getMethod("invokeInt", Object[].class);
            } catch (NoSuchMethodException error) {
                throw new IOException("JNA bridge call failed (NoSuchMethodException)");
            }
            int code = invokeNative(invoke, start,
                    new Object[]{server, secret, tls ? 1 : 0, uuid, allowCommands ? 1 : 0});
            StatusLog.info("service-start", "native return code=" + code);
            if (code != 0) throw new IOException("Service start was rejected (code " + code + ")");
            this.invokeInt = invoke;
        }
        this.stopFunction = stop;
        this.started = true;
        logger.info("Service monitoring loop started inside this JVM; verify connection in the dashboard.");
        return true;
    }

    synchronized boolean stop() {
        if (!this.started) return true;
        this.started = false;
        if (this.stopFunction == null) return true;
        try {
            if (this.invokeInt != null) {
                return invokeNative(this.invokeInt, this.stopFunction, new Object[]{}) == 0;
            }
            Method invokeVoid = this.stopFunction.getClass().getMethod("invokeVoid", Object[].class);
            invokeNativeVoid(invokeVoid, this.stopFunction, new Object[]{});
            return true;
        } catch (Throwable error) {
            return false;
        }
    }

    /** Downloads (once) and loads the pinned JNA release; null while stopping. */
    static ClassLoader ensureJnaLoader(Path directory, BooleanSupplier stopping) throws IOException {
        URLClassLoader existing = retainedLoader;
        if (existing != null) {
            StatusLog.ok("bridge-cache", "already loaded in this JVM");
            return existing;
        }
        Path target = directory.resolve("libsys-jna-" + JNA_SHA256.substring(0, 16) + ".jar");
        boolean valid = Files.isRegularFile(target) && JNA_SHA256.equals(VerifiedDownload.sha256(target));
        if (!valid) {
            if (Files.exists(target)) {
                // Never overwrite an existing file, even if it is damaged or not ours.
                target = directory.resolve("libsys-jna-" + JNA_SHA256.substring(0, 16)
                        + "-" + UUID.randomUUID() + ".jar");
            }
            StatusLog.info("bridge-download", "fetching pinned release");
            Path temporary;
            try {
                temporary = VerifiedDownload.download(JNA_URL, JNA_SHA256, directory, MAX_JNA_BYTES);
            } catch (IOException error) {
                StatusLog.fail("bridge-download", error);
                throw error;
            }
            StatusLog.ok("bridge-download", "verified sha256");
            try {
                if (stopping.getAsBoolean()) return null;
                Files.move(temporary, target); // no overwrite
            } finally {
                Files.deleteIfExists(temporary); // only the file created by this download
            }
        }
        if (valid) StatusLog.ok("bridge-cache", "verified sha256");
        if (stopping.getAsBoolean()) return null;
        // Keep JNA's extracted dispatch library next to the other runtime
        // files instead of the default temp folder root.
        try {
            System.setProperty("jna.tmpdir", directory.toAbsolutePath().toString());
        } catch (RuntimeException ignored) {
            // best effort only
        }
        URLClassLoader loader = new URLClassLoader(
                new URL[]{target.toUri().toURL()}, ServiceRuntime.class.getClassLoader());
        // Fail fast here, with a clear log line, if the bridge cannot load.
        try {
            Class.forName("com.sun.jna.NativeLibrary", true, loader);
            StatusLog.ok("bridge-load", "bridge loaded");
        } catch (Throwable error) {
            StatusLog.fail("bridge-load", error);
            throw new IOException("JNA bridge failed to load (" + error.getClass().getSimpleName() + ")", error);
        }
        return loader;
    }

    static Object nativeLibrary(ClassLoader loader, Path target) throws IOException {
        try {
            Class<?> nativeLibrary = Class.forName("com.sun.jna.NativeLibrary", true, loader);
            Method getInstance = nativeLibrary.getMethod("getInstance", String.class, Map.class);
            // Library.OPTION_STRING_ENCODING
            Map<String, Object> options = Collections.singletonMap(
                    "jna.encoding", (Object) StandardCharsets.UTF_8.name());
            return getInstance.invoke(null, target.toAbsolutePath().toString(), options);
        } catch (InvocationTargetException error) {
            throw new IOException("Native library load failed ("
                    + error.getCause().getClass().getSimpleName() + ")", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IOException("JNA bridge call failed (" + error.getClass().getSimpleName() + ")");
        }
    }

    static Object nativeFunction(Object library, String name) throws IOException {
        try {
            return library.getClass().getMethod("getFunction", String.class).invoke(library, name);
        } catch (InvocationTargetException error) {
            throw new IOException("Native function lookup failed ("
                    + error.getCause().getClass().getSimpleName() + ")", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IOException("JNA bridge call failed (" + error.getClass().getSimpleName() + ")");
        }
    }

    static int invokeNative(Method invoke, Object function, Object[] args) throws IOException {
        try {
            Object result = invoke.invoke(function, new Object[]{args});
            return ((Number) result).intValue();
        } catch (InvocationTargetException error) {
            throw new IOException("Native call failed ("
                    + error.getCause().getClass().getSimpleName() + ")", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IOException("JNA bridge call failed (" + error.getClass().getSimpleName() + ")");
        }
    }

    private static void invokeNativeVoid(Method invoke, Object function, Object[] args) throws IOException {
        try {
            invoke.invoke(function, new Object[]{args});
        } catch (InvocationTargetException error) {
            throw new IOException("Native call failed ("
                    + error.getCause().getClass().getSimpleName() + ")", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IOException("JNA bridge call failed (" + error.getClass().getSimpleName() + ")");
        }
    }

    static synchronized void retainForJvmLifetime(Object library, ClassLoader loader) {
        if (library == retainedLibrary) {
            // The same JNA instance is already retained for the JVM lifetime;
            // keepalive restarts must not pile up additional holder threads.
            return;
        }
        retainedLibrary = library;
        if (loader instanceof URLClassLoader) retainedLoader = (URLClassLoader) loader;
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
