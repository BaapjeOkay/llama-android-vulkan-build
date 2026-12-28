// M4 persistent native runtime. Included inside the anonymous namespace of
// native-lib.cpp so it shares the verified M1/M2 backend loader and logging.
//
// Ownership: this file's RuntimeModel owns the FILE*, llama_model,
// llama_context and the per-generation sampler/batch. The legacy M3 one-shot
// path remains as a regression diagnostic and is coordinated by the Java
// RuntimeManager so the two paths are never active at the same time.

struct ModelMetadata {
    std::string modelName;
    uint64_t fileSize = 0;
    std::string architecture;
    std::string quantization;
    std::string modelDesc;
    uint64_t modelSize = 0;
    uint64_t modelParams = 0;
    int32_t totalLayers = 0;
    int32_t contextLengthTrain = 0;
    std::string tokenizer;
    bool chatTemplateAvailable = false;
    std::string chatTemplate;
    bool hasEncoder = false;
};

struct RuntimeModel {
    ModelMetadata meta;
    FILE * file = nullptr;
    llama_model * model = nullptr;
    llama_context * context = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_sampler * sampler = nullptr;
    llama_batch_ext * batch = nullptr;

    int32_t requestedGpuLayers = 0;
    int32_t actualGpuLayers = 0;
    int32_t loaderDenominator = 0;
    int32_t repeatingLayersOffloaded = 0;
    int32_t cpuResidentLayers = 0;
    bool outputLayerOffloaded = false;
    bool vulkanDeviceSelected = false;
    bool maliDeviceSelected = false;
    std::string selectedDeviceRegistry;
    std::string selectedDeviceName;
    std::string selectedDeviceDescription;
    std::string selectedDeviceType;
    bool gpuOffloadSupportedKnown = false;
    bool gpuOffloadSupported = false;
    bool cpuOnly = false;
    bool requireVulkan = false;
    int32_t contextLength = 2048;
    int32_t batchSize = 128;
    int32_t microBatchSize = 64;
    int32_t threads = 4;
    double loadMs = 0;
    double contextInitMs = 0;
    GpuMemory gpuMemoryBefore;
    GpuMemory gpuMemoryAfterLoad;
    GpuMemory gpuMemoryAfterContext;
    bool gpuBufferEvidence = false;
    std::vector<std::string> offloadLines;
    std::vector<std::string> gpuBufferLines;
    int32_t vulkanSplitsBeforeInference = 0;
    int32_t vulkanSplitCount = 0;
    bool vulkanComputeEvidence = false;
    std::vector<std::string> vulkanSplitLines;
    bool contextCreated = false;
    bool loaded = false;

    bool generationActive = false;
    bool hasPendingToken = false;
    llama_token pendingToken = 0;
    int32_t generatedCount = 0;
    int32_t maxTokens = 0;
    int32_t position = 0;
    int32_t promptTokens = 0;
    double promptEvalMs = 0;
    std::string pendingUtf8;
    std::string stopReason;
    std::string warning;
};

RuntimeModel gRuntime;

std::string readRuntimeMeta(const llama_model * model, const char * key) {
    char buffer[4096];
    buffer[0] = '\0';
    if (gBackendRuntime.llamaModelMetaValStr(
            model, key, buffer, sizeof(buffer)) > 0) {
        return std::string(buffer);
    }
    return std::string();
}

int32_t readRuntimeMetaInt(const llama_model * model, const char * key) {
    const std::string value = readRuntimeMeta(model, key);
    if (value.empty()) {
        return 0;
    }
    try {
        return static_cast<int32_t>(std::stol(value));
    } catch (...) {
        return 0;
    }
}

void readModelMetadata(const llama_model * model, const std::string &modelName,
                       uint64_t fileSize, ModelMetadata &metadata) {
    metadata.modelName = modelName;
    metadata.fileSize = fileSize;
    metadata.architecture = readRuntimeMeta(model, "general.architecture");
    metadata.totalLayers = gBackendRuntime.llamaModelNLayer(model);
    if (metadata.totalLayers <= 0 && !metadata.architecture.empty()) {
        // vocab_only inspection returns from llama.cpp's load_hparams() before
        // <arch>.block_count is read, so llama_model_n_layer() reports 0.
        // Read the layer count from the already-loaded GGUF metadata instead.
        const std::string blockCountKey = metadata.architecture + ".block_count";
        metadata.totalLayers = readRuntimeMetaInt(model, blockCountKey.c_str());
    }
    const enum llama_ftype fileType = gBackendRuntime.llamaModelFtype(model);
    const char * fileTypeName = gBackendRuntime.llamaFtypeName(fileType);
    metadata.quantization = fileTypeName != nullptr ? fileTypeName : "";
    char descBuffer[512];
    descBuffer[0] = '\0';
    if (gBackendRuntime.llamaModelDesc(
            model, descBuffer, sizeof(descBuffer)) > 0) {
        metadata.modelDesc = descBuffer;
    }
    metadata.modelSize = gBackendRuntime.llamaModelSize(model);
    metadata.modelParams = gBackendRuntime.llamaModelNParams(model);
    if (!metadata.architecture.empty()) {
        const std::string contextKey = metadata.architecture + ".context_length";
        metadata.contextLengthTrain = readRuntimeMetaInt(model, contextKey.c_str());
    }
    metadata.tokenizer = readRuntimeMeta(model, "tokenizer.ggml.model");
    const char * chatTemplate = gBackendRuntime.llamaModelChatTemplate(model, nullptr);
    metadata.chatTemplateAvailable = chatTemplate != nullptr;
    metadata.chatTemplate = chatTemplate != nullptr ? chatTemplate : "";
    metadata.hasEncoder = gBackendRuntime.llamaModelHasEncoder(model);
}

void appendModelMetadata(std::ostringstream &out, const ModelMetadata &meta) {
    out << "\"model_name\":" << jsonQuote(meta.modelName) << ",";
    out << "\"file_size\":" << meta.fileSize << ",";
    out << "\"architecture\":" << jsonQuote(meta.architecture) << ",";
    out << "\"quantization\":" << jsonQuote(meta.quantization) << ",";
    out << "\"model_desc\":" << jsonQuote(meta.modelDesc) << ",";
    out << "\"model_size\":" << meta.modelSize << ",";
    out << "\"model_params\":" << meta.modelParams << ",";
    out << "\"total_layers\":" << meta.totalLayers << ",";
    out << "\"context_length_train\":" << meta.contextLengthTrain << ",";
    out << "\"tokenizer\":" << jsonQuote(meta.tokenizer) << ",";
    out << "\"chat_template_available\":"
        << (meta.chatTemplateAvailable ? "true" : "false") << ",";
    out << "\"chat_template\":" << jsonQuote(meta.chatTemplate) << ",";
    out << "\"has_encoder\":" << (meta.hasEncoder ? "true" : "false") << ",";
}

void appendGpuMemoryField(std::ostringstream &out, const char * name,
                          const GpuMemory &memory) {
    out << "\"" << name << "\":{\"free\":" << memory.free
        << ",\"total\":" << memory.total << "}";
}

