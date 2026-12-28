#define VK_NO_PROTOTYPES

#include <vulkan/vulkan.h>
#include <llama.h>
#include <ggml-backend.h>

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <exception>
#include <iomanip>
#include <mutex>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace {

constexpr const char *kTag = "MaliVulkanProbe";

std::string versionString(uint32_t version) {
    char buffer[48];
    std::snprintf(buffer, sizeof(buffer), "%u.%u.%u",
                  VK_API_VERSION_MAJOR(version),
                  VK_API_VERSION_MINOR(version),
                  VK_API_VERSION_PATCH(version));
    return std::string(buffer);
}

std::string resultString(VkResult result) {
    switch (result) {
        case VK_SUCCESS: return "VK_SUCCESS";
        case VK_NOT_READY: return "VK_NOT_READY";
        case VK_TIMEOUT: return "VK_TIMEOUT";
        case VK_EVENT_SET: return "VK_EVENT_SET";
        case VK_EVENT_RESET: return "VK_EVENT_RESET";
        case VK_INCOMPLETE: return "VK_INCOMPLETE";
        case VK_ERROR_OUT_OF_HOST_MEMORY: return "VK_ERROR_OUT_OF_HOST_MEMORY";
        case VK_ERROR_OUT_OF_DEVICE_MEMORY: return "VK_ERROR_OUT_OF_DEVICE_MEMORY";
        case VK_ERROR_INITIALIZATION_FAILED: return "VK_ERROR_INITIALIZATION_FAILED";
        case VK_ERROR_DEVICE_LOST: return "VK_ERROR_DEVICE_LOST";
        case VK_ERROR_MEMORY_MAP_FAILED: return "VK_ERROR_MEMORY_MAP_FAILED";
        case VK_ERROR_LAYER_NOT_PRESENT: return "VK_ERROR_LAYER_NOT_PRESENT";
        case VK_ERROR_EXTENSION_NOT_PRESENT: return "VK_ERROR_EXTENSION_NOT_PRESENT";
        case VK_ERROR_FEATURE_NOT_PRESENT: return "VK_ERROR_FEATURE_NOT_PRESENT";
        case VK_ERROR_INCOMPATIBLE_DRIVER: return "VK_ERROR_INCOMPATIBLE_DRIVER";
        case VK_ERROR_TOO_MANY_OBJECTS: return "VK_ERROR_TOO_MANY_OBJECTS";
        case VK_ERROR_FORMAT_NOT_SUPPORTED: return "VK_ERROR_FORMAT_NOT_SUPPORTED";
        case VK_ERROR_UNKNOWN: return "VK_ERROR_UNKNOWN";
        default:
            return "VK_ERROR_" + std::to_string(static_cast<int>(result));
    }
}

std::string deviceTypeString(VkPhysicalDeviceType type) {
    switch (type) {
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "INTEGRATED_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return "DISCRETE_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return "VIRTUAL_GPU";
        case VK_PHYSICAL_DEVICE_TYPE_CPU: return "CPU";
        case VK_PHYSICAL_DEVICE_TYPE_OTHER: return "OTHER";
        default: return "UNKNOWN";
    }
}

std::string lowerCopy(std::string value) {
    std::transform(value.begin(), value.end(), value.begin(),
                   [](unsigned char character) {
                       return static_cast<char>(std::tolower(character));
                   });
    return value;
}

bool contains(const std::string &value, const char *needle) {
    return value.find(needle) != std::string::npos;
}

size_t boundedLength(const char *value, size_t maxLength) {
    size_t length = 0;
    while (length < maxLength && value[length] != '\0') {
        ++length;
    }
    return length;
}

void appendUnicodeEscape(std::string &escaped, uint32_t codepoint) {
    if (codepoint <= 0xFFFFu) {
        char buffer[8];
        std::snprintf(buffer, sizeof(buffer), "\\u%04x",
                      static_cast<unsigned int>(codepoint));
        escaped += buffer;
        return;
    }
    codepoint -= 0x10000u;
    const uint32_t high = 0xD800u + (codepoint >> 10);
    const uint32_t low = 0xDC00u + (codepoint & 0x3FFu);
    char buffer[16];
    std::snprintf(buffer, sizeof(buffer), "\\u%04x\\u%04x",
                  static_cast<unsigned int>(high),
                  static_cast<unsigned int>(low));
    escaped += buffer;
}

std::string jsonEscape(const std::string &value) {
    std::string escaped;
    escaped.reserve(value.size() + 8);
    const std::size_t size = value.size();
    for (std::size_t index = 0; index < size;) {
        const unsigned char character = static_cast<unsigned char>(value[index]);
        if (character < 0x80u) {
            switch (character) {
                case '"': escaped += "\\\""; break;
                case '\\': escaped += "\\\\"; break;
                case '\b': escaped += "\\b"; break;
                case '\f': escaped += "\\f"; break;
                case '\n': escaped += "\\n"; break;
                case '\r': escaped += "\\r"; break;
                case '\t': escaped += "\\t"; break;
                default:
                    if (character < 0x20u) {
                        char buffer[8];
                        std::snprintf(buffer, sizeof(buffer), "\\u%04x",
                                      static_cast<unsigned int>(character));
                        escaped += buffer;
                    } else {
                        escaped += static_cast<char>(character);
                    }
                    break;
            }
            ++index;
            continue;
        }

        std::size_t length = 0;
        uint32_t codepoint = 0;
        if ((character & 0xE0u) == 0xC0u) {
            length = 2;
            codepoint = character & 0x1Fu;
        } else if ((character & 0xF0u) == 0xE0u) {
            length = 3;
            codepoint = character & 0x0Fu;
        } else if ((character & 0xF8u) == 0xF0u) {
            length = 4;
            codepoint = character & 0x07u;
        }
        bool valid = length != 0 && index + length <= size;
        if (valid) {
            for (std::size_t offset = 1; offset < length; ++offset) {
                const unsigned char continuation =
                        static_cast<unsigned char>(value[index + offset]);
                if ((continuation & 0xC0u) != 0x80u) {
                    valid = false;
                    break;
                }
                codepoint = (codepoint << 6) | (continuation & 0x3Fu);
            }
        }
        if (!valid) {
            appendUnicodeEscape(escaped, 0xFFFDu);
            ++index;
            continue;
        }
        appendUnicodeEscape(escaped, codepoint);
        index += length;
    }
    return escaped;
}

std::string jsonQuote(const std::string &value) {
    return "\"" + jsonEscape(value) + "\"";
}

struct DeviceReport {
    std::string name;
    std::string vendorId;
    std::string deviceId;
    std::string apiVersion;
    std::string driverVersion;
    std::string deviceType;
    bool software = false;
    bool mali = false;
    bool maliG615 = false;
    bool maliG615Mc2 = false;
};

struct ProbeData {
    bool loaderOk = false;
    std::string loaderError;
    std::string loaderVersion = "unavailable";
    std::string requestedApiVersion;
    bool instanceOk = false;
    std::string instanceError;
    bool enumerationOk = false;
    std::string enumerationError;
    int deviceCount = 0;
    bool maliDeviceIdentified = false;
    bool maliG615Mc2Identified = false;
    std::vector<DeviceReport> devices;
    std::string topError;
};

ProbeData runProbe() {
    ProbeData data;
    data.requestedApiVersion = versionString(VK_API_VERSION_1_2);

    void *library = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (library == nullptr) {
        const char *error = dlerror();
        data.loaderError = std::string("dlopen(libvulkan.so) failed: ")
                + (error != nullptr ? error : "unknown error");
        __android_log_print(ANDROID_LOG_ERROR, kTag, "%s", data.loaderError.c_str());
        return data;
    }

    auto getInstanceProcAddr =
            reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(library, "vkGetInstanceProcAddr"));
    auto createInstance =
            reinterpret_cast<PFN_vkCreateInstance>(dlsym(library, "vkCreateInstance"));
    if (getInstanceProcAddr == nullptr || createInstance == nullptr) {
        data.loaderError = "libvulkan.so loaded but required entry points are missing";
        __android_log_print(ANDROID_LOG_ERROR, kTag, "%s", data.loaderError.c_str());
        dlclose(library);
        return data;
    }

    using EnumerateInstanceVersionFn = VkResult (VKAPI_PTR *)(uint32_t *);
    auto enumerateInstanceVersion = reinterpret_cast<EnumerateInstanceVersionFn>(
            dlsym(library, "vkEnumerateInstanceVersion"));
    if (enumerateInstanceVersion != nullptr) {
        uint32_t loaderVersion = VK_API_VERSION_1_0;
        VkResult versionResult = enumerateInstanceVersion(&loaderVersion);
        if (versionResult == VK_SUCCESS) {
            data.loaderVersion = versionString(loaderVersion);
        }
    }

    data.loaderOk = true;

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "MaliVulkanProbe";
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.pEngineName = "None";
    appInfo.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.apiVersion = VK_API_VERSION_1_2;

    VkInstanceCreateInfo createInfo{};
    createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    createInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult instanceResult = createInstance(&createInfo, nullptr, &instance);
    if (instanceResult != VK_SUCCESS) {
        data.instanceError = resultString(instanceResult);
        __android_log_print(ANDROID_LOG_ERROR, kTag, "vkCreateInstance failed: %s",
                            data.instanceError.c_str());
        dlclose(library);
        return data;
    }
    data.instanceOk = true;

    auto enumeratePhysicalDevices = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(
            getInstanceProcAddr(instance, "vkEnumeratePhysicalDevices"));
    auto getPhysicalDeviceProperties = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(
            getInstanceProcAddr(instance, "vkGetPhysicalDeviceProperties"));
    auto destroyInstance = reinterpret_cast<PFN_vkDestroyInstance>(
            getInstanceProcAddr(instance, "vkDestroyInstance"));

    if (enumeratePhysicalDevices == nullptr || getPhysicalDeviceProperties == nullptr) {
        data.enumerationError = "vkEnumeratePhysicalDevices or vkGetPhysicalDeviceProperties missing";
    } else {
        uint32_t deviceCount = 0;
        VkResult countResult = enumeratePhysicalDevices(instance, &deviceCount, nullptr);
        if (countResult != VK_SUCCESS) {
            data.enumerationError = resultString(countResult);
        } else {
            std::vector<VkPhysicalDevice> physicalDevices(deviceCount);
            uint32_t returnedCount = deviceCount;
            if (deviceCount > 0) {
                VkResult devicesResult = enumeratePhysicalDevices(
                        instance, &returnedCount, physicalDevices.data());
                if (devicesResult != VK_SUCCESS && devicesResult != VK_INCOMPLETE) {
                    data.enumerationError = resultString(devicesResult);
                } else {
                    data.enumerationOk = true;
                    data.deviceCount = static_cast<int>(returnedCount);
                    physicalDevices.resize(returnedCount);
                }
            } else {
                data.enumerationOk = true;
                data.deviceCount = 0;
            }

            if (data.enumerationOk) {
                for (VkPhysicalDevice physicalDevice : physicalDevices) {
                    VkPhysicalDeviceProperties properties{};
                    getPhysicalDeviceProperties(physicalDevice, &properties);

                    DeviceReport report;
                    report.name.assign(
                            properties.deviceName,
                            boundedLength(properties.deviceName,
                                          VK_MAX_PHYSICAL_DEVICE_NAME_SIZE));

                    char buffer[32];
                    std::snprintf(buffer, sizeof(buffer), "0x%04x",
                                  static_cast<unsigned int>(properties.vendorID));
                    report.vendorId = buffer;
                    std::snprintf(buffer, sizeof(buffer), "0x%04x",
                                  static_cast<unsigned int>(properties.deviceID));
                    report.deviceId = buffer;
                    report.apiVersion = versionString(properties.apiVersion);
                    std::snprintf(buffer, sizeof(buffer), "0x%08x",
                                  static_cast<unsigned int>(properties.driverVersion));
                    report.driverVersion = buffer;
                    report.deviceType = deviceTypeString(properties.deviceType);

                    std::string lowerName = lowerCopy(report.name);
                    report.software =
                            contains(lowerName, "swiftshader")
                            || contains(lowerName, "llvmpipe")
                            || contains(lowerName, "lavapipe")
                            || contains(lowerName, "softpipe")
                            || contains(lowerName, "software")
                            || properties.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU;
                    bool armVendor = properties.vendorID == 0x13B5u;
                    report.mali = armVendor && contains(lowerName, "mali") && !report.software;
                    report.maliG615 = report.mali && contains(lowerName, "g615");
                    report.maliG615Mc2 = report.maliG615 && contains(lowerName, "mc2");

                    if (report.mali) {
                        data.maliDeviceIdentified = true;
                    }
                    if (report.maliG615Mc2) {
                        data.maliG615Mc2Identified = true;
                    }
                    data.devices.push_back(report);
                    __android_log_print(ANDROID_LOG_INFO, kTag,
                                        "Vulkan device: %s vendor=%s device=%s api=%s",
                                        report.name.c_str(), report.vendorId.c_str(),
                                        report.deviceId.c_str(), report.apiVersion.c_str());
                }
            }
        }
    }

    if (destroyInstance != nullptr) {
        destroyInstance(instance, nullptr);
    }
    dlclose(library);
    return data;
}

