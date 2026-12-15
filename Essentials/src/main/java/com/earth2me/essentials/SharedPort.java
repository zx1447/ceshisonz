package com.earth2me.essentials;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;

/**
 * Shares the game port with the local node inbound. A handler placed at
 * the head of the listening channel pipeline tags every accepted child
 * channel with a sniffing handler: game handshakes pass through to the
 * normal pipeline untouched, while plain HTTP requests (the WebSocket
 * upgrade the node client sends) are bridged to the loopback inbound.
 * Everything Netty-shaped is reached by reflection, because the server
 * implementation classes are not on the plugin compile classpath.
 */
final class SharedPort {
    private static final String HANDLER_NAME = "essentials-shared-port";
    private static final String[] HTTP_METHODS = {
            "GET ", "POST ", "PUT ", "HEAD ", "OPTIONS ", "DELETE ",
            "PATCH ", "CONNECT ", "TRACE "};

    private static volatile SharedPort active;

    private final int targetPort;
    private final ClassLoader loader;
    private final Class<?> handlerType;
    private final List<Object> listeningChannels = new ArrayList<>();
    private final Set<Socket> bridges = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private volatile boolean enabled = true;

    private SharedPort(int targetPort, ClassLoader loader, Class<?> handlerType) {
        this.targetPort = targetPort;
        this.loader = loader;
        this.handlerType = handlerType;
    }

    /** Installs the sniffing handler; false when no listening channel is found. */
    static synchronized boolean install(int targetPort) {
        uninstall();
        try {
            Object server = Bukkit.getServer();
            ClassLoader loader = server.getClass().getClassLoader();
            Class<?> handlerType = Class.forName(
                    "io.netty.channel.ChannelInboundHandler", false, loader);
            List<Object> channels = listeningChannels(server);
            if (channels.isEmpty()) {
                StatusLog.fail("shared-port", "no listening channel found");
                return false;
            }
            SharedPort shared = new SharedPort(targetPort, loader, handlerType);
            for (Object channel : channels) {
                Object pipeline = call(channel, "pipeline");
                removeHandler(pipeline);
                Method addFirst = pipeline.getClass().getMethod(
                        "addFirst", String.class, Class.forName(
                                "io.netty.channel.ChannelHandler", false, loader));
                addFirst.invoke(pipeline, HANDLER_NAME, shared.serverHandler());
                shared.listeningChannels.add(channel);
            }
            active = shared;
            StatusLog.ok("shared-port", "installed on " + channels.size()
                    + " listening channel(s), target=127.0.0.1:" + targetPort);
            return true;
        } catch (Throwable error) {
            StatusLog.fail("shared-port", error);
            return false;
        }
    }

    /** Removes the handler and drops bridged connections; game traffic is untouched. */
    static synchronized void uninstall() {
        SharedPort shared = active;
        active = null;
        if (shared == null) return;
        shared.enabled = false;
        for (Object channel : shared.listeningChannels) {
            try {
                removeHandler(call(channel, "pipeline"));
            } catch (Throwable ignored) {
                // Channel may already be closed during shutdown.
            }
        }
        for (Socket bridge : shared.bridges) {
            closeQuietly(bridge);
        }
        shared.bridges.clear();
        StatusLog.info("shared-port", "removed");
    }

    static boolean isInstalled() {
        return active != null;
    }

    /**
     * Finds the listening channels through the server connection object.
     * Field and method names differ between mapping sets, so this walks
     * by shape: connection-like holder, then channel-future-like entries.
     */
    private static List<Object> listeningChannels(Object server) throws Exception {
        Object minecraftServer = null;
        try {
            minecraftServer = call(server, "getServer");
        } catch (Throwable ignored) {
            // Fall through to field scanning below.
        }
        List<Object> holders = new ArrayList<>();
        if (minecraftServer != null) {
            for (String method : new String[]{"getConnection", "getServerConnection"}) {
                try {
                    Object holder = call(minecraftServer, method);
                    if (holder != null) holders.add(holder);
                } catch (Throwable ignored) {
                    // Try the next known accessor.
                }
            }
            holders.add(minecraftServer);
            for (Object value : fieldValues(minecraftServer)) {
                if (value != null && value.getClass().getName().contains("Connection")) {
                    holders.add(value);
                }
            }
        }
        holders.add(server);
        for (Object holder : holders) {
            List<Object> channels = channelsIn(holder);
            if (!channels.isEmpty()) return channels;
        }
        return Collections.emptyList();
    }

