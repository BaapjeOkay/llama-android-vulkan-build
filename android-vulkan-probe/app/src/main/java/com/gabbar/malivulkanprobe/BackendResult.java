package com.gabbar.malivulkanprobe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class BackendResult {
    public static final class Device {
        public final String registry;
        public final String name;
        public final String description;
        public final String type;
        public final long memoryFree;
        public final long memoryTotal;
        public final boolean vulkan;

        Device(String registry, String name, String description, String type,
               long memoryFree, long memoryTotal, boolean vulkan) {
            this.registry = registry;
            this.name = name;
            this.description = description;
            this.type = type;
            this.memoryFree = memoryFree;
            this.memoryTotal = memoryTotal;
            this.vulkan = vulkan;
        }
    }

    public final boolean librariesLoaded;
    public final String librariesError;
    public final boolean backendLoadCalled;
    public final boolean backendInitialized;
    public final boolean pluginsLoaded;
    public final boolean vulkanPluginLoaded;
    public final boolean cpuPluginLoaded;
    public final List<String> registryNames;
    public final boolean vulkanDeviceEnumerated;
    public final List<Device> devices;
    public final Boolean gpuOffloadSupported;
    public final String error;
    public final String nativeLibraryDir;
    public final List<String> logs;
    public final String rawJson;

    private BackendResult(boolean librariesLoaded, String librariesError,
                          boolean backendLoadCalled, boolean backendInitialized,
                          boolean pluginsLoaded, boolean vulkanPluginLoaded,
                          boolean cpuPluginLoaded, List<String> registryNames,
                          boolean vulkanDeviceEnumerated, List<Device> devices,
                          Boolean gpuOffloadSupported, String error,
                          String nativeLibraryDir, List<String> logs, String rawJson) {
        this.librariesLoaded = librariesLoaded;
        this.librariesError = librariesError;
        this.backendLoadCalled = backendLoadCalled;
        this.backendInitialized = backendInitialized;
        this.pluginsLoaded = pluginsLoaded;
        this.vulkanPluginLoaded = vulkanPluginLoaded;
        this.cpuPluginLoaded = cpuPluginLoaded;
        this.registryNames = registryNames;
        this.vulkanDeviceEnumerated = vulkanDeviceEnumerated;
        this.devices = devices;
        this.gpuOffloadSupported = gpuOffloadSupported;
        this.error = error;
        this.nativeLibraryDir = nativeLibraryDir;
        this.logs = logs;
        this.rawJson = rawJson;
    }

    public static BackendResult failure(String message, String rawJson) {
        return new BackendResult(
                false,
                message,
                false,
                false,
                false,
                false,
                false,
                Collections.emptyList(),
                false,
                Collections.emptyList(),
                null,
                message,
                "",
                Collections.emptyList(),
                rawJson
        );
    }

    public static BackendResult parse(String json) {
        if (json == null) {
            return failure("Native backend probe returned no data", null);
        }
        try {
            JSONObject root = new JSONObject(json);
            List<Device> devices = new ArrayList<>();
            JSONArray deviceArray = root.optJSONArray("devices");
            if (deviceArray != null) {
                for (int index = 0; index < deviceArray.length(); index++) {
                    JSONObject device = deviceArray.optJSONObject(index);
                    if (device == null) {
                        continue;
                    }
                    devices.add(new Device(
                            device.optString("registry"),
                            device.optString("name"),
                            device.optString("description"),
                            device.optString("type"),
                            device.optLong("memory_free"),
                            device.optLong("memory_total"),
                            device.optBoolean("vulkan")
                    ));
                }
            }
            Boolean gpuOffload = null;
            if (root.has("gpu_offload_supported") && !root.isNull("gpu_offload_supported")) {
                gpuOffload = root.optBoolean("gpu_offload_supported");
            }
            return new BackendResult(
                    root.optBoolean("libraries_loaded"),
                    root.optString("libraries_error"),
                    root.optBoolean("backend_load_called"),
                    root.optBoolean("backend_initialized"),
                    root.optBoolean("plugins_loaded"),
                    root.optBoolean("vulkan_plugin_loaded"),
                    root.optBoolean("cpu_plugin_loaded"),
                    readStringArray(root, "registry_names"),
                    root.optBoolean("vulkan_device_enumerated"),
                    devices,
                    gpuOffload,
                    root.optString("error"),
                    root.optString("native_library_dir"),
                    readStringArray(root, "logs"),
                    json
            );
        } catch (JSONException e) {
            return failure("Could not parse native backend result: " + e.getMessage(), json);
        }
    }

    private static List<String> readStringArray(JSONObject root, String key) {
        JSONArray array = root.optJSONArray(key);
        List<String> values = new ArrayList<>();
        if (array != null) {
            for (int index = 0; index < array.length(); index++) {
                values.add(array.optString(index));
            }
        }
        return values;
    }

    public Device firstVulkanDevice() {
        for (Device device : devices) {
            if (device.vulkan) {
                return device;
            }
        }
        return null;
    }

    public boolean matchesMaliDevice(ProbeResult androidProbe) {
        if (androidProbe == null || !androidProbe.maliG615Mc2Identified) {
            return false;
        }
        for (Device device : devices) {
            if (!device.vulkan) {
                continue;
            }
            String text = ((device.name == null ? "" : device.name) + " "
                    + (device.description == null ? "" : device.description))
                    .toLowerCase(Locale.US);
            if (text.contains("mali") && text.contains("g615") && text.contains("mc2")) {
                return true;
            }
            for (ProbeResult.DeviceInfo androidDevice : androidProbe.devices) {
                if (!androidDevice.maliG615Mc2) {
                    continue;
                }
                String androidName = androidDevice.name == null
                        ? "" : androidDevice.name.toLowerCase(Locale.US);
                if (!androidName.isEmpty() && text.contains(androidName)) {
                    return true;
                }
            }
        }
        return false;
    }
}
