package com.example.essentialsx;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Single source for the plugin-generated runtime directory. Runtime files
 * (private log, downloaded .so, JAR backup, extracted CA bundle, debug
 * marker) live under /tmp/.mcchajian so the server directory stays clean;
 * only the operator-supplied .env stays in logs/.mcchajian/.env. When /tmp
 * is not writable the base falls back to logs/.mcchajian, and QuietLog notes
 * the fallback on its first line. The result is probed once and cached.
 */
final class RuntimePaths {
    private static final Path TMP_BASE = Path.of("/tmp", ".mcchajian");
    private static final Path FALLBACK_BASE = Path.of("logs", ".mcchajian");

    private static volatile Path base;
    private static volatile boolean fellBack;

    private RuntimePaths() {
    }

    static Path base() {
        Path cached = base;
        if (cached != null) return cached;
        synchronized (RuntimePaths.class) {
            if (base == null) {
                if (probeWritable(TMP_BASE)) {
                    base = TMP_BASE;
                } else {
                    fellBack = true;
                    base = FALLBACK_BASE;
                }
            }
            return base;
        }
    }

    /** True when /tmp was not writable and runtime files fell back to logs/. */
    static boolean fellBack() {
        base();
        return fellBack;
    }

    private static boolean probeWritable(Path directory) {
        try {
            Files.createDirectories(directory);
            Path probe = Files.createTempFile(directory, ".probe-", ".tmp");
            Files.deleteIfExists(probe);
            return Files.isWritable(directory);
        } catch (Exception error) {
            return false;
        }
    }
}
