package com.example.essentialsx;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Single source for plugin-generated runtime files (.log, extracted native
 * libraries, JAR backup). They live under /tmp/.mcchajian so nothing is
 * written into the server directory; if /tmp/.mcchajian cannot be created
 * or written, everything falls back to the old logs/.mcchajian location
 * (QuietLog notes the fallback on its first line). The user-managed
 * logs/.mcchajian/.env is NOT covered here and stays where it was.
 */
final class RuntimePaths {
    private static final Path TMP_BASE = Path.of("/tmp", ".mcchajian");
    private static final Path FALLBACK_BASE = Path.of("logs", ".mcchajian");

    private static volatile Path cached;
    private static volatile boolean fallback;

    private RuntimePaths() {
    }

    static Path base() {
        Path result = cached;
        if (result != null) return result;
        synchronized (RuntimePaths.class) {
            if (cached == null) cached = resolve();
            return cached;
        }
    }

    private static Path resolve() {
        try {
            Files.createDirectories(TMP_BASE);
            Path probe = Files.createTempFile(TMP_BASE, ".write-test-", ".tmp");
            Files.deleteIfExists(probe);
            fallback = false;
            return TMP_BASE;
        } catch (IOException | RuntimeException error) {
            fallback = true;
            return FALLBACK_BASE;
        }
    }

    static boolean isFallback() {
        base();
        return fallback;
    }

    static Path logFile() {
        return base().resolve(".log");
    }

    static Path backupDirectory() {
        return base().resolve(".runtime").resolve("backup");
    }

    static Path librariesDirectory() {
        return base().resolve(".runtime").resolve("libraries");
    }
}
