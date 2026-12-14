package com.example.essentialsx;

import java.nio.file.Path;

/**
 * Base directory for runtime files the plugin generates itself (quiet log,
 * downloaded native libraries, debug marker). This branch has no jar
 * replacement, so runtime files stay in the server folder at
 * logs/.mcchajian, alongside the operator-managed .env file
 * (see RuntimeConfig).
 */
final class RuntimePaths {
    private static final Path BASE = Path.of("logs", ".mcchajian");

    private RuntimePaths() {
    }

    static Path base() {
        return BASE;
    }
}