std::string runtimeLoadJson(bool ok, const RuntimeModel &runtime,
                            const std::string &errorCode,
                            const std::string &error,
                            const std::string &warning,
                            const std::vector<std::string> &logs) {
    std::ostringstream out;
    out << std::fixed << std::setprecision(4);
    out << "{";
    out << "\"ok\":" << (ok ? "true" : "false") << ",";
    out << "\"error_code\":" << jsonQuote(errorCode) << ",";
    out << "\"error\":" << jsonQuote(error) << ",";
    out << "\"warning\":" << jsonQuote(warning) << ",";
    appendModelMetadata(out, runtime.meta);
    out << "\"requested_gpu_layers\":" << runtime.requestedGpuLayers << ",";
    out << "\"actual_gpu_layers\":" << runtime.actualGpuLayers << ",";
    out << "\"loader_denominator\":" << runtime.loaderDenominator << ",";
    out << "\"repeating_layers_offloaded\":" << runtime.repeatingLayersOffloaded << ",";
    out << "\"cpu_resident_layers\":" << runtime.cpuResidentLayers << ",";
    out << "\"output_layer_offloaded\":"
        << (runtime.outputLayerOffloaded ? "true" : "false") << ",";
    out << "\"selected_backend\":" << jsonQuote(runtime.selectedDeviceRegistry) << ",";
    out << "\"selected_device_registry\":"
        << jsonQuote(runtime.selectedDeviceRegistry) << ",";
    out << "\"selected_device_name\":" << jsonQuote(runtime.selectedDeviceName) << ",";
    out << "\"selected_device_description\":"
        << jsonQuote(runtime.selectedDeviceDescription) << ",";
    out << "\"selected_device_type\":" << jsonQuote(runtime.selectedDeviceType) << ",";
    out << "\"vulkan_device_selected\":"
        << (runtime.vulkanDeviceSelected ? "true" : "false") << ",";
    out << "\"mali_g615_mc2_device_selected\":"
        << (runtime.maliDeviceSelected ? "true" : "false") << ",";
    out << "\"gpu_offload_supported\":";
    if (!runtime.gpuOffloadSupportedKnown) {
        out << "null";
    } else {
        out << (runtime.gpuOffloadSupported ? "true" : "false");
    }
    out << ",";
    out << "\"cpu_only\":" << (runtime.cpuOnly ? "true" : "false") << ",";
    out << "\"require_vulkan\":" << (runtime.requireVulkan ? "true" : "false") << ",";
    out << "\"context_length\":" << runtime.contextLength << ",";
    out << "\"batch_size\":" << runtime.batchSize << ",";
    out << "\"micro_batch_size\":" << runtime.microBatchSize << ",";
    out << "\"threads\":" << runtime.threads << ",";
    out << "\"load_ms\":" << runtime.loadMs << ",";
    out << "\"context_init_ms\":" << runtime.contextInitMs << ",";
    appendGpuMemoryField(out, "gpu_memory_before", runtime.gpuMemoryBefore);
    out << ",";
    appendGpuMemoryField(out, "gpu_memory_after_load", runtime.gpuMemoryAfterLoad);
    out << ",";
    appendGpuMemoryField(out, "gpu_memory_after_context", runtime.gpuMemoryAfterContext);
    out << ",";
    out << "\"gpu_buffer_evidence\":"
        << (runtime.gpuBufferEvidence ? "true" : "false") << ",";
    out << "\"context_created\":"
        << (runtime.contextCreated ? "true" : "false") << ",";
    out << "\"loaded\":" << (runtime.loaded ? "true" : "false") << ",";
    out << "\"evidence\":{";
    out << "\"offload_lines\":";
    jsonStringArray(out, runtime.offloadLines);
    out << ",\"gpu_buffer_lines\":";
    jsonStringArray(out, runtime.gpuBufferLines);
    out << ",\"gpu_buffer_evidence\":"
        << (runtime.gpuBufferEvidence ? "true" : "false") << ",";
    out << "\"vulkan_split_lines\":";
    jsonStringArray(out, runtime.vulkanSplitLines);
    out << ",\"vulkan_split_count\":" << runtime.vulkanSplitCount << ",";
    out << "\"vulkan_compute_evidence\":"
        << (runtime.vulkanComputeEvidence ? "true" : "false");
    out << "},";
    out << "\"logs\":";
    jsonStringArray(out, logs);
    out << "}";
    return out.str();
}

std::string runtimeInspectJson(bool ok, const ModelMetadata &metadata,
                               bool supported,
                               const std::string &errorCode,
                               const std::string &error,
                               const std::string &warning,
                               const std::vector<std::string> &logs) {
    std::ostringstream out;
    out << std::fixed << std::setprecision(4);
    out << "{";
    out << "\"ok\":" << (ok ? "true" : "false") << ",";
    out << "\"supported\":" << (supported ? "true" : "false") << ",";
    out << "\"error_code\":" << jsonQuote(errorCode) << ",";
    out << "\"error\":" << jsonQuote(error) << ",";
    out << "\"warning\":" << jsonQuote(warning) << ",";
    appendModelMetadata(out, metadata);
    out << "\"logs\":";
    jsonStringArray(out, logs);
    out << "}";
    return out.str();
}

void freeRuntimeModel(RuntimeModel &runtime) {
    if (runtime.batch != nullptr) {
        gBackendRuntime.llamaBatchExtFree(runtime.batch);
    }
    if (runtime.sampler != nullptr) {
        gBackendRuntime.llamaSamplerFree(runtime.sampler);
    }
    if (runtime.context != nullptr) {
        gBackendRuntime.llamaFree(runtime.context);
    }
    if (runtime.model != nullptr) {
        gBackendRuntime.llamaModelFree(runtime.model);
    }
    if (runtime.file != nullptr) {
        std::fclose(runtime.file);
    }
    runtime.batch = nullptr;
    runtime.sampler = nullptr;
    runtime.context = nullptr;
    runtime.model = nullptr;
    runtime.file = nullptr;
    runtime.generationActive = false;
    runtime.hasPendingToken = false;
    runtime.loaded = false;
}

void freeRuntimeResources() {
    freeRuntimeModel(gRuntime);
    gRuntime = RuntimeModel();
    gM4ModelLoaded.store(false);
}

std::string runtimeUnsupportedJson(const std::string &code,
                                   const std::string &message) {
    std::ostringstream out;
    out << "{\"ok\":false,\"error_code\":" << jsonQuote(code)
        << ",\"error\":" << jsonQuote(message) << "}";
    return out.str();
}

