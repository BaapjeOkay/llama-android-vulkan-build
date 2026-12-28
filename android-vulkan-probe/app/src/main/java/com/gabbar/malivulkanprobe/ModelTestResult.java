package com.gabbar.malivulkanprobe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ModelTestResult {
    public final boolean ok;
    public final boolean gpuInferenceVerified;
    public final String modelName;
    public final long fileSize;
    public final String architecture;
    public final String quantization;
    public final String modelDesc;
    public final long modelSize;
    public final long modelParams;
    public final int totalLayers;
    public final int requestedGpuLayers;
    public final int actualGpuLayers;
    public final int loaderDenominator;
    public final int cpuResidentLayers;
    public final int repeatingLayersOffloaded;
    public final boolean outputLayerOffloaded;
    public final String selectedDeviceRegistry;
    public final String selectedDeviceName;
    public final String selectedDeviceDescription;
    public final String selectedDeviceType;
    public final boolean vulkanDeviceSelected;
    public final boolean maliDeviceSelected;
    public final Boolean gpuOffloadSupported;
    public final long gpuMemoryFreeBefore;
    public final long gpuMemoryTotalBefore;
    public final long gpuMemoryFreeAfterLoad;
    public final long gpuMemoryTotalAfterLoad;
    public final long gpuMemoryFreeAfterContext;
    public final long gpuMemoryTotalAfterContext;
    public final boolean gpuBufferEvidence;
    public final List<String> gpuBufferLines;
    public final List<String> offloadLines;
    public final boolean vulkanComputeEvidence;
    public final List<String> vulkanSplitLines;
    public final int vulkanSplitCount;
    public final double loadSeconds;
    public final String prompt;
    public final int promptTokens;
    public final double promptEvalSeconds;
    public final int generatedTokens;
    public final double generationSeconds;
    public final double tokensPerSecond;
    public final double totalInferenceSeconds;
    public final String output;
    public final boolean stopped;
    public final boolean unloaded;
    public final boolean modelLoaded;
    public final boolean contextCreated;
    public final String error;
    public final String warning;
    public final String nativeLibraryDir;
    public final List<String> logs;
    public final String rawJson;

    private ModelTestResult(JSONObject root, String rawJson) {
        ok = root.optBoolean("ok");
        gpuInferenceVerified = root.optBoolean("gpu_inference_verified");
        modelName = root.optString("model_name");
        fileSize = root.optLong("file_size");
        architecture = root.optString("architecture");
        quantization = root.optString("quantization");
        modelDesc = root.optString("model_desc");
        modelSize = root.optLong("model_size");
        modelParams = root.optLong("model_params");
        totalLayers = root.optInt("total_layers");
        requestedGpuLayers = root.optInt("requested_gpu_layers");
        actualGpuLayers = root.optInt("actual_gpu_layers");
        loaderDenominator = root.optInt("loader_denominator");
        cpuResidentLayers = root.optInt("cpu_resident_layers");
        repeatingLayersOffloaded = root.optInt("repeating_layers_offloaded");
        outputLayerOffloaded = root.optBoolean("output_layer_offloaded");
        selectedDeviceRegistry = root.optString("selected_device_registry");
        selectedDeviceName = root.optString("selected_device_name");
        selectedDeviceDescription = root.optString("selected_device_description");
        selectedDeviceType = root.optString("selected_device_type");
        vulkanDeviceSelected = root.optBoolean("vulkan_device_selected");
        maliDeviceSelected = root.optBoolean("mali_g615_mc2_device_selected");
        gpuOffloadSupported = root.has("gpu_offload_supported")
                && !root.isNull("gpu_offload_supported")
                ? root.optBoolean("gpu_offload_supported") : null;
        JSONObject memoryBefore = root.optJSONObject("gpu_memory_before");
        JSONObject memoryAfterLoad = root.optJSONObject("gpu_memory_after_load");
        JSONObject memoryAfterContext = root.optJSONObject("gpu_memory_after_context");
        gpuMemoryFreeBefore = memoryBefore == null ? 0 : memoryBefore.optLong("free");
        gpuMemoryTotalBefore = memoryBefore == null ? 0 : memoryBefore.optLong("total");
        gpuMemoryFreeAfterLoad = memoryAfterLoad == null ? 0 : memoryAfterLoad.optLong("free");
        gpuMemoryTotalAfterLoad = memoryAfterLoad == null ? 0 : memoryAfterLoad.optLong("total");
        gpuMemoryFreeAfterContext = memoryAfterContext == null
                ? 0 : memoryAfterContext.optLong("free");
        gpuMemoryTotalAfterContext = memoryAfterContext == null
                ? 0 : memoryAfterContext.optLong("total");
        gpuBufferEvidence = root.optBoolean("gpu_buffer_evidence");
        gpuBufferLines = readStringArray(root, "gpu_buffer_lines");
        offloadLines = readStringArray(root, "offload_lines");
        vulkanComputeEvidence = root.optBoolean("vulkan_compute_evidence");
        vulkanSplitLines = readStringArray(root, "vulkan_split_lines");
        vulkanSplitCount = root.optInt("vulkan_split_count");
        loadSeconds = root.optDouble("load_seconds", 0.0);
        prompt = root.optString("prompt");
        promptTokens = root.optInt("prompt_tokens");
        promptEvalSeconds = root.optDouble("prompt_eval_seconds", 0.0);
        generatedTokens = root.optInt("generated_tokens");
        generationSeconds = root.optDouble("generation_seconds", 0.0);
        tokensPerSecond = root.optDouble("tokens_per_second", 0.0);
        totalInferenceSeconds = root.optDouble("total_inference_seconds", 0.0);
        output = root.optString("output");
        stopped = root.optBoolean("stopped");
        unloaded = root.optBoolean("unloaded");
        modelLoaded = root.optBoolean("model_loaded");
        contextCreated = root.optBoolean("context_created");
        error = root.optString("error");
        warning = root.optString("warning");
        nativeLibraryDir = root.optString("native_library_dir");
        logs = readStringArray(root, "logs");
        this.rawJson = rawJson;
    }

    public static ModelTestResult failure(String message, String rawJson) {
        try {
            JSONObject root = new JSONObject();
            root.put("error", message);
            root.put("unloaded", true);
            return new ModelTestResult(root, rawJson);
        } catch (JSONException e) {
            return new ModelTestResult(new JSONObject(), rawJson);
        }
    }

    public static ModelTestResult parse(String json) {
        if (json == null) {
            return failure("Native model test returned no data", null);
        }
        try {
            JSONObject root = new JSONObject(json);
            return new ModelTestResult(root, json);
        } catch (JSONException e) {
            return failure("Could not parse native model test result: " + e.getMessage(), json);
        }
    }

    private static List<String> readStringArray(JSONObject root, String key) {
        JSONArray array = root.optJSONArray(key);
        if (array == null) {
            return Collections.emptyList();
        }
        List<String> values = new ArrayList<>();
        for (int index = 0; index < array.length(); index++) {
            values.add(array.optString(index));
        }
        return values;
    }
}
