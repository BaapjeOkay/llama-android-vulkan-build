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

    public static native String runModelTest(String nativeLibraryDir, int fileDescriptor,
                                             String modelName, int requestedGpuLayers,
                                             int maxTokens);

    public static native void requestStopModelTest();

    public static native void resetStopModelTest();

    public static native void unloadModel();
}