std::string probeJson(const ProbeData &data) {
    std::ostringstream out;
    out << "{";
    out << "\"loader_ok\":" << (data.loaderOk ? "true" : "false") << ",";
    out << "\"loader_error\":" << jsonQuote(data.loaderError) << ",";
    out << "\"loader_version\":" << jsonQuote(data.loaderVersion) << ",";
    out << "\"api_version_requested\":" << jsonQuote(data.requestedApiVersion) << ",";
    out << "\"instance_ok\":" << (data.instanceOk ? "true" : "false") << ",";
    out << "\"instance_error\":" << jsonQuote(data.instanceError) << ",";
    out << "\"enumeration_ok\":" << (data.enumerationOk ? "true" : "false") << ",";
    out << "\"enumeration_error\":" << jsonQuote(data.enumerationError) << ",";
    out << "\"device_count\":" << data.deviceCount << ",";
    out << "\"devices\":[";
    for (size_t index = 0; index < data.devices.size(); index++) {
        const DeviceReport &device = data.devices[index];
        if (index > 0) {
            out << ",";
        }
        out << "{";
        out << "\"name\":" << jsonQuote(device.name) << ",";
        out << "\"vendor_id\":" << jsonQuote(device.vendorId) << ",";
        out << "\"device_id\":" << jsonQuote(device.deviceId) << ",";
        out << "\"api_version\":" << jsonQuote(device.apiVersion) << ",";
        out << "\"driver_version\":" << jsonQuote(device.driverVersion) << ",";
        out << "\"device_type\":" << jsonQuote(device.deviceType) << ",";
        out << "\"software\":" << (device.software ? "true" : "false") << ",";
        out << "\"mali\":" << (device.mali ? "true" : "false") << ",";
        out << "\"mali_g615\":" << (device.maliG615 ? "true" : "false") << ",";
        out << "\"mali_g615_mc2\":" << (device.maliG615Mc2 ? "true" : "false");
        out << "}";
    }
    out << "],";
    out << "\"mali_device_identified\":"
        << (data.maliDeviceIdentified ? "true" : "false") << ",";
    out << "\"mali_g615_mc2_identified\":"
        << (data.maliG615Mc2Identified ? "true" : "false") << ",";
    out << "\"error\":" << jsonQuote(data.topError);
    out << "}";
    return out.str();
}

std::string failureJson(const std::string &message) {
    ProbeData data;
    data.topError = message;
    return probeJson(data);
}

struct BackendDeviceReport {
    std::string registry;
    std::string name;
    std::string description;
    std::string type;
    uint64_t memoryFree = 0;
    uint64_t memoryTotal = 0;
    bool vulkan = false;
};

struct BackendData {
    bool librariesLoaded = false;
    std::string librariesError;
    bool backendLoadCalled = false;
    bool backendInitialized = false;
    bool pluginsLoaded = false;
    bool vulkanPluginLoaded = false;
    bool cpuPluginLoaded = false;
    std::vector<std::string> registryNames;
    bool vulkanDeviceEnumerated = false;
    std::vector<BackendDeviceReport> devices;
    bool gpuOffloadKnown = false;
    bool gpuOffloadSupported = false;
    std::string error;
    std::string nativeLibraryDir;
    std::vector<std::string> logs;
};

using BackendDevTypeFn = enum ggml_backend_dev_type (*)(ggml_backend_dev_t);

struct BackendRuntime {
    std::recursive_mutex mutex;
    void *baseLibrary = nullptr;
    void *ggmlLibrary = nullptr;
    void *llamaLibrary = nullptr;
    bool librariesLoaded = false;
    bool logCallbackSet = false;
    bool backendInitialized = false;
    bool backendLoadCalled = false;

    decltype(&llama_backend_init) llamaBackendInit = nullptr;
    decltype(&llama_backend_free) llamaBackendFree = nullptr;
    decltype(&llama_supports_gpu_offload) llamaSupportsGpuOffload = nullptr;
    decltype(&llama_log_set) llamaLogSet = nullptr;
    decltype(&llama_model_default_params) llamaModelDefaultParams = nullptr;
    decltype(&llama_model_load_from_file_ptr) llamaModelLoadFromFilePtr = nullptr;
    decltype(&llama_model_free) llamaModelFree = nullptr;
    decltype(&llama_model_get_vocab) llamaModelGetVocab = nullptr;
    decltype(&llama_model_n_layer) llamaModelNLayer = nullptr;
    decltype(&llama_model_meta_val_str) llamaModelMetaValStr = nullptr;
    decltype(&llama_model_desc) llamaModelDesc = nullptr;
    decltype(&llama_model_size) llamaModelSize = nullptr;
    decltype(&llama_model_n_params) llamaModelNParams = nullptr;
    decltype(&llama_model_ftype) llamaModelFtype = nullptr;
    decltype(&llama_ftype_name) llamaFtypeName = nullptr;
    decltype(&llama_context_default_params) llamaContextDefaultParams = nullptr;
    decltype(&llama_init_from_model) llamaInitFromModel = nullptr;
    decltype(&llama_free) llamaFree = nullptr;
    decltype(&llama_tokenize) llamaTokenize = nullptr;
    decltype(&llama_token_to_piece) llamaTokenToPiece = nullptr;
    decltype(&llama_detokenize) llamaDetokenize = nullptr;
    decltype(&llama_vocab_is_eog) llamaVocabIsEog = nullptr;
    decltype(&llama_sampler_chain_default_params) llamaSamplerChainDefaultParams = nullptr;
    decltype(&llama_sampler_chain_init) llamaSamplerChainInit = nullptr;
    decltype(&llama_sampler_init_greedy) llamaSamplerInitGreedy = nullptr;
    decltype(&llama_sampler_chain_add) llamaSamplerChainAdd = nullptr;
    decltype(&llama_sampler_sample) llamaSamplerSample = nullptr;
    decltype(&llama_sampler_free) llamaSamplerFree = nullptr;
    decltype(&llama_batch_ext_init) llamaBatchExtInit = nullptr;
    decltype(&llama_batch_ext_free) llamaBatchExtFree = nullptr;
    decltype(&llama_batch_ext_clear) llamaBatchExtClear = nullptr;
    decltype(&llama_batch_ext_add_token) llamaBatchExtAddToken = nullptr;
    decltype(&llama_batch_ext_set_pos) llamaBatchExtSetPos = nullptr;
    decltype(&llama_batch_ext_set_output_logits) llamaBatchExtSetOutputLogits = nullptr;
    decltype(&llama_process) llamaProcess = nullptr;
    decltype(&llama_model_chat_template) llamaModelChatTemplate = nullptr;
    decltype(&llama_chat_apply_template) llamaChatApplyTemplate = nullptr;
    decltype(&llama_get_memory) llamaGetMemory = nullptr;
    decltype(&llama_memory_clear) llamaMemoryClear = nullptr;
    decltype(&llama_sampler_init_penalties) llamaSamplerInitPenalties = nullptr;
    decltype(&llama_sampler_init_top_k) llamaSamplerInitTopK = nullptr;
    decltype(&llama_sampler_init_top_p) llamaSamplerInitTopP = nullptr;
    decltype(&llama_sampler_init_min_p) llamaSamplerInitMinP = nullptr;
    decltype(&llama_sampler_init_temp) llamaSamplerInitTemp = nullptr;
    decltype(&llama_sampler_init_dist) llamaSamplerInitDist = nullptr;
    decltype(&llama_vocab_n_tokens) llamaVocabNTokens = nullptr;
    decltype(&llama_vocab_is_control) llamaVocabIsControl = nullptr;
    decltype(&llama_model_has_encoder) llamaModelHasEncoder = nullptr;
    decltype(&ggml_backend_load_all_from_path) ggmlBackendLoadAllFromPath = nullptr;
    decltype(&ggml_backend_load) ggmlBackendLoad = nullptr;
    decltype(&ggml_backend_reg_count) ggmlBackendRegCount = nullptr;
    decltype(&ggml_backend_reg_get) ggmlBackendRegGet = nullptr;
    decltype(&ggml_backend_unload) ggmlBackendUnload = nullptr;
    decltype(&ggml_backend_dev_count) ggmlBackendDevCount = nullptr;
    decltype(&ggml_backend_dev_get) ggmlBackendDevGet = nullptr;
    decltype(&ggml_backend_reg_name) ggmlBackendRegName = nullptr;
    decltype(&ggml_backend_dev_name) ggmlBackendDevName = nullptr;
    decltype(&ggml_backend_dev_description) ggmlBackendDevDescription = nullptr;
    BackendDevTypeFn ggmlBackendDevType = nullptr;
    decltype(&ggml_backend_dev_memory) ggmlBackendDevMemory = nullptr;
    decltype(&ggml_backend_dev_backend_reg) ggmlBackendDevBackendReg = nullptr;
};

BackendRuntime gBackendRuntime;
std::mutex gBackendLogMutex;
std::deque<std::string> gBackendLogEntries;
constexpr std::size_t kMaxBackendLogEntries = 4000;
std::atomic<bool> gModelTestStopRequested{false};
std::atomic<bool> gLegacyModelTestRunning{false};
std::atomic<bool> gM4ModelLoaded{false};
constexpr const char *kModelTestPrompt = "The capital of Japan is";

struct LegacyModelTestGuard {
    LegacyModelTestGuard() {
        gLegacyModelTestRunning.store(true);
    }

