package com.example.essentialsx;
final class NativeBridge {
    private NativeBridge() {}
    static native int start(String path, String server, String secret, int tls, String uuid, int allowCommands);
    static native int stop();
}
