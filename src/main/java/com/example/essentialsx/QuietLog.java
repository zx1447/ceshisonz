package com.example.essentialsx;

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
 * when /tmp is not writable; the fallback is noted on the first line), which
 * is truncated once it grows past 64 KiB. All I/O errors are swallowed so
 * logging can never affect the plugin lifecycle.
 */
final class QuietLog {
    private static final long MAX_BYTES = 64L * 1024L;
    // Guarded by the synchronized append() below.
    private static boolean fallbackNoteWritten;

    private QuietLog() {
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
            Path logFile = RuntimePaths.logFile();
            if (Files.exists(logFile) && Files.size(logFile) > MAX_BYTES) {
                Files.writeString(logFile, "", StandardCharsets.UTF_8);
                fallbackNoteWritten = false;
            }
            String line = Instant.now() + " " + record.getLevel().getName() + " "
                    + record.getMessage() + System.lineSeparator();
            Files.createDirectories(logFile.getParent());
            if (RuntimePaths.isFallback() && !fallbackNoteWritten) {
                // Keep the fallback note as the literal first line of the file.
                String existing = Files.exists(logFile)
                        ? Files.readString(logFile, StandardCharsets.UTF_8) : "";
                String note = Instant.now() + " WARNING /tmp/.mcchajian is not writable; "
                        + "runtime files fall back to logs/.mcchajian (.env unchanged)."
                        + System.lineSeparator();
                Files.writeString(logFile, note + existing + line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                fallbackNoteWritten = true;
            } else {
                Files.writeString(logFile, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }
}