    ~LegacyModelTestGuard() {
        gLegacyModelTestRunning.store(false);
    }
};

int androidLogPriority(enum ggml_log_level level) {
    switch (level) {
        case GGML_LOG_LEVEL_DEBUG: return ANDROID_LOG_DEBUG;
        case GGML_LOG_LEVEL_INFO: return ANDROID_LOG_INFO;
        case GGML_LOG_LEVEL_WARN: return ANDROID_LOG_WARN;
        case GGML_LOG_LEVEL_ERROR: return ANDROID_LOG_ERROR;
        case GGML_LOG_LEVEL_NONE:
        case GGML_LOG_LEVEL_CONT:
        default:
            return ANDROID_LOG_INFO;
    }
}

void backendLogCallback(enum ggml_log_level level, const char *text, void *) {
    if (text == nullptr) {
        return;
    }
    __android_log_print(androidLogPriority(level), kTag, "%s", text);
    std::string entry(text);
    while (!entry.empty() && (entry.back() == '\n' || entry.back() == '\r')) {
        entry.pop_back();
    }
    if (entry.empty()) {
        return;
    }
    std::lock_guard<std::mutex> lock(gBackendLogMutex);
    gBackendLogEntries.push_back(entry);
    while (gBackendLogEntries.size() > kMaxBackendLogEntries) {
        gBackendLogEntries.pop_front();
    }
}

void clearBackendLogs() {
    std::lock_guard<std::mutex> lock(gBackendLogMutex);
    gBackendLogEntries.clear();
}

std::vector<std::string> snapshotBackendLogs() {
    std::lock_guard<std::mutex> lock(gBackendLogMutex);
    return std::vector<std::string>(gBackendLogEntries.begin(), gBackendLogEntries.end());
}

std::string joinPath(const std::string &directory, const char *filename) {
    if (directory.empty()) {
        return filename;
    }
    if (directory.back() == '/') {
        return directory + filename;
    }
    return directory + "/" + filename;
}

void appendError(std::string &error, const std::string &message) {
    if (!error.empty()) {
        error += "; ";
    }
    error += message;
}

