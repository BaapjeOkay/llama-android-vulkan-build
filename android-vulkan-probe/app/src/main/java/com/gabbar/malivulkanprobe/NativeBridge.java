package com.gabbar.malivulkanprobe;

public final class NativeBridge {
    static {
        System.loadLibrary("malivulkanprobe");
    }

    private NativeBridge() {
    }

    public static native String probeVulkan();

    public static native String probeBackend(String nativeLibraryDir);

    public static native void shutdownBackend();
}