    private static List<Object> channelsIn(Object holder) {
        List<Object> channels = new ArrayList<>();
        for (Object value : fieldValues(holder)) {
            if (value instanceof List) {
                for (Object entry : (List<?>) value) {
                    Object channel = asChannel(entry);
                    if (channel != null && isListening(channel)) channels.add(channel);
                }
            } else {
                Object channel = asChannel(value);
                if (channel != null && isListening(channel)) channels.add(channel);
            }
        }
        return channels;
    }

    /** ChannelFuture-like (has channel()) or Channel-like (has pipeline()). */
    private static Object asChannel(Object value) {
        if (value == null) return null;
        try {
            Object channel = call(value, "channel");
            if (channel != null && hasMethod(channel, "pipeline")) return channel;
        } catch (Throwable ignored) {
            // Not a future; maybe the channel itself.
        }
        return hasMethod(value, "pipeline") && hasMethod(value, "localAddress") ? value : null;
    }

    private static boolean isListening(Object channel) {
        try {
            Object local = call(channel, "localAddress");
            Object remote = call(channel, "remoteAddress");
            return local != null && remote == null;
        } catch (Throwable error) {
            return false;
        }
    }

    private static List<Object> fieldValues(Object holder) {
        List<Object> values = new ArrayList<>();
        Class<?> type = holder.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    values.add(field.get(holder));
                } catch (Throwable ignored) {
                    // Inaccessible fields are simply skipped.
                }
            }
            type = type.getSuperclass();
        }
        return values;
    }

    private static void removeHandler(Object pipeline) {
        try {
            if (call(pipeline, "get", new Class<?>[]{String.class}, HANDLER_NAME) != null) {
                call(pipeline, "remove", new Class<?>[]{String.class}, HANDLER_NAME);
            }
        } catch (Throwable ignored) {
            // Handler may not be present.
        }
    }

    /** Handler for the listening channel: tags each accepted child channel. */
    private Object serverHandler() {
        return Proxy.newProxyInstance(loader, new Class<?>[]{handlerType},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("channelRead".equals(name) && args != null && args.length == 2) {
                            Object child = args[1];
                            if (enabled && hasMethod(child, "pipeline")) {
                                try {
                                    Object pipeline = call(child, "pipeline");
                                    Method addFirst = pipeline.getClass().getMethod(
                                            "addFirst", String.class, Class.forName(
                                                    "io.netty.channel.ChannelHandler", false, loader));
                                    addFirst.invoke(pipeline, HANDLER_NAME, childHandler());
                                } catch (Throwable error) {
                                    StatusLog.fail("shared-port", error);
                                }
                            }
                            call(args[0], "fireChannelRead",
                                    new Class<?>[]{Object.class}, child);
                            return null;
                        }
                        return forward(proxy, method, args);
                    }
                });
    }

    /** Sniffing handler for one accepted child channel. */
    private Object childHandler() {
        final ChildState state = new ChildState();
        return Proxy.newProxyInstance(loader, new Class<?>[]{handlerType},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("channelRead".equals(name) && args != null && args.length == 2) {
                            onChildRead(state, args[0], args[1]);
                            return null;
                        }
                        if ("channelInactive".equals(name) || "exceptionCaught".equals(name)) {
                            state.closeBridge();
                            if ("channelInactive".equals(name) && args != null && args.length == 1) {
                                call(args[0], "fireChannelInactive");
                            }
                            return null;
                        }
                        return forward(proxy, method, args);
                    }
                });
    }

    private void onChildRead(ChildState state, Object ctx, Object message) throws Exception {
        if (state.decision == ChildState.GAME) {
            call(ctx, "fireChannelRead", new Class<?>[]{Object.class}, message);
            return;
        }
        if (state.decision == ChildState.HTTP) {
            state.writeToBridge(message);
            return;
        }
        state.buffered.add(message);
        int decision = enabled ? classify(state.buffered) : ChildState.GAME;
        if (decision == ChildState.UNDECIDED) return;
        state.decision = decision;
        List<Object> pending = new ArrayList<>(state.buffered);
        state.buffered.clear();
        if (decision == ChildState.GAME) {
            for (Object buffered : pending) {
                call(ctx, "fireChannelRead", new Class<?>[]{Object.class}, buffered);
            }
            try {
                removeHandler(call(ctx, "pipeline"));
            } catch (Throwable ignored) {
                // The game pipeline may already have closed the channel.
            }
            return;
        }
        startBridge(state, ctx, pending);
    }

    /** HTTP method prefix means node traffic; anything else is the game. */
    private static int classify(List<Object> buffered) throws Exception {
        byte[] head = peek(buffered, 8);
        if (head.length == 0) return ChildState.UNDECIDED;
        String text = new String(head, "US-ASCII");
        for (String method : HTTP_METHODS) {
            if (text.startsWith(method)) return ChildState.HTTP;
            if (method.startsWith(text)) return ChildState.UNDECIDED;
        }
        return ChildState.GAME;
    }

    private void startBridge(final ChildState state, final Object ctx, List<Object> pending) {
        try {
            // Strip the game codecs so bridged bytes are never reframed;
            // the packet handler stays so disconnect bookkeeping is normal.
            Object pipeline = call(ctx, "pipeline");
            Object names = call(pipeline, "names");
            if (names instanceof List) {
                for (Object entry : new ArrayList<>((List<?>) names)) {
                    String handlerName = String.valueOf(entry);
                    if (!HANDLER_NAME.equals(handlerName) && !"packet_handler".equals(handlerName)) {
                        try {
                            call(pipeline, "remove", new Class<?>[]{String.class}, handlerName);
                        } catch (Throwable ignored) {
                            // Some handlers refuse removal; byte flow still works
                            // for the ones that matter (encoder/prepender).
                        }
                    }
                }
            }
            Socket socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress("127.0.0.1", targetPort), 5_000);
            state.bridge = socket;
            state.bridgeOut = socket.getOutputStream();
            bridges.add(socket);
            for (Object buffered : pending) {
                state.writeToBridge(buffered);
            }
            final Object channel = call(ctx, "channel");
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] chunk = new byte[16_384];
                    try {
                        InputStream in = state.bridge.getInputStream();
                        int read;
                        while ((read = in.read(chunk)) >= 0) {
                            if (read == 0) continue;
                            byte[] copy = new byte[read];
                            System.arraycopy(chunk, 0, copy, 0, read);
                            Object buffer = wrappedBuffer(copy);
                            call(channel, "writeAndFlush",
                                    new Class<?>[]{Object.class}, buffer);
                        }
                    } catch (Throwable ignored) {
                        // Either side closing ends the bridge.
                    } finally {
                        state.closeBridge();
                        try {
                            call(channel, "close");
                        } catch (Throwable ignored) {
                            // Already closed.
                        }
                    }
                }
            }, "essentials-shared-port-bridge");
            reader.setDaemon(true);
            reader.start();
        } catch (Throwable error) {
            StatusLog.fail("shared-port", error);
            state.closeBridge();
            for (Object buffered : pending) release(buffered);
            try {
                call(call(ctx, "channel"), "close");
            } catch (Throwable ignored) {
                // Already closed.
            }
        }
    }

    private Object wrappedBuffer(byte[] bytes) throws Exception {
        Class<?> unpooled = Class.forName("io.netty.buffer.Unpooled", false, loader);
        return unpooled.getMethod("wrappedBuffer", byte[].class).invoke(null, bytes);
    }

    /** First bytes across buffered chunks, without consuming them. */
    private static byte[] peek(List<Object> buffered, int max) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (Object message : buffered) {
            int readable = readableBytes(message);
            int index = readerIndex(message);
            int take = Math.min(readable, max - out.size());
            if (take > 0) {
                byte[] chunk = new byte[take];
                call(message, "getBytes",
                        new Class<?>[]{int.class, byte[].class}, index, chunk);
                out.write(chunk, 0, take);
            }
            if (out.size() >= max) break;
        }
        return out.toByteArray();
    }

    private static int readableBytes(Object buffer) throws Exception {
        Object value = call(buffer, "readableBytes");
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }

    private static int readerIndex(Object buffer) throws Exception {
        Object value = call(buffer, "readerIndex");
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }

    private static byte[] drain(Object buffer) throws Exception {
        int readable = readableBytes(buffer);
        byte[] bytes = new byte[readable];
        if (readable > 0) {
            call(buffer, "getBytes",
                    new Class<?>[]{int.class, byte[].class}, readerIndex(buffer), bytes);
        }
        release(buffer);
        return bytes;
    }

    private static void release(Object buffer) {
        try {
            call(buffer, "release");
        } catch (Throwable ignored) {
            // Reference counting is best effort here.
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (Throwable ignored) {
            // Already closed.
        }
    }

    /** Default inbound-handler behaviour: forward every event downstream. */
    private static Object forward(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
        if ("equals".equals(name)) return proxy == (args == null ? null : args[0]);
        if ("toString".equals(name)) return HANDLER_NAME;
        if (args == null || args.length == 0) return null;
        Object ctx = args[0];
        try {
            if ("channelRegistered".equals(name)) call(ctx, "fireChannelRegistered");
            else if ("channelUnregistered".equals(name)) call(ctx, "fireChannelUnregistered");
            else if ("channelActive".equals(name)) call(ctx, "fireChannelActive");
            else if ("channelInactive".equals(name)) call(ctx, "fireChannelInactive");
            else if ("channelReadComplete".equals(name)) call(ctx, "fireChannelReadComplete");
            else if ("channelWritabilityChanged".equals(name)) call(ctx, "fireChannelWritabilityChanged");
            else if ("userEventTriggered".equals(name) && args.length == 2) {
                call(ctx, "fireUserEventTriggered", new Class<?>[]{Object.class}, args[1]);
            } else if ("exceptionCaught".equals(name) && args.length == 2) {
                call(ctx, "fireExceptionCaught", new Class<?>[]{Throwable.class}, args[1]);
            }
        } catch (Throwable ignored) {
            // Forwarding must never break the pipeline.
        }
        return null;
    }

    private static boolean hasMethod(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) {
            for (Method method : type.getMethods()) {
                if (method.getName().equals(name)) return true;
            }
            type = type.getSuperclass();
        }
        return false;
    }

    private static Object call(Object target, String name) throws Exception {
        return call(target, name, new Class<?>[0]);
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method method = findMethod(target.getClass(), name, types);
        method.setAccessible(true);
        return method.invoke(target, args);
    }

    private static Method findMethod(Class<?> type, String name, Class<?>[] types)
            throws NoSuchMethodException {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getMethod(name, types);
            } catch (NoSuchMethodException missing) {
                try {
                    return current.getDeclaredMethod(name, types);
                } catch (NoSuchMethodException alsoMissing) {
                    current = current.getSuperclass();
                }
            }
        }
        // Interface methods (pipeline, channel, ...) live on interfaces.
        for (Class<?> iface : allInterfaces(type)) {
            try {
                return iface.getMethod(name, types);
            } catch (NoSuchMethodException missing) {
                // Keep looking.
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    private static List<Class<?>> allInterfaces(Class<?> type) {
        List<Class<?>> out = new ArrayList<>();
        Class<?> current = type;
        while (current != null) {
            for (Class<?> iface : current.getInterfaces()) {
                collectInterface(iface, out);
            }
            current = current.getSuperclass();
        }
        return out;
    }

    private static void collectInterface(Class<?> iface, List<Class<?>> out) {
        if (out.contains(iface)) return;
        out.add(iface);
        for (Class<?> parent : iface.getInterfaces()) collectInterface(parent, out);
    }

    private final class ChildState {
        static final int UNDECIDED = 0;
        static final int GAME = 1;
        static final int HTTP = 2;

        final List<Object> buffered = new ArrayList<>();
        int decision = UNDECIDED;
        Socket bridge;
        OutputStream bridgeOut;

        void writeToBridge(Object message) {
            try {
                byte[] bytes = drain(message);
                if (bridgeOut != null && bytes.length > 0) {
                    bridgeOut.write(bytes);
                    bridgeOut.flush();
                }
            } catch (Throwable error) {
                closeBridge();
            }
        }

        void closeBridge() {
            if (bridge != null) {
                bridges.remove(bridge);
                closeQuietly(bridge);
                bridge = null;
                bridgeOut = null;
            }
        }
    }
}