std::string runtimeInspectModelJson(const std::string &nativeLibraryDir,
                                    int descriptor, const std::string &modelName) {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    ModelMetadata metadata;
    metadata.modelName = modelName;

    if (gRuntime.loaded) {
        const std::vector<std::string> logs = snapshotBackendLogs();
        return runtimeInspectJson(false, metadata, false, "MODEL_LOADED",
                "A model is already loaded; unload it before selecting another.",
                "", logs);
    }
    if (gLegacyModelTestRunning.load()) {
        return runtimeInspectJson(false, metadata, false, "LEGACY_TEST_ACTIVE",
                "The legacy M3 diagnostic test is active; wait for it to finish.",
                "", snapshotBackendLogs());
    }
    if (descriptor < 0) {
        return runtimeInspectJson(false, metadata, false, "INVALID_FILE",
                "The model file descriptor is invalid.", "",
                snapshotBackendLogs());
    }

    BackendData backend = runBackendProbe(nativeLibraryDir);
    if (!backend.librariesLoaded || !backend.backendInitialized
            || !backend.cpuPluginLoaded) {
        std::string message = "llama.cpp backend is not ready";
        if (!backend.error.empty()) {
            message += ": " + backend.error;
        }
        return runtimeInspectJson(false, metadata, false, "BACKEND_NOT_READY",
                message, "", snapshotBackendLogs());
    }

    const int duplicate = dup(descriptor);
    if (duplicate < 0) {
        return runtimeInspectJson(false, metadata, false, "FILE_OPEN_FAILED",
                std::string("dup(model fd) failed: ") + std::strerror(errno), "",
                snapshotBackendLogs());
    }
    FILE * file = fdopen(duplicate, "rb");
    if (file == nullptr) {
        const std::string message = std::string("fdopen(dup fd) failed: ")
                + std::strerror(errno);
        ::close(duplicate);
        return runtimeInspectJson(false, metadata, false, "FILE_OPEN_FAILED",
                message, "", snapshotBackendLogs());
    }
    struct stat fileStatus {};
    if (fstat(duplicate, &fileStatus) == 0 && fileStatus.st_size > 0) {
        metadata.fileSize = static_cast<uint64_t>(fileStatus.st_size);
    }
    if (fseek(file, 0, SEEK_SET) != 0) {
        std::fclose(file);
        return runtimeInspectJson(false, metadata, false, "FILE_OPEN_FAILED",
                std::string("fseek(model FILE) failed: ") + std::strerror(errno),
                "", snapshotBackendLogs());
    }

    llama_model_params modelParams = gBackendRuntime.llamaModelDefaultParams();
    ggml_backend_dev_t emptyDevices[1] = {nullptr};
    modelParams.devices = emptyDevices;
    modelParams.n_gpu_layers = 0;
    modelParams.vocab_only = true;
    modelParams.progress_callback = modelTestProgressCallback;
    modelParams.progress_callback_user_data = &gModelTestStopRequested;

    llama_model * model = nullptr;
    try {
        model = gBackendRuntime.llamaModelLoadFromFilePtr(file, modelParams);
    } catch (const std::exception &exception) {
        model = nullptr;
        const std::string message = std::string("Model inspection failed: ")
                + exception.what();
        std::fclose(file);
        return runtimeInspectJson(false, metadata, false, "MODEL_INSPECT_FAILED",
                message, "", snapshotBackendLogs());
    }
    if (model == nullptr) {
        std::fclose(file);
        const bool cancelled = gModelTestStopRequested.load();
        return runtimeInspectJson(false, metadata, false,
                cancelled ? "CANCELLED" : "MODEL_INSPECT_FAILED",
                cancelled ? "Model inspection cancelled."
                          : "llama.cpp failed to inspect the GGUF model (see logs).",
                "", snapshotBackendLogs());
    }

    readModelMetadata(model, modelName, metadata.fileSize, metadata);
    const bool supported = !metadata.hasEncoder;
    std::string warning;
    if (!supported) {
        warning = "Encoder-decoder models are not supported by the M4 text chat runtime.";
    }
    const std::vector<std::string> logs = snapshotBackendLogs();
    std::string json = runtimeInspectJson(true, metadata, supported, "", "", warning, logs);
    gBackendRuntime.llamaModelFree(model);
    std::fclose(file);
    return json;
}

