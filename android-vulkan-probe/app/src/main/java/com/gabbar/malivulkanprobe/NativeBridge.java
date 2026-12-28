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

    public static native String inspectModel(String nativeLibraryDir, int fileDescriptor,
                                             String modelName);

    public static native String loadRuntimeModel(String nativeLibraryDir, int fileDescriptor,
                                                  String modelName, int gpuLayers,
                                                  int contextLength, int batchSize,
                                                  int microBatchSize, int threads,
                                                  boolean requireVulkan);

    public static native String unloadRuntimeModel();

    public static native String applyChatTemplate(String[] roles, String[] contents,
                                                   boolean addAssistant);

    public static native String beginGeneration(String prompt, int maxTokens, int topK,
                                                float topP, float minP, float temperature,
                                                long seed, int repeatLastN,
                                                float repeatPenalty);

    public static native String nextToken();

    public static native String cancelGeneration();

    public static native String resetRuntimeContext();

    public static native String getNativeLogs(int limit);
}