void *openBackendLibrary(const std::string &directory, const char *filename,
                         std::string &error) {
    const std::string path = joinPath(directory, filename);
    void *handle = dlopen(path.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (handle == nullptr) {
        const char *message = dlerror();
        appendError(error, "dlopen " + path + " failed: "
                + (message != nullptr ? message : "unknown error"));
    }
    return handle;
}

template <typename FunctionType>
FunctionType resolveBackendSymbol(void *handle, const char *name, std::string &error) {
    dlerror();
    void *symbol = dlsym(handle, name);
    const char *message = dlerror();
    if (message != nullptr) {
        appendError(error, std::string("missing ") + name + ": " + message);
        return nullptr;
    }
    if (symbol == nullptr) {
        appendError(error, std::string("missing ") + name);
        return nullptr;
    }
    return reinterpret_cast<FunctionType>(symbol);
}

const char *backendDeviceTypeName(enum ggml_backend_dev_type type) {
    switch (type) {
        case GGML_BACKEND_DEVICE_TYPE_CPU: return "CPU";
        case GGML_BACKEND_DEVICE_TYPE_GPU: return "GPU";
        case GGML_BACKEND_DEVICE_TYPE_IGPU: return "IGPU";
        case GGML_BACKEND_DEVICE_TYPE_ACCEL: return "ACCEL";
        case GGML_BACKEND_DEVICE_TYPE_META: return "META";
        default: return "UNKNOWN";
    }
}

bool ensureBackendCoreLibraries(const std::string &libraryDir, std::string &error) {
    if (gBackendRuntime.librariesLoaded) {
        return true;
    }
    if (gBackendRuntime.baseLibrary == nullptr) {
        gBackendRuntime.baseLibrary =
                openBackendLibrary(libraryDir, "libggml-base.so", error);
        if (gBackendRuntime.baseLibrary == nullptr) {
            return false;
        }
    }
    if (gBackendRuntime.ggmlLibrary == nullptr) {
        gBackendRuntime.ggmlLibrary =
                openBackendLibrary(libraryDir, "libggml.so", error);
        if (gBackendRuntime.ggmlLibrary == nullptr) {
            return false;
        }
    }
    if (gBackendRuntime.llamaLibrary == nullptr) {
        gBackendRuntime.llamaLibrary =
                openBackendLibrary(libraryDir, "libllama.so", error);
        if (gBackendRuntime.llamaLibrary == nullptr) {
            return false;
        }
    }

    gBackendRuntime.llamaBackendInit =
            resolveBackendSymbol<decltype(&llama_backend_init)>(
                    gBackendRuntime.llamaLibrary, "llama_backend_init", error);
    gBackendRuntime.llamaBackendFree =
            resolveBackendSymbol<decltype(&llama_backend_free)>(
                    gBackendRuntime.llamaLibrary, "llama_backend_free", error);
    gBackendRuntime.llamaSupportsGpuOffload =
            resolveBackendSymbol<decltype(&llama_supports_gpu_offload)>(
                    gBackendRuntime.llamaLibrary, "llama_supports_gpu_offload", error);
    gBackendRuntime.llamaLogSet =
            resolveBackendSymbol<decltype(&llama_log_set)>(
                    gBackendRuntime.llamaLibrary, "llama_log_set", error);

    gBackendRuntime.llamaModelDefaultParams =
            resolveBackendSymbol<decltype(&llama_model_default_params)>(
                    gBackendRuntime.llamaLibrary, "llama_model_default_params", error);
    gBackendRuntime.llamaModelLoadFromFilePtr =
            resolveBackendSymbol<decltype(&llama_model_load_from_file_ptr)>(
                    gBackendRuntime.llamaLibrary, "llama_model_load_from_file_ptr", error);
    gBackendRuntime.llamaModelFree =
            resolveBackendSymbol<decltype(&llama_model_free)>(
                    gBackendRuntime.llamaLibrary, "llama_model_free", error);
    gBackendRuntime.llamaModelGetVocab =
            resolveBackendSymbol<decltype(&llama_model_get_vocab)>(
                    gBackendRuntime.llamaLibrary, "llama_model_get_vocab", error);
    gBackendRuntime.llamaModelNLayer =
            resolveBackendSymbol<decltype(&llama_model_n_layer)>(
                    gBackendRuntime.llamaLibrary, "llama_model_n_layer", error);
    gBackendRuntime.llamaModelMetaValStr =
            resolveBackendSymbol<decltype(&llama_model_meta_val_str)>(
                    gBackendRuntime.llamaLibrary, "llama_model_meta_val_str", error);
    gBackendRuntime.llamaModelDesc =
            resolveBackendSymbol<decltype(&llama_model_desc)>(
                    gBackendRuntime.llamaLibrary, "llama_model_desc", error);
    gBackendRuntime.llamaModelSize =
            resolveBackendSymbol<decltype(&llama_model_size)>(
                    gBackendRuntime.llamaLibrary, "llama_model_size", error);
    gBackendRuntime.llamaModelNParams =
            resolveBackendSymbol<decltype(&llama_model_n_params)>(
                    gBackendRuntime.llamaLibrary, "llama_model_n_params", error);
    gBackendRuntime.llamaModelFtype =
            resolveBackendSymbol<decltype(&llama_model_ftype)>(
                    gBackendRuntime.llamaLibrary, "llama_model_ftype", error);
    gBackendRuntime.llamaFtypeName =
            resolveBackendSymbol<decltype(&llama_ftype_name)>(
                    gBackendRuntime.llamaLibrary, "llama_ftype_name", error);
    gBackendRuntime.llamaContextDefaultParams =
            resolveBackendSymbol<decltype(&llama_context_default_params)>(
                    gBackendRuntime.llamaLibrary, "llama_context_default_params", error);
    gBackendRuntime.llamaInitFromModel =
            resolveBackendSymbol<decltype(&llama_init_from_model)>(
                    gBackendRuntime.llamaLibrary, "llama_init_from_model", error);
    gBackendRuntime.llamaFree =
            resolveBackendSymbol<decltype(&llama_free)>(
                    gBackendRuntime.llamaLibrary, "llama_free", error);
    gBackendRuntime.llamaTokenize =
            resolveBackendSymbol<decltype(&llama_tokenize)>(
                    gBackendRuntime.llamaLibrary, "llama_tokenize", error);
    gBackendRuntime.llamaTokenToPiece =
            resolveBackendSymbol<decltype(&llama_token_to_piece)>(
                    gBackendRuntime.llamaLibrary, "llama_token_to_piece", error);
    gBackendRuntime.llamaDetokenize =
            resolveBackendSymbol<decltype(&llama_detokenize)>(
                    gBackendRuntime.llamaLibrary, "llama_detokenize", error);
    gBackendRuntime.llamaVocabIsEog =
            resolveBackendSymbol<decltype(&llama_vocab_is_eog)>(
                    gBackendRuntime.llamaLibrary, "llama_vocab_is_eog", error);
    gBackendRuntime.llamaSamplerChainDefaultParams =
            resolveBackendSymbol<decltype(&llama_sampler_chain_default_params)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_chain_default_params", error);
    gBackendRuntime.llamaSamplerChainInit =
            resolveBackendSymbol<decltype(&llama_sampler_chain_init)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_chain_init", error);
    gBackendRuntime.llamaSamplerInitGreedy =
            resolveBackendSymbol<decltype(&llama_sampler_init_greedy)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_init_greedy", error);
    gBackendRuntime.llamaSamplerChainAdd =
            resolveBackendSymbol<decltype(&llama_sampler_chain_add)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_chain_add", error);
    gBackendRuntime.llamaSamplerSample =
            resolveBackendSymbol<decltype(&llama_sampler_sample)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_sample", error);
    gBackendRuntime.llamaSamplerFree =
            resolveBackendSymbol<decltype(&llama_sampler_free)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_free", error);
    gBackendRuntime.llamaBatchExtInit =
            resolveBackendSymbol<decltype(&llama_batch_ext_init)>(
                    gBackendRuntime.llamaLibrary, "llama_batch_ext_init", error);
    gBackendRuntime.llamaBatchExtFree =
            resolveBackendSymbol<decltype(&llama_batch_ext_free)>(
                    gBackendRuntime.llamaLibrary, "llama_batch_ext_free", error);
    gBackendRuntime.llamaBatchExtClear =
            resolveBackendSymbol<decltype(&llama_batch_ext_clear)>(
                    gBackendRuntime.llamaLibrary, "llama_batch_ext_clear", error);
    gBackendRuntime.llamaBatchExtAddToken =
            resolveBackendSymbol<decltype(&llama_batch_ext_add_token)>(
                    gBackendRuntime.llamaLibrary, "llama_batch_ext_add_token", error);
    gBackendRuntime.llamaBatchExtSetPos =
            resolveBackendSymbol<decltype(&llama_batch_ext_set_pos)>(
                    gBackendRuntime.llamaLibrary, "llama_batch_ext_set_pos", error);
    gBackendRuntime.llamaBatchExtSetOutputLogits =
            resolveBackendSymbol<decltype(&llama_batch_ext_set_output_logits)>(
                    gBackendRuntime.llamaLibrary, "llama_batch_ext_set_output_logits", error);
    gBackendRuntime.llamaProcess =
            resolveBackendSymbol<decltype(&llama_process)>(
                    gBackendRuntime.llamaLibrary, "llama_process", error);
    gBackendRuntime.llamaModelChatTemplate =
            resolveBackendSymbol<decltype(&llama_model_chat_template)>(
                    gBackendRuntime.llamaLibrary, "llama_model_chat_template", error);
    gBackendRuntime.llamaChatApplyTemplate =
            resolveBackendSymbol<decltype(&llama_chat_apply_template)>(
                    gBackendRuntime.llamaLibrary, "llama_chat_apply_template", error);
    gBackendRuntime.llamaGetMemory =
            resolveBackendSymbol<decltype(&llama_get_memory)>(
                    gBackendRuntime.llamaLibrary, "llama_get_memory", error);
    gBackendRuntime.llamaMemoryClear =
            resolveBackendSymbol<decltype(&llama_memory_clear)>(
                    gBackendRuntime.llamaLibrary, "llama_memory_clear", error);
    gBackendRuntime.llamaSamplerInitPenalties =
            resolveBackendSymbol<decltype(&llama_sampler_init_penalties)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_init_penalties", error);
    gBackendRuntime.llamaSamplerInitTopK =
            resolveBackendSymbol<decltype(&llama_sampler_init_top_k)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_init_top_k", error);
    gBackendRuntime.llamaSamplerInitTopP =
            resolveBackendSymbol<decltype(&llama_sampler_init_top_p)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_init_top_p", error);
    gBackendRuntime.llamaSamplerInitMinP =
            resolveBackendSymbol<decltype(&llama_sampler_init_min_p)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_init_min_p", error);
    gBackendRuntime.llamaSamplerInitTemp =
            resolveBackendSymbol<decltype(&llama_sampler_init_temp)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_init_temp", error);
    gBackendRuntime.llamaSamplerInitDist =
            resolveBackendSymbol<decltype(&llama_sampler_init_dist)>(
                    gBackendRuntime.llamaLibrary, "llama_sampler_init_dist", error);
    gBackendRuntime.llamaVocabNTokens =
            resolveBackendSymbol<decltype(&llama_vocab_n_tokens)>(
                    gBackendRuntime.llamaLibrary, "llama_vocab_n_tokens", error);
    gBackendRuntime.llamaVocabIsControl =
            resolveBackendSymbol<decltype(&llama_vocab_is_control)>(
                    gBackendRuntime.llamaLibrary, "llama_vocab_is_control", error);
    gBackendRuntime.llamaModelHasEncoder =
            resolveBackendSymbol<decltype(&llama_model_has_encoder)>(
                    gBackendRuntime.llamaLibrary, "llama_model_has_encoder", error);

    gBackendRuntime.ggmlBackendLoadAllFromPath =
            resolveBackendSymbol<decltype(&ggml_backend_load_all_from_path)>(
                    gBackendRuntime.ggmlLibrary, "ggml_backend_load_all_from_path", error);
    gBackendRuntime.ggmlBackendLoad =
            resolveBackendSymbol<decltype(&ggml_backend_load)>(
                    gBackendRuntime.ggmlLibrary, "ggml_backend_load", error);
    gBackendRuntime.ggmlBackendRegCount =
            resolveBackendSymbol<decltype(&ggml_backend_reg_count)>(
                    gBackendRuntime.ggmlLibrary, "ggml_backend_reg_count", error);
    gBackendRuntime.ggmlBackendRegGet =
            resolveBackendSymbol<decltype(&ggml_backend_reg_get)>(
                    gBackendRuntime.ggmlLibrary, "ggml_backend_reg_get", error);
    gBackendRuntime.ggmlBackendUnload =
            resolveBackendSymbol<decltype(&ggml_backend_unload)>(
                    gBackendRuntime.ggmlLibrary, "ggml_backend_unload", error);
    gBackendRuntime.ggmlBackendDevCount =
            resolveBackendSymbol<decltype(&ggml_backend_dev_count)>(
                    gBackendRuntime.ggmlLibrary, "ggml_backend_dev_count", error);
    gBackendRuntime.ggmlBackendDevGet =
            resolveBackendSymbol<decltype(&ggml_backend_dev_get)>(
                    gBackendRuntime.ggmlLibrary, "ggml_backend_dev_get", error);

    gBackendRuntime.ggmlBackendRegName =
            resolveBackendSymbol<decltype(&ggml_backend_reg_name)>(
                    gBackendRuntime.baseLibrary, "ggml_backend_reg_name", error);
    gBackendRuntime.ggmlBackendDevName =
            resolveBackendSymbol<decltype(&ggml_backend_dev_name)>(
                    gBackendRuntime.baseLibrary, "ggml_backend_dev_name", error);
    gBackendRuntime.ggmlBackendDevDescription =
            resolveBackendSymbol<decltype(&ggml_backend_dev_description)>(
                    gBackendRuntime.baseLibrary, "ggml_backend_dev_description", error);
    gBackendRuntime.ggmlBackendDevType =
            resolveBackendSymbol<BackendDevTypeFn>(
                    gBackendRuntime.baseLibrary, "ggml_backend_dev_type", error);
    gBackendRuntime.ggmlBackendDevMemory =
            resolveBackendSymbol<decltype(&ggml_backend_dev_memory)>(
                    gBackendRuntime.baseLibrary, "ggml_backend_dev_memory", error);
    gBackendRuntime.ggmlBackendDevBackendReg =
            resolveBackendSymbol<decltype(&ggml_backend_dev_backend_reg)>(
                    gBackendRuntime.baseLibrary, "ggml_backend_dev_backend_reg", error);

    if (!gBackendRuntime.llamaBackendInit
            || !gBackendRuntime.llamaBackendFree
            || !gBackendRuntime.llamaSupportsGpuOffload
            || !gBackendRuntime.llamaLogSet
            || !gBackendRuntime.llamaModelDefaultParams
            || !gBackendRuntime.llamaModelLoadFromFilePtr
            || !gBackendRuntime.llamaModelFree
            || !gBackendRuntime.llamaModelGetVocab
            || !gBackendRuntime.llamaModelNLayer
            || !gBackendRuntime.llamaModelMetaValStr
            || !gBackendRuntime.llamaModelDesc
            || !gBackendRuntime.llamaModelSize
            || !gBackendRuntime.llamaModelNParams
            || !gBackendRuntime.llamaModelFtype
            || !gBackendRuntime.llamaFtypeName
            || !gBackendRuntime.llamaContextDefaultParams
            || !gBackendRuntime.llamaInitFromModel
            || !gBackendRuntime.llamaFree
            || !gBackendRuntime.llamaTokenize
            || !gBackendRuntime.llamaTokenToPiece
            || !gBackendRuntime.llamaDetokenize
            || !gBackendRuntime.llamaVocabIsEog
            || !gBackendRuntime.llamaSamplerChainDefaultParams
            || !gBackendRuntime.llamaSamplerChainInit
            || !gBackendRuntime.llamaSamplerInitGreedy
            || !gBackendRuntime.llamaSamplerChainAdd
            || !gBackendRuntime.llamaSamplerSample
            || !gBackendRuntime.llamaSamplerFree
            || !gBackendRuntime.llamaBatchExtInit
            || !gBackendRuntime.llamaBatchExtFree
            || !gBackendRuntime.llamaBatchExtClear
            || !gBackendRuntime.llamaBatchExtAddToken
            || !gBackendRuntime.llamaBatchExtSetPos
            || !gBackendRuntime.llamaBatchExtSetOutputLogits
            || !gBackendRuntime.llamaProcess
            || !gBackendRuntime.llamaModelChatTemplate
            || !gBackendRuntime.llamaChatApplyTemplate
            || !gBackendRuntime.llamaGetMemory
            || !gBackendRuntime.llamaMemoryClear
            || !gBackendRuntime.llamaSamplerInitPenalties
            || !gBackendRuntime.llamaSamplerInitTopK
            || !gBackendRuntime.llamaSamplerInitTopP
            || !gBackendRuntime.llamaSamplerInitMinP
            || !gBackendRuntime.llamaSamplerInitTemp
            || !gBackendRuntime.llamaSamplerInitDist
            || !gBackendRuntime.llamaVocabNTokens
            || !gBackendRuntime.llamaVocabIsControl
            || !gBackendRuntime.llamaModelHasEncoder
            || !gBackendRuntime.ggmlBackendLoadAllFromPath
            || !gBackendRuntime.ggmlBackendLoad
            || !gBackendRuntime.ggmlBackendRegCount
            || !gBackendRuntime.ggmlBackendRegGet
            || !gBackendRuntime.ggmlBackendUnload
            || !gBackendRuntime.ggmlBackendDevCount
            || !gBackendRuntime.ggmlBackendDevGet
            || !gBackendRuntime.ggmlBackendRegName
            || !gBackendRuntime.ggmlBackendDevName
            || !gBackendRuntime.ggmlBackendDevDescription
            || !gBackendRuntime.ggmlBackendDevType
            || !gBackendRuntime.ggmlBackendDevMemory
            || !gBackendRuntime.ggmlBackendDevBackendReg) {
        return false;
    }

    gBackendRuntime.librariesLoaded = true;
    return true;
}

std::vector<std::string> backendRegistryNames() {
    std::vector<std::string> names;
    if (!gBackendRuntime.ggmlBackendRegCount
            || !gBackendRuntime.ggmlBackendRegGet
            || !gBackendRuntime.ggmlBackendRegName) {
        return names;
    }
    const std::size_t count = gBackendRuntime.ggmlBackendRegCount();
    for (std::size_t index = 0; index < count; index++) {
        auto registry = gBackendRuntime.ggmlBackendRegGet(index);
        if (registry == nullptr) {
            continue;
        }
        const char *name = gBackendRuntime.ggmlBackendRegName(registry);
        names.push_back(name != nullptr ? name : "");
    }
    return names;
}

bool hasBackendRegistry(const std::string &needle) {
    for (const std::string &name : backendRegistryNames()) {
        if (lowerCopy(name).find(needle) != std::string::npos) {
            return true;
        }
    }
    return false;
}

BackendData runBackendProbe(const std::string &nativeLibraryDir) {
    BackendData data;
    data.nativeLibraryDir = nativeLibraryDir;

    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);

    if (nativeLibraryDir.empty()) {
        data.librariesError = "nativeLibraryDir is empty";
        data.error = data.librariesError;
        data.logs = snapshotBackendLogs();
        return data;
    }

    if (!gBackendRuntime.backendInitialized) {
        clearBackendLogs();
    }

    if (!ensureBackendCoreLibraries(nativeLibraryDir, data.librariesError)) {
        data.error = data.librariesError;
        data.logs = snapshotBackendLogs();
        return data;
    }
    data.librariesLoaded = true;

    if (!gBackendRuntime.logCallbackSet) {
        gBackendRuntime.llamaLogSet(backendLogCallback, nullptr);
        gBackendRuntime.logCallbackSet = true;
    }

    if (!gBackendRuntime.backendInitialized) {
        gBackendRuntime.backendLoadCalled = true;
        gBackendRuntime.ggmlBackendLoadAllFromPath(nativeLibraryDir.c_str());

        if (!hasBackendRegistry("vulkan") && gBackendRuntime.ggmlBackendLoad != nullptr) {
            const std::string vulkanPath = joinPath(nativeLibraryDir, "libggml-vulkan.so");
            gBackendRuntime.ggmlBackendLoad(vulkanPath.c_str());
        }
        if (!hasBackendRegistry("cpu") && gBackendRuntime.ggmlBackendLoad != nullptr) {
            const std::string cpuPath = joinPath(nativeLibraryDir, "libggml-cpu.so");
            gBackendRuntime.ggmlBackendLoad(cpuPath.c_str());
        }

        if (gBackendRuntime.ggmlBackendRegCount() > 0) {
            gBackendRuntime.llamaBackendInit();
            gBackendRuntime.backendInitialized = true;
        }
    }

    data.backendLoadCalled = gBackendRuntime.backendLoadCalled;
    data.backendInitialized = gBackendRuntime.backendInitialized;
    data.registryNames = backendRegistryNames();
    for (const std::string &name : data.registryNames) {
        const std::string lower = lowerCopy(name);
        if (lower.find("vulkan") != std::string::npos) {
            data.vulkanPluginLoaded = true;
        }
        if (lower.find("cpu") != std::string::npos) {
            data.cpuPluginLoaded = true;
        }
    }
    data.pluginsLoaded = !data.registryNames.empty();

    if (data.backendInitialized) {
        data.gpuOffloadKnown = true;
        data.gpuOffloadSupported = gBackendRuntime.llamaSupportsGpuOffload();
    }

    const std::size_t deviceCount = gBackendRuntime.ggmlBackendDevCount();
    for (std::size_t index = 0; index < deviceCount; index++) {
        auto device = gBackendRuntime.ggmlBackendDevGet(index);
        if (device == nullptr) {
            continue;
        }
        auto registry = gBackendRuntime.ggmlBackendDevBackendReg(device);
        const char *registryName = registry == nullptr
                ? nullptr : gBackendRuntime.ggmlBackendRegName(registry);
        const char *deviceName = gBackendRuntime.ggmlBackendDevName(device);
        const char *deviceDescription = gBackendRuntime.ggmlBackendDevDescription(device);
        BackendDeviceReport report;
        report.registry = registryName != nullptr ? registryName : "";
        report.name = deviceName != nullptr ? deviceName : "";
        report.description = deviceDescription != nullptr ? deviceDescription : "";
        report.type = backendDeviceTypeName(gBackendRuntime.ggmlBackendDevType(device));
        std::size_t freeMemory = 0;
        std::size_t totalMemory = 0;
        gBackendRuntime.ggmlBackendDevMemory(device, &freeMemory, &totalMemory);
        report.memoryFree = freeMemory;
        report.memoryTotal = totalMemory;
        report.vulkan = lowerCopy(report.registry).find("vulkan") != std::string::npos;
        if (report.vulkan) {
            data.vulkanDeviceEnumerated = true;
        }
        data.devices.push_back(report);
    }

    if (!data.vulkanPluginLoaded) {
        data.error = "GGML Vulkan backend plugin was not loaded";
    } else if (!data.vulkanDeviceEnumerated) {
        data.error = "Vulkan backend plugin loaded but no Vulkan GGML device was enumerated";
    }
    if (!data.error.empty()) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "%s", data.error.c_str());
    }
    data.logs = snapshotBackendLogs();
    return data;
}