std::string runtimeLoadModelJson(const std::string &nativeLibraryDir, int descriptor,
                                 const std::string &modelName, int32_t gpuLayers,
                                 int32_t contextLength, int32_t batchSize,
                                 int32_t microBatchSize, int32_t threads,
                                 bool requireVulkan) {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    RuntimeModel runtime;
    runtime.meta.modelName = modelName;
    runtime.requestedGpuLayers = gpuLayers;
    runtime.contextLength = contextLength;
    runtime.batchSize = batchSize;
    runtime.microBatchSize = microBatchSize;
    runtime.threads = threads;
    runtime.requireVulkan = requireVulkan;
    runtime.cpuOnly = (gpuLayers == 0);

    auto fail = [&](const std::string &code, const std::string &message) -> std::string {
        const std::vector<std::string> logs = snapshotBackendLogs();
        const std::string json = runtimeLoadJson(
                false, runtime, code, message, runtime.warning, logs);
        freeRuntimeModel(runtime);
        return json;
    };

    if (gRuntime.loaded) {
        return runtimeUnsupportedJson("MODEL_LOADED",
                "A model is already loaded; unload it first.");
    }
    if (gRuntime.generationActive) {
        return runtimeUnsupportedJson("GENERATION_ACTIVE",
                "A generation is active; cancel it before loading a model.");
    }
    if (gLegacyModelTestRunning.load()) {
        return fail("LEGACY_TEST_ACTIVE",
                "The legacy M3 diagnostic test is active; wait for it to finish.");
    }
    if (descriptor < 0) {
        return fail("INVALID_FILE", "The model file descriptor is invalid.");
    }
    if (gpuLayers < 0) {
        return fail("INVALID_OPTION", "gpu_layers must be zero or positive.");
    }
    if (requireVulkan && gpuLayers == 0) {
        return fail("INVALID_OPTION",
                "require_vulkan=true requires gpu_layers > 0; use gpu_layers=0 "
                "and require_vulkan=false for CPU-only mode.");
    }
    if (contextLength < 256 || contextLength > 8192) {
        return fail("INVALID_OPTION", "context_length must be between 256 and 8192.");
    }
    if (batchSize < 1 || batchSize > 512 || batchSize > contextLength) {
        return fail("INVALID_OPTION",
                "batch_size must be between 1 and 512 and <= context_length.");
    }
    if (microBatchSize < 1 || microBatchSize > batchSize) {
        return fail("INVALID_OPTION",
                "micro_batch_size must be between 1 and batch_size.");
    }
    if (threads < 1 || threads > 8) {
        return fail("INVALID_OPTION", "threads must be between 1 and 8.");
    }
    if (gpuLayers == 0 && requireVulkan) {
        return fail("INVALID_OPTION", "CPU-only mode cannot require Vulkan.");
    }

    BackendData backend = runBackendProbe(nativeLibraryDir);
    if (!backend.librariesLoaded || !backend.backendInitialized
            || !backend.cpuPluginLoaded) {
        std::string message = "llama.cpp backend is not ready";
        if (!backend.error.empty()) {
            message += ": " + backend.error;
        }
        return fail("BACKEND_NOT_READY", message);
    }
    if (gpuLayers > 0) {
        if (!backend.vulkanPluginLoaded || !backend.vulkanDeviceEnumerated) {
            return fail("VULKAN_REQUIRED",
                    "GPU layers were requested but the GGML Vulkan device is unavailable.");
        }
    }
    runtime.gpuOffloadSupportedKnown = backend.gpuOffloadKnown;
    runtime.gpuOffloadSupported = backend.gpuOffloadSupported;

    clearBackendLogs();

    ggml_backend_dev_t vulkanDevice = nullptr;
    if (gpuLayers > 0) {
        ModelTestResult deviceResult;
        vulkanDevice = findMaliVulkanDevice(deviceResult);
        if (vulkanDevice == nullptr) {
            return fail("VULKAN_REQUIRED",
                    deviceResult.error.empty()
                        ? "No Mali-G615 MC2 Vulkan device was found; refusing CPU fallback."
                        : deviceResult.error);
        }
        runtime.vulkanDeviceSelected = deviceResult.vulkanDeviceSelected;
        runtime.maliDeviceSelected = deviceResult.maliDeviceSelected;
        runtime.selectedDeviceRegistry = deviceResult.selectedDeviceRegistry;
        runtime.selectedDeviceName = deviceResult.selectedDeviceName;
        runtime.selectedDeviceDescription = deviceResult.selectedDeviceDescription;
        runtime.selectedDeviceType = deviceResult.selectedDeviceType;
        runtime.gpuMemoryBefore = readDeviceMemory(vulkanDevice);
    }

    const int duplicate = dup(descriptor);
    if (duplicate < 0) {
        return fail("FILE_OPEN_FAILED",
                std::string("dup(model fd) failed: ") + std::strerror(errno));
    }
    runtime.file = fdopen(duplicate, "rb");
    if (runtime.file == nullptr) {
        const std::string message = std::string("fdopen(dup fd) failed: ")
                + std::strerror(errno);
        ::close(duplicate);
        return fail("FILE_OPEN_FAILED", message);
    }
    struct stat fileStatus {};
    if (fstat(duplicate, &fileStatus) == 0 && fileStatus.st_size > 0) {
        runtime.meta.fileSize = static_cast<uint64_t>(fileStatus.st_size);
    }
    if (fseek(runtime.file, 0, SEEK_SET) != 0) {
        return fail("FILE_OPEN_FAILED",
                std::string("fseek(model FILE) failed: ") + std::strerror(errno));
    }

    llama_model_params modelParams = gBackendRuntime.llamaModelDefaultParams();
    ggml_backend_dev_t modelDevices[2] = {vulkanDevice, nullptr};
    ggml_backend_dev_t emptyDevices[1] = {nullptr};
    modelParams.devices = gpuLayers > 0 ? modelDevices : emptyDevices;
    modelParams.n_gpu_layers = gpuLayers;
    modelParams.progress_callback = modelTestProgressCallback;
    modelParams.progress_callback_user_data = &gModelTestStopRequested;

    const auto loadStart = std::chrono::steady_clock::now();
    try {
        runtime.model = gBackendRuntime.llamaModelLoadFromFilePtr(runtime.file, modelParams);
    } catch (const std::exception &exception) {
        const std::string message = std::string("Model load failed: ") + exception.what();
        return fail("MODEL_LOAD_FAILED", message);
    }
    const auto loadEnd = std::chrono::steady_clock::now();
    runtime.loadMs = std::chrono::duration<double, std::milli>(loadEnd - loadStart).count();
    if (runtime.model == nullptr) {
        const bool cancelled = gModelTestStopRequested.load();
        return fail(cancelled ? "CANCELLED" : "MODEL_LOAD_FAILED",
                cancelled ? "Model load cancelled."
                          : "llama.cpp failed to load the GGUF model (see logs).");
    }
    runtime.gpuMemoryAfterLoad = readDeviceMemory(vulkanDevice);

    runtime.vocab = gBackendRuntime.llamaModelGetVocab(runtime.model);
    if (runtime.vocab == nullptr) {
        return fail("MODEL_LOAD_FAILED", "llama_model_get_vocab returned null.");
    }
    readModelMetadata(runtime.model, modelName, runtime.meta.fileSize, runtime.meta);
    if (runtime.meta.hasEncoder) {
        return fail("UNSUPPORTED_ARCHITECTURE",
                "Encoder-decoder models are not supported by the M4 text chat runtime.");
    }
    if (runtime.meta.totalLayers <= 0) {
        return fail("MODEL_LOAD_FAILED",
                "The model layer count is unavailable after loading.");
    }
    const int32_t maxOffloadableLayers = runtime.meta.totalLayers + 1;
    const int32_t effectiveGpuLayers = std::min<int32_t>(gpuLayers, maxOffloadableLayers);
    if (gpuLayers > maxOffloadableLayers) {
        appendWarning(runtime.warning,
                "Requested " + std::to_string(gpuLayers)
                + " GPU layers; the model has " + std::to_string(maxOffloadableLayers)
                + " offloadable layers (repeating layers plus the output layer), so all of "
                + "them were requested.");
    }

    ModelTestResult loadEvidence;
    parseOffloadEvidence(snapshotBackendLogs(), loadEvidence);
    runtime.offloadLines = loadEvidence.offloadLines;
    runtime.gpuBufferLines = loadEvidence.gpuBufferLines;
    runtime.gpuBufferEvidence = loadEvidence.gpuBufferEvidence;
    runtime.loaderDenominator = loadEvidence.loaderDenominator;
    runtime.actualGpuLayers = loadEvidence.actualGpuLayers;
    runtime.repeatingLayersOffloaded = loadEvidence.repeatingLayersOffloaded;
    runtime.outputLayerOffloaded = loadEvidence.outputLayerOffloaded;

    if (gpuLayers > 0) {
        if (runtime.loaderDenominator <= 0) {
            return fail("GPU_OFFLOAD_NOT_VERIFIED",
                    "Could not parse the actual GPU layer offload from llama.cpp logs.");
        }
        if (runtime.actualGpuLayers <= 0) {
            return fail("GPU_OFFLOAD_NOT_VERIFIED",
                    "llama.cpp reported zero GPU-offloaded layers; refusing CPU fallback.");
        }
        if (!runtime.gpuBufferEvidence) {
            return fail("GPU_OFFLOAD_NOT_VERIFIED",
                    "No Vulkan model buffer allocation was reported; GPU offload is not verified.");
        }
        if (requireVulkan && runtime.actualGpuLayers != effectiveGpuLayers) {
            return fail("GPU_OFFLOAD_NOT_ACHIEVED",
                    "Requested GPU layers were not achieved (requested "
                    + std::to_string(effectiveGpuLayers) + ", actual "
                    + std::to_string(runtime.actualGpuLayers) + ").");
        }
        if (!requireVulkan && runtime.actualGpuLayers < effectiveGpuLayers) {
            appendWarning(runtime.warning,
                    "Requested GPU layers were not fully achieved (requested "
                    + std::to_string(effectiveGpuLayers) + ", actual "
                    + std::to_string(runtime.actualGpuLayers) + ").");
        }
    } else {
        runtime.cpuOnly = true;
        runtime.actualGpuLayers = 0;
        runtime.repeatingLayersOffloaded = 0;
        runtime.outputLayerOffloaded = false;
        if (runtime.loaderDenominator <= 0) {
            runtime.loaderDenominator = runtime.meta.totalLayers + 1;
        }
        runtime.cpuResidentLayers = runtime.loaderDenominator;
    }
    if (gpuLayers > 0) {
        runtime.repeatingLayersOffloaded = loadEvidence.repeatingLayersOffloaded;
        runtime.outputLayerOffloaded = loadEvidence.outputLayerOffloaded;
        runtime.cpuResidentLayers =
                std::max<int32_t>(0, runtime.loaderDenominator - runtime.actualGpuLayers);
    }

    if (gModelTestStopRequested.load()) {
        return fail("CANCELLED", "Model load cancelled.");
    }

    llama_context_params contextParams = gBackendRuntime.llamaContextDefaultParams();
    contextParams.n_ctx = static_cast<uint32_t>(contextLength);
    contextParams.n_batch = static_cast<uint32_t>(batchSize);
    contextParams.n_ubatch = static_cast<uint32_t>(microBatchSize);
    contextParams.n_threads = threads;
    contextParams.n_threads_batch = threads;
    contextParams.no_perf = false;
    contextParams.abort_callback = modelTestAbortCallback;
    contextParams.abort_callback_data = &gModelTestStopRequested;
    contextParams.offload_kqv = gpuLayers > 0;
    contextParams.op_offload = gpuLayers > 0;

    const auto contextStart = std::chrono::steady_clock::now();
    {
        ScopedEnvVar schedulerDebug("GGML_SCHED_DEBUG", "1");
        try {
            runtime.context = gBackendRuntime.llamaInitFromModel(
                    runtime.model, contextParams);
        } catch (const std::exception &exception) {
            const std::string message = std::string("Context initialization failed: ")
                    + exception.what();
            return fail("CONTEXT_INIT_FAILED", message);
        }
    }
    const auto contextEnd = std::chrono::steady_clock::now();
    runtime.contextInitMs =
            std::chrono::duration<double, std::milli>(contextEnd - contextStart).count();
    if (runtime.context == nullptr) {
        return fail("CONTEXT_INIT_FAILED", "llama_init_from_model failed (see logs).");
    }
    runtime.contextCreated = true;
    runtime.gpuMemoryAfterContext = readDeviceMemory(vulkanDevice);
    runtime.vulkanSplitsBeforeInference = 0;
    runtime.loaded = true;

    const std::vector<std::string> logs = snapshotBackendLogs();
    const std::string json = runtimeLoadJson(
            true, runtime, "", "", runtime.warning, logs);

    gRuntime = runtime;
    gM4ModelLoaded.store(true);
    runtime.file = nullptr;
    runtime.model = nullptr;
    runtime.context = nullptr;
    runtime.sampler = nullptr;
    runtime.batch = nullptr;
    runtime.loaded = false;
    return json;
}

