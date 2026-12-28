package com.gabbar.malivulkanprobe;

import org.json.JSONObject;

public final class PerformanceTracker {
    private volatile String activeJson;
    private volatile String lastJson;

    public synchronized void setActive(JSONObject metrics) {
        activeJson = metrics == null ? null : metrics.toString();
    }

    public synchronized void clearActive() {
        activeJson = null;
    }

    public synchronized void setLast(JSONObject metrics) {
        lastJson = metrics == null ? null : metrics.toString();
    }

    public synchronized String activeJson() {
        return activeJson;
    }

    public synchronized String lastJson() {
        return lastJson;
    }

    public synchronized void clear() {
        activeJson = null;
        lastJson = null;
    }
}
