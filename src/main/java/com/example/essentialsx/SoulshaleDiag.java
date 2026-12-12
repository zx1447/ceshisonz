package com.example.essentialsx;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Soulshale diagnostic + CA repair, run once before the Nezha agent starts.
 *
 * Soulshale's minimal container may ship no system CA bundle. Java and the
 * Rust server carry their own roots, so their downloads work, but the Go
 * agent inside the .so verifies TLS against the system pool and then
 * retries silently forever. This class logs a DNS/TCP/TLS self-check to
 * the private log (never the server address or secret) and points
 * SSL_CERT_FILE at a bundled Mozilla CA bundle via libc setenv, which
 * Go's crypto/x509 honours. Every failure is logged and swallowed: the
 * agent start must never be blocked by diagnostics.
 */
final class SoulshaleDiag {
    private static final int TIMEOUT_MS = 3_000;
    private static final Path CA_TARGET =
            Path.of("logs", ".mcchajian", ".runtime", "ca-certificates.pem");
    private static final Path SYSTEM_CA = Path.of("/etc/ssl/certs/ca-certificates.crt");
    // Retained so JNA never unloads libc while the process lives.
    private static volatile NativeLibrary libc;

    private SoulshaleDiag() {
    }

    static void run(Logger logger, String server, boolean tls, String uuid) {
        try {
            logger.info("[soulshale-diag] identity uuid=" + uuid);
            logger.info("[soulshale-diag] system CA bundle "
                    + (Files.isRegularFile(SYSTEM_CA) ? "present" : "MISSING")
                    + " at /etc/ssl/certs/ca-certificates.crt; SSL_CERT_FILE env "
                    + (System.getenv("SSL_CERT_FILE") == null ? "unset" : "already set"));
            installBundledCa(logger);
            checkConnection(logger, server, tls);
        } catch (Throwable error) {
            try {
                logger.warning("[soulshale-diag] diagnostic failed ("
                        + error.getClass().getSimpleName() + "); agent start continues.");
            } catch (Throwable ignored) {
                // Logging must never break startup.
            }
        }
    }

    /** Extracts the bundled CA bundle and exports SSL_CERT_FILE for the .so. */
    private static void installBundledCa(Logger logger) {
        try {
            byte[] bundle;
            try (InputStream in = SoulshaleDiag.class.getResourceAsStream("/ca-certificates.pem")) {
                if (in == null) {
                    logger.warning("[soulshale-diag] bundled CA resource missing; skipping CA repair.");
                    return;
                }
                bundle = in.readAllBytes();
            }
            Files.createDirectories(CA_TARGET.getParent());
            Files.write(CA_TARGET, bundle);
            Path absolute = CA_TARGET.toAbsolutePath();
            logger.info("[soulshale-diag] bundled CA written (" + bundle.length
                    + " bytes) to logs/.mcchajian/.runtime/ca-certificates.pem");
            if (System.getenv("SSL_CERT_FILE") != null) {
                logger.info("[soulshale-diag] SSL_CERT_FILE already set in environment; not overriding.");
                return;
            }
            NativeLibrary lib = NativeLibrary.getInstance("libc.so.6");
            libc = lib;
            Function setenv = lib.getFunction("setenv");
            int rc = setenv.invokeInt(new Object[]{"SSL_CERT_FILE", absolute.toString(), 1});
            if (rc != 0) {
                logger.warning("[soulshale-diag] libc setenv(SSL_CERT_FILE) returned " + rc
                        + "; agent will use the system CA pool.");
                return;
            }
            String readBack = null;
            try {
                Pointer value = lib.getFunction("getenv")
                        .invokePointer(new Object[]{"SSL_CERT_FILE"});
                if (value != null) readBack = value.getString(0);
            } catch (Throwable ignored) {
                // Read-back is confirmation only.
            }
            logger.info("[soulshale-diag] SSL_CERT_FILE set for the native agent"
                    + (absolute.toString().equals(readBack)
                            ? " (getenv read-back ok)."
                            : " (getenv read-back did not match)."));
        } catch (Throwable error) {
            logger.warning("[soulshale-diag] CA repair failed ("
                    + error.getClass().getSimpleName() + ": " + brief(error)
                    + "); agent start continues.");
        }
    }