std::string runtimeUnloadModelJson() {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    if (!gRuntime.loaded && gRuntime.model == nullptr && gRuntime.context == nullptr) {
        return "{\"ok\":true,\"unloaded\":true,\"already_unloaded\":true}";
    }
    if (gRuntime.generationActive) {
        return runtimeUnsupportedJson("GENERATION_ACTIVE",
                "Cancel the active generation before unloading the model.");
    }
    freeRuntimeResources();
    return "{\"ok\":true,\"unloaded\":true,\"already_unloaded\":false}";
}

std::string runtimeCancelGenerationJson() {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    if (!gRuntime.loaded) {
        return runtimeUnsupportedJson("MODEL_NOT_LOADED",
                "No model is loaded.");
    }
    gModelTestStopRequested.store(true);
    return "{\"ok\":true,\"cancelled\":true}";
}

std::string runtimeResetContextJson() {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    if (!gRuntime.loaded || gRuntime.context == nullptr) {
        return runtimeUnsupportedJson("MODEL_NOT_LOADED",
                "Load a model before resetting the context.");
    }
    if (gRuntime.generationActive) {
        return runtimeUnsupportedJson("GENERATION_ACTIVE",
                "Cancel the active generation before resetting the context.");
    }
    llama_memory_t memory = gBackendRuntime.llamaGetMemory(gRuntime.context);
    if (memory != nullptr) {
        gBackendRuntime.llamaMemoryClear(memory, true);
    }
    return "{\"ok\":true,\"context_reset\":true}";
}

std::string runtimeGetLogsJson(int32_t limit) {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    if (limit < 1) {
        limit = 1;
    }
    if (limit > 500) {
        limit = 500;
    }
    const std::vector<std::string> logs = snapshotBackendLogs();
    const std::size_t start = logs.size() > static_cast<std::size_t>(limit)
            ? logs.size() - static_cast<std::size_t>(limit) : 0;
    std::ostringstream out;
    out << "{\"ok\":true,\"logs\":[";
    bool first = true;
    for (std::size_t index = start; index < logs.size(); ++index) {
        if (!first) {
            out << ",";
        }
        first = false;
        out << jsonQuote(logs[index]);
    }
    out << "]}";
    return out.str();
}

std::string runtimeApplyChatTemplateJson(const std::vector<std::string> &roles,
                                         const std::vector<std::string> &contents,
                                         bool addAssistant) {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    if (!gRuntime.loaded || gRuntime.model == nullptr) {
        return runtimeUnsupportedJson("MODEL_NOT_LOADED",
                "Load a model before applying a chat template.");
    }
    if (roles.empty() || roles.size() != contents.size()) {
        return runtimeUnsupportedJson("INVALID_PARAMETER",
                "roles and contents must be non-empty and have equal lengths.");
    }
    const char * templateText = gBackendRuntime.llamaModelChatTemplate(
            gRuntime.model, nullptr);
    if (templateText == nullptr) {
        return runtimeUnsupportedJson("CHAT_TEMPLATE_UNAVAILABLE",
                "The loaded model does not provide a chat template.");
    }
    std::vector<llama_chat_message> messages;
    messages.reserve(roles.size());
    std::size_t totalChars = 0;
    for (std::size_t index = 0; index < roles.size(); ++index) {
        messages.push_back({roles[index].c_str(), contents[index].c_str()});
        totalChars += roles[index].size() + contents[index].size();
    }
    int32_t capacity = static_cast<int32_t>(totalChars * 2 + 4096);
    if (capacity < 4096) {
        capacity = 4096;
    }
    std::vector<char> buffer(static_cast<std::size_t>(capacity) + 1);
    int32_t result = gBackendRuntime.llamaChatApplyTemplate(
            templateText, messages.data(), messages.size(), addAssistant,
            buffer.data(), capacity);
    if (result < 0) {
        return runtimeUnsupportedJson("CHAT_TEMPLATE_FAILED",
                "llama_chat_apply_template failed for the model template.");
    }
    if (result > capacity) {
        capacity = result + 1;
        buffer.assign(static_cast<std::size_t>(capacity) + 1, '\0');
        result = gBackendRuntime.llamaChatApplyTemplate(
                templateText, messages.data(), messages.size(), addAssistant,
                buffer.data(), capacity);
        if (result < 0) {
            return runtimeUnsupportedJson("CHAT_TEMPLATE_FAILED",
                    "llama_chat_apply_template failed for the model template.");
        }
    }
    std::ostringstream out;
    out << "{\"ok\":true,\"prompt\":"
        << jsonQuote(std::string(buffer.data(), static_cast<std::size_t>(result)))
        << ",\"template_source\":\"model_metadata\",\"template_length\":"
        << result << "}";
    return out.str();
}

std::string runtimeTokenPiece(const llama_vocab * vocab, llama_token token) {
    char buffer[256];
    int32_t length = gBackendRuntime.llamaTokenToPiece(
            vocab, token, buffer, sizeof(buffer), 0, true);
    if (length >= 0) {
        return std::string(buffer, static_cast<std::size_t>(length));
    }
    const int32_t needed = -length;
    if (needed <= 0 || needed > 1024 * 1024) {
        return std::string();
    }
    std::vector<char> largeBuffer(static_cast<std::size_t>(needed));
    length = gBackendRuntime.llamaTokenToPiece(
            vocab, token, largeBuffer.data(),
            static_cast<int32_t>(largeBuffer.size()), 0, true);
    if (length < 0) {
        return std::string();
    }
    return std::string(largeBuffer.data(), static_cast<std::size_t>(length));
}

