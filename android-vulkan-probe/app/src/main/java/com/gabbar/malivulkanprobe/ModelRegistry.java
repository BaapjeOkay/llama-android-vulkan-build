package com.gabbar.malivulkanprobe;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class ModelRegistry {
    private static final String PREFS_NAME = "mali_vulkan_probe";
    private static final String KEY_MODELS = "m4_models";
    private static final String KEY_SELECTED = "m4_selected_model";
    private static final String LEGACY_URI = "model_uri";
    private static final String LEGACY_NAME = "model_name";

    private static volatile ModelRegistry instance;

    private final SharedPreferences preferences;
    private final List<ModelEntry> entries = new ArrayList<>();
    private String selectedId = "";
    private boolean loaded;

    private ModelRegistry(Context context) {
        preferences = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static ModelRegistry getInstance(Context context) {
        ModelRegistry local = instance;
        if (local == null) {
            synchronized (ModelRegistry.class) {
                local = instance;
                if (local == null) {
                    local = new ModelRegistry(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    private synchronized void ensureLoaded() {
        if (loaded) {
            syncLegacySelectionLocked();
            return;
        }
        loaded = true;
        selectedId = preferences.getString(KEY_SELECTED, "");
        String raw = preferences.getString(KEY_MODELS, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray array = new JSONArray(raw);
                for (int index = 0; index < array.length(); index++) {
                    JSONObject object = array.optJSONObject(index);
                    if (object != null) {
                        ModelEntry entry = ModelEntry.fromJson(object);
                        if (entry.id != null && !entry.id.isEmpty()) {
                            entry.applyRecommendations();
                            entry.applyDefaultSettingsIfNotCustomized();
                            entries.add(entry);
                        }
                    }
                }
            } catch (JSONException ignored) {
            }
        }
        syncLegacySelectionLocked();
    }

    private void syncLegacySelectionLocked() {
        String uri = preferences.getString(LEGACY_URI, null);
        String name = preferences.getString(LEGACY_NAME, "");
        if (uri == null || uri.isEmpty()) {
            return;
        }
        ModelEntry existing = findByUriLocked(uri);
        if (existing == null) {
            ModelEntry entry = new ModelEntry();
            entry.id = idForUri(uri);
            entry.uri = uri;
            entry.name = name == null || name.isEmpty() ? "selected.gguf" : name;
            entry.metadataLoaded = false;
            entry.applyRecommendations();
            entry.applyDefaultSettingsIfNotCustomized();
            entries.add(entry);
            existing = entry;
            if (selectedId == null || selectedId.isEmpty()) {
                selectedId = entry.id;
                preferences.edit().putString(KEY_SELECTED, selectedId).apply();
            }
        } else if (name != null && !name.isEmpty() && !name.equals(existing.name)
                && !existing.metadataLoaded) {
            existing.name = name;
        }
    }

    public synchronized List<ModelEntry> list() {
        ensureLoaded();
        List<ModelEntry> result = new ArrayList<>();
        for (ModelEntry entry : entries) {
            result.add(entry.copy());
        }
        return result;
    }

    public synchronized ModelEntry get(String id) {
        ensureLoaded();
        for (ModelEntry entry : entries) {
            if (entry.id.equals(id)) {
                return entry.copy();
            }
        }
        return null;
    }

    public synchronized ModelEntry findByUri(String uri) {
        ensureLoaded();
        ModelEntry entry = findByUriLocked(uri);
        return entry == null ? null : entry.copy();
    }

    private ModelEntry findByUriLocked(String uri) {
        for (ModelEntry entry : entries) {
            if (uri != null && uri.equals(entry.uri)) {
                return entry;
            }
        }
        return null;
    }

    public synchronized String selectedId() {
        ensureLoaded();
        return selectedId == null ? "" : selectedId;
    }

    public synchronized ModelEntry selectedEntry() {
        ensureLoaded();
        if (selectedId == null || selectedId.isEmpty()) {
            return null;
        }
        ModelEntry entry = getLocked(selectedId);
        return entry == null ? null : entry.copy();
    }

    private ModelEntry getLocked(String id) {
        for (ModelEntry entry : entries) {
            if (entry.id.equals(id)) {
                return entry;
            }
        }
        return null;
    }

    public synchronized boolean setSelected(String id) {
        ensureLoaded();
        ModelEntry entry = getLocked(id);
        if (entry == null) {
            return false;
        }
        selectedId = id;
        preferences.edit()
                .putString(KEY_SELECTED, selectedId)
                .putString(LEGACY_URI, entry.uri)
                .putString(LEGACY_NAME, entry.name)
                .apply();
        return true;
    }

    public synchronized void clearSelected() {
        ensureLoaded();
        selectedId = "";
        preferences.edit()
                .putString(KEY_SELECTED, "")
                .remove(LEGACY_URI)
                .remove(LEGACY_NAME)
                .apply();
    }

    public synchronized void upsert(ModelEntry entry) {
        ensureLoaded();
        if (entry == null || entry.id == null || entry.id.isEmpty()) {
            return;
        }
        entry.applyRecommendations();
        entry.applyDefaultSettingsIfNotCustomized();
        for (int index = 0; index < entries.size(); index++) {
            if (entries.get(index).id.equals(entry.id)) {
                entries.set(index, entry.copy());
                saveLocked();
                return;
            }
        }
        entries.add(entry.copy());
        saveLocked();
    }

    public synchronized void save() {
        ensureLoaded();
        saveLocked();
    }

    private void saveLocked() {
        JSONArray array = new JSONArray();
        for (ModelEntry entry : entries) {
            array.put(entry.toJson(false, false));
        }
        preferences.edit()
                .putString(KEY_MODELS, array.toString())
                .putString(KEY_SELECTED, selectedId == null ? "" : selectedId)
                .apply();
    }

    public static String idForUri(String uri) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(uri.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder("model_");
            for (int index = 0; index < 8; index++) {
                builder.append(String.format("%02x", hash[index] & 0xff));
            }
            return builder.toString();
        } catch (Exception ignored) {
            return "model_" + UUID.nameUUIDFromBytes(
                    uri.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        }
    }
}
