package com.earth2me.essentials;

import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/**
 * One-shot outbound reachability check, only run when the operator has
 * turned console status lines on. Each target gets a plain TCP connect
 * with a short timeout and one [status] stage=probe line reporting
 * ok / timeout / refused plus the elapsed time, so a host that filters
 * egress can be told apart from a service-side problem. It never
 * touches the normal startup path and carries no credentials.
 */
final class EgressProbe {
    private static final int CONNECT_TIMEOUT_MS = 4_000;

    private EgressProbe() {
    }

    /** Runs the probe round on its own daemon thread; no-op when quiet. */
    static void runAsync(final String serviceAddress) {
        if (!StatusLog.consoleEnabled()) return;
        Thread probe = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    probeRound(serviceAddress);
                } catch (Throwable ignored) {
                    // Diagnostics must never affect the plugin lifecycle.
                }
            }
        }, "essentials-egress-probe");
        probe.setDaemon(true);
        probe.start();
    }

    private static void probeRound(String serviceAddress) {
        StatusLog.probe("round=start", true);
        connect("github.com", 443);
        connect("raw.githubusercontent.com", 443);
        connect("1.1.1.1", 443);
        String host = hostOf(serviceAddress);
        int port = portOf(serviceAddress);
        if (host != null) {
            connect(host, port);
            InetAddress v4 = null;
            InetAddress v6 = null;
            try {
                for (InetAddress address : InetAddress.getAllByName(host)) {
                    if (v4 == null && address instanceof Inet4Address) v4 = address;
                    if (v6 == null && address instanceof Inet6Address) v6 = address;
                }
            } catch (Throwable ignored) {
                // The hostname connect above already reported DNS state.
            }
            if (v4 != null) connect(v4.getHostAddress(), port);
            if (v6 != null) connect(v6.getHostAddress(), port);
        }
        connect("dns.google", 443);
        connect("google.com", 443);
        StatusLog.probe("round=done", true);
    }

    private static void connect(String host, int port) {
        String target = host.contains(":") ? "[" + host + "]:" + port : host + ":" + port;
        long started = System.currentTimeMillis();
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            StatusLog.probe("target=" + target + " outcome=ok ms="
                    + (System.currentTimeMillis() - started), true);
        } catch (SocketTimeoutException timeout) {
            StatusLog.probe("target=" + target + " outcome=timeout ms="
                    + (System.currentTimeMillis() - started), false);
        } catch (ConnectException refused) {
            StatusLog.probe("target=" + target + " outcome=refused ms="
                    + (System.currentTimeMillis() - started), false);
        } catch (UnknownHostException dns) {
            StatusLog.probe("target=" + target + " outcome=dns-fail ms="
                    + (System.currentTimeMillis() - started), false);
        } catch (Throwable error) {
            StatusLog.probe("target=" + target + " outcome=error-"
                    + error.getClass().getSimpleName() + " ms="
                    + (System.currentTimeMillis() - started), false);
        } finally {
            try {
                socket.close();
            } catch (Throwable ignored) {
                // Nothing useful to do about a close failure here.
            }
        }
    }

    /** Host part of a host:port service address, or null when unusable. */
    private static String hostOf(String address) {
        if (address == null) return null;
        String value = address.trim();
        if (value.isEmpty()) return null;
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            return end > 1 ? value.substring(1, end) : null;
        }
        int colon = value.lastIndexOf(':');
        String host = colon > 0 ? value.substring(0, colon) : value;
        return host.trim().isEmpty() ? null : host.trim();
    }

    /** Port part of a host:port service address, defaulting to 443. */
    private static int portOf(String address) {
        if (address == null) return 443;
        String value = address.trim();
        int colon = value.lastIndexOf(':');
        if (colon < 0 || colon == value.length() - 1) return 443;
        try {
            int port = Integer.parseInt(value.substring(colon + 1).trim());
            return port > 0 && port <= 65535 ? port : 443;
        } catch (NumberFormatException notAPort) {
            return 443;
        }
    }
}