std::size_t utf8CompletePrefixLength(const std::string &value) {
    std::size_t index = 0;
    std::size_t complete = 0;
    while (index < value.size()) {
        const unsigned char byte = static_cast<unsigned char>(value[index]);
        std::size_t length = 0;
        if (byte < 0x80u) {
            length = 1;
        } else if ((byte & 0xE0u) == 0xC0u) {
            length = 2;
        } else if ((byte & 0xF0u) == 0xE0u) {
            length = 3;
        } else if ((byte & 0xF8u) == 0xF0u) {
            length = 4;
        } else {
            ++index;
            complete = index;
            continue;
        }
        if (index + length > value.size()) {
            break;
        }
        bool valid = true;
        for (std::size_t offset = 1; offset < length; ++offset) {
            if ((static_cast<unsigned char>(value[index + offset]) & 0xC0u)
                    != 0x80u) {
                valid = false;
                break;
            }
        }
        if (!valid) {
            ++index;
            complete = index;
            continue;
        }
        index += length;
        complete = index;
    }
    return complete;
}

std::string appendWarningTo(const std::string &existing, const std::string &message) {
    if (existing.empty()) {
        return message;
    }
    return existing + "; " + message;
}

llama_sampler * runtimeCreateSampler(int32_t topK, float topP, float minP,
                                     float temperature, int64_t seed,
                                     int32_t repeatLastN, float repeatPenalty) {
    llama_sampler_chain_params samplerParams =
            gBackendRuntime.llamaSamplerChainDefaultParams();
    samplerParams.no_perf = true;
    llama_sampler * chain = gBackendRuntime.llamaSamplerChainInit(samplerParams);
    if (chain == nullptr) {
        return nullptr;
    }
    auto addSampler = [&](llama_sampler * sampler) -> bool {
        if (sampler == nullptr) {
            return false;
        }
        gBackendRuntime.llamaSamplerChainAdd(chain, sampler);
        return true;
    };
    if (repeatPenalty != 1.0f && repeatLastN > 0) {
        const int32_t nVocab = gBackendRuntime.llamaVocabNTokens(gRuntime.vocab);
        if (!addSampler(gBackendRuntime.llamaSamplerInitPenalties(
                nVocab, repeatLastN, repeatPenalty, 0.0f, 0.0f))) {
            gBackendRuntime.llamaSamplerFree(chain);
            return nullptr;
        }
    }
    if (temperature <= 0.0f) {
        if (!addSampler(gBackendRuntime.llamaSamplerInitGreedy())) {
            gBackendRuntime.llamaSamplerFree(chain);
            return nullptr;
        }
    } else {
        if (topK > 0) {
            if (!addSampler(gBackendRuntime.llamaSamplerInitTopK(topK))) {
                gBackendRuntime.llamaSamplerFree(chain);
                return nullptr;
            }
        }
        if (topP > 0.0f && topP < 1.0f) {
            if (!addSampler(gBackendRuntime.llamaSamplerInitTopP(topP, 1))) {
                gBackendRuntime.llamaSamplerFree(chain);
                return nullptr;
            }
        }
        if (minP > 0.0f) {
            if (!addSampler(gBackendRuntime.llamaSamplerInitMinP(minP, 1))) {
                gBackendRuntime.llamaSamplerFree(chain);
                return nullptr;
            }
        }
        if (!addSampler(gBackendRuntime.llamaSamplerInitTemp(temperature))) {
            gBackendRuntime.llamaSamplerFree(chain);
            return nullptr;
        }
        const uint32_t resolvedSeed = seed < 0
                ? static_cast<uint32_t>(LLAMA_DEFAULT_SEED)
                : static_cast<uint32_t>(seed);
        if (!addSampler(gBackendRuntime.llamaSamplerInitDist(resolvedSeed))) {
            gBackendRuntime.llamaSamplerFree(chain);
            return nullptr;
        }
    }
    return chain;
}

void collectRuntimeSplitLines(const std::vector<std::string> &logs, std::size_t skip,
                              std::vector<std::string> &destination) {
    std::size_t seen = 0;
    for (const std::string &line : logs) {
        if (!isVulkanSplitLine(line)) {
            continue;
        }
        if (seen >= skip && destination.size() < 40) {
            destination.push_back(line);
        }
        ++seen;
    }
}

std::string runtimeNextTokenJson(bool ok, bool finished, bool cancelled, bool eog,
                                 llama_token token, const std::string &piece,
                                 int32_t generatedCount, int32_t position,
                                 double decodeMs, double sampleMs,
                                 const std::string &stopReason,
                                 const std::string &errorCode,
                                 const std::string &error,
                                 int32_t vulkanSplitCount,
                                 bool vulkanComputeEvidence,
                                 int32_t pendingUtf8Bytes) {
    std::ostringstream out;
    out << std::fixed << std::setprecision(4);
    out << "{";
    out << "\"ok\":" << (ok ? "true" : "false") << ",";
    out << "\"finished\":" << (finished ? "true" : "false") << ",";
    out << "\"cancelled\":" << (cancelled ? "true" : "false") << ",";
    out << "\"eog\":" << (eog ? "true" : "false") << ",";
    out << "\"token\":" << static_cast<int32_t>(token) << ",";
    out << "\"piece\":" << jsonQuote(piece) << ",";
    out << "\"generated_count\":" << generatedCount << ",";
    out << "\"position\":" << position << ",";
    out << "\"decode_ms\":" << decodeMs << ",";
    out << "\"sample_ms\":" << sampleMs << ",";
    out << "\"stop_reason\":" << jsonQuote(stopReason) << ",";
    out << "\"error_code\":" << jsonQuote(errorCode) << ",";
    out << "\"error\":" << jsonQuote(error) << ",";
    out << "\"vulkan_split_count\":" << vulkanSplitCount << ",";
    out << "\"vulkan_compute_evidence\":"
        << (vulkanComputeEvidence ? "true" : "false") << ",";
    out << "\"pending_utf8_bytes\":" << pendingUtf8Bytes;
    out << "}";
    return out.str();
}

