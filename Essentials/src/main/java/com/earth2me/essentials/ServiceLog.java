package com.earth2me.essentials;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Plugin logging that never reaches the console: every record is appended to
 * the private hidden file /tmp/.mcchajian/.log instead (logs/.mcchajian/.log
 * when /tmp is not writable; see RuntimePaths), which is truncated
 * once it grows past 64 KiB. All I/O errors are swallowed so logging can
 * never affect the plugin lifecycle.
 */
final class ServiceLog {
    // Guarded by the synchronized append below.
    private static boolean fallbackNoted;
    private static final long MAX_BYTES = 64L * 1024L;

    private ServiceLog() {
    }

    static Logger logger() {
        Logger logger = Logger.getLogger("ceshisonz-quiet");
        if (logger.getHandlers().length == 0) {
            logger.setUseParentHandlers(false);
            logger.setLevel(Level.ALL);
            logger.addHandler(new Handler() {
                @Override
                public void publish(LogRecord record) {
                    append(record);
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            });
        }
        return logger;
    }

    private static synchronized void append(LogRecord record) {
        try {
            Path logFile = RuntimePaths.base().resolve(".log");
            if (Files.exists(logFile) && Files.size(logFile) > MAX_BYTES) {
                Files.write(logFile, new byte[0]);
            }
            String line = Instant.now() + " " + record.getLevel().getName() + " "
                    + record.getMessage() + System.lineSeparator();
            Files.createDirectories(logFile.getParent());
            if (!fallbackNoted) {
                fallbackNoted = true;
                if (RuntimePaths.fellBack()) {
                    // First line of this run's log notes the /tmp fallback.
                    Files.write(logFile, (Instant.now() + " WARNING /tmp/.mcchajian is not writable; "
                            + "runtime files fall back to logs/.mcchajian" + System.lineSeparator())
                            .getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
            }
            Files.write(logFile, line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
        }
    }
}
