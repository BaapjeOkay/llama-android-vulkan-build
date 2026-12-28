package com.gabbar.malivulkanprobe;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

public final class Diagnostics {
    public static final class Entry {
        public final double timestamp;
        public final String source;
        public final String level;
        public final String message;

        Entry(double timestamp, String source, String level, String message) {
            this.timestamp = timestamp;
            this.source = source;
            this.level = level;
            this.message = message;
        }

        public JSONObject toJson() {
            JSONObject out = new JSONObject();
            try {
                out.put("ts", timestamp);
                out.put("source", source);
                out.put("level", level);
                out.put("message", message);
            } catch (Exception ignored) {
            }
            return out;
        }
    }

    private final Deque<Entry> entries = new ArrayDeque<>();
    private final int maxEntries;

    public Diagnostics(int maxEntries) {
        this.maxEntries = Math.max(20, maxEntries);
    }

    public synchronized void add(String source, String level, String message) {
        entries.addLast(new Entry(System.currentTimeMillis() / 1000.0,
                source == null ? "engine" : source,
                level == null ? "info" : level,
                message == null ? "" : message));
        while (entries.size() > maxEntries) {
            entries.removeFirst();
        }
    }

    public synchronized List<Entry> snapshot(int limit) {
        int bounded = Math.max(1, Math.min(limit, maxEntries));
        List<Entry> all = new ArrayList<>(entries);
        int start = Math.max(0, all.size() - bounded);
        return new ArrayList<>(all.subList(start, all.size()));
    }

    public synchronized int size() {
        return entries.size();
    }
}