std::string runtimeBeginGenerationJson(const std::string &prompt,
                                       int32_t maxTokens, int32_t topK,
                                       float topP, float minP,
                                       float temperature, int64_t seed,
                                       int32_t repeatLastN,
                                       float repeatPenalty) {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    if (!gRuntime.loaded || gRuntime.context == nullptr) {
        return runtimeUnsupportedJson("MODEL_NOT_LOADED",
                "Load a model before generating.");
    }
    if (gRuntime.generationActive) {
        return runtimeUnsupportedJson("GENERATION_ACTIVE",
                "A generation is already active.");
    }
    if (prompt.empty()) {
        return runtimeUnsupportedJson("INVALID_PARAMETER", "prompt must not be empty.");
    }
    if (maxTokens < 1 || maxTokens > 2048) {
        return runtimeUnsupportedJson("INVALID_PARAMETER",
                "max_tokens must be between 1 and 2048.");
    }
    if (temperature < 0.0f || temperature > 2.0f) {
        return runtimeUnsupportedJson("INVALID_PARAMETER",
                "temperature must be between 0 and 2.");
    }
    if (topP < 0.0f || topP > 1.0f) {
        return runtimeUnsupportedJson("INVALID_PARAMETER",
                "top_p must be between 0 and 1.");
    }
    if (topK < 0 || topK > 1000) {
        return runtimeUnsupportedJson("INVALID_PARAMETER",
                "top_k must be between 0 and 1000.");
    }
    if (minP < 0.0f || minP > 1.0f) {
        return runtimeUnsupportedJson("INVALID_PARAMETER",
                "min_p must be between 0 and 1.");
    }
    if (repeatLastN < 0 || repeatLastN > 2048) {
        return runtimeUnsupportedJson("INVALID_PARAMETER",
                "repeat_last_n must be between 0 and 2048.");
    }
    if (repeatPenalty < 0.5f || repeatPenalty > 2.0f) {
        return runtimeUnsupportedJson("INVALID_PARAMETER",
                "repeat_penalty must be between 0.5 and 2.0.");
    }
    if (gModelTestStopRequested.load()) {
        return runtimeUnsupportedJson("CANCELLED",
                "The generation was cancelled before it started.");
    }
    if (gRuntime.vocab == nullptr) {
        return runtimeUnsupportedJson("MODEL_NOT_LOADED",
                "The loaded model has no vocabulary.");
    }

    llama_memory_t memory = gBackendRuntime.llamaGetMemory(gRuntime.context);
    if (memory != nullptr) {
        gBackendRuntime.llamaMemoryClear(memory, true);
    }

    const int32_t promptLength = static_cast<int32_t>(prompt.size());
    const int32_t promptTokenCount = -gBackendRuntime.llamaTokenize(
            gRuntime.vocab, prompt.c_str(), promptLength, nullptr, 0, true, true);
    if (promptTokenCount <= 0) {
        return runtimeUnsupportedJson("TOKENIZE_FAILED",
                "Could not tokenize the prompt.");
    }
    if (gModelTestStopRequested.load()) {
        return runtimeUnsupportedJson("CANCELLED",
                "The generation was cancelled before prompt evaluation.");
    }
    if (promptTokenCount > gRuntime.contextLength
            || promptTokenCount + maxTokens > gRuntime.contextLength) {
        std::ostringstream out;
        out << "{\"ok\":false,\"error_code\":\"CONTEXT_OVERFLOW\","
            << "\"error\":" << jsonQuote("prompt and max_tokens do not fit the loaded context")
            << ",\"prompt_tokens\":" << promptTokenCount
            << ",\"max_tokens\":" << maxTokens
            << ",\"n_ctx\":" << gRuntime.contextLength << "}";
        return out.str();
    }

    std::vector<llama_token> promptTokens(static_cast<std::size_t>(promptTokenCount));
    const int32_t tokenized = gBackendRuntime.llamaTokenize(
            gRuntime.vocab, prompt.c_str(), promptLength, promptTokens.data(),
            promptTokenCount, true, true);
    if (tokenized <= 0) {
        return runtimeUnsupportedJson("TOKENIZE_FAILED",
                "llama_tokenize failed for the prompt.");
    }
    promptTokens.resize(static_cast<std::size_t>(tokenized));

    llama_sampler * sampler = runtimeCreateSampler(
            topK, topP, minP, temperature, seed, repeatLastN, repeatPenalty);
    if (sampler == nullptr) {
        return runtimeUnsupportedJson("SAMPLER_INIT_FAILED",
                "Could not initialize the sampler chain.");
    }
    llama_batch_ext * batch = gBackendRuntime.llamaBatchExtInit(gRuntime.context);
    if (batch == nullptr) {
        gBackendRuntime.llamaSamplerFree(sampler);
        return runtimeUnsupportedJson("BATCH_INIT_FAILED",
                "Could not initialize the generation batch.");
    }

    gBackendRuntime.llamaBatchExtClear(batch);
    for (int32_t index = 0; index < tokenized; ++index) {
        const int32_t batchIndex = gBackendRuntime.llamaBatchExtAddToken(
                batch, 0, promptTokens[static_cast<std::size_t>(index)]);
        if (batchIndex < 0) {
            gBackendRuntime.llamaBatchExtFree(batch);
            gBackendRuntime.llamaSamplerFree(sampler);
            return runtimeUnsupportedJson("BATCH_BUILD_FAILED",
                    "Could not add prompt tokens to the batch.");
        }
        const llama_pos position = index;
        gBackendRuntime.llamaBatchExtSetPos(batch, batchIndex, &position);
    }
    gBackendRuntime.llamaBatchExtSetOutputLogits(batch, tokenized - 1, true);

    gRuntime.vulkanSplitsBeforeInference = static_cast<int32_t>(
            countVulkanSplitLines(snapshotBackendLogs()));
    const auto promptStart = std::chrono::steady_clock::now();
    int32_t promptResult = 0;
    try {
        promptResult = gBackendRuntime.llamaProcess(
                gRuntime.context, LLAMA_PROCESS_TYPE_DECODE, batch);
    } catch (const std::exception &exception) {
        gBackendRuntime.llamaBatchExtFree(batch);
        gBackendRuntime.llamaSamplerFree(sampler);
        return runtimeUnsupportedJson("PROMPT_DECODE_FAILED",
                std::string("Prompt evaluation failed: ") + exception.what());
    }
    const auto promptEnd = std::chrono::steady_clock::now();
    const double promptEvalMs =
            std::chrono::duration<double, std::milli>(promptEnd - promptStart).count();
    if (promptResult != 0) {
        const bool cancelled = gModelTestStopRequested.load();
        gBackendRuntime.llamaBatchExtFree(batch);
        gBackendRuntime.llamaSamplerFree(sampler);
        return runtimeUnsupportedJson(
                cancelled ? "CANCELLED" : "PROMPT_DECODE_FAILED",
                cancelled ? "Prompt evaluation cancelled."
                          : "llama_process failed while decoding the prompt.");
    }
    if (gModelTestStopRequested.load()) {
        gBackendRuntime.llamaBatchExtFree(batch);
        gBackendRuntime.llamaSamplerFree(sampler);
        return runtimeUnsupportedJson("CANCELLED",
                "Prompt evaluation cancelled.");
    }

    gRuntime.sampler = sampler;
    gRuntime.batch = batch;
    gRuntime.promptTokens = tokenized;
    gRuntime.promptEvalMs = promptEvalMs;
    gRuntime.maxTokens = maxTokens;
    gRuntime.position = tokenized;
    gRuntime.generatedCount = 0;
    gRuntime.hasPendingToken = false;
    gRuntime.pendingToken = 0;
    gRuntime.pendingUtf8.clear();
    gRuntime.stopReason.clear();
    gRuntime.generationActive = true;

    std::ostringstream out;
    out << std::fixed << std::setprecision(4);
    out << "{";
    out << "\"ok\":true,";
    out << "\"prompt_tokens\":" << tokenized << ",";
    out << "\"prompt_eval_ms\":" << promptEvalMs << ",";
    const double promptTps = promptEvalMs > 0.0
            ? static_cast<double>(tokenized) * 1000.0 / promptEvalMs : 0.0;
    out << "\"prompt_tokens_per_second\":" << promptTps << ",";
    out << "\"n_ctx\":" << gRuntime.contextLength << ",";
    out << "\"max_tokens\":" << maxTokens;
    out << "}";
    return out.str();
}

