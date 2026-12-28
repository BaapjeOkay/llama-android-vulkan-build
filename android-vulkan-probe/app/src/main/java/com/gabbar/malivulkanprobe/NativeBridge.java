package com.gabbar.malivulkanprobe;

public final class NativeBridge {
    static {
        System.loadLibrary("malivulkanprobe");
    }

    private NativeBridge() {
    }

    public static native String probeVulkan();
}