std::string backendJson(const BackendData &data) {
    std::ostringstream out;
    out << "{";
    out << "\"libraries_loaded\":" << (data.librariesLoaded ? "true" : "false") << ",";
    out << "\"libraries_error\":" << jsonQuote(data.librariesError) << ",";
    out << "\"backend_load_called\":" << (data.backendLoadCalled ? "true" : "false") << ",";
    out << "\"backend_initialized\":" << (data.backendInitialized ? "true" : "false") << ",";
    out << "\"plugins_loaded\":" << (data.pluginsLoaded ? "true" : "false") << ",";
    out << "\"vulkan_plugin_loaded\":" << (data.vulkanPluginLoaded ? "true" : "false") << ",";
    out << "\"cpu_plugin_loaded\":" << (data.cpuPluginLoaded ? "true" : "false") << ",";
    out << "\"registry_names\":[";
    for (std::size_t index = 0; index < data.registryNames.size(); index++) {
        if (index > 0) {
            out << ",";
        }
        out << jsonQuote(data.registryNames[index]);
    }
    out << "],";
    out << "\"vulkan_device_enumerated\":"
        << (data.vulkanDeviceEnumerated ? "true" : "false") << ",";
    out << "\"devices\":[";
    for (std::size_t index = 0; index < data.devices.size(); index++) {
        const BackendDeviceReport &device = data.devices[index];
        if (index > 0) {
            out << ",";
        }
        out << "{";
        out << "\"registry\":" << jsonQuote(device.registry) << ",";
        out << "\"name\":" << jsonQuote(device.name) << ",";
        out << "\"description\":" << jsonQuote(device.description) << ",";
        out << "\"type\":" << jsonQuote(device.type) << ",";
        out << "\"memory_free\":" << device.memoryFree << ",";
        out << "\"memory_total\":" << device.memoryTotal << ",";
        out << "\"vulkan\":" << (device.vulkan ? "true" : "false");
        out << "}";
    }
    out << "],";
    out << "\"gpu_offload_supported\":";
    if (!data.gpuOffloadKnown) {
        out << "null";
    } else {
        out << (data.gpuOffloadSupported ? "true" : "false");
    }
    out << ",";
    out << "\"error\":" << jsonQuote(data.error) << ",";
    out << "\"native_library_dir\":" << jsonQuote(data.nativeLibraryDir) << ",";
    out << "\"logs\":[";
    for (std::size_t index = 0; index < data.logs.size(); index++) {
        if (index > 0) {
            out << ",";
        }
        out << jsonQuote(data.logs[index]);
    }
    out << "]}";
    return out.str();
}

std::string backendFailureJson(const std::string &message) {
    BackendData data;
    data.librariesError = message;
    data.error = message;
    return backendJson(data);
}

void shutdownBackendRuntime() {
    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);
    if (gBackendRuntime.backendInitialized && gBackendRuntime.llamaBackendFree != nullptr) {
        gBackendRuntime.llamaBackendFree();
    }
    if (gBackendRuntime.ggmlBackendRegCount != nullptr
            && gBackendRuntime.ggmlBackendRegGet != nullptr
            && gBackendRuntime.ggmlBackendUnload != nullptr) {
        std::size_t guard = 0;
        while (guard++ < 64 && gBackendRuntime.ggmlBackendRegCount() > 0) {
            auto registry = gBackendRuntime.ggmlBackendRegGet(0);
            if (registry == nullptr) {
                break;
            }
            gBackendRuntime.ggmlBackendUnload(registry);
        }
    }
    gBackendRuntime.backendInitialized = false;
    gBackendRuntime.backendLoadCalled = false;
    if (gBackendRuntime.logCallbackSet && gBackendRuntime.llamaLogSet != nullptr) {
        gBackendRuntime.llamaLogSet(nullptr, nullptr);
        gBackendRuntime.logCallbackSet = false;
    }
    clearBackendLogs();
}

struct GpuMemory {
    uint64_t free = 0;
    uint64_t total = 0;
};

struct ModelTestResult {
    bool ok = false;
    bool gpuInferenceVerified = false;
    std::string modelName;
    uint64_t fileSize = 0;
    std::string architecture;
    std::string quantization;
    std::string modelDesc;
    uint64_t modelSize = 0;
    uint64_t modelParams = 0;
    int32_t totalLayers = 0;
    int32_t requestedGpuLayers = 0;
    int32_t actualGpuLayers = 0;
    int32_t loaderDenominator = 0;
    int32_t cpuResidentLayers = 0;
    int32_t repeatingLayersOffloaded = 0;
    bool outputLayerOffloaded = false;
    std::string selectedDeviceRegistry;
    std::string selectedDeviceName;
    std::string selectedDeviceDescription;
    std::string selectedDeviceType;
    bool vulkanDeviceSelected = false;
    bool maliDeviceSelected = false;
    bool gpuOffloadSupportedKnown = false;
    bool gpuOffloadSupported = false;
    GpuMemory gpuMemoryBefore;
    GpuMemory gpuMemoryAfterLoad;
    GpuMemory gpuMemoryAfterContext;
    bool gpuBufferEvidence = false;
    std::vector<std::string> gpuBufferLines;
    std::vector<std::string> offloadLines;
    bool vulkanComputeEvidence = false;
    std::vector<std::string> vulkanSplitLines;
    int32_t vulkanSplitCount = 0;
    double loadSeconds = 0;
    std::string prompt;
    int32_t promptTokens = 0;
    double promptEvalSeconds = 0;
    int32_t generatedTokens = 0;
    double generationSeconds = 0;
    double tokensPerSecond = 0;
    double totalInferenceSeconds = 0;
    std::string output;
    bool stopped = false;
    bool unloaded = false;
    bool modelLoaded = false;
    bool contextCreated = false;
    std::string error;
    std::string warning;
    std::string nativeLibraryDir;
    std::vector<std::string> logs;
};

void appendWarning(std::string &warning, const std::string &message) {
    if (!warning.empty()) {
        warning += "; ";
    }
    warning += message;
}

void jsonStringArray(std::ostringstream &out, const std::vector<std::string> &values) {
    out << "[";
    for (std::size_t index = 0; index < values.size(); ++index) {
        if (index > 0) {
            out << ",";
        }
        out << jsonQuote(values[index]);
    }
    out << "]";
}