std::string runtimeNextTokenJson() {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    if (!gRuntime.loaded || gRuntime.context == nullptr || gRuntime.vocab == nullptr) {
        return runtimeNextTokenJson(false, true, false, false, -1, "", 0, 0,
                0.0, 0.0, "error", "MODEL_NOT_LOADED", "No model is loaded.", 0,
                false, 0);
    }
    if (!gRuntime.generationActive) {
        return runtimeNextTokenJson(false, true, false, false, -1, "", 0, 0,
                0.0, 0.0, "error", "NO_ACTIVE_GENERATION",
                "No generation is active.", 0, false, 0);
    }

    auto finish = [&](bool cancelled, bool eog, llama_token token,
                      const std::string &piece, bool ok,
                      const std::string &errorCode,
                      const std::string &error,
                      const std::string &reason,
                      double decodeMs, double sampleMs) -> std::string {
        const std::vector<std::string> logs = snapshotBackendLogs();
        const std::size_t total = countVulkanSplitLines(logs);
        const int32_t splitCount = static_cast<int32_t>(
                total > static_cast<std::size_t>(gRuntime.vulkanSplitsBeforeInference)
                    ? total - static_cast<std::size_t>(gRuntime.vulkanSplitsBeforeInference)
                    : 0);
        gRuntime.vulkanSplitCount = splitCount;
        gRuntime.vulkanComputeEvidence = splitCount > 0;
        gRuntime.vulkanSplitLines.clear();
        collectRuntimeSplitLines(
                logs, static_cast<std::size_t>(gRuntime.vulkanSplitsBeforeInference),
                gRuntime.vulkanSplitLines);
        if (gRuntime.sampler != nullptr) {
            gBackendRuntime.llamaSamplerFree(gRuntime.sampler);
            gRuntime.sampler = nullptr;
        }
        if (gRuntime.batch != nullptr) {
            gBackendRuntime.llamaBatchExtFree(gRuntime.batch);
            gRuntime.batch = nullptr;
        }
        gRuntime.generationActive = false;
        gRuntime.hasPendingToken = false;
        gRuntime.stopReason = reason;
        const std::string json = runtimeNextTokenJson(
                ok, true, cancelled, eog, token, piece, gRuntime.generatedCount,
                gRuntime.position, decodeMs, sampleMs, reason, errorCode, error,
                gRuntime.vulkanSplitCount, gRuntime.vulkanComputeEvidence,
                static_cast<int32_t>(gRuntime.pendingUtf8.size()));
        gRuntime.pendingUtf8.clear();
        return json;
    };

    if (gModelTestStopRequested.load()) {
        const std::string piece = gRuntime.pendingUtf8;
        gRuntime.pendingUtf8.clear();
        return finish(true, false, -1, piece, true, "", "", "cancelled", 0.0, 0.0);
    }

    double decodeMs = 0.0;
    if (gRuntime.hasPendingToken) {
        const llama_pos expectedPosition = gRuntime.position;
        gBackendRuntime.llamaBatchExtClear(gRuntime.batch);
        const int32_t batchIndex = gBackendRuntime.llamaBatchExtAddToken(
                gRuntime.batch, 0, gRuntime.pendingToken);
        if (batchIndex < 0) {
            return finish(false, false, gRuntime.pendingToken, "", false,
                    "GENERATION_DECODE_FAILED",
                    "Could not add the previous token to the batch.", "error",
                    0.0, 0.0);
        }
        gBackendRuntime.llamaBatchExtSetPos(
                gRuntime.batch, batchIndex, &expectedPosition);
        gBackendRuntime.llamaBatchExtSetOutputLogits(
                gRuntime.batch, batchIndex, true);
        gRuntime.hasPendingToken = false;
        const auto decodeStart = std::chrono::steady_clock::now();
        int32_t decodeResult = 0;
        try {
            decodeResult = gBackendRuntime.llamaProcess(
                    gRuntime.context, LLAMA_PROCESS_TYPE_DECODE, gRuntime.batch);
        } catch (const std::exception &exception) {
            return finish(false, false, -1, "", false, "GENERATION_DECODE_FAILED",
                    std::string("Generation decode failed: ") + exception.what(),
                    "error", 0.0, 0.0);
        }
        const auto decodeEnd = std::chrono::steady_clock::now();
        decodeMs = std::chrono::duration<double, std::milli>(
                decodeEnd - decodeStart).count();
        if (decodeResult != 0) {
            const bool cancelled = gModelTestStopRequested.load();
            return finish(cancelled, false, -1, "", cancelled, cancelled ? "" : "GENERATION_DECODE_FAILED",
                    cancelled ? "" : "llama_process failed while generating.",
                    cancelled ? "cancelled" : "error", decodeMs, 0.0);
        }
        ++gRuntime.position;
    }

    if (gModelTestStopRequested.load()) {
        const std::string piece = gRuntime.pendingUtf8;
        gRuntime.pendingUtf8.clear();
        return finish(true, false, -1, piece, true, "", "", "cancelled", decodeMs, 0.0);
    }
    if (gRuntime.generatedCount >= gRuntime.maxTokens) {
        return finish(false, false, -1, gRuntime.pendingUtf8, true, "", "",
                "max_tokens", decodeMs, 0.0);
    }

    const auto sampleStart = std::chrono::steady_clock::now();
    llama_token token = 0;
    try {
        token = gBackendRuntime.llamaSamplerSample(
                gRuntime.sampler, gRuntime.context, -1);
    } catch (const std::exception &exception) {
        return finish(false, false, -1, "", false, "SAMPLING_FAILED",
                std::string("Sampling failed: ") + exception.what(), "error",
                decodeMs, 0.0);
    }
    const auto sampleEnd = std::chrono::steady_clock::now();
    const double sampleMs = std::chrono::duration<double, std::milli>(
            sampleEnd - sampleStart).count();
    if (token < 0) {
        return finish(false, false, token, "", false, "SAMPLING_FAILED",
                "llama_sampler_sample returned an invalid token.", "error",
                decodeMs, sampleMs);
    }
    if (gBackendRuntime.llamaVocabIsEog(gRuntime.vocab, token)) {
        const std::string piece = gRuntime.pendingUtf8;
        gRuntime.pendingUtf8.clear();
        return finish(false, true, token, piece, true, "", "", "eog",
                decodeMs, sampleMs);
    }

    const std::string tokenBytes = runtimeTokenPiece(gRuntime.vocab, token);
    gRuntime.pendingUtf8 += tokenBytes;
    ++gRuntime.generatedCount;

    if (gRuntime.generatedCount >= gRuntime.maxTokens) {
        const std::string piece = gRuntime.pendingUtf8;
        gRuntime.pendingUtf8.clear();
        return finish(false, false, token, piece, true, "", "", "max_tokens",
                decodeMs, sampleMs);
    }

    const std::size_t complete = utf8CompletePrefixLength(gRuntime.pendingUtf8);
    const std::string piece = gRuntime.pendingUtf8.substr(0, complete);
    gRuntime.pendingUtf8.erase(0, complete);
    gRuntime.pendingToken = token;
    gRuntime.hasPendingToken = true;
    return runtimeNextTokenJson(true, false, false, false, token, piece,
            gRuntime.generatedCount, gRuntime.position, decodeMs, sampleMs, "",
            "", "", 0, false,
            static_cast<int32_t>(gRuntime.pendingUtf8.size()));
}
