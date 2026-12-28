package com.gabbar.malivulkanprobe;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

public final class RuntimeManager {
    public static final String VERSION = "1.3.0";
    public static final int API_VERSION = 1;
    private static final String TAG = "MaliVulkanProbe";
    private static volatile RuntimeManager instance;

    public enum State {
        UNLOADED, SELECTED, LOADING, LOADED, GENERATING, CANCELLING, UNLOADING, ERROR
    }

    public interface GenerationSink {
        void onDelta(String text) throws IOException;
    }

    public static final class GenerationTicket {
        public String requestId;
        public String kind;
        public long startNanos;
        public long generationStartNanos;
        public double startedAtEpoch;
        public double generationStartedAtEpoch;
        public int promptTokens;
        public double promptEvalMs;
        public double promptTps;
        public int messagesTrimmed;
        public String templateSource = "";
        public List<String> stopSequences = Collections.emptyList();
        public int maxTokens;
        public boolean stream;
        public boolean includeUsage;
        public ApiRequests.GenerationOptions options;
        public ModelEntry.Settings settings;
        public ModelEntry modelEntry;
        public boolean consumed;
    }

    public static final class GenerationOutcome {
        public boolean ok = true;
        public String errorCode = "";
        public String errorMessage = "";
        public String fullText = "";
        public int promptTokens;
        public int generatedTokens;
        public double promptEvalMs;
        public double promptTps;
        public double ttftMs = -1.0;
        public double generationMs;
        public double generationTps = -1.0;
        public double totalElapsedMs;
        public String stopReason = "eog";
        public String finishReason = "stop";
        public int messagesTrimmed;
        public String templateSource = "";
        public int vulkanSplitCount;
        public boolean vulkanComputeEvidence;
        public boolean clientDisconnected;
        public String requestId = "";
        public String kind = "chat";
        public String modelId = "";
        public String modelName = "";
        public double startedAt;
        public double finishedAt;
        public JSONObject configJson = new JSONObject();
        public JSONObject modelRuntimeJson = new JSONObject();
        public JSONObject memoryJson = new JSONObject();

        public JSONObject usageJson() {
            JSONObject usage = new JSONObject();
            try {
                usage.put("prompt_tokens", promptTokens);
                usage.put("completion_tokens", generatedTokens);
                usage.put("total_tokens", promptTokens + generatedTokens);
            } catch (JSONException ignored) {
            }
            return usage;
        }

        public JSONObject maliJson() {
            JSONObject mali = new JSONObject();
            try {
                mali.put("request_id", requestId);
                mali.put("kind", kind);
                mali.put("prompt_tokens", promptTokens);
                mali.put("generated_tokens", generatedTokens);
                mali.put("prompt_eval_ms", promptEvalMs);
                mali.put("prompt_tokens_per_second", promptTps);
                mali.put("ttft_ms", ttftMs >= 0.0 ? ttftMs : JSONObject.NULL);
                mali.put("generation_ms", generationMs);
                mali.put("generation_tokens_per_second",
                        generationTps >= 0.0 ? generationTps : JSONObject.NULL);
                mali.put("total_elapsed_ms", totalElapsedMs);
                mali.put("stop_reason", stopReason);
                mali.put("finish_reason", finishReason);
                mali.put("messages_trimmed", messagesTrimmed);
                mali.put("template_source", templateSource);
                mali.put("vulkan_split_count", vulkanSplitCount);
                mali.put("vulkan_compute_evidence", vulkanComputeEvidence);
                mali.put("client_disconnected", clientDisconnected);
                mali.put("config", configJson);
                mali.put("model_runtime", modelRuntimeJson);
            } catch (JSONException ignored) {
            }
            return mali;
        }

        public JSONObject lastRecordJson() {
            JSONObject record = new JSONObject();
            try {
                record.put("request_id", requestId);
                record.put("kind", kind);
                record.put("model_id", modelId);
                record.put("model_name", modelName);
                record.put("started_at", startedAt);
                record.put("finished_at", finishedAt);
                record.put("prompt_tokens", promptTokens);
                record.put("generated_tokens", generatedTokens);
                record.put("prompt_eval_ms", promptEvalMs);
                record.put("prompt_tokens_per_second", promptTps);
                record.put("ttft_ms", ttftMs >= 0.0 ? ttftMs : JSONObject.NULL);
                record.put("generation_ms", generationMs);
                record.put("generation_tokens_per_second",
                        generationTps >= 0.0 ? generationTps : JSONObject.NULL);
                record.put("total_elapsed_ms", totalElapsedMs);
                record.put("stop_reason", stopReason);
                record.put("messages_trimmed", messagesTrimmed);
                record.put("template_source", templateSource);
                record.put("vulkan_split_count", vulkanSplitCount);
                record.put("vulkan_compute_evidence", vulkanComputeEvidence);
                record.put("client_disconnected", clientDisconnected);
                record.put("config", configJson);
                record.put("model_runtime", modelRuntimeJson);
                record.put("memory", memoryJson);
            } catch (JSONException ignored) {
            }
            return record;
        }
    }

    private static final class PromptResult {
        final String prompt;
        final String templateSource;

        PromptResult(String prompt, String templateSource) {
            this.prompt = prompt;
            this.templateSource = templateSource;
        }
    }

    private final Context appContext;
    private final ModelRegistry registry;
    private final String nativeLibraryDir;
    private final PerformanceTracker performance = new PerformanceTracker();
    private final Diagnostics diagnostics = new Diagnostics(600);
    private final Object lifecycleLock = new Object();
    private final Object generationWaitLock = new Object();

    private volatile State state = State.UNLOADED;
    private volatile boolean generationActive;
    private volatile boolean cancelRequested;
    private volatile boolean shuttingDown;
    private volatile String lastError;
    private volatile String lastRequestId;
    private volatile JSONObject loadedRuntime;
    private volatile ModelEntry loadedEntry;
    private volatile int lastVulkanSplitCount;
    private volatile boolean lastVulkanComputeEvidence;

    private RuntimeManager(Context context) {
        appContext = context.getApplicationContext();
        registry = ModelRegistry.getInstance(appContext);
        nativeLibraryDir = appContext.getApplicationInfo().nativeLibraryDir;
        String selected = registry.selectedId();
        state = selected == null || selected.isEmpty() ? State.UNLOADED : State.SELECTED;
    }

