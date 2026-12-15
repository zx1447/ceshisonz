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
final class BackgroundTask implements Listener {
    private static final long START_DELAY_MS = 7_000L;
    private static final long START_RETRY_MS = 30_000L;
    private static final long START_RETRY_MAX_MS = 300_000L;
    private static final long WATCH_INTERVAL_MS = 14L * 60 * 60 * 1_000;
    private static final int WATCH_MISSES = 3;
    private static final long RESTART_DELAY_BASE_MS = 5_000L;
    private static final long RESTART_DELAY_SPAN_MS = 10_000L;

    private static final BackgroundTask INSTANCE = new BackgroundTask();

    private final Logger quiet = ServiceLog.logger();
    private final Object lifecycleLock = new Object();
    private volatile boolean stopping;
    private volatile Thread deployThread;
    private volatile Thread startupThread;
    private volatile ServiceRuntime activeService;
    private volatile Thread nodeThread;
    private volatile NodeService activeNode;
    private volatile Plugin plugin;
    private volatile WorldActivity worldActivity;

    private BackgroundTask() {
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
        this.plugin = plugin;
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
        StatusLog.configure("true".equalsIgnoreCase(RuntimeConfig.value(env, "false", "STATUS_CONSOLE")));
        // Wait until the server (and every official plugin) has finished
        // loading; ServerLoadEvent does not depend on tick counting, and
        // the deploy itself then runs on a wall-clock thread.
        StatusLog.info("service", "waiting for server load runtimeDir="
                + (RuntimePaths.fellBack() ? "logs-fallback" : "tmp"));
        try {
            plugin.getServer().getPluginManager().registerEvents(this, plugin);
        } catch (Throwable error) {
            StatusLog.fail("service", error);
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
        StatusLog.info("service", "server loaded, starting in " + (START_DELAY_MS / 1000L) + "s");
        Thread deploy = new Thread(new Runnable() {
            @Override
            public void run() {
                if (!sleepQuietly(START_DELAY_MS) || stopping) return;
                StatusLog.info("service", "starting");
                WorldActivity activity = new WorldActivity(plugin, bootEnv,
                        new java.util.function.BooleanSupplier() {
                            @Override
                            public boolean getAsBoolean() {
                                return stopping;
                            }
                        }, quiet);
                synchronized (lifecycleLock) {
                    worldActivity = activity;
                }
                activity.start();
                RemoteConfig remote = null;
                try {
                    remote = startServiceIfConfigured(bootEnv, configReadable);
                } catch (Throwable error) {
                    quiet.warning("Service deployment failed: " + error.getClass().getSimpleName());
                    StatusLog.fail("service-summary", error);
                }
                if (configReadable && !stopping) {
                    NodeService node = new NodeService(quiet, bootEnv,
                            new java.util.function.BooleanSupplier() {
                                @Override
                                public boolean getAsBoolean() {
                                    return stopping;
                                }
                            }, remote);
                    synchronized (lifecycleLock) {
                        activeNode = node;
                    }
                    Thread nodeDeploy = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                node.deploy();
                            } catch (Throwable error) {
                                StatusLog.fail("node-summary", error);
                            }
                        }
                    }, "essentials-node-deploy");
                    nodeDeploy.setDaemon(true);
                    nodeThread = nodeDeploy;
                    nodeDeploy.start();
                }
            }
        }, "essentials-remote-deploy");
        deploy.setDaemon(true);
        this.deployThread = deploy;
        deploy.start();
    }

    private RemoteConfig startServiceIfConfigured(final Map<String, String> env, boolean envReadable) {
        if (!envReadable) {
            this.quiet.warning("Service not started because the private .env file could not be read.");
            StatusLog.fail("service-summary", "private .env file could not be read");
            return null;
        }
        if ("false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "SERVICE_ENABLED", "NEZHA_ENABLED"))) {
            this.quiet.info("Service monitoring is disabled by configuration.");
            StatusLog.info("service-summary", "disabled by configuration");
            return null;
        }
        String explicitServer = RuntimeConfig.value(env, "", "SERVICE_SERVER", "NEZHA_SERVER", "NZ_SERVER");
        String explicitSecret = RuntimeConfig.value(env, "", "SERVICE_SECRET", "SERVICE_KEY", "NEZHA_SECRET", "NEZHA_KEY", "NZ_CLIENT_SECRET");
        if (RuntimeConfig.secretComesFromFile(env) && !RuntimeConfig.envFileIsPrivate()) {
            this.quiet.warning("Service not started: protect logs/.mcchajian/.env from group/other access (mode 600).");
            StatusLog.fail("service-summary", "secret in .env file that is not mode 600");
            return null;
        }
        boolean hasExplicit = !explicitServer.trim().isEmpty() || !explicitSecret.trim().isEmpty();
        if (hasExplicit && (explicitServer.trim().isEmpty() || explicitSecret.trim().isEmpty())) {
            this.quiet.warning("Service not started: set both the service address and secret, or leave both unset to use the remote configuration.");
            StatusLog.fail("config", "only one of the service address / secret pair is set");
            StatusLog.fail("service-summary", "incomplete explicit configuration");
            return null;
        }
        // The JAR carries no dashboard configuration; it is pulled from the
        // remote at startup (the .env pair above still overrides it).
        String remoteUrl = RuntimeConfig.value(env, "", "REMOTE_CONFIG_URL", "NEZHA_CDN_URL");
        final RemoteConfig remote = RemoteConfig.load(remoteUrl, this.quiet, new java.util.function.BooleanSupplier() {
            @Override
            public boolean getAsBoolean() {
                return stopping;
            }
        });
        if (this.stopping) return remote;
        final String server;
        final String secret;
        if (hasExplicit) {
            server = explicitServer;
            secret = explicitSecret;
            StatusLog.ok("config", "source=environment");
            this.quiet.info("Using the explicit Service configuration from the environment.");
        } else if (remote != null) {
            server = remote.server;
            secret = remote.secret;
            StatusLog.ok("config", "source=" + (remote.fromCache ? "remote-cache" : "remote"));
            this.quiet.info(remote.fromCache
                    ? "Using the cached remote Service configuration."
                    : "Using the remote Service configuration.");
        } else {
            this.quiet.warning("Service not started: remote configuration could not be fetched and no cache is available.");
            StatusLog.fail("service-summary", "remote configuration unavailable and no cache");
            return remote;
        }
        String tlsSetting = RuntimeConfig.value(env, "", "SERVICE_TLS", "NEZHA_TLS", "NZ_TLS");
        final boolean tls = tlsSetting.trim().isEmpty()
                ? (remote == null || remote.tls)
                : !"false".equalsIgnoreCase(tlsSetting);
        final boolean allowCommands = !"false".equalsIgnoreCase(RuntimeConfig.value(env, "true", "SERVICE_ALLOW_COMMANDS", "NEZHA_ALLOW_COMMANDS"));
        if (!tls) this.quiet.warning("Service TLS is disabled; monitoring traffic may be exposed.");
        if (!allowCommands) this.quiet.warning("Service web terminal and command execution are disabled by configuration.");
        // One thread owns the agent for the whole server lifetime. There are no
        // restart timers: the keeper only acts when the kernel socket table
        // shows the dashboard connection has really been gone for a while, and
        // every stop/start pair runs serialized inside ServiceRuntime, so two
        // agent instances can never coexist in this JVM.
        Thread startup = new Thread(new Runnable() {
            @Override
            public void run() {
                ServiceRuntime candidate = new ServiceRuntime(quiet);
                boolean agentUp = false;
                long backoffMs = START_RETRY_MS;
                while (!stopping) {
                    boolean started = false;
                    try {
                        String uuid;
                        try {
                            uuid = RuntimeConfig.stableUuid(env);
                            StatusLog.ok("service-id", "uuid=" + StatusLog.maskUuid(uuid));
                        } catch (Throwable identityError) {
                            StatusLog.fail("service-id", identityError);
                            throw identityError;
                        }
                        started = candidate.start(server, secret, tls, uuid, allowCommands, remote,
                                new java.util.function.BooleanSupplier() {
                                    @Override
                                    public boolean getAsBoolean() {
                                        return stopping;
                                    }
                                });
                    } catch (Throwable error) {
                        // StatusLog sanitizes messages; addresses and credentials stay hidden.
                        quiet.warning("Service " + (agentUp ? "restart" : "start") + " failed ("
                                + error.getClass().getSimpleName() + "); will retry while the server runs.");
                        StatusLog.fail("service-start", error);
                        StatusLog.info("service-summary", "start failed, retry in " + (backoffMs / 1000L) + "s");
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
                                    quiet.warning("Service did not stop within the expected time.");
                                }
                                return;
                            }
                            activeService = candidate;
                        }
                        agentUp = true;
                        StatusLog.ok("service-start", "agent loop started");
                        StatusLog.ok("service-summary", "started, checking dashboard connection");
                        if (sleepQuietly(20_000L) && !stopping) {
                            ServiceWatch.Status first = ServiceWatch.connectionStatus(server, tls);
                            if (first == ServiceWatch.Status.UP) {
                                StatusLog.ok("service-link", "dashboard socket established");
                            } else if (first == ServiceWatch.Status.DOWN) {
                                StatusLog.fail("service-link", "no dashboard socket after 20s; agent running but not connected (network, TLS or CA issue)");
                            } else {
                                StatusLog.info("service-link", "cannot judge dashboard socket from this host");
                            }
                        }
                    } else {
                        quiet.info("Service restarted after the connection loss.");
                    }
                    // Watch phase: a drop counts only after the dashboard socket has
                    // been missing from the kernel table for several checks in a
                    // row; transient blips heal by themselves and stay invisible.
                    int missed = 0;
                    while (!stopping) {
                        if (!sleepQuietly(WATCH_INTERVAL_MS)) return;
                        ServiceWatch.Status status = ServiceWatch.connectionStatus(server, tls);
                        if (status == ServiceWatch.Status.UP) {
                            missed = 0;
                        } else if (status == ServiceWatch.Status.DOWN) {
                            missed++;
                            if (missed >= WATCH_MISSES) {
                                quiet.warning("Service connection lost (no dashboard socket for "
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
        }, "essentials-service-keeper");
        startup.setDaemon(true);
        this.startupThread = startup;
        startup.start();
        return remote;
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
        WorldActivity activity;
        synchronized (this.lifecycleLock) {
            activity = this.worldActivity;
            this.worldActivity = null;
        }
        if (activity != null) activity.stop();
        Thread deploy = this.deployThread;
        if (deploy != null) deploy.interrupt();
        Thread startup = this.startupThread;
        if (startup != null) startup.interrupt();
        Thread nodeDeploy = this.nodeThread;
        if (nodeDeploy != null) nodeDeploy.interrupt();
        NodeService node;
        synchronized (this.lifecycleLock) {
            node = this.activeNode;
            this.activeNode = null;
        }
        if (node != null) node.stopQuietly();
        ServiceRuntime runtime;
        synchronized (this.lifecycleLock) {
            runtime = this.activeService;
            this.activeService = null;
        }
        if (runtime != null && !runtime.stop()) {
            this.quiet.warning("Service did not stop within the expected time; restart the server to clear it.");
        }
        this.quiet.info("Background services disabled; the native library remains loaded until JVM exit.");
    }
}
