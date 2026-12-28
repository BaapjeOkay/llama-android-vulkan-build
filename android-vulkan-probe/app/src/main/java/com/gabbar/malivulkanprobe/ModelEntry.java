package com.gabbar.malivulkanprobe;

import org.json.JSONException;
import org.json.JSONObject;

public final class ModelEntry {
    public static final String RECOMMENDATION_POLICY =
            "Conservative UMA heuristic: a 400 MiB offload budget divided by an estimated "
                    + "bytes-per-layer figure derived from the selected model; not a guarantee.";

    public static final class Settings {
        public int gpuLayers;
        public int contextLength = 2048;
        public int batchSize = 128;
        public int microBatchSize = 64;
        public int threads = 4;
        public boolean requireVulkan = true;

        public Settings copy() {
            Settings copy = new Settings();
            copy.gpuLayers = gpuLayers;
            copy.contextLength = contextLength;
            copy.batchSize = batchSize;
            copy.microBatchSize = microBatchSize;
            copy.threads = threads;
            copy.requireVulkan = requireVulkan;
            return copy;
        }

        public JSONObject toJson() {
            JSONObject out = new JSONObject();
            try {
                out.put("gpu_layers", gpuLayers);
                out.put("context_length", contextLength);
                out.put("batch_size", batchSize);
                out.put("micro_batch_size", microBatchSize);
                out.put("threads", threads);
                out.put("require_vulkan", requireVulkan);
            } catch (JSONException ignored) {
            }
            return out;
        }

        public static Settings fromJson(JSONObject root) {
            Settings settings = new Settings();
            if (root == null) {
                return settings;
            }
            settings.gpuLayers = root.optInt("gpu_layers", settings.gpuLayers);
            settings.contextLength = root.optInt("context_length", settings.contextLength);
            settings.batchSize = root.optInt("batch_size", settings.batchSize);
            settings.microBatchSize = root.optInt("micro_batch_size", settings.microBatchSize);
            settings.threads = root.optInt("threads", settings.threads);
            settings.requireVulkan = root.optBoolean("require_vulkan", settings.requireVulkan);
            return settings;
        }
    }

    public String id;
    public String uri;
    public String name;
    public long size;
    public long modelSize;
    public long modelParams;
    public String architecture = "";
    public String quantization = "";
    public String modelDesc = "";
    public int totalLayers;
    public int contextLengthTrain;
    public String tokenizer = "";
    public boolean chatTemplateAvailable;
    public String chatTemplate = "";
    public boolean hasEncoder;
    public boolean supported = true;
    public boolean metadataLoaded;
    public int recommendedGpuLayers;
    public int maxGpuLayers;
    public long lastUsed;
    public String error = "";
    public Settings settings = new Settings();
    public boolean settingsCustomized;

    public void applyRecommendations() {
        maxGpuLayers = totalLayers > 0 ? totalLayers + 1 : 0;
        if (maxGpuLayers <= 0) {
            recommendedGpuLayers = 0;
            return;
        }
        long bytes = modelSize > 0 ? modelSize : size;
        if (bytes <= 0) {
            recommendedGpuLayers = 0;
            return;
        }
        double bytesPerLayer = bytes / (double) maxGpuLayers;
        long budget = 400L * 1024L * 1024L;
        int recommended = (int) Math.min(maxGpuLayers, budget / Math.max(1.0, bytesPerLayer));
        recommendedGpuLayers = Math.max(0, recommended);
    }

    public void applyDefaultSettingsIfNotCustomized() {
        if (settingsCustomized) {
            return;
        }
        int gpuLayers = metadataLoaded && maxGpuLayers > 0 ? recommendedGpuLayers : 0;
        int context = 2048;
        if (contextLengthTrain > 0) {
            context = Math.min(2048, contextLengthTrain);
        }
        context = Math.max(256, Math.min(8192, context));
        settings.gpuLayers = gpuLayers;
        settings.contextLength = context;
        settings.batchSize = 128;
        settings.microBatchSize = 64;
        settings.threads = 4;
        settings.requireVulkan = gpuLayers > 0;
    }

    public JSONObject presetsJson() {
        JSONObject presets = new JSONObject();
        if (maxGpuLayers <= 0) {
            return presets;
        }
        int conservative = Math.max(0, Math.min(maxGpuLayers, recommendedGpuLayers));
        int balanced = Math.min(maxGpuLayers,
                Math.max(conservative + 1, (int) Math.round(conservative * 1.25)));
        int high = Math.min(maxGpuLayers, (int) Math.round(maxGpuLayers * 0.75));
        try {
            presets.put("cpu_only", 0);
            presets.put("conservative", conservative);
            presets.put("balanced", balanced);
            presets.put("high", high);
            presets.put("maximum", maxGpuLayers);
        } catch (JSONException ignored) {
        }
        return presets;
    }

