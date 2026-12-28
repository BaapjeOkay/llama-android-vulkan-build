package com.gabbar.malivulkanprobe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

public final class ApiRequests {
    public static final class ApiException extends Exception {
        public final int status;
        public final String code;
        public final String param;
        public final JSONObject extra;

        public ApiException(int status, String code, String message) {
            this(status, code, message, null, null);
        }

        public ApiException(int status, String code, String message, String param) {
            this(status, code, message, param, null);
        }

        public ApiException(int status, String code, String message, String param,
                            JSONObject extra) {
            super(message);
            this.status = status;
            this.code = code;
            this.param = param;
            this.extra = extra;
        }
    }

    public static final class ChatMessage {
        public final String role;
        public final String content;

        public ChatMessage(String role, String content) {
            this.role = role;
            this.content = content;
        }
    }

    public static final class GenerationOptions {
        public int maxTokens = 256;
        public int topK = 40;
        public float topP = 0.9f;
        public float minP = 0.0f;
        public float temperature = 0.7f;
        public int repeatLastN = 64;
        public float repeatPenalty = 1.1f;
        public long seed = -1L;
        public boolean stream;
        public boolean includeUsage;
        public List<String> stop = new ArrayList<>();

        public JSONObject configJson(ModelEntry.Settings settings) {
            JSONObject config = new JSONObject();
            try {
                config.put("gpu_layers", settings == null ? 0 : settings.gpuLayers);
                config.put("context_length", settings == null ? 0 : settings.contextLength);
                config.put("batch_size", settings == null ? 0 : settings.batchSize);
                config.put("micro_batch_size", settings == null
                        ? 0 : settings.microBatchSize);
                config.put("threads", settings == null ? 0 : settings.threads);
                config.put("require_vulkan", settings != null && settings.requireVulkan);
                config.put("temperature", temperature);
                config.put("top_p", topP);
                config.put("top_k", topK);
                config.put("min_p", minP);
                config.put("repeat_penalty", repeatPenalty);
                config.put("repeat_last_n", repeatLastN);
                config.put("seed", seed);
                config.put("max_tokens", maxTokens);
                config.put("stream", stream);
                config.put("stop_count", stop.size());
            } catch (JSONException ignored) {
            }
            return config;
        }
    }

    public static final class ChatRequest {
        public final List<ChatMessage> messages;
        public final GenerationOptions options;
        public final String model;

        public ChatRequest(List<ChatMessage> messages, GenerationOptions options,
                           String model) {
            this.messages = messages;
            this.options = options;
            this.model = model;
        }
    }

    public static final class GenerateRequest {
        public final String prompt;
        public final GenerationOptions options;

        public GenerateRequest(String prompt, GenerationOptions options) {
            this.prompt = prompt;
            this.options = options;
        }
    }

    public static final class LoadOptions {
        public String id;
        public Integer gpuLayers;
        public Integer contextLength;
        public Integer batchSize;
        public Integer microBatchSize;
        public Integer threads;
        public Boolean requireVulkan;
    }

    public static final class SelectOptions {
        public String id;
        public String uri;
        public String name;
        public boolean clear;
    }

    private static final Set<String> CHAT_FIELDS = new HashSet<>(Arrays.asList(
            "model", "messages", "temperature", "top_p", "top_k", "min_p",
            "repeat_penalty", "repeat_last_n", "max_tokens", "stop", "stream",
            "stream_options", "seed"));
    private static final Set<String> GENERATE_FIELDS = new HashSet<>(Arrays.asList(
            "prompt", "temperature", "top_p", "top_k", "min_p", "repeat_penalty",
            "repeat_last_n", "max_tokens", "stop", "stream", "stream_options", "seed"));
    private static final Set<String> LOAD_FIELDS = new HashSet<>(Arrays.asList(
            "id", "gpu_layers", "context_length", "batch_size", "micro_batch_size",
            "threads", "require_vulkan"));
    private static final Set<String> SELECT_FIELDS = new HashSet<>(Arrays.asList(
            "id", "uri", "name", "clear"));
    private static final Set<String> MESSAGE_FIELDS = new HashSet<>(Arrays.asList(
            "role", "content"));
    private static final Set<String> CONTENT_PART_FIELDS = new HashSet<>(Arrays.asList(
            "type", "text"));
    private static final Set<String> STREAM_OPTIONS_FIELDS = new HashSet<>(Arrays.asList(
            "include_usage"));

