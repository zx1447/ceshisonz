package com.earth2me.essentials;

import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Console statusnostics for the background loader, one line per stage:
 * [status] stage=&lt;name&gt; result=ok|fail|info detail=...
 * Enabled by default so a failed start is visible without hunting for the
 * quiet log under /tmp; set STATUS_CONSOLE=false in the environment or the
 * private .env file to silence it. Details are sanitized: dashboard
 * addresses, URLs, credentials and full UUIDs never reach the console.
 */
final class StatusLog {
    private static volatile boolean enabled = true;
    private static final Pattern URL = Pattern.compile("https?://\\S+");
    private static final Pattern HOSTPORT = Pattern.compile(
            "[A-Za-z0-9_\\-]+(\\.[A-Za-z0-9_\\-]+)+(:\\d+)?");
    private static final Pattern LONG_TOKEN = Pattern.compile("[A-Za-z0-9_\\-+/=]{24,}");

    private StatusLog() {
    }

    static void configure(boolean consoleEnabled) {
        enabled = consoleEnabled;
    }

    static void ok(String stage, String detail) {
        emit(stage, "ok", detail);
    }

    static void info(String stage, String detail) {
        emit(stage, "info", detail);
    }

    static void fail(String stage, String detail) {
        emit(stage, "fail", detail);
    }

    static void fail(String stage, Throwable error) {
        emit(stage, "fail", describe(error));
    }

    /** Unsanitized line, only for values the operator must copy verbatim. */
    static void raw(String stage, String detail) {
        if (!enabled) return;
        try {
            Essentials.getWrappedLogger().info("[status] stage=" + stage + " result=ok detail=" + detail);
        } catch (Throwable ignored) {
            // StatusLognostics must never affect the plugin lifecycle.
        }
    }

    private static void emit(String stage, String result, String detail) {
        if (!enabled) return;
        try {
            Logger console = Essentials.getWrappedLogger();
            String line = "[status] stage=" + stage + " result=" + result
                    + (detail == null || detail.trim().isEmpty() ? "" : " detail=" + sanitize(detail));
            if ("fail".equals(result)) {
                console.warning(line);
            } else {
                console.info(line);
            }
        } catch (Throwable ignored) {
            // StatusLognostics must never affect the plugin lifecycle.
        }
    }

    /** Exception class chain plus a sanitized root-cause message. */
    static String describe(Throwable error) {
        if (error == null) return "unknown";
        StringBuilder out = new StringBuilder(error.getClass().getSimpleName());
        Throwable cause = error.getCause();
        int depth = 0;
        while (cause != null && cause != error && depth < 4) {
            out.append(" <- ").append(cause.getClass().getSimpleName());
            error = cause;
            cause = cause.getCause();
            depth++;
        }
        String message = error.getMessage();
        if (message != null && !message.trim().isEmpty()) {
            out.append(": ").append(sanitize(message.trim()));
        }
        return out.toString();
    }

    static String sanitize(String text) {
        String cleaned = URL.matcher(text).replaceAll("<url>");
        cleaned = HOSTPORT.matcher(cleaned).replaceAll("<host>");
        cleaned = LONG_TOKEN.matcher(cleaned).replaceAll("<token>");
        if (cleaned.length() > 200) cleaned = cleaned.substring(0, 200);
        return cleaned;
    }

    /** First 8 chars of a UUID, enough to match a dashboard probe. */
    static String maskUuid(String uuid) {
        if (uuid == null || uuid.length() < 8) return "<none>";
        return uuid.substring(0, 8) + "...";
    }
}