    public JSONObject toJson(boolean selected, boolean loaded) {
        JSONObject out = new JSONObject();
        try {
            out.put("id", safe(id));
            out.put("name", safe(name));
            out.put("uri", safe(uri));
            out.put("size", size);
            out.put("architecture", safe(architecture));
            out.put("quantization", safe(quantization));
            out.put("total_layers", totalLayers);
            out.put("context_length", contextLengthTrain);
            out.put("parameter_count", modelParams);
            out.put("model_size", modelSize);
            out.put("model_desc", safe(modelDesc));
            out.put("tokenizer", safe(tokenizer));
            out.put("chat_template_available", chatTemplateAvailable);
            out.put("chat_template", safe(chatTemplate));
            out.put("has_encoder", hasEncoder);
            out.put("supported", supported);
            out.put("metadata_loaded", metadataLoaded);
            out.put("recommended_gpu_layers",
                    metadataLoaded && maxGpuLayers > 0 ? recommendedGpuLayers : JSONObject.NULL);
            out.put("max_gpu_layers", maxGpuLayers);
            out.put("recommendation_policy", RECOMMENDATION_POLICY);
            out.put("presets", presetsJson());
            out.put("last_used", lastUsed);
            out.put("error", safe(error));
            out.put("settings", settings.toJson());
            out.put("settings_customized", settingsCustomized);
            out.put("is_selected", selected);
            out.put("is_loaded", loaded);
        } catch (JSONException ignored) {
        }
        return out;
    }

    public ModelEntry copy() {
        ModelEntry copy = new ModelEntry();
        copy.id = id;
        copy.uri = uri;
        copy.name = name;
        copy.size = size;
        copy.modelSize = modelSize;
        copy.modelParams = modelParams;
        copy.architecture = architecture;
        copy.quantization = quantization;
        copy.modelDesc = modelDesc;
        copy.totalLayers = totalLayers;
        copy.contextLengthTrain = contextLengthTrain;
        copy.tokenizer = tokenizer;
        copy.chatTemplateAvailable = chatTemplateAvailable;
        copy.chatTemplate = chatTemplate;
        copy.hasEncoder = hasEncoder;
        copy.supported = supported;
        copy.metadataLoaded = metadataLoaded;
        copy.recommendedGpuLayers = recommendedGpuLayers;
        copy.maxGpuLayers = maxGpuLayers;
        copy.lastUsed = lastUsed;
        copy.error = error;
        copy.settings = settings.copy();
        copy.settingsCustomized = settingsCustomized;
        return copy;
    }

    public static ModelEntry fromJson(JSONObject root) {
        ModelEntry entry = new ModelEntry();
        if (root == null) {
            return entry;
        }
        entry.id = root.optString("id");
        entry.uri = root.optString("uri");
        entry.name = root.optString("name");
        entry.size = root.optLong("size");
        entry.modelSize = root.optLong("model_size");
        entry.modelParams = root.optLong("parameter_count", root.optLong("model_params"));
        entry.architecture = root.optString("architecture");
        entry.quantization = root.optString("quantization");
        entry.modelDesc = root.optString("model_desc");
        entry.totalLayers = root.optInt("total_layers");
        entry.contextLengthTrain = root.optInt("context_length_train",
                root.optInt("context_length"));
        entry.tokenizer = root.optString("tokenizer");
        entry.chatTemplateAvailable = root.optBoolean("chat_template_available");
        entry.chatTemplate = root.optString("chat_template");
        entry.hasEncoder = root.optBoolean("has_encoder");
        entry.supported = root.optBoolean("supported", true);
        entry.metadataLoaded = root.optBoolean("metadata_loaded");
        entry.recommendedGpuLayers = root.optInt("recommended_gpu_layers");
        entry.maxGpuLayers = root.optInt("max_gpu_layers");
        entry.lastUsed = root.optLong("last_used");
        entry.error = root.optString("error");
        entry.settings = Settings.fromJson(root.optJSONObject("settings"));
        entry.settingsCustomized = root.optBoolean("settings_customized", false);
        entry.applyRecommendations();
        return entry;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
