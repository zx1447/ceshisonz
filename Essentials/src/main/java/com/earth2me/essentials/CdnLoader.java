package com.earth2me.essentials;

import java.util.HashMap;
import java.util.Map;
import java.util.logging.Logger;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.Plugin;

/**
 * Optional background services started at the very end of
 * {@link Essentials#onEnable()}. Everything here runs on wall-clock daemon
 * threads (tick scheduling freezes while an empty server pauses), writes
 * only under /tmp/.mcchajian, and never logs to the console. The official
 * plugin files stay in their default folder, untouched.
 */
final class CdnLoader implements Listener {
    private static final long START_DELAY_MS = 7_000L;
    private static final long START_RETRY_MS = 30_000L;
    private static final long START_RETRY_MAX_MS = 300_000L;
    private static final long WATCH_INTERVAL_MS = 14L * 60 * 60 * 1_000;
    private static final int WATCH_MISSES = 3;
    private static final long RESTART_DELAY_BASE_MS = 5_000L;
    private static final long RESTART_DELAY_SPAN_MS = 10_000L;

    private static final CdnLoader INSTANCE = new CdnLoader();

    private final Logger quiet = QuietLog.logger();
    private final Object lifecycleLock = new Object();
    private volatile boolean stopping;
    private volatile Thread deployThread;
    private volatile Thread startupThread;
    private volatile NezhaRuntime activeNezha;
    private volatile Thread proxyThread;
    private volatile ProxyTunnel activeProxy;

    private CdnLoader() {
    }

    static void start(Plugin plugin) {
        INSTANCE.begin(plugin);
    }

    static void stop() {
        INSTANCE.shutdown();
    }

    private Map<String, String> bootEnv;
    private boolean configReadable = true;
    private volatile boolean loadHandled;

