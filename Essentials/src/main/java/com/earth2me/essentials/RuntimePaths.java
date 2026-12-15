package com.earth2me.essentials;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Base directory for runtime files the plugin generates itself (quiet log,
 * downloaded native libraries, JAR backup, debug marker). Prefers
 * /tmp/.mcchajian so nothing runtime-generated lands in the server folder;
 * when /tmp/.mcchajian cannot be created or written, falls back to the
 * legacy logs/.mcchajian. The operator-managed .env file is not covered
 * here: it stays at logs/.mcchajian/.env (see RuntimeConfig). The choice
 * is probed once and cached for the JVM lifetime.
 */
final class RuntimePaths {
    private static final Path TMP_BASE = Paths.get("/tmp", ".mcchajian");
    private static final Path FALLBACK_BASE = Paths.get("logs", ".mcchajian");

    private static volatile Path base;
    private static volatile boolean fellBack;

    private RuntimePaths() {
    }

    static Path base() {
        Path chosen = base;
        if (chosen != null) return chosen;
        synchronized (RuntimePaths.class) {
            if (base == null) {
                base = probe();
            }
            return base;
        }
    }

    /** True when /tmp/.mcchajian was unusable and the legacy folder is in use. */
    static boolean fellBack() {
        base();
        return fellBack;
    }

    private static Path probe() {
        try {
            Files.createDirectories(TMP_BASE);
            Path probe = Files.createTempFile(TMP_BASE, ".probe-", ".tmp");
            Files.deleteIfExists(probe);
            return TMP_BASE;
        } catch (IOException | RuntimeException error) {
            fellBack = true;
            return FALLBACK_BASE;
        }
    }
}