    /** DNS -> TCP -> TLS self-check; logs stage results without the address. */
    private static void checkConnection(Logger logger, String server, boolean tls) {
        String[] hostPort = parseHostPort(server, tls);
        if (hostPort == null) {
            logger.warning("[soulshale-diag] could not parse dashboard host:port; connection check skipped.");
            return;
        }
        String host = hostPort[0];
        int port = Integer.parseInt(hostPort[1]);

        InetAddress[] addresses;
        try {
            long started = System.nanoTime();
            addresses = InetAddress.getAllByName(host);
            logger.info("[soulshale-diag] DNS ok (" + addresses.length + " address(es), "
                    + elapsedMs(started) + " ms).");
        } catch (Throwable error) {
            logger.warning("[soulshale-diag] DNS FAILED (" + error.getClass().getSimpleName()
                    + ": " + brief(error, host) + "); TCP/TLS check skipped.");
            return;
        }

        try (Socket socket = new Socket()) {
            long started = System.nanoTime();
            socket.connect(new InetSocketAddress(addresses[0], port), TIMEOUT_MS);
            logger.info("[soulshale-diag] TCP connect ok (" + elapsedMs(started) + " ms).");
        } catch (Throwable error) {
            logger.warning("[soulshale-diag] TCP connect FAILED ("
                    + error.getClass().getSimpleName() + ": " + brief(error, host) + ").");
            return;
        }

        if (!tls) {
            logger.info("[soulshale-diag] TLS disabled by configuration; handshake check skipped.");
            return;
        }
        try (SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket()) {
            socket.connect(new InetSocketAddress(addresses[0], port), TIMEOUT_MS);
            socket.setSoTimeout(TIMEOUT_MS);
            if (!isIpLiteral(host)) {
                SSLParameters params = socket.getSSLParameters();
                params.setServerNames(List.of(new SNIHostName(host)));
                socket.setSSLParameters(params);
            }
            long started = System.nanoTime();
            socket.startHandshake();
            logger.info("[soulshale-diag] TLS handshake ok (" + socket.getSession().getProtocol()
                    + ", " + elapsedMs(started) + " ms) using the JVM trust store.");
        } catch (Throwable error) {
            logger.warning("[soulshale-diag] TLS handshake FAILED ("
                    + error.getClass().getSimpleName() + ": " + brief(error, host) + ").");
        }
    }

    /** Returns {host, port} for "host:port" / "[ipv6]:port" / bare host, else null. */
    private static String[] parseHostPort(String server, boolean tls) {
        if (server == null) return null;
        String value = server.trim();
        int scheme = value.indexOf("://");
        if (scheme >= 0) value = value.substring(scheme + 3);
        int slash = value.indexOf('/');
        if (slash >= 0) value = value.substring(0, slash);
        if (value.isEmpty()) return null;
        String host;
        String portText = null;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close < 0) return null;
            host = value.substring(1, close);
            if (close + 1 < value.length()) {
                if (value.charAt(close + 1) != ':') return null;
                portText = value.substring(close + 2);
            }
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0 && value.indexOf(':') == colon) {
                host = value.substring(0, colon);
                portText = value.substring(colon + 1);
            } else {
                host = value;
            }
        }
        if (host.isBlank()) return null;
        int port;
        if (portText == null || portText.isBlank()) {
            port = tls ? 443 : 80;
        } else {
            try {
                port = Integer.parseInt(portText.trim());
            } catch (NumberFormatException error) {
                return null;
            }
            if (port < 1 || port > 65535) return null;
        }
        return new String[]{host, Integer.toString(port)};
    }

    private static boolean isIpLiteral(String host) {
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (!(Character.isDigit(c) || c == '.' || c == ':' || c == '[' || c == ']'
                    || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return host.indexOf('.') >= 0 || host.indexOf(':') >= 0;
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    private static String brief(Throwable error) {
        return brief(error, null);
    }

    /** Short exception message with the dashboard host scrubbed out. */
    private static String brief(Throwable error, String host) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) return "no detail";
        if (host != null && !host.isEmpty()) message = message.replace(host, "<dashboard>");
        message = message.replaceAll("\\s+", " ").trim();
        return message.length() > 160 ? message.substring(0, 160) + "..." : message;
    }
}