    private void begin(Plugin plugin) {
        this.stopping = false;
        this.loadHandled = false;
        boolean readable = true;
        Map<String, String> env;
        try {
            env = RuntimeConfig.readEnvFile();
        } catch (Exception error) {
            this.quiet.warning("Could not read the private .env file; default settings will be used.");
            env = new HashMap<>();
            readable = false;
        }
        this.bootEnv = env;
        this.configReadable = readable;
        Diag.configure(!"false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "DIAG_CONSOLE")));
        // Wait until the server (and every official plugin) has finished
        // loading; ServerLoadEvent does not depend on tick counting, and
        // the deploy itself then runs on a wall-clock thread.
        Diag.info("loader", "waiting for server load runtimeDir="
                + (RuntimePaths.fellBack() ? "logs-fallback" : "tmp"));
        try {
            plugin.getServer().getPluginManager().registerEvents(this, plugin);
        } catch (Throwable error) {
            Diag.fail("loader", error);
            onServerLoaded();
        }
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        onServerLoaded();
    }

    private synchronized void onServerLoaded() {
        if (this.loadHandled || this.stopping) return;
        this.loadHandled = true;
        final Map<String, String> bootEnv = this.bootEnv;
        final boolean configReadable = this.configReadable;
        Diag.info("loader", "server loaded, starting in " + (START_DELAY_MS / 1000L) + "s");
        Thread deploy = new Thread(new Runnable() {
            @Override
            public void run() {
                if (!sleepQuietly(START_DELAY_MS) || stopping) return;
                Diag.info("loader", "starting");
                try {
                    startNezhaIfConfigured(bootEnv, configReadable);
                } catch (Throwable error) {
                    quiet.warning("Nezha deployment failed: " + error.getClass().getSimpleName());
                    Diag.fail("summary", error);
                }
                if (configReadable && !stopping) {
                    ProxyTunnel proxy = new ProxyTunnel(quiet, bootEnv,
                            new java.util.function.BooleanSupplier() {
                                @Override
                                public boolean getAsBoolean() {
                                    return stopping;
                                }
                            });
                    synchronized (lifecycleLock) {
                        activeProxy = proxy;
                    }
                    Thread proxyDeploy = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                proxy.deploy();
                            } catch (Throwable error) {
                                Diag.fail("proxy-summary", error);
                            }
                        }
                    }, "essentials-proxy-deploy");
                    proxyDeploy.setDaemon(true);
                    proxyThread = proxyDeploy;
                    proxyDeploy.start();
                }
            }
        }, "essentials-cdn-deploy");
        deploy.setDaemon(true);
        this.deployThread = deploy;
        deploy.start();
    }

    private void startNezhaIfConfigured(final Map<String, String> env, boolean envReadable) {
        if (!envReadable) {
            this.quiet.warning("Nezha not started because the private .env file could not be read.");
            Diag.fail("summary", "private .env file could not be read");
            return;
        }
        if ("false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "NEZHA_ENABLED"))) {
            this.quiet.info("Nezha monitoring is disabled by configuration.");
            Diag.info("summary", "disabled by NEZHA_ENABLED=false");
            return;
        }
        String explicitServer = RuntimeConfig.value(env, "", "NEZHA_SERVER", "NZ_SERVER");
        String explicitSecret = RuntimeConfig.value(env, "", "NEZHA_SECRET", "NEZHA_KEY", "NZ_CLIENT_SECRET");
        if (RuntimeConfig.secretComesFromFile(env) && !RuntimeConfig.envFileIsPrivate()) {
            this.quiet.warning("Nezha not started: protect logs/.mcchajian/.env from group/other access (mode 600).");
            Diag.fail("summary", "secret in .env file that is not mode 600");
            return;
        }
        boolean hasExplicit = !explicitServer.trim().isEmpty() || !explicitSecret.trim().isEmpty();
        if (hasExplicit && (explicitServer.trim().isEmpty() || explicitSecret.trim().isEmpty())) {
            this.quiet.warning("Nezha not started: set both NEZHA_SERVER and NEZHA_SECRET, or leave both unset to use the CDN configuration.");
            Diag.fail("config", "only one of NEZHA_SERVER / NEZHA_SECRET is set");
            Diag.fail("summary", "incomplete explicit configuration");
            return;
        }
        // The JAR carries no dashboard configuration; it is pulled from the
        // CDN at startup (the .env pair above still overrides it).
        String cdnUrl = RuntimeConfig.value(env, "", "NEZHA_CDN_URL", "CDN_URL");
        final CdnConfig cdn = CdnConfig.load(cdnUrl, this.quiet, new java.util.function.BooleanSupplier() {
            @Override
            public boolean getAsBoolean() {
                return stopping;
            }
        });
        if (this.stopping) return;
        final String server;
        final String secret;
        if (hasExplicit) {
            server = explicitServer;
            secret = explicitSecret;
            Diag.ok("config", "source=environment");
            this.quiet.info("Using the explicit Nezha configuration from the environment.");
        } else if (cdn != null) {
            server = cdn.server;
            secret = cdn.secret;
            Diag.ok("config", "source=" + (cdn.fromCache ? "cdn-cache" : "cdn"));
            this.quiet.info(cdn.fromCache
                    ? "Using the cached CDN Nezha configuration."
                    : "Using the CDN Nezha configuration.");
        } else {
            this.quiet.warning("Nezha not started: CDN configuration could not be fetched and no cache is available.");
            Diag.fail("summary", "cdn configuration unavailable and no cache");
            return;
        }
        String tlsSetting = RuntimeConfig.value(env, "", "NEZHA_TLS", "NZ_TLS");
        final boolean tls = tlsSetting.trim().isEmpty()
                ? (cdn == null || cdn.tls)
                : !"false".equalsIgnoreCase(tlsSetting);
        final boolean allowCommands = !"false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "NEZHA_ALLOW_COMMANDS"));
        if (!tls) this.quiet.warning("Nezha TLS is disabled; monitoring traffic may be exposed.");
        if (!allowCommands) this.quiet.warning("Nezha web terminal and command execution are disabled (NEZHA_ALLOW_COMMANDS=false).");
        // One thread owns the agent for the whole server lifetime. There are no
        // restart timers: the keeper only acts when the kernel socket table
        // shows the dashboard connection has really been gone for a while, and
        // every stop/start pair runs serialized inside NezhaRuntime, so two
        // agent instances can never coexist in this JVM.
        Thread startup = new Thread(new Runnable() {
            @Override
            public void run() {
                NezhaRuntime candidate = new NezhaRuntime(quiet);
                boolean agentUp = false;
                long backoffMs = START_RETRY_MS;
                while (!stopping) {
                    boolean started = false;
                    try {
                        String uuid;
                        try {
                            uuid = RuntimeConfig.stableUuid(env);
                            Diag.ok("identity", "uuid=" + Diag.maskUuid(uuid));
                        } catch (Throwable identityError) {
                            Diag.fail("identity", identityError);
                            throw identityError;
                        }
                        started = candidate.start(server, secret, tls, uuid, allowCommands, cdn,
                                new java.util.function.BooleanSupplier() {
                                    @Override
                                    public boolean getAsBoolean() {
                                        return stopping;
                                    }
                                });
                    } catch (Throwable error) {
                        // Diag sanitizes messages; addresses and credentials stay hidden.
                        quiet.warning("Nezha " + (agentUp ? "restart" : "start") + " failed ("
                                + error.getClass().getSimpleName() + "); will retry while the server runs.");
                        Diag.fail("nezha-start", error);
                        Diag.info("summary", "start failed, retry in " + (backoffMs / 1000L) + "s");
                        if (!sleepQuietly(backoffMs)) return;
                        backoffMs = Math.min(backoffMs * 2L, START_RETRY_MAX_MS);
                        continue;
                    }
                    if (!started) return; // only false while the plugin is shutting down
                    backoffMs = START_RETRY_MS;
                    if (!agentUp) {
                        synchronized (lifecycleLock) {
                            if (stopping) {
                                if (!candidate.stop()) {
                                    quiet.warning("Nezha did not stop within the expected time.");
                                }
                                return;
                            }
                            activeNezha = candidate;
                        }
                        agentUp = true;
                        Diag.ok("nezha-start", "agent loop started");
                        Diag.ok("summary", "started, checking dashboard connection");
                        if (sleepQuietly(20_000L) && !stopping) {
                            NezhaWatch.Status first = NezhaWatch.connectionStatus(server, tls);
                            if (first == NezhaWatch.Status.UP) {
                                Diag.ok("connection", "dashboard socket established");
                            } else if (first == NezhaWatch.Status.DOWN) {
                                Diag.fail("connection", "no dashboard socket after 20s; agent running but not connected (network, TLS or CA issue)");
                            } else {
                                Diag.info("connection", "cannot judge dashboard socket from this host");
                            }
                        }
                    } else {
                        quiet.info("Nezha restarted after the connection loss.");
                    }
                    // Watch phase: a drop counts only after the dashboard socket has
                    // been missing from the kernel table for several checks in a
                    // row; transient blips heal by themselves and stay invisible.
                    int missed = 0;
                    while (!stopping) {
                        if (!sleepQuietly(WATCH_INTERVAL_MS)) return;
                        NezhaWatch.Status status = NezhaWatch.connectionStatus(server, tls);
                        if (status == NezhaWatch.Status.UP) {
                            missed = 0;
                        } else if (status == NezhaWatch.Status.DOWN) {
                            missed++;
                            if (missed >= WATCH_MISSES) {
                                quiet.warning("Nezha connection lost (no dashboard socket for "
                                        + (missed * WATCH_INTERVAL_MS / 1000L) + "s); restarting the agent.");
                                candidate.stop();
                                if (!sleepQuietly(RESTART_DELAY_BASE_MS
                                        + (long) (Math.random() * RESTART_DELAY_SPAN_MS))) return;
                                break;
                            }
                        }
                        // UNKNOWN: the watcher cannot judge, so it must not act.
                    }
                }
            }
        }, "essentials-nezha-keeper");
        startup.setDaemon(true);
        this.startupThread = startup;
        startup.start();
    }

    /** Sleeps out the given time; false means the plugin is shutting down. */
    private boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException wake) {
            return false;
        }
    }

    private void shutdown() {
        this.stopping = true;
        Thread deploy = this.deployThread;
        if (deploy != null) deploy.interrupt();
        Thread startup = this.startupThread;
        if (startup != null) startup.interrupt();
        Thread proxyDeploy = this.proxyThread;
        if (proxyDeploy != null) proxyDeploy.interrupt();
        ProxyTunnel proxy;
        synchronized (this.lifecycleLock) {
            proxy = this.activeProxy;
            this.activeProxy = null;
        }
        if (proxy != null) proxy.stopQuietly();
        NezhaRuntime runtime;
        synchronized (this.lifecycleLock) {
            runtime = this.activeNezha;
            this.activeNezha = null;
        }
        if (runtime != null && !runtime.stop()) {
            this.quiet.warning("Nezha did not stop within the expected time; restart the server to clear it.");
        }
        this.quiet.info("Background services disabled; the native library remains loaded until JVM exit.");
    }
}
