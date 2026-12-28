#define VK_NO_PROTOTYPES

#include <vulkan/vulkan.h>

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <exception>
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
