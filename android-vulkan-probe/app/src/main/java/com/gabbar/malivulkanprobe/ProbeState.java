package com.gabbar.malivulkanprobe;

public final class ProbeState {
    public static final String SERVER_HOST = "127.0.0.1";
    public static final int SERVER_PORT = 18080;

    public static volatile String token;
    public static volatile boolean serviceRunning;
    public static volatile boolean serverRunning;
    public static volatile String serverError;
    public static volatile ProbeResult result;
    public static volatile BackendResult backendResult;
    public static volatile boolean probeRunning;
    public static volatile String lastError;
    public static volatile String nativeLibraryDir;

    private ProbeState() {
    }
}
