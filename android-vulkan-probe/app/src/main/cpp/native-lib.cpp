#define VK_NO_PROTOTYPES

#include <vulkan/vulkan.h>
#include <llama.h>
#include <ggml-backend.h>

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <cctype>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <exception>
#include <mutex>
#include <sstream>
#include <string>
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

std::string jsonEscape(const std::string &value) {
    std::string escaped;
    escaped.reserve(value.size() + 8);
    for (unsigned char character : value) {
        switch (character) {
            case '"': escaped += "\\\""; break;
            case '\\': escaped += "\\\\"; break;
            case '\b': escaped += "\\b"; break;
            case '\f': escaped += "\\f"; break;
            case '\n': escaped += "\\n"; break;
            case '\r': escaped += "\\r"; break;
            case '\t': escaped += "\\t"; break;
            default:
                if (character < 0x20) {
                    char buffer[8];
                    std::snprintf(buffer, sizeof(buffer), "\\u%04x",
                                  static_cast<unsigned int>(character));
                    escaped += buffer;
                } else {
                    escaped += static_cast<char>(character);
                }
                break;
        }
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
    std::mutex mutex;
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
constexpr std::size_t kMaxBackendLogEntries = 200;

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

    std::lock_guard<std::mutex> lock(gBackendRuntime.mutex);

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
    std::lock_guard<std::mutex> lock(gBackendRuntime.mutex);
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