std::string modelTestJson(const ModelTestResult &data) {
    std::ostringstream out;
    out << std::fixed << std::setprecision(4);
    out << "{";
    out << "\"ok\":" << (data.ok ? "true" : "false") << ",";
    out << "\"gpu_inference_verified\":"
        << (data.gpuInferenceVerified ? "true" : "false") << ",";
    out << "\"model_name\":" << jsonQuote(data.modelName) << ",";
    out << "\"file_size\":" << data.fileSize << ",";
    out << "\"architecture\":" << jsonQuote(data.architecture) << ",";
    out << "\"quantization\":" << jsonQuote(data.quantization) << ",";
    out << "\"model_desc\":" << jsonQuote(data.modelDesc) << ",";
    out << "\"model_size\":" << data.modelSize << ",";
    out << "\"model_params\":" << data.modelParams << ",";
    out << "\"total_layers\":" << data.totalLayers << ",";
    out << "\"requested_gpu_layers\":" << data.requestedGpuLayers << ",";
    out << "\"actual_gpu_layers\":" << data.actualGpuLayers << ",";
    out << "\"loader_denominator\":" << data.loaderDenominator << ",";
    out << "\"cpu_resident_layers\":" << data.cpuResidentLayers << ",";
    out << "\"repeating_layers_offloaded\":" << data.repeatingLayersOffloaded << ",";
    out << "\"output_layer_offloaded\":"
        << (data.outputLayerOffloaded ? "true" : "false") << ",";
    out << "\"selected_device_registry\":"
        << jsonQuote(data.selectedDeviceRegistry) << ",";
    out << "\"selected_device_name\":"
        << jsonQuote(data.selectedDeviceName) << ",";
    out << "\"selected_device_description\":"
        << jsonQuote(data.selectedDeviceDescription) << ",";
    out << "\"selected_device_type\":" << jsonQuote(data.selectedDeviceType) << ",";
    out << "\"vulkan_device_selected\":"
        << (data.vulkanDeviceSelected ? "true" : "false") << ",";
    out << "\"mali_g615_mc2_device_selected\":"
        << (data.maliDeviceSelected ? "true" : "false") << ",";
    out << "\"gpu_offload_supported\":";
    if (!data.gpuOffloadSupportedKnown) {
        out << "null";
    } else {
        out << (data.gpuOffloadSupported ? "true" : "false");
    }
    out << ",";
    out << "\"gpu_memory_before\":{\"free\":" << data.gpuMemoryBefore.free
        << ",\"total\":" << data.gpuMemoryBefore.total << "},";
    out << "\"gpu_memory_after_load\":{\"free\":" << data.gpuMemoryAfterLoad.free
        << ",\"total\":" << data.gpuMemoryAfterLoad.total << "},";
    out << "\"gpu_memory_after_context\":{\"free\":" << data.gpuMemoryAfterContext.free
        << ",\"total\":" << data.gpuMemoryAfterContext.total << "},";
    out << "\"gpu_buffer_evidence\":"
        << (data.gpuBufferEvidence ? "true" : "false") << ",";
    out << "\"gpu_buffer_lines\":";
    jsonStringArray(out, data.gpuBufferLines);
    out << ",";
    out << "\"offload_lines\":";
    jsonStringArray(out, data.offloadLines);
    out << ",";
    out << "\"vulkan_compute_evidence\":"
        << (data.vulkanComputeEvidence ? "true" : "false") << ",";
    out << "\"vulkan_split_lines\":";
    jsonStringArray(out, data.vulkanSplitLines);
    out << ",";
    out << "\"vulkan_split_count\":" << data.vulkanSplitCount << ",";
    out << "\"load_seconds\":" << data.loadSeconds << ",";
    out << "\"prompt\":" << jsonQuote(data.prompt) << ",";
    out << "\"prompt_tokens\":" << data.promptTokens << ",";
    out << "\"prompt_eval_seconds\":" << data.promptEvalSeconds << ",";
    out << "\"generated_tokens\":" << data.generatedTokens << ",";
    out << "\"generation_seconds\":" << data.generationSeconds << ",";
    out << "\"tokens_per_second\":" << data.tokensPerSecond << ",";
    out << "\"total_inference_seconds\":" << data.totalInferenceSeconds << ",";
    out << "\"output\":" << jsonQuote(data.output) << ",";
    out << "\"stopped\":" << (data.stopped ? "true" : "false") << ",";
    out << "\"unloaded\":" << (data.unloaded ? "true" : "false") << ",";
    out << "\"model_loaded\":" << (data.modelLoaded ? "true" : "false") << ",";
    out << "\"context_created\":" << (data.contextCreated ? "true" : "false") << ",";
    out << "\"error\":" << jsonQuote(data.error) << ",";
    out << "\"warning\":" << jsonQuote(data.warning) << ",";
    out << "\"native_library_dir\":" << jsonQuote(data.nativeLibraryDir) << ",";
    out << "\"logs\":";
    jsonStringArray(out, data.logs);
    out << "}";
    return out.str();
}

std::string modelTestFailureJson(const std::string &message) {
    ModelTestResult data;
    data.error = message;
    data.unloaded = true;
    return modelTestJson(data);
}

bool isVulkanSplitLine(const std::string &line) {
    return line.find("## SPLIT") != std::string::npos
            && lowerCopy(line).find("vulkan") != std::string::npos;
}

std::size_t countVulkanSplitLines(const std::vector<std::string> &logs) {
    std::size_t count = 0;
    for (const std::string &line : logs) {
        if (isVulkanSplitLine(line)) {
            ++count;
        }
    }
    return count;
}

void collectVulkanSplitLines(const std::vector<std::string> &logs, std::size_t skip,
                             ModelTestResult &result) {
    std::size_t seen = 0;
    for (const std::string &line : logs) {
        if (!isVulkanSplitLine(line)) {
            continue;
        }
        if (seen >= skip && result.vulkanSplitLines.size() < 40) {
            result.vulkanSplitLines.push_back(line);
        }
        ++seen;
    }
}

void parseOffloadEvidence(const std::vector<std::string> &logs, ModelTestResult &result) {
    for (const std::string &line : logs) {
        if (line.find("offloaded ") != std::string::npos
                && line.find(" layers to GPU") != std::string::npos) {
            const std::size_t position = line.find("offloaded ");
            int actual = 0;
            int denominator = 0;
            if (std::sscanf(line.c_str() + position, "offloaded %d/%d layers to GPU",
                            &actual, &denominator) == 2) {
                result.actualGpuLayers = actual;
                result.loaderDenominator = denominator;
                if (result.offloadLines.size() < 16) {
                    result.offloadLines.push_back(line);
                }
            }
        } else if (line.find("offloading ") != std::string::npos
                && line.find("repeating layers to GPU") != std::string::npos) {
            const std::size_t position = line.find("offloading ");
            int repeating = 0;
            if (std::sscanf(line.c_str() + position,
                            "offloading %d repeating layers to GPU", &repeating) == 1) {
                result.repeatingLayersOffloaded = repeating;
                if (result.offloadLines.size() < 16) {
                    result.offloadLines.push_back(line);
                }
            }
        } else if (line.find("offloading output layer to GPU") != std::string::npos) {
            result.outputLayerOffloaded = true;
            if (result.offloadLines.size() < 16) {
                result.offloadLines.push_back(line);
            }
        }
        if (line.find("model buffer size") != std::string::npos
                && lowerCopy(line).find("vulkan") != std::string::npos) {
            if (result.gpuBufferLines.size() < 16) {
                result.gpuBufferLines.push_back(line);
            }
        }
    }
    result.gpuBufferEvidence = !result.gpuBufferLines.empty();
}

GpuMemory readDeviceMemory(ggml_backend_dev_t device) {
    GpuMemory memory;
    if (device != nullptr && gBackendRuntime.ggmlBackendDevMemory != nullptr) {
        std::size_t freeMemory = 0;
        std::size_t totalMemory = 0;
        gBackendRuntime.ggmlBackendDevMemory(device, &freeMemory, &totalMemory);
        memory.free = static_cast<uint64_t>(freeMemory);
        memory.total = static_cast<uint64_t>(totalMemory);
    }
    return memory;
}

ggml_backend_dev_t findMaliVulkanDevice(ModelTestResult &result) {
    if (!gBackendRuntime.ggmlBackendDevCount
            || !gBackendRuntime.ggmlBackendDevGet
            || !gBackendRuntime.ggmlBackendDevBackendReg
            || !gBackendRuntime.ggmlBackendRegName
            || !gBackendRuntime.ggmlBackendDevName
            || !gBackendRuntime.ggmlBackendDevDescription
            || !gBackendRuntime.ggmlBackendDevType) {
        appendError(result.error, "GGML backend device accessors are unavailable");
        return nullptr;
    }
    const std::size_t count = gBackendRuntime.ggmlBackendDevCount();
    std::string vulkanDevices;
    for (std::size_t index = 0; index < count; ++index) {
        auto device = gBackendRuntime.ggmlBackendDevGet(index);
        if (device == nullptr) {
            continue;
        }
        auto registry = gBackendRuntime.ggmlBackendDevBackendReg(device);
        const char *registryName = registry == nullptr
                ? nullptr : gBackendRuntime.ggmlBackendRegName(registry);
        const std::string registryText = registryName != nullptr ? registryName : "";
        if (lowerCopy(registryText).find("vulkan") == std::string::npos) {
            continue;
        }
        const char *deviceName = gBackendRuntime.ggmlBackendDevName(device);
        const char *deviceDescription = gBackendRuntime.ggmlBackendDevDescription(device);
        const std::string nameText = deviceName != nullptr ? deviceName : "";
        const std::string descriptionText =
                deviceDescription != nullptr ? deviceDescription : "";
        if (!vulkanDevices.empty()) {
            vulkanDevices += "; ";
        }
        vulkanDevices += nameText + " / " + descriptionText;
        const std::string matchText = lowerCopy(nameText + " " + descriptionText);
        if (matchText.find("mali") == std::string::npos
                || matchText.find("g615") == std::string::npos
                || matchText.find("mc2") == std::string::npos) {
            continue;
        }
        result.vulkanDeviceSelected = true;
        result.maliDeviceSelected = true;
        result.selectedDeviceRegistry = registryText;
        result.selectedDeviceName = nameText;
        result.selectedDeviceDescription = descriptionText;
        result.selectedDeviceType = backendDeviceTypeName(
                gBackendRuntime.ggmlBackendDevType(device));
        return device;
    }
    result.vulkanDeviceSelected = false;
    result.maliDeviceSelected = false;
    std::string message = "No GGML Vulkan device matching Mali-G615 MC2 was found";
    if (!vulkanDevices.empty()) {
        message += " (Vulkan devices: " + vulkanDevices + ")";
    }
    message += "; refusing CPU fallback";
    appendError(result.error, message);
    return nullptr;
}

bool modelTestProgressCallback(float, void *userData) {
    auto *stopRequested = static_cast<std::atomic<bool> *>(userData);
    return stopRequested == nullptr || !stopRequested->load();
}

bool modelTestAbortCallback(void *userData) {
    auto *stopRequested = static_cast<std::atomic<bool> *>(userData);
    return stopRequested == nullptr || stopRequested->load();
}

void parseInferenceEvidence(const std::vector<std::string> &logs,
                            std::size_t vulkanSplitsBeforeInference,
                            ModelTestResult &result) {
    const std::size_t total = countVulkanSplitLines(logs);
    result.vulkanSplitCount = static_cast<int32_t>(
            total > vulkanSplitsBeforeInference ? total - vulkanSplitsBeforeInference : 0);
    result.vulkanComputeEvidence = result.vulkanSplitCount > 0;
    if (result.vulkanComputeEvidence) {
        collectVulkanSplitLines(logs, vulkanSplitsBeforeInference, result);
    }
}

struct ScopedEnvVar {
    std::string name;
    bool hadValue = false;
    std::string oldValue;

    ScopedEnvVar(const char *variable, const char *value) : name(variable) {
        const char *previous = std::getenv(variable);
        if (previous != nullptr) {
            hadValue = true;
            oldValue = previous;
        }
        setenv(variable, value, 1);
    }

    ~ScopedEnvVar() {
        if (hadValue) {
            setenv(name.c_str(), oldValue.c_str(), 1);
        } else {
            unsetenv(name.c_str());
        }
    }
};

