package com.gabbar.malivulkanprobe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ProbeResult {
    public static final class DeviceInfo {
        public final String name;
        public final String vendorId;
        public final String deviceId;
        public final String apiVersion;
        public final String driverVersion;
        public final String deviceType;
        public final boolean software;
        public final boolean mali;
        public final boolean maliG615;
        public final boolean maliG615Mc2;

        DeviceInfo(String name, String vendorId, String deviceId, String apiVersion,
                   String driverVersion, String deviceType, boolean software,
                   boolean mali, boolean maliG615, boolean maliG615Mc2) {
            this.name = name;
            this.vendorId = vendorId;
            this.deviceId = deviceId;
            this.apiVersion = apiVersion;
            this.driverVersion = driverVersion;
            this.deviceType = deviceType;
            this.software = software;
            this.mali = mali;
            this.maliG615 = maliG615;
            this.maliG615Mc2 = maliG615Mc2;
        }
    }

    public final boolean loaderOk;
    public final String loaderError;
    public final String loaderVersion;
    public final String requestedApiVersion;
    public final boolean instanceOk;
    public final String instanceError;
    public final boolean enumerationOk;
    public final String enumerationError;
    public final int deviceCount;
    public final boolean maliDeviceIdentified;
    public final boolean maliG615Mc2Identified;
    public final String topError;
    public final List<DeviceInfo> devices;
    public final String rawJson;

    private ProbeResult(boolean loaderOk, String loaderError, String loaderVersion,
                        String requestedApiVersion, boolean instanceOk, String instanceError,
                        boolean enumerationOk, String enumerationError, int deviceCount,
                        boolean maliDeviceIdentified, boolean maliG615Mc2Identified,
                        String topError, List<DeviceInfo> devices, String rawJson) {
        this.loaderOk = loaderOk;
        this.loaderError = loaderError;
        this.loaderVersion = loaderVersion;
        this.requestedApiVersion = requestedApiVersion;
        this.instanceOk = instanceOk;
        this.instanceError = instanceError;
        this.enumerationOk = enumerationOk;
        this.enumerationError = enumerationError;
        this.deviceCount = deviceCount;
        this.maliDeviceIdentified = maliDeviceIdentified;
        this.maliG615Mc2Identified = maliG615Mc2Identified;
        this.topError = topError;
        this.devices = devices;
        this.rawJson = rawJson;
    }

    public static ProbeResult failure(String message, String rawJson) {
        return new ProbeResult(false, message, "", "", false, "", false, "", 0,
                false, false, message, Collections.emptyList(), rawJson);
    }

    public static ProbeResult parse(String json) {
        if (json == null) {
            return failure("Native probe returned no data", null);
        }
        try {
            JSONObject root = new JSONObject(json);
            List<DeviceInfo> devices = new ArrayList<>();
            JSONArray array = root.optJSONArray("devices");
            if (array != null) {
                for (int index = 0; index < array.length(); index++) {
                    JSONObject device = array.optJSONObject(index);
                    if (device == null) {
                        continue;
                    }
                    devices.add(new DeviceInfo(
                            device.optString("name"),
                            device.optString("vendor_id"),
                            device.optString("device_id"),
                            device.optString("api_version"),
                            device.optString("driver_version"),
                            device.optString("device_type"),
                            device.optBoolean("software"),
                            device.optBoolean("mali"),
                            device.optBoolean("mali_g615"),
                            device.optBoolean("mali_g615_mc2")
                    ));
                }
            }
            return new ProbeResult(
                    root.optBoolean("loader_ok"),
                    root.optString("loader_error"),
                    root.optString("loader_version"),
                    root.optString("api_version_requested"),
                    root.optBoolean("instance_ok"),
                    root.optString("instance_error"),
                    root.optBoolean("enumeration_ok"),
                    root.optString("enumeration_error"),
                    root.optInt("device_count", devices.size()),
                    root.optBoolean("mali_device_identified"),
                    root.optBoolean("mali_g615_mc2_identified"),
                    root.optString("error"),
                    devices,
                    json
            );
        } catch (JSONException e) {
            return failure("Could not parse native probe result: " + e.getMessage(), json);
        }
    }
}