    public static RuntimeManager getInstance(Context context) {
        RuntimeManager local = instance;
        if (local == null) {
            synchronized (RuntimeManager.class) {
                local = instance;
                if (local == null) {
                    local = new RuntimeManager(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    public static String newRequestId() {
        return "req_" + Long.toHexString(System.currentTimeMillis()) + "_"
                + Long.toHexString(System.nanoTime());
    }

    private static String stateName(State value) {
        return value.name().toLowerCase(java.util.Locale.US);
    }

    public String stateName() {
        return stateName(state);
    }

    public boolean isModelLoaded() {
        return loadedRuntime != null;
    }

    public boolean isGenerationActive() {
        return generationActive;
    }

    public boolean isBusyForLegacyTest() {
        State current = state;
        return loadedRuntime != null || generationActive || current == State.LOADING
                || current == State.LOADED || current == State.GENERATING
                || current == State.CANCELLING || current == State.UNLOADING;
    }

    public void onServiceStart() {
        synchronized (lifecycleLock) {
            shuttingDown = false;
            lastError = null;
            if (loadedRuntime != null) {
                state = State.LOADED;
            } else {
                state = registry.selectedId().isEmpty() ? State.UNLOADED : State.SELECTED;
            }
        }
    }

    private void requireAlive() throws ApiRequests.ApiException {
        if (shuttingDown) {
            throw new ApiRequests.ApiException(503, "SERVICE_UNAVAILABLE",
                    "The engine is shutting down.");
        }
    }

    private void requireNoLegacyTest() throws ApiRequests.ApiException {
        if (ProbeState.modelTestRunning) {
            throw new ApiRequests.ApiException(409, "LEGACY_TEST_ACTIVE",
                    "The legacy M3 diagnostic test is active; wait for it to finish.");
        }
    }

    private void log(String level, String message) {
        String redacted = Redactor.redact(message, ProbeState.token, nativeLibraryDir);
        diagnostics.add("engine", level, redacted);
        Log.i(TAG, redacted);
    }

    public void logApi(String method, String path, int status, String requestId) {
        String level = status >= 500 ? "error" : (status >= 400 ? "warn" : "info");
        diagnostics.add("api", level, method + " " + path + " -> " + status
                + " (" + requestId + ")");
    }

    /**
     * Registers or refreshes a model from a SAF URI and inspects its GGUF metadata.
     * selectAfter=true also selects it when it is supported and no model is loaded.
     */
    public JSONObject registerModelFromUri(Uri uri, String displayName, boolean selectAfter)
            throws ApiRequests.ApiException {
        synchronized (lifecycleLock) {
            requireAlive();
            requireNoLegacyTest();
            if (generationActive || loadedRuntime != null || state == State.LOADING
                    || state == State.UNLOADING) {
                throw new ApiRequests.ApiException(409, "MODEL_LOADED",
                        "Unload the active model before selecting another.");
            }
            return inspectModelLocked(uri, displayName, selectAfter);
        }
    }

    private JSONObject inspectModelLocked(Uri uri, String displayName, boolean selectAfter)
            throws ApiRequests.ApiException {
        if (uri == null) {
            throw new ApiRequests.ApiException(422, "INVALID_PARAMETER", "A model URI is required.");
        }
        String name = displayName == null ? "" : displayName.trim();
        ParcelFileDescriptor descriptor = null;
        String json;
        try {
            descriptor = appContext.getContentResolver().openFileDescriptor(uri, "r");
            if (descriptor == null) {
                throw new ApiRequests.ApiException(403, "FILE_ACCESS_DENIED",
                        "Could not open the selected model URI for reading.");
            }
            if (name.isEmpty()) {
                name = queryDisplayName(uri);
            }
            if (name.isEmpty()) {
                name = "model.gguf";
            }
            NativeBridge.resetStopModelTest();
            json = NativeBridge.inspectModel(nativeLibraryDir, descriptor.getFd(), name);
        } catch (ApiRequests.ApiException error) {
            throw error;
        } catch (Throwable error) {
            throw new ApiRequests.ApiException(403, "FILE_ACCESS_DENIED",
                    "Could not open the selected model URI: " + error.getMessage());
        } finally {
            if (descriptor != null) {
                try {
                    descriptor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        JSONObject nativeResult;
        try {
            nativeResult = new JSONObject(json);
        } catch (JSONException error) {
            throw new ApiRequests.ApiException(500, "INTERNAL_ERROR",
                    "Could not parse the native inspection result.");
        }
        if (!nativeResult.optBoolean("ok", false)) {
            String code = nativeResult.optString("error_code", "MODEL_INSPECT_FAILED");
            String message = nativeResult.optString("error", "Model inspection failed.");
            log("warn", "Model inspection failed: " + code + ": " + message);
            throw mapNativeError(code, message, nativeResult);
        }
        ModelEntry entry = registry.findByUri(uri.toString());
        boolean isNew = entry == null;
        if (isNew) {
            entry = new ModelEntry();
            entry.id = ModelRegistry.idForUri(uri.toString());
            entry.uri = uri.toString();
            entry.name = name;
            entry.metadataLoaded = false;
        }
        if (!name.isEmpty() && (entry.name == null || entry.name.isEmpty())) {
            entry.name = name;
        }
        applyInspectionMetadata(entry, nativeResult);
        boolean supported = nativeResult.optBoolean("supported", true)
                && !entry.hasEncoder;
        entry.supported = supported;
        if (!supported) {
            entry.error = nativeResult.optString("warning",
                    "This model architecture is not supported by the M4 text chat runtime.");
        } else {
            entry.error = "";
        }
        entry.applyRecommendations();
        entry.applyDefaultSettingsIfNotCustomized();
        registry.upsert(entry);
        boolean selected = false;
        if (selectAfter && supported) {
            registry.setSelected(entry.id);
            state = State.SELECTED;
            lastError = null;
            selected = true;
            log("info", "Model selected: " + entry.name);
        }
        JSONObject result = new JSONObject();
        try {
            result.put("ok", true);
            result.put("supported", supported);
            result.put("model", entry.toJson(selected, false));
            result.put("state", stateName(state));
            result.put("warning", nativeResult.optString("warning", ""));
        } catch (JSONException ignored) {
        }
        return result;
    }

    private void applyInspectionMetadata(ModelEntry entry, JSONObject nativeResult) {
        entry.size = nativeResult.optLong("file_size", entry.size);
        entry.modelSize = nativeResult.optLong("model_size", entry.modelSize);
        entry.modelParams = nativeResult.optLong("model_params", entry.modelParams);
        entry.architecture = nativeResult.optString("architecture", entry.architecture);
        entry.quantization = nativeResult.optString("quantization", entry.quantization);
        entry.modelDesc = nativeResult.optString("model_desc", entry.modelDesc);
        entry.totalLayers = nativeResult.optInt("total_layers", entry.totalLayers);
        entry.contextLengthTrain = nativeResult.optInt("context_length_train",
                entry.contextLengthTrain);
        entry.tokenizer = nativeResult.optString("tokenizer", entry.tokenizer);
        entry.chatTemplateAvailable = nativeResult.optBoolean("chat_template_available",
                entry.chatTemplateAvailable);
        entry.chatTemplate = nativeResult.optString("chat_template", entry.chatTemplate);
        entry.hasEncoder = nativeResult.optBoolean("has_encoder", entry.hasEncoder);
        entry.metadataLoaded = true;
        entry.applyRecommendations();
    }

    private String queryDisplayName(Uri uri) {
        Cursor cursor = null;
        try {
            cursor = appContext.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String value = cursor.getString(index);
                    if (value != null && !value.isEmpty()) {
                        return value;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        String last = uri.getLastPathSegment();
        return last == null ? "" : last;
    }

    public JSONObject selectModel(JSONObject body) throws ApiRequests.ApiException {
        ApiRequests.SelectOptions options = ApiRequests.parseSelect(body);
        synchronized (lifecycleLock) {
            requireAlive();
            requireNoLegacyTest();
            if (generationActive || loadedRuntime != null || state == State.LOADING
                    || state == State.UNLOADING) {
                throw new ApiRequests.ApiException(409, "MODEL_LOADED",
                        "Unload the active model before selecting another.");
            }
            if (options.clear) {
                registry.clearSelected();
                state = State.UNLOADED;
                lastError = null;
                log("info", "Model selection cleared.");
                JSONObject result = new JSONObject();
                try {
                    result.put("ok", true);
                    result.put("model", JSONObject.NULL);
                    result.put("state", stateName(state));
                } catch (JSONException ignored) {
                }
                return result;
            }
            ModelEntry entry;
            if (options.id != null && !options.id.isEmpty()) {
                entry = registry.get(options.id);
                if (entry == null) {
                    throw new ApiRequests.ApiException(404, "MODEL_NOT_FOUND",
                            "No registered model has that id.", "id");
                }
                if (!entry.metadataLoaded) {
                    JSONObject inspected = inspectModelLocked(
                            Uri.parse(entry.uri), entry.name, false);
                    if (!inspected.optBoolean("supported", false)) {
                        throw new ApiRequests.ApiException(422, "UNSUPPORTED_ARCHITECTURE",
                                "This model architecture is not supported by the M4 text chat runtime.");
                    }
                    entry = registry.get(entry.id);
                    if (entry == null) {
                        throw new ApiRequests.ApiException(404, "MODEL_NOT_FOUND",
                                "The model disappeared from the registry.", "id");
                    }
                }
                if (!entry.supported) {
                    throw new ApiRequests.ApiException(422, "UNSUPPORTED_ARCHITECTURE",
                            "This model architecture is not supported by the M4 text chat runtime.");
                }
                registry.setSelected(entry.id);
                state = State.SELECTED;
                lastError = null;
                log("info", "Model selected: " + entry.name);
                JSONObject result = new JSONObject();
                try {
                    result.put("ok", true);
                    result.put("model", entry.toJson(true, false));
                    result.put("state", stateName(state));
                } catch (JSONException ignored) {
                }
                return result;
            }
            Uri uri = Uri.parse(options.uri);
            JSONObject inspected = inspectModelLocked(uri, options.name, true);
            if (!inspected.optBoolean("supported", false)) {
                throw new ApiRequests.ApiException(422, "UNSUPPORTED_ARCHITECTURE",
                        "This model architecture is not supported by the M4 text chat runtime.");
            }
            return inspected;
        }
    }

    public JSONObject loadModel(ApiRequests.LoadOptions options) throws ApiRequests.ApiException {
        ModelEntry entry;
        ModelEntry.Settings resolved;
        synchronized (lifecycleLock) {
            requireAlive();
            requireNoLegacyTest();
            if (generationActive) {
                throw new ApiRequests.ApiException(409, "GENERATION_ACTIVE",
                        "Cancel the active generation before loading a model.");
            }
            if (state == State.LOADING || state == State.UNLOADING) {
                throw new ApiRequests.ApiException(409, "MODEL_LOADING",
                        "A model load or unload is already in progress.");
            }
            if (options.id != null && !options.id.isEmpty()) {
                entry = registry.get(options.id);
                if (entry == null) {
                    throw new ApiRequests.ApiException(404, "MODEL_NOT_FOUND",
                            "No registered model has that id.", "id");
                }
                if (loadedRuntime != null && loadedEntry != null
                        && !entry.id.equals(loadedEntry.id)) {
                    throw new ApiRequests.ApiException(409, "MODEL_LOADED",
                            "Unload the current model before loading a different one.");
                }
            } else {
                entry = registry.selectedEntry();
                if (entry == null) {
                    throw new ApiRequests.ApiException(409, "MODEL_NOT_SELECTED",
                            "Select a model before loading.");
                }
            }
            if (entry.uri == null || entry.uri.isEmpty()) {
                throw new ApiRequests.ApiException(422, "MODEL_NOT_FOUND",
                        "The selected model does not have a readable URI.");
            }
            if (!entry.metadataLoaded) {
                inspectModelLocked(Uri.parse(entry.uri), entry.name, false);
                entry = registry.get(entry.id);
                if (entry == null) {
                    throw new ApiRequests.ApiException(404, "MODEL_NOT_FOUND",
                            "The model disappeared from the registry.");
                }
            }
            if (!entry.supported) {
                throw new ApiRequests.ApiException(422, "UNSUPPORTED_ARCHITECTURE",
                        "This model architecture is not supported by the M4 text chat runtime.");
            }
            resolved = resolveSettings(entry, options);
            if (loadedRuntime != null) {
                if (loadedEntry != null && sameSettings(loadedEntry.settings, resolved)) {
                    return currentLoadResponseLocked(loadedEntry);
                }
                throw new ApiRequests.ApiException(409, "RELOAD_REQUIRED",
                        "The model is already loaded with different settings; unload it first.");
            }
            NativeBridge.resetStopModelTest();
            state = State.LOADING;
            lastError = null;
            generationActive = false;
            cancelRequested = false;
        }

        String rawJson;
        try (ParcelFileDescriptor descriptor = appContext.getContentResolver()
                .openFileDescriptor(Uri.parse(entry.uri), "r")) {
            if (descriptor == null) {
                throw new IOException("openFileDescriptor returned null");
            }
            rawJson = NativeBridge.loadRuntimeModel(nativeLibraryDir, descriptor.getFd(),
                    entry.name, resolved.gpuLayers, resolved.contextLength,
                    resolved.batchSize, resolved.microBatchSize, resolved.threads,
                    resolved.requireVulkan);
        } catch (Throwable error) {
            synchronized (lifecycleLock) {
                state = State.ERROR;
                lastError = "Could not read the selected model file: " + error.getMessage();
                ModelEntry current = registry.get(entry.id);
                if (current != null) {
                    current.error = lastError;
                    registry.upsert(current);
                }
                log("error", lastError);
                synchronized (generationWaitLock) {
                    generationWaitLock.notifyAll();
                }
            }
            throw new ApiRequests.ApiException(403, "FILE_ACCESS_DENIED", lastError);
        }

        JSONObject nativeResult;
        try {
            nativeResult = new JSONObject(rawJson);
        } catch (JSONException error) {
            synchronized (lifecycleLock) {
                state = State.ERROR;
                lastError = "Could not parse the native model-load result.";
                log("error", lastError);
            }
            throw new ApiRequests.ApiException(500, "INTERNAL_ERROR", lastError);
        }

        synchronized (lifecycleLock) {
            if (!nativeResult.optBoolean("ok", false)) {
                String code = nativeResult.optString("error_code", "MODEL_LOAD_FAILED");
                String message = nativeResult.optString("error", "Model load failed.");
                state = State.ERROR;
                lastError = message;
                ModelEntry current = registry.get(entry.id);
                if (current != null) {
                    current.error = message;
                    registry.upsert(current);
                }
                log("error", "Model load failed: " + code + ": " + message);
                synchronized (generationWaitLock) {
                    generationWaitLock.notifyAll();
                }
                throw mapNativeError(code, message, nativeResult);
            }
            ModelEntry current = registry.get(entry.id);
            if (current == null) {
                current = entry.copy();
            }
            applyLoadedMetadata(current, nativeResult, resolved);
            current.settingsCustomized = true;
            current.lastUsed = System.currentTimeMillis() / 1000L;
            current.error = "";
            current.supported = true;
            registry.upsert(current);
            registry.setSelected(current.id);
            loadedRuntime = nativeResult;
            loadedEntry = current.copy();
            lastVulkanSplitCount = 0;
            lastVulkanComputeEvidence = false;
            state = State.LOADED;
            lastError = null;
            generationActive = false;
            cancelRequested = false;
            log("info", "Model loaded: " + current.name + " ("
                    + nativeResult.optInt("actual_gpu_layers") + "/"
                    + nativeResult.optInt("loader_denominator") + " GPU layers)");
            synchronized (generationWaitLock) {
                generationWaitLock.notifyAll();
            }
            return buildLoadResponseLocked(current, nativeResult);
        }
    }

    private ModelEntry.Settings resolveSettings(ModelEntry entry, ApiRequests.LoadOptions options)
            throws ApiRequests.ApiException {
        ModelEntry.Settings resolved = entry.settings.copy();
        if (options.gpuLayers != null) {
            resolved.gpuLayers = options.gpuLayers;
        }
        if (options.contextLength != null) {
            resolved.contextLength = options.contextLength;
        }
        if (options.batchSize != null) {
            resolved.batchSize = options.batchSize;
        }
        if (options.microBatchSize != null) {
            resolved.microBatchSize = options.microBatchSize;
        }
        if (options.threads != null) {
            resolved.threads = options.threads;
        }
        if (options.requireVulkan != null) {
            resolved.requireVulkan = options.requireVulkan;
        } else if (options.gpuLayers != null) {
            resolved.requireVulkan = resolved.gpuLayers > 0;
        }
        if (entry.maxGpuLayers <= 0) {
            throw new ApiRequests.ApiException(422, "INVALID_OPTION",
                    "The model layer count is unavailable; inspect or reload the model.");
        }
        if (resolved.gpuLayers < 0 || resolved.gpuLayers > entry.maxGpuLayers) {
            throw new ApiRequests.ApiException(422, "INVALID_OPTION",
                    "gpu_layers must be between 0 and " + entry.maxGpuLayers
                            + " (repeating layers plus the output layer).", "gpu_layers");
        }
        if (resolved.contextLength < 256 || resolved.contextLength > 8192) {
            throw new ApiRequests.ApiException(422, "INVALID_OPTION",
                    "context_length must be between 256 and 8192.", "context_length");
        }
        if (entry.contextLengthTrain > 0
                && resolved.contextLength > entry.contextLengthTrain) {
            throw new ApiRequests.ApiException(422, "INVALID_OPTION",
                    "context_length exceeds the model training context.", "context_length");
        }
        if (resolved.batchSize < 1 || resolved.batchSize > 512
                || resolved.batchSize > resolved.contextLength) {
            throw new ApiRequests.ApiException(422, "INVALID_OPTION",
                    "batch_size must be between 1 and 512 and <= context_length.", "batch_size");
        }
        if (resolved.microBatchSize < 1 || resolved.microBatchSize > resolved.batchSize) {
            throw new ApiRequests.ApiException(422, "INVALID_OPTION",
                    "micro_batch_size must be between 1 and batch_size.", "micro_batch_size");
        }
        if (resolved.threads < 1 || resolved.threads > 8) {
            throw new ApiRequests.ApiException(422, "INVALID_OPTION",
                    "threads must be between 1 and 8.", "threads");
        }
        if (resolved.requireVulkan && resolved.gpuLayers == 0) {
            throw new ApiRequests.ApiException(422, "INVALID_OPTION",
                    "require_vulkan=true requires gpu_layers > 0; use gpu_layers=0 and "
                            + "require_vulkan=false for CPU-only mode.");
        }
        return resolved;
    }

    private static boolean sameSettings(ModelEntry.Settings left, ModelEntry.Settings right) {
        return left.gpuLayers == right.gpuLayers
                && left.contextLength == right.contextLength
                && left.batchSize == right.batchSize
                && left.microBatchSize == right.microBatchSize
                && left.threads == right.threads
                && left.requireVulkan == right.requireVulkan;
    }

    private void applyLoadedMetadata(ModelEntry entry, JSONObject nativeResult,
                                     ModelEntry.Settings settings) {
        applyInspectionMetadata(entry, nativeResult);
        entry.settings = settings.copy();
        entry.metadataLoaded = true;
        entry.supported = true;
        entry.applyRecommendations();
    }

    private JSONObject buildLoadResponseLocked(ModelEntry entry, JSONObject nativeResult) {
        JSONObject response = new JSONObject();
        try {
            response.put("ok", true);
            response.put("state", stateName(state));
            response.put("model", entry.toJson(true, true));
            response.put("runtime", buildRuntimeObject(entry, nativeResult,
                    lastVulkanSplitCount, lastVulkanComputeEvidence));
            response.put("load_ms", nativeResult.optDouble("load_ms"));
            response.put("evidence", nativeResult.optJSONObject("evidence"));
            response.put("warning", nativeResult.optString("warning", ""));
        } catch (JSONException ignored) {
        }
        return response;
    }

    private JSONObject currentLoadResponseLocked(ModelEntry entry) {
        JSONObject response = new JSONObject();
        try {
            response.put("ok", true);
            response.put("state", stateName(state));
            response.put("already_loaded", true);
            response.put("model", entry.toJson(true, true));
            response.put("runtime", buildRuntimeObject(entry, loadedRuntime,
                    lastVulkanSplitCount, lastVulkanComputeEvidence));
            response.put("load_ms", loadedRuntime == null
                    ? JSONObject.NULL : loadedRuntime.optDouble("load_ms"));
            response.put("evidence", loadedRuntime == null
                    ? JSONObject.NULL : loadedRuntime.optJSONObject("evidence"));
            response.put("warning", loadedRuntime == null
                    ? "" : loadedRuntime.optString("warning", ""));
        } catch (JSONException ignored) {
        }
        return response;
    }

    public JSONObject unloadModel() throws ApiRequests.ApiException {
        synchronized (lifecycleLock) {
            requireAlive();
            if (generationActive) {
                throw new ApiRequests.ApiException(409, "GENERATION_ACTIVE",
                        "Cancel the active generation before unloading the model.");
            }
            if (state == State.LOADING || state == State.UNLOADING) {
                throw new ApiRequests.ApiException(409, "MODEL_LOADING",
                        "A model load or unload is already in progress.");
            }
            if (loadedRuntime == null) {
                state = registry.selectedId().isEmpty() ? State.UNLOADED : State.SELECTED;
                JSONObject response = new JSONObject();
                try {
                    response.put("ok", true);
                    response.put("state", stateName(state));
                    response.put("already_unloaded", true);
                    response.put("model_loaded", JSONObject.NULL);
                } catch (JSONException ignored) {
                }
                return response;
            }
            state = State.UNLOADING;
            lastError = null;
        }
        String rawJson;
        try {
            rawJson = NativeBridge.unloadRuntimeModel();
        } catch (Throwable error) {
            rawJson = null;
        }
        synchronized (lifecycleLock) {
            boolean ok = false;
            String code = "UNLOAD_FAILED";
            String message = "Native model unload failed.";
            if (rawJson != null) {
                try {
                    JSONObject nativeResult = new JSONObject(rawJson);
                    ok = nativeResult.optBoolean("ok", false);
                    if (!ok) {
                        code = nativeResult.optString("error_code", code);
                        message = nativeResult.optString("error", message);
                    }
                } catch (JSONException ignored) {
                }
            } else {
                message = "Native model unload call failed.";
            }
            if (!ok) {
                state = State.ERROR;
                lastError = message;
                log("error", "Model unload failed: " + code + ": " + message);
                throw new ApiRequests.ApiException(500, code, message);
            }
            loadedRuntime = null;
            loadedEntry = null;
            lastVulkanSplitCount = 0;
            lastVulkanComputeEvidence = false;
            state = registry.selectedId().isEmpty() ? State.UNLOADED : State.SELECTED;
            lastError = null;
            log("info", "Model unloaded; native context, sampler, model and file released.");
            synchronized (generationWaitLock) {
                generationWaitLock.notifyAll();
            }
            JSONObject response = new JSONObject();
            try {
                response.put("ok", true);
                response.put("state", stateName(state));
                response.put("already_unloaded", false);
                response.put("model_loaded", JSONObject.NULL);
            } catch (JSONException ignored) {
            }
            return response;
        }
    }

    public GenerationTicket beginChat(ApiRequests.ChatRequest request, String requestId)
            throws ApiRequests.ApiException {
        GenerationTicket ticket = reserveGeneration(requestId, "chat", request.options);
        boolean nativeStarted = false;
        try {
            ModelEntry loaded = ticket.modelEntry;
            if (request.model != null && !request.model.isEmpty()
                    && !"current".equals(request.model)) {
                if (!request.model.equals(loaded.id) && !request.model.equals(loaded.name)) {
                    throw new ApiRequests.ApiException(404, "MODEL_NOT_FOUND",
                            "The requested model is not the loaded model.", "model");
                }
            }
            List<ApiRequests.ChatMessage> working = new ArrayList<>(request.messages);
            int trimmed = 0;
            String templateSource = "model_metadata";
            while (true) {
                if (cancelRequested) {
                    throw new ApiRequests.ApiException(409, "GENERATION_CANCELLED",
                            "Generation cancelled before prompt evaluation.");
                }
                PromptResult promptResult = buildChatPrompt(working);
                templateSource = promptResult.templateSource;
                String beginJson = NativeBridge.beginGeneration(
                        promptResult.prompt, request.options.maxTokens,
                        request.options.topK, request.options.topP, request.options.minP,
                        request.options.temperature, request.options.seed,
                        request.options.repeatLastN, request.options.repeatPenalty);
                JSONObject begin = new JSONObject(beginJson);
                if (begin.optBoolean("ok", false)) {
                    nativeStarted = true;
                    if (cancelRequested) {
                        NativeBridge.requestStopModelTest();
                        drainNativeGeneration();
                        nativeStarted = false;
                        throw new ApiRequests.ApiException(409, "GENERATION_CANCELLED",
                                "Generation cancelled during prompt evaluation.");
                    }
                    fillTicketAfterBegin(ticket, begin, trimmed, templateSource, request.options);
                    log("info", "Generation started: " + requestId + " (chat, prompt "
                            + ticket.promptTokens + " tokens)");
                    return ticket;
                }
                String code = begin.optString("error_code", "GENERATION_BEGIN_FAILED");
                if ("CONTEXT_OVERFLOW".equals(code)) {
                    int removeIndex = findOldestRemovable(working);
                    if (removeIndex >= 0) {
                        working.remove(removeIndex);
                        trimmed++;
                        continue;
                    }
                    throw new ApiRequests.ApiException(422, "CONTEXT_OVERFLOW",
                            "The conversation does not fit the loaded context.",
                            "messages", begin);
                }
                if ("CANCELLED".equals(code)) {
                    throw new ApiRequests.ApiException(409, "GENERATION_CANCELLED",
                            "Generation cancelled before prompt evaluation.");
                }
                throw mapNativeError(code, begin.optString("error",
                        "Generation setup failed."), begin);
            }
        } catch (ApiRequests.ApiException error) {
            if (nativeStarted) {
                try {
                    NativeBridge.requestStopModelTest();
                    drainNativeGeneration();
                } catch (Throwable ignored) {
                }
            }
            settleGenerationFailure();
            throw error;
        } catch (Throwable error) {
            if (nativeStarted) {
                try {
                    NativeBridge.requestStopModelTest();
                    drainNativeGeneration();
                } catch (Throwable ignored) {
                }
            }
            settleGenerationFailure();
            throw new ApiRequests.ApiException(500, "INTERNAL_ERROR",
                    "Generation setup failed.");
        }
    }

    public GenerationTicket beginRaw(ApiRequests.GenerateRequest request, String requestId)
            throws ApiRequests.ApiException {
        GenerationTicket ticket = reserveGeneration(requestId, "generate", request.options);
        boolean nativeStarted = false;
        try {
            if (cancelRequested) {
                throw new ApiRequests.ApiException(409, "GENERATION_CANCELLED",
                        "Generation cancelled before prompt evaluation.");
            }
            String beginJson = NativeBridge.beginGeneration(
                    request.prompt, request.options.maxTokens, request.options.topK,
                    request.options.topP, request.options.minP, request.options.temperature,
                    request.options.seed, request.options.repeatLastN,
                    request.options.repeatPenalty);
            JSONObject begin = new JSONObject(beginJson);
            if (!begin.optBoolean("ok", false)) {
                String code = begin.optString("error_code", "GENERATION_BEGIN_FAILED");
                if ("CONTEXT_OVERFLOW".equals(code)) {
                    throw new ApiRequests.ApiException(422, "CONTEXT_OVERFLOW",
                            "The prompt does not fit the loaded context.", "prompt", begin);
                }
                if ("CANCELLED".equals(code)) {
                    throw new ApiRequests.ApiException(409, "GENERATION_CANCELLED",
                            "Generation cancelled before prompt evaluation.");
                }
                throw mapNativeError(code, begin.optString("error",
                        "Generation setup failed."), begin);
            }
            nativeStarted = true;
            if (cancelRequested) {
                NativeBridge.requestStopModelTest();
                drainNativeGeneration();
                nativeStarted = false;
                throw new ApiRequests.ApiException(409, "GENERATION_CANCELLED",
                        "Generation cancelled during prompt evaluation.");
            }
            fillTicketAfterBegin(ticket, begin, 0, "raw", request.options);
            log("info", "Generation started: " + requestId + " (raw, prompt "
                    + ticket.promptTokens + " tokens)");
            return ticket;
        } catch (ApiRequests.ApiException error) {
            if (nativeStarted) {
                try {
                    NativeBridge.requestStopModelTest();
                    drainNativeGeneration();
                } catch (Throwable ignored) {
                }
            }
            settleGenerationFailure();
            throw error;
        } catch (Throwable error) {
            if (nativeStarted) {
                try {
                    NativeBridge.requestStopModelTest();
                    drainNativeGeneration();
                } catch (Throwable ignored) {
                }
            }
            settleGenerationFailure();
            throw new ApiRequests.ApiException(500, "INTERNAL_ERROR",
                    "Generation setup failed.");
        }
    }

    private GenerationTicket reserveGeneration(String requestId, String kind,
                                               ApiRequests.GenerationOptions options)
            throws ApiRequests.ApiException {
        GenerationTicket ticket = new GenerationTicket();
        synchronized (lifecycleLock) {
            requireAlive();
            if (loadedRuntime == null || loadedEntry == null || state != State.LOADED) {
                throw new ApiRequests.ApiException(409, "MODEL_NOT_LOADED",
                        "Load a model before generating.");
            }
            requireNoLegacyTest();
            if (generationActive) {
                throw new ApiRequests.ApiException(409, "GENERATION_ACTIVE",
                        "A generation is already active.");
            }
            NativeBridge.resetStopModelTest();
            generationActive = true;
            cancelRequested = false;
            state = State.GENERATING;
            lastRequestId = requestId;
            ticket.requestId = requestId;
            ticket.kind = kind;
            ticket.startNanos = System.nanoTime();
            ticket.startedAtEpoch = System.currentTimeMillis() / 1000.0;
            ticket.options = options;
            ticket.settings = loadedEntry.settings.copy();
            ticket.modelEntry = loadedEntry.copy();
            ticket.stopSequences = options.stop == null
                    ? Collections.emptyList() : new ArrayList<>(options.stop);
            ticket.maxTokens = options.maxTokens;
            ticket.stream = options.stream;
            ticket.includeUsage = options.includeUsage;
        }
        return ticket;
    }

    private void fillTicketAfterBegin(GenerationTicket ticket, JSONObject begin, int trimmed,
                                      String templateSource,
                                      ApiRequests.GenerationOptions options) {
        ticket.promptTokens = begin.optInt("prompt_tokens");
        ticket.promptEvalMs = begin.optDouble("prompt_eval_ms");
        ticket.promptTps = begin.optDouble("prompt_tokens_per_second");
        ticket.messagesTrimmed = trimmed;
        ticket.templateSource = templateSource;
        ticket.maxTokens = options.maxTokens;
        ticket.generationStartNanos = System.nanoTime();
        ticket.generationStartedAtEpoch = System.currentTimeMillis() / 1000.0;
        if (trimmed > 0) {
            log("info", "Generation history trimmed: " + trimmed
                    + " oldest messages removed to fit the context.");
        }
        if ("fallback_chatml".equals(templateSource)) {
            log("warn", "Chat prompt used the built-in ChatML fallback because the "
                    + "model template was unavailable or unsupported.");
        }
        updateActiveMetrics(ticket, 0, -1L);
    }

    private PromptResult buildChatPrompt(List<ApiRequests.ChatMessage> messages)
            throws ApiRequests.ApiException {
        String[] roles = new String[messages.size()];
        String[] contents = new String[messages.size()];
        for (int index = 0; index < messages.size(); index++) {
            roles[index] = messages.get(index).role;
            contents[index] = messages.get(index).content;
        }
        String templateJson;
        try {
            templateJson = NativeBridge.applyChatTemplate(roles, contents, true);
        } catch (Throwable error) {
            throw new ApiRequests.ApiException(500, "CHAT_TEMPLATE_FAILED",
                    "Native chat template call failed.");
        }
        JSONObject templateResult;
        try {
            templateResult = new JSONObject(templateJson);
        } catch (JSONException error) {
            templateResult = new JSONObject();
        }
        if (templateResult.optBoolean("ok", false)) {
            String prompt = templateResult.optString("prompt", "");
            if (!prompt.isEmpty()) {
                return new PromptResult(prompt, "model_metadata");
            }
        }
        String code = templateResult.optString("error_code", "CHAT_TEMPLATE_FAILED");
        if ("MODEL_NOT_LOADED".equals(code)) {
            throw new ApiRequests.ApiException(409, "MODEL_NOT_LOADED",
                    "The model is no longer loaded.");
        }
        return new PromptResult(buildChatMlFallback(messages), "fallback_chatml");
    }

    private static String buildChatMlFallback(List<ApiRequests.ChatMessage> messages) {
        StringBuilder prompt = new StringBuilder();
        for (ApiRequests.ChatMessage message : messages) {
            prompt.append("<|im_start|>").append(message.role).append("\n")
                    .append(message.content).append("<|im_end|>\n");
        }
        prompt.append("<|im_start|>assistant\n");
        return prompt.toString();
    }

    private static int findOldestRemovable(List<ApiRequests.ChatMessage> messages) {
        for (int index = 0; index < messages.size() - 1; index++) {
            if (!"system".equals(messages.get(index).role)) {
                return index;
            }
        }
        return -1;
    }

    public GenerationOutcome consumeGeneration(GenerationTicket ticket, GenerationSink sink)
            throws ApiRequests.ApiException {
        if (ticket == null) {
            throw new ApiRequests.ApiException(409, "NO_ACTIVE_GENERATION",
                    "No generation ticket was supplied.");
        }
        synchronized (ticket) {
            if (ticket.consumed) {
                throw new ApiRequests.ApiException(409, "NO_ACTIVE_GENERATION",
                        "The generation ticket has already been consumed.");
            }
            ticket.consumed = true;
        }
        if (!generationActive) {
            throw new ApiRequests.ApiException(409, "NO_ACTIVE_GENERATION",
                    "No generation is active.");
        }

        GenerationOutcome outcome = new GenerationOutcome();
        StringBuilder fullText = new StringBuilder();
        StopFilter stopFilter = new StopFilter(ticket.stopSequences);
        long firstTokenNanos = -1L;
        boolean nativeFinished = false;
        boolean sinkFailed = false;
        String nativeStopReason = "";
        String nativeErrorCode = "";
        String nativeErrorMessage = "";
        int generatedCount = 0;
        int vulkanSplitCount = 0;
        boolean vulkanComputeEvidence = false;
        boolean eog = false;

        try {
            while (!nativeFinished) {
                if (cancelRequested) {
                    try {
                        NativeBridge.requestStopModelTest();
                    } catch (Throwable ignored) {
                    }
                }
                String stepJson;
                try {
                    stepJson = NativeBridge.nextToken();
                } catch (Throwable error) {
                    nativeErrorCode = "INTERNAL_ERROR";
                    nativeErrorMessage = "Native token step failed.";
                    cancelRequested = true;
                    break;
                }
                JSONObject step;
                try {
                    step = new JSONObject(stepJson);
                } catch (JSONException error) {
                    nativeErrorCode = "INTERNAL_ERROR";
                    nativeErrorMessage = "Could not parse the native token step.";
                    cancelRequested = true;
                    break;
                }
                if (!step.optBoolean("ok", false)) {
                    nativeErrorCode = step.optString("error_code", "GENERATION_FAILED");
                    nativeErrorMessage = step.optString("error", "Generation failed.");
                }
                generatedCount = Math.max(generatedCount, step.optInt("generated_count", 0));
                vulkanSplitCount = step.optInt("vulkan_split_count", vulkanSplitCount);
                vulkanComputeEvidence = step.optBoolean("vulkan_compute_evidence",
                        vulkanComputeEvidence);
                eog = eog || step.optBoolean("eog", false);
                String piece = step.optString("piece", "");
                if (!piece.isEmpty()) {
                    String safe = stopFilter.add(piece);
                    if (!safe.isEmpty()) {
                        fullText.append(safe);
                        if (firstTokenNanos < 0L) {
                            firstTokenNanos = System.nanoTime();
                        }
                        if (!sinkFailed && sink != null) {
                            try {
                                sink.onDelta(safe);
                            } catch (IOException error) {
                                sinkFailed = true;
                                cancelRequested = true;
                                try {
                                    NativeBridge.requestStopModelTest();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                    if (stopFilter.matched && !cancelRequested) {
                        cancelRequested = true;
                        synchronized (lifecycleLock) {
                            if (state == State.GENERATING) {
                                state = State.CANCELLING;
                            }
                        }
                        try {
                            NativeBridge.requestStopModelTest();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                updateActiveMetrics(ticket, generatedCount, firstTokenNanos);
                if (step.optBoolean("finished", false)) {
                    nativeFinished = true;
                    nativeStopReason = step.optString("stop_reason", "");
                    break;
                }
                if (!step.optBoolean("ok", false)) {
                    cancelRequested = true;
                    try {
                        NativeBridge.requestStopModelTest();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable error) {
            nativeErrorCode = "INTERNAL_ERROR";
            nativeErrorMessage = "Generation loop failed: " + error.getClass().getSimpleName();
            cancelRequested = true;
            try {
                NativeBridge.requestStopModelTest();
            } catch (Throwable ignored) {
            }
        } finally {
            if (!nativeFinished) {
                try {
                    drainNativeGeneration();
                } catch (Throwable ignored) {
                }
            }
            if (!stopFilter.matched) {
                String tail = stopFilter.flush();
                if (!tail.isEmpty()) {
                    fullText.append(tail);
                    if (firstTokenNanos < 0L) {
                        firstTokenNanos = System.nanoTime();
                    }
                    if (!sinkFailed && sink != null) {
                        try {
                            sink.onDelta(tail);
                        } catch (IOException error) {
                            sinkFailed = true;
                        }
                    }
                }
            }
            long endNanos = System.nanoTime();
            double totalElapsedMs = (endNanos - ticket.startNanos) / 1e6;
            double generationMs = ticket.generationStartNanos > 0L
                    ? (endNanos - ticket.generationStartNanos) / 1e6 : 0.0;
            double ttftMs = firstTokenNanos > 0L
                    ? (firstTokenNanos - ticket.startNanos) / 1e6 : -1.0;
            double generationTps = generatedCount > 0 && generationMs > 0.0
                    ? generatedCount * 1000.0 / generationMs : -1.0;

            String stopReason;
            if (!nativeErrorCode.isEmpty()) {
                stopReason = "error";
            } else if (stopFilter.matched) {
                stopReason = "stop_sequence";
            } else if (sinkFailed) {
                stopReason = "client_disconnected";
            } else if (cancelRequested) {
                stopReason = "cancelled";
            } else if (!nativeStopReason.isEmpty()) {
                stopReason = nativeStopReason;
            } else {
                stopReason = eog ? "eog" : "max_tokens";
            }
            String finishReason = "max_tokens".equals(stopReason) ? "length" : "stop";

            outcome.ok = nativeErrorCode.isEmpty();
            outcome.errorCode = nativeErrorCode;
            outcome.errorMessage = nativeErrorMessage;
            outcome.fullText = fullText.toString();
            outcome.promptTokens = ticket.promptTokens;
            outcome.generatedTokens = generatedCount;
            outcome.promptEvalMs = ticket.promptEvalMs;
            outcome.promptTps = ticket.promptTps;
            outcome.ttftMs = ttftMs;
            outcome.generationMs = generationMs;
            outcome.generationTps = generationTps;
            outcome.totalElapsedMs = totalElapsedMs;
            outcome.stopReason = stopReason;
            outcome.finishReason = finishReason;
            outcome.messagesTrimmed = ticket.messagesTrimmed;
            outcome.templateSource = ticket.templateSource;
            outcome.vulkanSplitCount = vulkanSplitCount;
            outcome.vulkanComputeEvidence = vulkanComputeEvidence;
            outcome.clientDisconnected = sinkFailed;
            outcome.requestId = ticket.requestId;
            outcome.kind = ticket.kind;
            outcome.modelId = ticket.modelEntry == null ? "" : ticket.modelEntry.id;
            outcome.modelName = ticket.modelEntry == null ? "" : ticket.modelEntry.name;
            outcome.startedAt = ticket.startedAtEpoch;
            outcome.finishedAt = System.currentTimeMillis() / 1000.0;
            outcome.configJson = ticket.options == null
                    ? new JSONObject() : ticket.options.configJson(ticket.settings);
            lastVulkanSplitCount = vulkanSplitCount;
            lastVulkanComputeEvidence = vulkanComputeEvidence;
            outcome.modelRuntimeJson = buildRuntimeObject(ticket.modelEntry, loadedRuntime,
                    lastVulkanSplitCount, lastVulkanComputeEvidence);
            outcome.memoryJson = buildMemoryObject(loadedRuntime);

            synchronized (lifecycleLock) {
                generationActive = false;
                cancelRequested = false;
                State next = loadedRuntime != null ? State.LOADED
                        : (registry.selectedId().isEmpty() ? State.UNLOADED : State.SELECTED);
                state = next;
            }
            performance.setLast(outcome.lastRecordJson());
            performance.clearActive();
            if (outcome.ok) {
                log("info", "Generation finished: " + ticket.requestId + " ("
                        + outcome.generatedTokens + " tokens, " + outcome.stopReason + ")");
            } else {
                log("error", "Generation failed: " + ticket.requestId + " "
                        + outcome.errorCode + ": " + outcome.errorMessage);
            }
            synchronized (generationWaitLock) {
                generationWaitLock.notifyAll();
            }
        }
        return outcome;
    }

    public void abortTicket(GenerationTicket ticket) {
        if (ticket == null) {
            return;
        }
        synchronized (ticket) {
            if (ticket.consumed) {
                return;
            }
            ticket.consumed = true;
        }
        cancelRequested = true;
        try {
            NativeBridge.requestStopModelTest();
        } catch (Throwable ignored) {
        }
        try {
            drainNativeGeneration();
        } catch (Throwable ignored) {
        }
        settleGenerationFailure();
    }

    private void drainNativeGeneration() {
        try {
            NativeBridge.requestStopModelTest();
        } catch (Throwable ignored) {
        }
        for (int index = 0; index < 10000; index++) {
            try {
                String stepJson = NativeBridge.nextToken();
                JSONObject step = new JSONObject(stepJson);
                if (step.optBoolean("finished", false) || !step.optBoolean("ok", true)) {
                    return;
                }
            } catch (Throwable error) {
                return;
            }
        }
    }

    private void settleGenerationFailure() {
        synchronized (lifecycleLock) {
            generationActive = false;
            cancelRequested = false;
            State next = loadedRuntime != null ? State.LOADED
                    : (registry.selectedId().isEmpty() ? State.UNLOADED : State.SELECTED);
            state = next;
        }
        performance.clearActive();
        synchronized (generationWaitLock) {
            generationWaitLock.notifyAll();
        }
    }

    private void updateActiveMetrics(GenerationTicket ticket, int generatedCount,
                                     long firstTokenNanos) {
        JSONObject active = new JSONObject();
        try {
            long now = System.nanoTime();
            double elapsedMs = (now - ticket.startNanos) / 1e6;
            double generationElapsedMs = ticket.generationStartNanos > 0L
                    ? (now - ticket.generationStartNanos) / 1e6 : 0.0;
            double rollingTps = generatedCount > 0 && generationElapsedMs > 0.0
                    ? generatedCount * 1000.0 / generationElapsedMs : -1.0;
            active.put("request_id", ticket.requestId);
            active.put("kind", ticket.kind);
            active.put("model_id", ticket.modelEntry == null ? "" : ticket.modelEntry.id);
            active.put("prompt_tokens", ticket.promptTokens);
            active.put("generated_tokens", generatedCount);
            active.put("elapsed_ms", elapsedMs);
            active.put("rolling_tokens_per_second",
                    rollingTps >= 0.0 ? rollingTps : JSONObject.NULL);
            active.put("ttft_ms", firstTokenNanos > 0L
                    ? (firstTokenNanos - ticket.startNanos) / 1e6 : JSONObject.NULL);
            active.put("generation_started_at", ticket.generationStartedAtEpoch);
            active.put("stop_reason", JSONObject.NULL);
        } catch (JSONException ignored) {
        }
        performance.setActive(active);
    }

    public JSONObject cancelGeneration() throws ApiRequests.ApiException {
        synchronized (lifecycleLock) {
            if (!generationActive) {
                throw new ApiRequests.ApiException(409, "NO_ACTIVE_GENERATION",
                        "No generation is active.");
            }
            cancelRequested = true;
            if (state == State.GENERATING) {
                state = State.CANCELLING;
            }
        }
        try {
            NativeBridge.requestStopModelTest();
        } catch (Throwable ignored) {
        }
        log("info", "Generation cancellation requested.");
        JSONObject response = new JSONObject();
        try {
            response.put("ok", true);
            response.put("cancelled", true);
            response.put("generation_active", generationActive);
        } catch (JSONException ignored) {
        }
        return response;
    }

    public JSONObject resetContext() throws ApiRequests.ApiException {
        synchronized (lifecycleLock) {
            requireAlive();
            if (generationActive) {
                throw new ApiRequests.ApiException(409, "GENERATION_ACTIVE",
                        "Cancel the active generation before resetting the context.");
            }
            if (loadedRuntime == null) {
                throw new ApiRequests.ApiException(409, "MODEL_NOT_LOADED",
                        "Load a model before resetting the context.");
            }
            String rawJson;
            try {
                rawJson = NativeBridge.resetRuntimeContext();
            } catch (Throwable error) {
                throw new ApiRequests.ApiException(500, "INTERNAL_ERROR",
                        "Native context reset failed.");
            }
            JSONObject nativeResult;
            try {
                nativeResult = new JSONObject(rawJson);
            } catch (JSONException error) {
                throw new ApiRequests.ApiException(500, "INTERNAL_ERROR",
                        "Could not parse the native context reset result.");
            }
            if (!nativeResult.optBoolean("ok", false)) {
                throw mapNativeError(nativeResult.optString("error_code", "CONTEXT_RESET_FAILED"),
                        nativeResult.optString("error", "Context reset failed."), nativeResult);
            }
            JSONObject response = new JSONObject();
            try {
                response.put("ok", true);
                response.put("context_reset", true);
            } catch (JSONException ignored) {
            }
            return response;
        }
    }

    private ApiRequests.ApiException mapNativeError(String code, String message,
                                                    JSONObject extra) {
        int status;
        String resolvedCode = code == null || code.isEmpty()
                ? "NATIVE_ERROR" : code;
        if ("INVALID_OPTION".equals(code) || "INVALID_PARAMETER".equals(code)
                || "UNSUPPORTED_ARCHITECTURE".equals(code)
                || "GPU_OFFLOAD_NOT_ACHIEVED".equals(code)
                || "GPU_OFFLOAD_NOT_VERIFIED".equals(code)) {
            status = 422;
        } else if ("VULKAN_REQUIRED".equals(code) || "VULKAN_UNAVAILABLE".equals(code)
                || "BACKEND_NOT_READY".equals(code)) {
            status = 503;
        } else if ("MODEL_LOADED".equals(code) || "GENERATION_ACTIVE".equals(code)
                || "MODEL_NOT_LOADED".equals(code) || "MODEL_LOADING".equals(code)
                || "NO_ACTIVE_GENERATION".equals(code)) {
            status = 409;
        } else if ("CANCELLED".equals(code)) {
            status = 409;
            resolvedCode = "GENERATION_CANCELLED";
        } else if ("FILE_OPEN_FAILED".equals(code)) {
            status = 403;
            resolvedCode = "FILE_ACCESS_DENIED";
        } else {
            status = 500;
        }
        return new ApiRequests.ApiException(status, resolvedCode,
                message == null || message.isEmpty() ? "Native operation failed." : message,
                null, extra);
    }

    // ---------------------------------------------------------------- status --

    private boolean backendVulkanAvailable() {
        BackendResult backend = ProbeState.backendResult;
        if (backend != null && backend.vulkanPluginLoaded
                && backend.vulkanDeviceEnumerated) {
            return true;
        }
        JSONObject runtime = loadedRuntime;
        return runtime != null && runtime.optBoolean("vulkan_device_selected", false);
    }

    private boolean backendInitialized() {
        BackendResult backend = ProbeState.backendResult;
        return (backend != null && backend.backendInitialized) || loadedRuntime != null;
    }

    public JSONObject statusJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("service", "mali-ai-workstation");
            out.put("version", VERSION);
            out.put("state", stateName(state));
            out.put("server_running", ProbeState.serverRunning);
            out.put("backend_initialized", backendInitialized());
            out.put("vulkan_available", backendVulkanAvailable());
            BackendResult backend = ProbeState.backendResult;
            out.put("vulkan_plugin_loaded", backend != null && backend.vulkanPluginLoaded);
            out.put("cpu_plugin_loaded", backend != null && backend.cpuPluginLoaded);
            ModelEntry selected = registry.selectedEntry();
            ModelEntry loaded = loadedEntry;
            out.put("model_selected", selected == null ? JSONObject.NULL
                    : selected.toJson(true, loaded != null
                    && loaded.id.equals(selected.id)));
            out.put("model_loaded", loaded == null || loadedRuntime == null
                    ? JSONObject.NULL
                    : buildRuntimeObject(loaded, loadedRuntime, lastVulkanSplitCount,
                    lastVulkanComputeEvidence));
            out.put("context_ready", loadedRuntime != null);
            out.put("generation_active", generationActive);
            out.put("cancellation_requested", cancelRequested);
            out.put("unloading", state == State.UNLOADING);
            out.put("last_error", lastError == null ? JSONObject.NULL : lastError);
            out.put("last_request_id", lastRequestId == null
                    ? JSONObject.NULL : lastRequestId);
            ModelEntry settingsEntry = loaded != null ? loaded : selected;
            out.put("settings", settingsEntry == null
                    ? JSONObject.NULL : settingsEntry.settings.toJson());
        } catch (JSONException ignored) {
        }
        return out;
    }

    public JSONObject healthJson() {
        JSONObject out = new JSONObject();
        try {
            ProbeResult result = ProbeState.result;
            BackendResult backend = ProbeState.backendResult;
            boolean loaderOk = result != null && result.loaderOk;
            boolean instanceOk = result != null && result.instanceOk;
            boolean enumerationOk = result != null && result.enumerationOk;
            boolean maliDevice = result != null && result.maliDeviceIdentified;
            boolean maliG615Mc2 = result != null && result.maliG615Mc2Identified;
            int deviceCount = result == null ? 0 : result.deviceCount;
            boolean androidProbePass = loaderOk && instanceOk && enumerationOk && maliG615Mc2;
            out.put("ok", true);
            out.put("service", "mali-ai-workstation");
            out.put("version", VERSION);
            out.put("api_version", API_VERSION);
            out.put("android_vulkan_probe_pass", androidProbePass);
            out.put("probe", curatedProbeJson(result));
            out.put("backend", curatedBackendJson(backend, result));
            JSONObject engine = new JSONObject();
            engine.put("state", stateName(state));
            engine.put("model_id", loadedEntry == null ? JSONObject.NULL : loadedEntry.id);
            engine.put("model_name", loadedEntry == null ? JSONObject.NULL : loadedEntry.name);
            engine.put("model_loaded", loadedRuntime != null);
            engine.put("generation_active", generationActive);
            engine.put("vulkan_available", backendVulkanAvailable());
            out.put("engine", engine);
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static JSONObject curatedProbeJson(ProbeResult result) {
        JSONObject out = new JSONObject();
        try {
            if (result == null) {
                out.put("available", false);
                return out;
            }
            out.put("available", true);
            out.put("loader_ok", result.loaderOk);
            out.put("instance_ok", result.instanceOk);
            out.put("enumeration_ok", result.enumerationOk);
            out.put("mali_device_identified", result.maliDeviceIdentified);
            out.put("mali_g615_mc2_identified", result.maliG615Mc2Identified);
            out.put("device_count", result.deviceCount);
            JSONArray devices = new JSONArray();
            for (ProbeResult.DeviceInfo device : result.devices) {
                JSONObject item = new JSONObject();
                item.put("name", device.name);
                item.put("vendor_id", device.vendorId);
                item.put("device_id", device.deviceId);
                item.put("api_version", device.apiVersion);
                item.put("device_type", device.deviceType);
                item.put("software", device.software);
                item.put("mali", device.mali);
                item.put("mali_g615", device.maliG615);
                item.put("mali_g615_mc2", device.maliG615Mc2);
                devices.put(item);
            }
            out.put("devices", devices);
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static JSONObject curatedBackendJson(BackendResult backend, ProbeResult probe) {
        JSONObject out = new JSONObject();
        try {
            if (backend == null) {
                out.put("available", false);
                return out;
            }
            out.put("available", true);
            out.put("libraries_loaded", backend.librariesLoaded);
            out.put("backend_initialized", backend.backendInitialized);
            out.put("plugins_loaded", backend.pluginsLoaded);
            out.put("vulkan_plugin_loaded", backend.vulkanPluginLoaded);
            out.put("cpu_plugin_loaded", backend.cpuPluginLoaded);
            out.put("vulkan_device_enumerated", backend.vulkanDeviceEnumerated);
            out.put("mali_device_backend_match", backend.matchesMaliDevice(probe));
            out.put("gpu_offload_supported", backend.gpuOffloadSupported == null
                    ? JSONObject.NULL : backend.gpuOffloadSupported);
            BackendResult.Device vulkan = backend.firstVulkanDevice();
            out.put("ggml_vulkan_device_name", vulkan == null ? "" : vulkan.name);
            out.put("ggml_vulkan_device_description",
                    vulkan == null ? "" : vulkan.description);
        } catch (JSONException ignored) {
        }
        return out;
    }

    public JSONObject devicesJson() {
        JSONObject out = new JSONObject();
        try {
            ProbeResult result = ProbeState.result;
            BackendResult backend = ProbeState.backendResult;
            out.put("ok", true);
            out.put("android_probe", curatedProbeJson(result));
            out.put("backend", curatedBackendJson(backend, result));
            JSONArray devices = new JSONArray();
            if (backend != null) {
                for (BackendResult.Device device : backend.devices) {
                    JSONObject item = new JSONObject();
                    item.put("registry", device.registry);
                    item.put("name", device.name);
                    item.put("description", device.description);
                    item.put("type", device.type);
                    item.put("memory_free", device.memoryFree);
                    item.put("memory_total", device.memoryTotal);
                    item.put("vulkan", device.vulkan);
                    devices.put(item);
                }
            }
            out.put("devices", devices);
            BackendResult.Device vulkan = backend == null
                    ? null : backend.firstVulkanDevice();
            if (vulkan == null) {
                out.put("selected_vulkan_device", JSONObject.NULL);
            } else {
                JSONObject selected = new JSONObject();
                selected.put("name", vulkan.name);
                selected.put("description", vulkan.description);
                selected.put("type", vulkan.type);
                out.put("selected_vulkan_device", selected);
            }
            out.put("vulkan_required_available", backend != null
                    && backend.vulkanPluginLoaded && backend.vulkanDeviceEnumerated);
            out.put("cpu_only_available", backend != null && backend.cpuPluginLoaded);
        } catch (JSONException ignored) {
        }
        return out;
    }

    public JSONObject modelsJson() {
        JSONObject out = new JSONObject();
        try {
            String selectedId = registry.selectedId();
            String loadedId = loadedEntry == null ? "" : loadedEntry.id;
            JSONArray models = new JSONArray();
            for (ModelEntry entry : registry.list()) {
                boolean selected = entry.id.equals(selectedId);
                boolean loaded = entry.id.equals(loadedId) && loadedRuntime != null;
                models.put(entry.toJson(selected, loaded));
            }
            out.put("ok", true);
            out.put("models", models);
            out.put("selected_model_id", selectedId.isEmpty() ? JSONObject.NULL : selectedId);
            out.put("loaded_model_id", loadedId.isEmpty() ? JSONObject.NULL : loadedId);
        } catch (JSONException ignored) {
        }
        return out;
    }

    public JSONObject currentModelJson() {
        JSONObject out = new JSONObject();
        try {
            ModelEntry loaded = loadedEntry;
            ModelEntry selected = registry.selectedEntry();
            out.put("ok", true);
            if (loaded != null && loadedRuntime != null) {
                out.put("loaded", true);
                out.put("model", loaded.toJson(true, true));
            } else if (selected != null) {
                out.put("loaded", false);
                out.put("model", selected.toJson(true, false));
            } else {
                out.put("loaded", false);
                out.put("model", JSONObject.NULL);
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    public JSONObject performanceJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("source", "android-native");
            String active = performance.activeJson();
            out.put("active", active == null ? JSONObject.NULL : new JSONObject(active));
            String last = performance.lastJson();
            out.put("last", last == null ? JSONObject.NULL : new JSONObject(last));
        } catch (JSONException ignored) {
        }
        return out;
    }

    public JSONObject logsJson(int limit) {
        int bounded = Math.max(1, Math.min(limit, 500));
        JSONObject out = new JSONObject();
        try {
            JSONArray array = buildLogsArray(bounded);
            out.put("ok", true);
            out.put("logs", array);
            out.put("count", array.length());
        } catch (JSONException ignored) {
        }
        return out;
    }

    private JSONArray buildLogsArray(int limit) {
        JSONArray combined = new JSONArray();
        try {
            List<Diagnostics.Entry> entries = diagnostics.snapshot(limit);
            for (Diagnostics.Entry entry : entries) {
                JSONObject item = new JSONObject();
                item.put("ts", entry.timestamp);
                item.put("source", entry.source);
                item.put("level", entry.level);
                item.put("message", Redactor.redact(entry.message, ProbeState.token,
                        nativeLibraryDir));
                combined.put(item);
            }
            String nativeJson = NativeBridge.getNativeLogs(limit);
            JSONObject nativeObject = new JSONObject(nativeJson);
            JSONArray nativeLogs = nativeObject.optJSONArray("logs");
            if (nativeLogs != null) {
                double now = System.currentTimeMillis() / 1000.0;
                for (int index = 0; index < nativeLogs.length(); index++) {
                    JSONObject item = new JSONObject();
                    item.put("ts", now);
                    item.put("source", "android");
                    item.put("level", "info");
                    item.put("message", Redactor.redact(nativeLogs.optString(index),
                            ProbeState.token, nativeLibraryDir));
                    combined.put(item);
                }
            }
        } catch (Throwable ignored) {
        }
        if (combined.length() > limit) {
            JSONArray trimmed = new JSONArray();
            int start = combined.length() - limit;
            for (int index = start; index < combined.length(); index++) {
                try {
                    trimmed.put(combined.get(index));
                } catch (JSONException ignored) {
                }
            }
            return trimmed;
        }
        return combined;
    }

    public JSONObject diagnosticsJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("service", "mali-ai-workstation");
            out.put("version", VERSION);
            out.put("api_version", API_VERSION);
            out.put("state", stateName(state));
            out.put("last_error", lastError == null ? JSONObject.NULL : lastError);
            out.put("last_request_id", lastRequestId == null
                    ? JSONObject.NULL : lastRequestId);

            JSONObject engine = new JSONObject();
            engine.put("server_running", ProbeState.serverRunning);
            engine.put("backend_initialized", backendInitialized());
            engine.put("vulkan_available", backendVulkanAvailable());
            engine.put("generation_active", generationActive);
            engine.put("context_ready", loadedRuntime != null);
            engine.put("model_id", loadedEntry == null ? JSONObject.NULL : loadedEntry.id);
            engine.put("model_name", loadedEntry == null ? JSONObject.NULL : loadedEntry.name);
            out.put("engine", engine);

            ModelEntry selected = registry.selectedEntry();
            out.put("selected_model", selected == null ? JSONObject.NULL
                    : summaryModel(selected));
            out.put("runtime", loadedEntry == null || loadedRuntime == null
                    ? JSONObject.NULL
                    : buildRuntimeObject(loadedEntry, loadedRuntime, lastVulkanSplitCount,
                    lastVulkanComputeEvidence));
            out.put("m1", curatedProbeJson(ProbeState.result));
            out.put("m2", curatedBackendJson(ProbeState.backendResult, ProbeState.result));
            out.put("m3", m3Summary());
            JSONObject performanceObject = new JSONObject();
            String active = performance.activeJson();
            performanceObject.put("active",
                    active == null ? JSONObject.NULL : new JSONObject(active));
            String last = performance.lastJson();
            performanceObject.put("last",
                    last == null ? JSONObject.NULL : new JSONObject(last));
            out.put("performance", performanceObject);
            out.put("logs_tail", buildLogsArray(50));
            JSONObject secrets = new JSONObject();
            secrets.put("token_included", false);
            secrets.put("authorization_header_included", false);
            secrets.put("content_uri_redacted_from_logs", true);
            out.put("secrets", secrets);
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static JSONObject summaryModel(ModelEntry entry) {
        JSONObject out = new JSONObject();
        try {
            out.put("id", entry.id);
            out.put("name", entry.name);
            out.put("architecture", entry.architecture);
            out.put("quantization", entry.quantization);
            out.put("total_layers", entry.totalLayers);
            out.put("context_length", entry.contextLengthTrain);
            out.put("parameter_count", entry.modelParams);
            out.put("supported", entry.supported);
            out.put("metadata_loaded", entry.metadataLoaded);
            out.put("recommended_gpu_layers", entry.recommendedGpuLayers);
            out.put("max_gpu_layers", entry.maxGpuLayers);
            out.put("error", entry.error == null ? "" : entry.error);
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static JSONObject m3Summary() {
        ModelTestResult result = ProbeState.modelTestResult;
        JSONObject out = new JSONObject();
        try {
            if (result == null) {
                out.put("available", false);
                return out;
            }
            out.put("available", true);
            out.put("ok", result.ok);
            out.put("gpu_inference_verified", result.gpuInferenceVerified);
            out.put("model_name", result.modelName);
            out.put("architecture", result.architecture);
            out.put("quantization", result.quantization);
            out.put("total_layers", result.totalLayers);
            out.put("requested_gpu_layers", result.requestedGpuLayers);
            out.put("actual_gpu_layers", result.actualGpuLayers);
            out.put("loader_denominator", result.loaderDenominator);
            out.put("cpu_resident_layers", result.cpuResidentLayers);
            out.put("repeating_layers_offloaded", result.repeatingLayersOffloaded);
            out.put("output_layer_offloaded", result.outputLayerOffloaded);
            out.put("selected_device_name", result.selectedDeviceName);
            out.put("selected_device_description", result.selectedDeviceDescription);
            out.put("gpu_buffer_evidence", result.gpuBufferEvidence);
            out.put("vulkan_compute_evidence", result.vulkanComputeEvidence);
            out.put("vulkan_split_count", result.vulkanSplitCount);
            out.put("prompt_tokens", result.promptTokens);
            out.put("generated_tokens", result.generatedTokens);
            out.put("generation_seconds", result.generationSeconds);
            out.put("tokens_per_second", result.tokensPerSecond);
            out.put("stopped", result.stopped);
            out.put("unloaded", result.unloaded);
            out.put("error", result.error == null ? "" : result.error);
            out.put("warning", result.warning == null ? "" : result.warning);
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static JSONObject buildRuntimeObject(ModelEntry entry, JSONObject nativeResult,
                                                 int lastSplitCount,
                                                 boolean lastComputeEvidence) {
        JSONObject out = new JSONObject();
        try {
            if (entry == null || nativeResult == null) {
                return out;
            }
            out.put("id", entry.id);
            out.put("name", entry.name);
            out.put("architecture", nativeResult.optString("architecture"));
            out.put("quantization", nativeResult.optString("quantization"));
            out.put("total_layers", nativeResult.optInt("total_layers"));
            out.put("requested_gpu_layers", nativeResult.optInt("requested_gpu_layers"));
            out.put("actual_gpu_layers", nativeResult.optInt("actual_gpu_layers"));
            out.put("loader_denominator", nativeResult.optInt("loader_denominator"));
            out.put("repeating_layers_offloaded",
                    nativeResult.optInt("repeating_layers_offloaded"));
            out.put("output_layer_offloaded",
                    nativeResult.optBoolean("output_layer_offloaded"));
            out.put("cpu_resident_layers", nativeResult.optInt("cpu_resident_layers"));
            out.put("selected_backend", nativeResult.optString("selected_backend"));
            out.put("selected_device", nativeResult.optString("selected_device_name"));
            out.put("selected_device_description",
                    nativeResult.optString("selected_device_description"));
            out.put("selected_device_type", nativeResult.optString("selected_device_type"));
            out.put("vulkan_device_selected",
                    nativeResult.optBoolean("vulkan_device_selected"));
            out.put("mali_g615_mc2_device_selected",
                    nativeResult.optBoolean("mali_g615_mc2_device_selected"));
            out.put("gpu_offload_supported", nativeResult.has("gpu_offload_supported")
                    ? nativeResult.opt("gpu_offload_supported") : JSONObject.NULL);
            out.put("gpu_buffer_evidence", nativeResult.optBoolean("gpu_buffer_evidence"));
            out.put("vulkan_compute_evidence", lastComputeEvidence);
            out.put("vulkan_split_count", lastSplitCount);
            out.put("cpu_only", nativeResult.optBoolean("cpu_only"));
            out.put("require_vulkan", nativeResult.optBoolean("require_vulkan"));
            out.put("context_length", nativeResult.optInt("context_length"));
            out.put("batch_size", nativeResult.optInt("batch_size"));
            out.put("micro_batch_size", nativeResult.optInt("micro_batch_size"));
            out.put("threads", nativeResult.optInt("threads"));
            out.put("load_ms", nativeResult.optDouble("load_ms"));
            out.put("model_size", nativeResult.optLong("model_size"));
            out.put("model_params", nativeResult.optLong("model_params"));
            out.put("model_desc", nativeResult.optString("model_desc"));
            out.put("context_created", nativeResult.optBoolean("context_created"));
            out.put("supported", true);
            out.put("chat_template_available",
                    nativeResult.optBoolean("chat_template_available"));
            out.put("gpu_memory_before", nativeResult.optJSONObject("gpu_memory_before"));
            out.put("gpu_memory_after_load",
                    nativeResult.optJSONObject("gpu_memory_after_load"));
            out.put("gpu_memory_after_context",
                    nativeResult.optJSONObject("gpu_memory_after_context"));
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static JSONObject buildMemoryObject(JSONObject nativeResult) {
        JSONObject memory = new JSONObject();
        try {
            JSONObject before = nativeResult == null
                    ? null : nativeResult.optJSONObject("gpu_memory_before");
            JSONObject after = nativeResult == null
                    ? null : nativeResult.optJSONObject("gpu_memory_after_context");
            memory.put("gpu_free_before", before == null ? 0 : before.optLong("free"));
            memory.put("gpu_total_before", before == null ? 0 : before.optLong("total"));
            memory.put("gpu_free_after", after == null ? 0 : after.optLong("free"));
            memory.put("gpu_total_after", after == null ? 0 : after.optLong("total"));
        } catch (JSONException ignored) {
        }
        return memory;
    }

    public void shutdownBlocking(long timeoutMs) {
        shuttingDown = true;
        synchronized (lifecycleLock) {
            if (generationActive) {
                cancelRequested = true;
                if (state == State.GENERATING) {
                    state = State.CANCELLING;
                }
            }
        }
        try {
            NativeBridge.requestStopModelTest();
        } catch (Throwable ignored) {
        }
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (generationWaitLock) {
            while (generationActive || state == State.LOADING
                    || state == State.UNLOADING) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    break;
                }
                try {
                    generationWaitLock.wait(Math.min(200L, remaining / 1_000_000L));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        synchronized (lifecycleLock) {
            if (generationActive || state == State.LOADING || state == State.UNLOADING) {
                log("warn", "Shutdown timed out waiting for active generation; "
                        + "native cleanup deferred to process exit.");
                return;
            }
            if (loadedRuntime != null) {
                try {
                    NativeBridge.unloadRuntimeModel();
                } catch (Throwable error) {
                    log("warn", "Native unload during shutdown failed: "
                            + error.getClass().getSimpleName());
                }
                loadedRuntime = null;
                loadedEntry = null;
                lastVulkanSplitCount = 0;
                lastVulkanComputeEvidence = false;
                state = State.UNLOADED;
            }
        }
        performance.clear();
    }

    private static final class StopFilter {
        private final List<String> stops;
        private final int maxLength;
        private final StringBuilder buffer = new StringBuilder();
        private int emitted;
        boolean matched;

        StopFilter(List<String> stops) {
            this.stops = stops == null ? Collections.emptyList() : stops;
            int longest = 0;
            for (String stop : this.stops) {
                longest = Math.max(longest, stop.length());
            }
            this.maxLength = longest;
        }

        String add(String piece) {
            if (matched) {
                return "";
            }
            buffer.append(piece);
            int hit = earliestStopFrom(emitted);
            if (hit >= 0) {
                matched = true;
                String out = buffer.substring(emitted, hit);
                emitted = hit;
                return out;
            }
            int safeEnd = maxLength > 0
                    ? Math.max(0, buffer.length() - (maxLength - 1)) : buffer.length();
            if (safeEnd > emitted) {
                String out = buffer.substring(emitted, safeEnd);
                emitted = safeEnd;
                return out;
            }
            return "";
        }

        String flush() {
            if (matched || buffer.length() <= emitted) {
                return "";
            }
            String out = buffer.substring(emitted);
            emitted = buffer.length();
            return out;
        }

        private int earliestStopFrom(int from) {
            int earliest = -1;
            for (String stop : stops) {
                int index = buffer.indexOf(stop, from);
                if (index >= 0 && (earliest < 0 || index < earliest)) {
                    earliest = index;
                }
            }
            return earliest;
        }
    }
}