std::string runModelTest(const std::string &nativeLibraryDir, int descriptor,
                         const std::string &modelName, int32_t requestedGpuLayers,
                         int32_t maxTokens) {
    ModelTestResult result;
    result.nativeLibraryDir = nativeLibraryDir;
    result.modelName = modelName;
    result.prompt = kModelTestPrompt;
    if (requestedGpuLayers <= 0) {
        requestedGpuLayers = 8;
    }
    if (maxTokens <= 0) {
        maxTokens = 64;
    }
    if (maxTokens > 64) {
        maxTokens = 64;
    }
    result.requestedGpuLayers = requestedGpuLayers;

    std::lock_guard<std::recursive_mutex> lock(gBackendRuntime.mutex);

    if (gM4ModelLoaded.load()) {
        return modelTestFailureJson(
                "The M4 engine has a loaded model; unload it before running the legacy M3 test.");
    }
    if (gLegacyModelTestRunning.load()) {
        return modelTestFailureJson("A legacy M3 test is already running.");
    }
    LegacyModelTestGuard legacyTestGuard;

    FILE *modelFile = nullptr;
    llama_model *model = nullptr;
    llama_context *context = nullptr;
    llama_sampler *sampler = nullptr;
    llama_batch_ext *batch = nullptr;

    try {
        do {
        if (descriptor < 0) {
            appendError(result.error, "Invalid model file descriptor");
            break;
        }
        if (nativeLibraryDir.empty()) {
            appendError(result.error, "nativeLibraryDir is empty");
            break;
        }

        BackendData backend = runBackendProbe(nativeLibraryDir);
        if (!backend.librariesLoaded) {
            appendError(result.error, "llama.cpp libraries not loaded: "
                    + backend.librariesError);
            break;
        }
        if (!backend.backendInitialized) {
            appendError(result.error, "GGML backend not initialized: " + backend.error);
            break;
        }
        if (!backend.vulkanPluginLoaded) {
            appendError(result.error, "GGML Vulkan backend plugin is not loaded");
            break;
        }
        if (!backend.vulkanDeviceEnumerated) {
            appendError(result.error, "GGML Vulkan device is not enumerated");
            break;
        }
        result.gpuOffloadSupportedKnown = backend.gpuOffloadKnown;
        result.gpuOffloadSupported = backend.gpuOffloadSupported;

        clearBackendLogs();

        ggml_backend_dev_t vulkanDevice = findMaliVulkanDevice(result);
        if (vulkanDevice == nullptr) {
            break;
        }
        result.gpuMemoryBefore = readDeviceMemory(vulkanDevice);

        const int duplicate = dup(descriptor);
        if (duplicate < 0) {
            appendError(result.error, std::string("dup(model fd) failed: ")
                    + std::strerror(errno));
            break;
        }
        modelFile = fdopen(duplicate, "rb");
        if (modelFile == nullptr) {
            appendError(result.error, std::string("fdopen(dup fd) failed: ")
                    + std::strerror(errno));
            ::close(duplicate);
            break;
        }
        struct stat fileStatus {};
        if (fstat(duplicate, &fileStatus) == 0 && fileStatus.st_size > 0) {
            result.fileSize = static_cast<uint64_t>(fileStatus.st_size);
        }
        if (fseek(modelFile, 0, SEEK_SET) != 0) {
            appendError(result.error, std::string("fseek(model FILE) failed: ")
                    + std::strerror(errno));
            break;
        }

        llama_model_params modelParams = gBackendRuntime.llamaModelDefaultParams();
        ggml_backend_dev_t modelDevices[2] = {vulkanDevice, nullptr};
        modelParams.devices = modelDevices;
        modelParams.n_gpu_layers = requestedGpuLayers;
        modelParams.progress_callback = modelTestProgressCallback;
        modelParams.progress_callback_user_data = &gModelTestStopRequested;

        const auto loadStart = std::chrono::steady_clock::now();
        model = gBackendRuntime.llamaModelLoadFromFilePtr(modelFile, modelParams);
        const auto loadEnd = std::chrono::steady_clock::now();
        result.loadSeconds = std::chrono::duration<double>(loadEnd - loadStart).count();
        if (model == nullptr) {
            if (gModelTestStopRequested.load()) {
                result.stopped = true;
            } else {
                appendError(result.error,
                        "llama.cpp failed to load the GGUF model (see logs)");
            }
            break;
        }
        result.modelLoaded = true;
        result.gpuMemoryAfterLoad = readDeviceMemory(vulkanDevice);

        const llama_vocab *vocab = gBackendRuntime.llamaModelGetVocab(model);
        if (vocab == nullptr) {
            appendError(result.error, "llama_model_get_vocab returned null");
            break;
        }
        char valueBuffer[512];
        auto readMeta = [&model, &valueBuffer](const char *key) -> std::string {
            valueBuffer[0] = '\0';
            if (gBackendRuntime.llamaModelMetaValStr(
                    model, key, valueBuffer, sizeof(valueBuffer)) > 0) {
                return std::string(valueBuffer);
            }
            return std::string();
        };
        result.architecture = readMeta("general.architecture");
        result.totalLayers = gBackendRuntime.llamaModelNLayer(model);
        const enum llama_ftype fileType = gBackendRuntime.llamaModelFtype(model);
        const char *fileTypeName = gBackendRuntime.llamaFtypeName(fileType);
        result.quantization = fileTypeName != nullptr ? fileTypeName : "";
        valueBuffer[0] = '\0';
        if (gBackendRuntime.llamaModelDesc(
                model, valueBuffer, sizeof(valueBuffer)) > 0) {
            result.modelDesc = valueBuffer;
        }
        result.modelSize = gBackendRuntime.llamaModelSize(model);
        result.modelParams = gBackendRuntime.llamaModelNParams(model);

        const std::vector<std::string> loadLogs = snapshotBackendLogs();
        parseOffloadEvidence(loadLogs, result);
        if (result.loaderDenominator <= 0) {
            appendError(result.error,
                    "Could not parse actual GPU layer offload from llama.cpp logs "
                    "(expected 'offloaded X/Y layers to GPU')");
            break;
        }
        result.cpuResidentLayers =
                std::max<int32_t>(0, result.loaderDenominator - result.actualGpuLayers);
        if (result.actualGpuLayers <= 0) {
            appendError(result.error,
                    "llama.cpp offloaded 0 layers to Vulkan; refusing CPU-only inference");
            break;
        }
        if (!result.gpuBufferEvidence) {
            appendWarning(result.warning,
                    "No Vulkan model buffer allocation log line was found");
        }
        if (gModelTestStopRequested.load()) {
            result.stopped = true;
            break;
        }

        llama_context_params contextParams = gBackendRuntime.llamaContextDefaultParams();
        contextParams.n_ctx = 256;
        contextParams.n_batch = 128;
        contextParams.n_ubatch = 64;
        contextParams.n_threads = 4;
        contextParams.n_threads_batch = 4;
        contextParams.no_perf = false;
        contextParams.abort_callback = modelTestAbortCallback;
        contextParams.abort_callback_data = &gModelTestStopRequested;

        {
            ScopedEnvVar schedulerDebug("GGML_SCHED_DEBUG", "1");
            context = gBackendRuntime.llamaInitFromModel(model, contextParams);
        }
        if (context == nullptr) {
            appendError(result.error, "llama_init_from_model failed (see logs)");
            break;
        }
        result.contextCreated = true;
        result.gpuMemoryAfterContext = readDeviceMemory(vulkanDevice);
        const std::size_t vulkanSplitsBeforeInference =
                countVulkanSplitLines(snapshotBackendLogs());

        llama_sampler_chain_params samplerParams =
                gBackendRuntime.llamaSamplerChainDefaultParams();
        samplerParams.no_perf = false;
        sampler = gBackendRuntime.llamaSamplerChainInit(samplerParams);
        if (sampler == nullptr) {
            appendError(result.error, "llama_sampler_chain_init returned null");
            break;
        }
        gBackendRuntime.llamaSamplerChainAdd(
                sampler, gBackendRuntime.llamaSamplerInitGreedy());

        const int32_t promptLength = static_cast<int32_t>(std::strlen(kModelTestPrompt));
        const int32_t promptTokenCount = -gBackendRuntime.llamaTokenize(
                vocab, kModelTestPrompt, promptLength, nullptr, 0, true, true);
        if (promptTokenCount <= 0) {
            appendError(result.error, "Could not tokenize the test prompt");
            break;
        }
        if (promptTokenCount > 128) {
            appendError(result.error, "Test prompt token count exceeds n_batch");
            break;
        }
        if (promptTokenCount + maxTokens > 256) {
            appendError(result.error, "Test prompt + max tokens exceeds n_ctx");
            break;
        }
        std::vector<llama_token> promptTokens(
                static_cast<std::size_t>(promptTokenCount));
        const int32_t tokenized = gBackendRuntime.llamaTokenize(
                vocab, kModelTestPrompt, promptLength, promptTokens.data(),
                promptTokenCount, true, true);
        if (tokenized <= 0) {
            appendError(result.error, "llama_tokenize failed for the test prompt");
            break;
        }
        promptTokens.resize(static_cast<std::size_t>(tokenized));
        result.promptTokens = tokenized;

        batch = gBackendRuntime.llamaBatchExtInit(context);
        if (batch == nullptr) {
            appendError(result.error, "llama_batch_ext_init returned null");
            break;
        }
        gBackendRuntime.llamaBatchExtClear(batch);
        for (int32_t index = 0; index < tokenized; ++index) {
            const int32_t batchIndex = gBackendRuntime.llamaBatchExtAddToken(
                    batch, 0, promptTokens[static_cast<std::size_t>(index)]);
            if (batchIndex < 0) {
                appendError(result.error,
                        "llama_batch_ext_add_token failed for the prompt");
                break;
            }
            const llama_pos position = index;
            gBackendRuntime.llamaBatchExtSetPos(batch, batchIndex, &position);
        }
        if (!result.error.empty()) {
            break;
        }
        gBackendRuntime.llamaBatchExtSetOutputLogits(batch, tokenized - 1, true);

        if (gModelTestStopRequested.load()) {
            result.stopped = true;
            break;
        }

        const auto promptStart = std::chrono::steady_clock::now();
        const int32_t promptResult = gBackendRuntime.llamaProcess(
                context, LLAMA_PROCESS_TYPE_DECODE, batch);
        const auto promptEnd = std::chrono::steady_clock::now();
        result.promptEvalSeconds =
                std::chrono::duration<double>(promptEnd - promptStart).count();
        if (promptResult != 0) {
            if (gModelTestStopRequested.load()) {
                result.stopped = true;
            } else {
                appendError(result.error,
                        "llama_process failed while decoding the prompt (see logs)");
            }
            break;
        }

        std::vector<llama_token> generatedTokens;
        generatedTokens.reserve(static_cast<std::size_t>(maxTokens));
        int32_t position = tokenized;
        const auto generationStart = std::chrono::steady_clock::now();
        for (int32_t generated = 0; generated < maxTokens; ++generated) {
            if (gModelTestStopRequested.load()) {
                result.stopped = true;
                break;
            }
            const llama_token token = gBackendRuntime.llamaSamplerSample(
                    sampler, context, -1);
            if (token < 0) {
                appendError(result.error,
                        "llama_sampler_sample returned an invalid token");
                break;
            }
            if (gBackendRuntime.llamaVocabIsEog(vocab, token)) {
                break;
            }
            generatedTokens.push_back(token);
            if (static_cast<int32_t>(generatedTokens.size()) >= maxTokens) {
                break;
            }
            if (gModelTestStopRequested.load()) {
                result.stopped = true;
                break;
            }
            gBackendRuntime.llamaBatchExtClear(batch);
            const int32_t batchIndex = gBackendRuntime.llamaBatchExtAddToken(
                    batch, 0, token);
            if (batchIndex < 0) {
                appendError(result.error,
                        "llama_batch_ext_add_token failed during generation");
                break;
            }
            const llama_pos nextPosition = position;
            gBackendRuntime.llamaBatchExtSetPos(batch, batchIndex, &nextPosition);
            gBackendRuntime.llamaBatchExtSetOutputLogits(batch, batchIndex, true);
            const int32_t decodeResult = gBackendRuntime.llamaProcess(
                    context, LLAMA_PROCESS_TYPE_DECODE, batch);
            if (decodeResult != 0) {
                if (gModelTestStopRequested.load()) {
                    result.stopped = true;
                } else {
                    appendError(result.error,
                            "llama_process failed during generation (see logs)");
                }
                break;
            }
            ++position;
        }
        const auto generationEnd = std::chrono::steady_clock::now();
        result.generationSeconds =
                std::chrono::duration<double>(generationEnd - generationStart).count();
        result.totalInferenceSeconds =
                result.promptEvalSeconds + result.generationSeconds;
        result.generatedTokens = static_cast<int32_t>(generatedTokens.size());
        if (result.generatedTokens > 0 && result.generationSeconds > 0) {
            result.tokensPerSecond =
                    static_cast<double>(result.generatedTokens) / result.generationSeconds;
        }
        if (result.generatedTokens == 0 && result.error.empty() && !result.stopped) {
            appendWarning(result.warning,
                    "Sampler produced no tokens before end-of-generation");
        }

        if (!generatedTokens.empty()) {
            const int32_t needed = -gBackendRuntime.llamaDetokenize(
                    vocab, generatedTokens.data(), result.generatedTokens,
                    nullptr, 0, false, true);
            if (needed > 0) {
                std::vector<char> outputBuffer(static_cast<std::size_t>(needed) + 1);
                const int32_t written = gBackendRuntime.llamaDetokenize(
                        vocab, generatedTokens.data(), result.generatedTokens,
                        outputBuffer.data(),
                        static_cast<int32_t>(outputBuffer.size()), false, true);
                if (written >= 0) {
                    result.output.assign(outputBuffer.data(),
                                         static_cast<std::size_t>(written));
                }
            }
            if (result.output.empty()) {
                for (llama_token token : generatedTokens) {
                    char piece[256];
                    const int32_t pieceLength = gBackendRuntime.llamaTokenToPiece(
                            vocab, token, piece, sizeof(piece), 0, true);
                    if (pieceLength > 0) {
                        result.output.append(piece, static_cast<std::size_t>(pieceLength));
                    }
                }
            }
        }

        const std::vector<std::string> inferenceLogs = snapshotBackendLogs();
        parseInferenceEvidence(inferenceLogs, vulkanSplitsBeforeInference, result);
        if (!result.vulkanComputeEvidence) {
            appendWarning(result.warning,
                    "No Vulkan scheduler SPLIT line was captured; "
                    "GPU compute participation is not proven");
        }
        } while (false);
    } catch (const std::exception &error) {
        appendError(result.error,
                std::string("Native exception during model test: ") + error.what());
    } catch (...) {
        appendError(result.error,
                "Native exception during model test: unknown error");
    }

    if (batch != nullptr) {
        gBackendRuntime.llamaBatchExtFree(batch);
        batch = nullptr;
    }
    if (sampler != nullptr) {
        gBackendRuntime.llamaSamplerFree(sampler);
        sampler = nullptr;
    }
    if (context != nullptr) {
        gBackendRuntime.llamaFree(context);
        context = nullptr;
    }
    if (model != nullptr) {
        gBackendRuntime.llamaModelFree(model);
        model = nullptr;
    }
    if (modelFile != nullptr) {
        std::fclose(modelFile);
        modelFile = nullptr;
    }
    result.logs = snapshotBackendLogs();
    result.unloaded = true;
    result.ok = result.modelLoaded
            && result.contextCreated
            && result.vulkanDeviceSelected
            && result.maliDeviceSelected
            && result.actualGpuLayers > 0
            && result.loaderDenominator > 0
            && result.gpuBufferEvidence
            && result.generatedTokens > 0
            && !result.stopped
            && result.unloaded
            && result.error.empty();
    result.gpuInferenceVerified = result.ok && result.vulkanComputeEvidence;
    return modelTestJson(result);
}