    private ApiRequests() {
    }

    private static void rejectUnknown(JSONObject object, Set<String> allowed,
                                      String prefix) throws ApiException {
        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!allowed.contains(key)) {
                throw new ApiException(422, "UNSUPPORTED_PARAMETER",
                        "Unsupported parameter: " + (prefix == null ? key : prefix + key),
                        prefix == null ? key : prefix + key);
            }
        }
    }

    private static void requireObject(JSONObject body) throws ApiException {
        if (body == null) {
            throw new ApiException(400, "INVALID_JSON", "Request body must be a JSON object.");
        }
    }

    public static ChatRequest parseChat(JSONObject body) throws ApiException {
        requireObject(body);
        rejectUnknown(body, CHAT_FIELDS, null);
        JSONArray messageArray = body.optJSONArray("messages");
        if (messageArray == null) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "messages must be a non-empty array.", "messages");
        }
        if (messageArray.length() < 1 || messageArray.length() > 200) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "messages must contain between 1 and 200 messages.", "messages");
        }
        List<ChatMessage> messages = new ArrayList<>();
        for (int index = 0; index < messageArray.length(); index++) {
            JSONObject message = messageArray.optJSONObject(index);
            if (message == null) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "messages[" + index + "] must be an object.",
                        "messages[" + index + "]");
            }
            rejectUnknown(message, MESSAGE_FIELDS, "messages[" + index + "].");
            String role = message.optString("role", "");
            if (!"system".equals(role) && !"user".equals(role)
                    && !"assistant".equals(role)) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "messages[" + index + "].role must be system, user or assistant.",
                        "messages[" + index + "].role");
            }
            if (!message.has("content")) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "messages[" + index + "].content is required.",
                        "messages[" + index + "].content");
            }
            String content = parseMessageContent(message.opt("content"), index);
            messages.add(new ChatMessage(role, content));
        }
        GenerationOptions options = parseOptions(body, CHAT_FIELDS);
        String model = body.optString("model", "current");
        if ("".equals(model)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "model must not be empty.", "model");
        }
        return new ChatRequest(messages, options, model);
    }

    private static String parseMessageContent(Object rawContent, int index)
            throws ApiException {
        if (rawContent instanceof String) {
            return (String) rawContent;
        }
        if (rawContent instanceof JSONArray) {
            JSONArray parts = (JSONArray) rawContent;
            StringBuilder builder = new StringBuilder();
            for (int partIndex = 0; partIndex < parts.length(); partIndex++) {
                JSONObject part = parts.optJSONObject(partIndex);
                if (part == null) {
                    throw new ApiException(422, "INVALID_PARAMETER",
                            "messages[" + index + "].content[" + partIndex
                                    + "] must be an object.",
                            "messages[" + index + "].content");
                }
                rejectUnknown(part, CONTENT_PART_FIELDS,
                        "messages[" + index + "].content[" + partIndex + "].");
                String type = part.optString("type", "");
                if (!"text".equals(type)) {
                    throw new ApiException(422, "UNSUPPORTED_CONTENT",
                            "Only text content parts are supported.",
                            "messages[" + index + "].content[" + partIndex + "].type");
                }
                if (!part.has("text") || !(part.opt("text") instanceof String)) {
                    throw new ApiException(422, "INVALID_PARAMETER",
                            "Text content parts require a string text field.",
                            "messages[" + index + "].content[" + partIndex + "].text");
                }
                builder.append(part.optString("text"));
            }
            return builder.toString();
        }
        throw new ApiException(422, "INVALID_PARAMETER",
                "messages[" + index + "].content must be a string or text parts array.",
                "messages[" + index + "].content");
    }

    public static GenerateRequest parseGenerate(JSONObject body) throws ApiException {
        requireObject(body);
        rejectUnknown(body, GENERATE_FIELDS, null);
        if (!body.has("prompt") || !(body.opt("prompt") instanceof String)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "prompt must be a non-empty string.", "prompt");
        }
        String prompt = body.optString("prompt");
        if (prompt.isEmpty()) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "prompt must not be empty.", "prompt");
        }
        if (prompt.length() > 1_000_000) {
            throw new ApiException(413, "BODY_TOO_LARGE",
                    "prompt is too large.", "prompt");
        }
        return new GenerateRequest(prompt, parseOptions(body, GENERATE_FIELDS));
    }

    private static GenerationOptions parseOptions(JSONObject body, Set<String> allowed)
            throws ApiException {
        GenerationOptions options = new GenerationOptions();
        options.maxTokens = readInt(body, "max_tokens", options.maxTokens, 1, 2048);
        options.topK = readInt(body, "top_k", options.topK, 0, 1000);
        options.topP = readFloat(body, "top_p", options.topP, 0.0f, 1.0f);
        options.minP = readFloat(body, "min_p", options.minP, 0.0f, 1.0f);
        options.temperature = readFloat(body, "temperature", options.temperature, 0.0f, 2.0f);
        options.repeatLastN = readInt(body, "repeat_last_n", options.repeatLastN, 0, 2048);
        options.repeatPenalty = readFloat(body, "repeat_penalty", options.repeatPenalty,
                0.5f, 2.0f);
        options.seed = readSeed(body);
        options.stream = readBoolean(body, "stream", false);
        if (body.has("stop")) {
            options.stop = readStop(body.opt("stop"));
        }
        if (body.has("stream_options")) {
            Object raw = body.opt("stream_options");
            if (!(raw instanceof JSONObject)) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "stream_options must be an object.", "stream_options");
            }
            JSONObject streamOptions = (JSONObject) raw;
            rejectUnknown(streamOptions, STREAM_OPTIONS_FIELDS, "stream_options.");
            options.includeUsage = streamOptions.optBoolean("include_usage", false);
        }
        return options;
    }

    private static List<String> readStop(Object raw) throws ApiException {
        List<String> stops = new ArrayList<>();
        if (raw instanceof String) {
            stops.add((String) raw);
        } else if (raw instanceof JSONArray) {
            JSONArray array = (JSONArray) raw;
            for (int index = 0; index < array.length(); index++) {
                Object element = array.opt(index);
                if (!(element instanceof String)) {
                    throw new ApiException(422, "INVALID_PARAMETER",
                            "stop array elements must be strings.", "stop");
                }
                stops.add((String) element);
            }
        } else {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "stop must be a string or an array of strings.", "stop");
        }
        if (stops.size() > 8) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "stop may contain at most 8 sequences.", "stop");
        }
        for (String stop : stops) {
            if (stop.isEmpty() || stop.length() > 128) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "Each stop sequence must contain 1..128 characters.", "stop");
            }
        }
        return stops;
    }

    private static int readInt(JSONObject body, String key, int fallback,
                               int min, int max) throws ApiException {
        if (!body.has(key) || body.isNull(key)) {
            return fallback;
        }
        Object raw = body.opt(key);
        if (!(raw instanceof Number)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    key + " must be an integer.", key);
        }
        Number number = (Number) raw;
        double doubleValue = number.doubleValue();
        if (doubleValue != Math.rint(doubleValue)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    key + " must be an integer.", key);
        }
        long value = number.longValue();
        if (value < min || value > max) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    key + " must be between " + min + " and " + max + ".", key);
        }
        return (int) value;
    }

    private static float readFloat(JSONObject body, String key, float fallback,
                                   float min, float max) throws ApiException {
        if (!body.has(key) || body.isNull(key)) {
            return fallback;
        }
        Object raw = body.opt(key);
        if (!(raw instanceof Number)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    key + " must be a number.", key);
        }
        double value = ((Number) raw).doubleValue();
        if (Double.isNaN(value) || Double.isInfinite(value)
                || value < min || value > max) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    key + " must be between " + min + " and " + max + ".", key);
        }
        return (float) value;
    }

    private static boolean readBoolean(JSONObject body, String key, boolean fallback)
            throws ApiException {
        if (!body.has(key) || body.isNull(key)) {
            return fallback;
        }
        Object raw = body.opt(key);
        if (!(raw instanceof Boolean)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    key + " must be a boolean.", key);
        }
        return (Boolean) raw;
    }

    private static long readSeed(JSONObject body) throws ApiException {
        if (!body.has("seed") || body.isNull("seed")) {
            return -1L;
        }
        Object raw = body.opt("seed");
        if (!(raw instanceof Number)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "seed must be an integer.", "seed");
        }
        Number number = (Number) raw;
        double doubleValue = number.doubleValue();
        if (doubleValue != Math.rint(doubleValue)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "seed must be an integer.", "seed");
        }
        long value = number.longValue();
        if (value != -1L && (value < 0L || value > 4_294_967_295L)) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "seed must be -1 or between 0 and 4294967295.", "seed");
        }
        return value;
    }

    public static LoadOptions parseLoad(JSONObject body) throws ApiException {
        requireObject(body);
        rejectUnknown(body, LOAD_FIELDS, null);
        LoadOptions options = new LoadOptions();
        if (body.has("id")) {
            Object raw = body.opt("id");
            if (!(raw instanceof String)) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "id must be a string.", "id");
            }
            options.id = (String) raw;
        }
        if (body.has("gpu_layers")) {
            options.gpuLayers = readInt(body, "gpu_layers", 0, 0, 100000);
        }
        if (body.has("context_length")) {
            options.contextLength = readInt(body, "context_length", 2048, 256, 8192);
        }
        if (body.has("batch_size")) {
            options.batchSize = readInt(body, "batch_size", 128, 1, 512);
        }
        if (body.has("micro_batch_size")) {
            options.microBatchSize = readInt(body, "micro_batch_size", 64, 1, 512);
        }
        if (body.has("threads")) {
            options.threads = readInt(body, "threads", 4, 1, 8);
        }
        if (body.has("require_vulkan")) {
            options.requireVulkan = readBoolean(body, "require_vulkan", true);
        }
        return options;
    }

    public static SelectOptions parseSelect(JSONObject body) throws ApiException {
        requireObject(body);
        rejectUnknown(body, SELECT_FIELDS, null);
        SelectOptions options = new SelectOptions();
        options.clear = readBoolean(body, "clear", false);
        if (body.has("id")) {
            Object raw = body.opt("id");
            if (!(raw instanceof String)) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "id must be a string.", "id");
            }
            options.id = (String) raw;
        }
        if (body.has("uri")) {
            Object raw = body.opt("uri");
            if (!(raw instanceof String)) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "uri must be a string.", "uri");
            }
            options.uri = (String) raw;
        }
        if (body.has("name")) {
            Object raw = body.opt("name");
            if (!(raw instanceof String)) {
                throw new ApiException(422, "INVALID_PARAMETER",
                        "name must be a string.", "name");
            }
            options.name = (String) raw;
        }
        int modes = (options.clear ? 1 : 0)
                + (options.id != null && !options.id.isEmpty() ? 1 : 0)
                + (options.uri != null && !options.uri.isEmpty() ? 1 : 0);
        if (modes != 1) {
            throw new ApiException(422, "INVALID_PARAMETER",
                    "Provide exactly one of id, uri or clear=true.");
        }
        return options;
    }
}