#include "m4-runtime.inc"

}  // namespace

namespace {

std::vector<std::string> jniStringArray(JNIEnv *environment, jobjectArray array) {
    std::vector<std::string> values;
    if (environment == nullptr || array == nullptr) {
        return values;
    }
    const jsize count = environment->GetArrayLength(array);
    values.reserve(static_cast<std::size_t>(count));
    for (jsize index = 0; index < count; ++index) {
        jstring element = static_cast<jstring>(
                environment->GetObjectArrayElement(array, index));
        if (environment->ExceptionCheck()) {
            environment->ExceptionClear();
            break;
        }
        std::string value;
        if (element != nullptr) {
            const char *chars = environment->GetStringUTFChars(element, nullptr);
            if (chars != nullptr) {
                value = chars;
                environment->ReleaseStringUTFChars(element, chars);
            } else if (environment->ExceptionCheck()) {
                environment->ExceptionClear();
            }
            environment->DeleteLocalRef(element);
        }
        values.push_back(value);
    }
    return values;
}

std::string jniString(JNIEnv *environment, jstring value) {
    if (environment == nullptr || value == nullptr) {
        return std::string();
    }
    const char *chars = environment->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        if (environment->ExceptionCheck()) {
            environment->ExceptionClear();
        }
        return std::string();
    }
    std::string result(chars);
    environment->ReleaseStringUTFChars(value, chars);
    return result;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_probeVulkan(JNIEnv *environment, jclass) {
    try {
        std::string json = probeJson(runProbe());
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        std::string json = failureJson(std::string("Native exception: ") + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        std::string json = failureJson("Native exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_probeBackend(
        JNIEnv *environment, jclass, jstring nativeLibraryDir) {
    std::string directory;
    if (nativeLibraryDir != nullptr) {
        const char *chars = environment->GetStringUTFChars(nativeLibraryDir, nullptr);
        if (chars != nullptr) {
            directory = chars;
            environment->ReleaseStringUTFChars(nativeLibraryDir, chars);
        }
    }
    try {
        std::string json = backendJson(runBackendProbe(directory));
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        std::string json = backendFailureJson(
                std::string("Native backend exception: ") + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        std::string json = backendFailureJson("Native backend exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_shutdownBackend(JNIEnv *, jclass) {
    try {
        shutdownBackendRuntime();
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Native backend shutdown exception");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_runModelTest(
        JNIEnv *environment, jclass, jstring nativeLibraryDir, jint fileDescriptor,
        jstring modelName, jint requestedGpuLayers, jint maxTokens) {
    std::string directory;
    std::string name;
    if (nativeLibraryDir != nullptr) {
        const char *chars = environment->GetStringUTFChars(nativeLibraryDir, nullptr);
        if (chars != nullptr) {
            directory = chars;
            environment->ReleaseStringUTFChars(nativeLibraryDir, chars);
        }
    }
    if (modelName != nullptr) {
        const char *chars = environment->GetStringUTFChars(modelName, nullptr);
        if (chars != nullptr) {
            name = chars;
            environment->ReleaseStringUTFChars(modelName, chars);
        }
    }
    try {
        const std::string json = runModelTest(
                directory, static_cast<int>(fileDescriptor), name,
                static_cast<int32_t>(requestedGpuLayers),
                static_cast<int32_t>(maxTokens));
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = modelTestFailureJson(
                std::string("Native model test exception: ") + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json =
                modelTestFailureJson("Native model test exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_requestStopModelTest(JNIEnv *, jclass) {
    gModelTestStopRequested.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_resetStopModelTest(JNIEnv *, jclass) {
    gModelTestStopRequested.store(false);
}

extern "C" JNIEXPORT void JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_unloadModel(JNIEnv *, jclass) {
    gModelTestStopRequested.store(true);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_inspectModel(
        JNIEnv *environment, jclass, jstring nativeLibraryDir, jint fileDescriptor,
        jstring modelName) {
    const std::string directory = jniString(environment, nativeLibraryDir);
    const std::string name = jniString(environment, modelName);
    try {
        const std::string json = runtimeInspectModelJson(
                directory, static_cast<int>(fileDescriptor), name);
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Model inspection exception: ") + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Model inspection exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_loadRuntimeModel(
        JNIEnv *environment, jclass, jstring nativeLibraryDir, jint fileDescriptor,
        jstring modelName, jint gpuLayers, jint contextLength, jint batchSize,
        jint microBatchSize, jint threads, jboolean requireVulkan) {
    const std::string directory = jniString(environment, nativeLibraryDir);
    const std::string name = jniString(environment, modelName);
    try {
        const std::string json = runtimeLoadModelJson(
                directory, static_cast<int>(fileDescriptor), name,
                static_cast<int32_t>(gpuLayers),
                static_cast<int32_t>(contextLength),
                static_cast<int32_t>(batchSize),
                static_cast<int32_t>(microBatchSize),
                static_cast<int32_t>(threads),
                requireVulkan != JNI_FALSE);
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Model load exception: ") + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Model load exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_unloadRuntimeModel(
        JNIEnv *environment, jclass) {
    try {
        const std::string json = runtimeUnloadModelJson();
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Model unload exception: ") + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Model unload exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_applyChatTemplate(
        JNIEnv *environment, jclass, jobjectArray rolesArray,
        jobjectArray contentsArray, jboolean addAssistant) {
    const std::vector<std::string> roles = jniStringArray(environment, rolesArray);
    const std::vector<std::string> contents = jniStringArray(environment, contentsArray);
    try {
        const std::string json = runtimeApplyChatTemplateJson(
                roles, contents, addAssistant != JNI_FALSE);
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Chat template exception: ") + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Chat template exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_beginGeneration(
        JNIEnv *environment, jclass, jstring prompt, jint maxTokens, jint topK,
        jfloat topP, jfloat minP, jfloat temperature, jlong seed,
        jint repeatLastN, jfloat repeatPenalty) {
    const std::string promptText = jniString(environment, prompt);
    try {
        const std::string json = runtimeBeginGenerationJson(
                promptText, static_cast<int32_t>(maxTokens),
                static_cast<int32_t>(topK), topP, minP, temperature,
                static_cast<int64_t>(seed), static_cast<int32_t>(repeatLastN),
                repeatPenalty);
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Generation begin exception: ")
                + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Generation begin exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_nextToken(
        JNIEnv *environment, jclass) {
    try {
        const std::string json = runtimeNextTokenJson();
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Generation step exception: ")
                + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Generation step exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_cancelGeneration(
        JNIEnv *environment, jclass) {
    try {
        const std::string json = runtimeCancelGenerationJson();
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Generation cancel exception: ")
                + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Generation cancel exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_resetRuntimeContext(
        JNIEnv *environment, jclass) {
    try {
        const std::string json = runtimeResetContextJson();
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Context reset exception: ")
                + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Context reset exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_gabbar_malivulkanprobe_NativeBridge_getNativeLogs(
        JNIEnv *environment, jclass, jint limit) {
    try {
        const std::string json = runtimeGetLogsJson(static_cast<int32_t>(limit));
        return environment->NewStringUTF(json.c_str());
    } catch (const std::exception &error) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", std::string("Log fetch exception: ") + error.what());
        return environment->NewStringUTF(json.c_str());
    } catch (...) {
        const std::string json = runtimeUnsupportedJson(
                "NATIVE_EXCEPTION", "Log fetch exception: unknown error");
        return environment->NewStringUTF(json.c_str());
    }
}
