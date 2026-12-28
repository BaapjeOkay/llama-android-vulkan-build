package com.gabbar.malivulkanprobe;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

public final class EngineHttpServer {
    private static final String TAG = "MaliVulkanProbe";
    private static final int MAX_HEADER_BYTES = 8192;
    private static final int MAX_JSON_BYTES = 2 * 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 30000;

    private final Context appContext;
    private final RuntimeManager runtimeManager;
    private final byte[] tokenBytes;
    private final ServerSocket serverSocket;
    private final ExecutorService executor;
    private final Thread acceptThread;
    private final Set<Socket> activeSockets = Collections.newSetFromMap(
            new ConcurrentHashMap<Socket, Boolean>());
    private final RateLimiter generalLimiter = new RateLimiter(120.0, 20.0);
    private final RateLimiter authFailureLimiter = new RateLimiter(10.0, 0.5);
    private volatile boolean running;

    public EngineHttpServer(Context context, String token, RuntimeManager runtimeManager)
            throws IOException {
        this.appContext = context.getApplicationContext();
        this.runtimeManager = runtimeManager;
        this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(
                InetAddress.getByName(ProbeState.SERVER_HOST), ProbeState.SERVER_PORT), 16);
        this.serverSocket = socket;
        this.executor = Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "mali-api");
            thread.setDaemon(true);
            return thread;
        });
        this.acceptThread = new Thread(this::acceptLoop, "mali-api-accept");
        this.acceptThread.setDaemon(true);
    }

    public void start() {
        running = true;
        acceptThread.start();
        Log.i(TAG, "M4 API server listening on " + ProbeState.SERVER_HOST + ":"
                + ProbeState.SERVER_PORT);
    }

    public void stop() {
        running = false;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        for (Socket socket : activeSockets) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        executor.shutdownNow();
        try {
            executor.awaitTermination(1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                activeSockets.add(client);
                try {
                    executor.execute(() -> handle(client));
                } catch (RejectedExecutionException error) {
                    activeSockets.remove(client);
                    closeQuietly(client);
                }
            } catch (SocketException error) {
                if (running) {
                    Log.w(TAG, "API accept socket error: " + error.getMessage());
                }
            } catch (IOException error) {
                if (running) {
                    Log.w(TAG, "API accept failed: " + error.getMessage());
                }
            } catch (RuntimeException error) {
                if (running) {
                    Log.w(TAG, "API accept runtime error: " + error.getMessage());
                }
            }
        }
    }

    private void handle(Socket socket) {
        Response response = null;
        String method = "";
        String path = "";
        String requestId = RuntimeManager.newRequestId();
        try {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            response = new Response(socket, requestId);
            InputStream input = socket.getInputStream();
            byte[] headerBytes = readHeaders(input);
            if (headerBytes == null) {
                return;
            }
            Request request = parseRequest(headerBytes, input);
            if (request == null) {
                response.sendError(400, "BAD_REQUEST", "Malformed HTTP request.",
                        null, null, false, null);
                return;
            }
            method = request.method;
            path = request.path;
            if (!isAllowedHost(request.headers.get("host"))) {
                response.sendError(403, "FORBIDDEN", "Host is not allowed.",
                        null, null, false, null);
                return;
            }
            if ("/ui".equals(path) || path.startsWith("/ui/")) {
                if (!"GET".equals(method)) {
                    response.sendError(405, "METHOD_NOT_ALLOWED", "Use GET for UI assets.",
                            null, null, false, allowHeader("GET"));
                    return;
                }
                serveUi(path, response);
                return;
            }
            if (!authorized(request.headers.get("authorization"))) {
                boolean underLimit = authFailureLimiter.tryAcquire();
                response.sendError(underLimit ? 401 : 429,
                        underLimit ? "UNAUTHORIZED" : "RATE_LIMITED",
                        underLimit ? "Missing or invalid bearer token."
                                : "Too many failed authentication attempts.",
                        null, null, false,
                        underLimit ? authHeader() : null);
                return;
            }
            if (!generalLimiter.tryAcquire()) {
                response.sendError(429, "RATE_LIMITED", "Too many requests.",
                        null, null, false, null);
                return;
            }
            boolean openAi = "/v1/chat/completions".equals(path)
                    || "/api/v1/chat/completions".equals(path);
            if ("GET".equals(method)) {
                handleGet(request, response);
            } else if ("POST".equals(method)) {
                handlePost(request, response, requestId);
            } else {
                response.sendError(405, "METHOD_NOT_ALLOWED",
                        "Only GET and POST are supported.", null, null, openAi, null);
            }
        } catch (ApiRequests.ApiException error) {
            if (response != null && !response.headersSent()) {
                boolean openAi = "/v1/chat/completions".equals(path)
                        || "/api/v1/chat/completions".equals(path);
                try {
                    response.sendError(error.status, error.code, error.getMessage(),
                            error.param, error.extra, openAi, null);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException error) {
            // Client disconnected or a socket write failed; never write again.
        } catch (JSONException error) {
            if (response != null && !response.headersSent()) {
                try {
                    response.sendError(500, "INTERNAL_ERROR", "Internal server error.",
                            null, null, false, null);
                } catch (IOException ignored) {
                }
            }
        } catch (Throwable error) {
            if (response != null && !response.headersSent()) {
                try {
                    response.sendError(500, "INTERNAL_ERROR", "Internal server error.",
                            null, null, false, null);
                } catch (IOException ignored) {
                }
            }
        } finally {
            try {
                if (response != null && !"/ui".equals(path)
                        && !path.startsWith("/ui/") && response.status() != 0) {
                    runtimeManager.logApi(method, path, response.status(), requestId);
                }
            } catch (Throwable ignored) {
            }
            activeSockets.remove(socket);
            closeQuietly(socket);
        }
    }

    private void handleGet(Request request, Response response)
            throws IOException, JSONException, ApiRequests.ApiException {
        String path = request.path;
        if ("/health".equals(path)) {
            response.sendJson(200, runtimeManager.healthJson());
        } else if ("/api/v1/status".equals(path)) {
            response.sendJson(200, runtimeManager.statusJson());
        } else if ("/api/v1/devices".equals(path)) {
            response.sendJson(200, runtimeManager.devicesJson());
        } else if ("/api/v1/models".equals(path)) {
            response.sendJson(200, runtimeManager.modelsJson());
        } else if ("/api/v1/models/current".equals(path)) {
            response.sendJson(200, runtimeManager.currentModelJson());
        } else if ("/api/v1/performance".equals(path)) {
            response.sendJson(200, runtimeManager.performanceJson());
        } else if ("/api/v1/diagnostics".equals(path)) {
            response.sendJson(200, runtimeManager.diagnosticsJson());
        } else if ("/api/v1/logs".equals(path)) {
            int limit = parseLimit(request.query);
            response.sendJson(200, runtimeManager.logsJson(limit));
        } else if ("/v1/models".equals(path)) {
            response.sendJson(200, openAiModelsJson());
        } else if (isPostOnlyPath(path)) {
            response.sendError(405, "METHOD_NOT_ALLOWED", "Use POST for this route.",
                    null, null, false, allowHeader("POST"));
        } else {
            response.sendError(404, "NOT_FOUND", "Unknown route.",
                    null, null, false, null);
        }
    }

    private void handlePost(Request request, Response response, String requestId)
            throws IOException, JSONException, ApiRequests.ApiException {
        String path = request.path;
        if ("/api/v1/models/select".equals(path)) {
            JSONObject body = readJson(request, false);
            response.sendJson(200, runtimeManager.selectModel(body));
        } else if ("/api/v1/models/load".equals(path)) {
            JSONObject body = readJson(request, true);
            response.sendJson(200,
                    runtimeManager.loadModel(ApiRequests.parseLoad(body)));
        } else if ("/api/v1/models/unload".equals(path)) {
            response.sendJson(200, runtimeManager.unloadModel());
        } else if ("/api/v1/generation/cancel".equals(path)) {
            response.sendJson(200, runtimeManager.cancelGeneration());
        } else if ("/api/v1/context/reset".equals(path)) {
            response.sendJson(200, runtimeManager.resetContext());
        } else if ("/api/v1/chat/completions".equals(path)
                || "/v1/chat/completions".equals(path)) {
            JSONObject body = readJson(request, false);
            ApiRequests.ChatRequest chat = ApiRequests.parseChat(body);
            handleChat(chat, response, requestId);
        } else if ("/api/v1/generate".equals(path)) {
            JSONObject body = readJson(request, false);
            ApiRequests.GenerateRequest generate = ApiRequests.parseGenerate(body);
            handleGenerate(generate, response, requestId);
        } else if (isGetOnlyPath(path)) {
            response.sendError(405, "METHOD_NOT_ALLOWED", "Use GET for this route.",
                    null, null, false, allowHeader("GET"));
        } else {
            response.sendError(404, "NOT_FOUND", "Unknown route.",
                    null, null, false, null);
        }
    }

    private void handleChat(ApiRequests.ChatRequest chat, Response response,
                            String requestId)
            throws IOException, JSONException, ApiRequests.ApiException {
        RuntimeManager.GenerationTicket ticket = runtimeManager.beginChat(chat, requestId);
        String modelName = ticket.modelEntry == null ? "" : ticket.modelEntry.name;
        long created = System.currentTimeMillis() / 1000L;
        String completionId = "chatcmpl-" + requestId;
        if (chat.options.stream) {
            try {
                response.sendSseHeaders(200);
                response.sendSseData(chatChunk(completionId, created, modelName,
                        "assistant", null, null));
            } catch (IOException error) {
                runtimeManager.abortTicket(ticket);
                throw error;
            }
            RuntimeManager.GenerationSink sink = text ->
                    response.sendSseData(chatChunk(completionId, created, modelName,
                            null, text, null));
            RuntimeManager.GenerationOutcome outcome;
            try {
                outcome = runtimeManager.consumeGeneration(ticket, sink);
            } catch (ApiRequests.ApiException error) {
                runtimeManager.abortTicket(ticket);
                return;
            }
            if (outcome.clientDisconnected) {
                return;
            }
            try {
                response.sendSseData(chatChunk(completionId, created, modelName,
                        null, null, outcome.finishReason));
                if (chat.options.includeUsage) {
                    response.sendSseData(chatUsageChunk(completionId, created, modelName,
                            outcome.usageJson()));
                }
                response.sendSseDone();
            } catch (IOException ignored) {
                // Client left after generation completed.
            }
        } else {
            RuntimeManager.GenerationOutcome outcome =
                    runtimeManager.consumeGeneration(ticket, text -> {
                    });
            if (!outcome.ok) {
                response.sendError(500,
                        outcome.errorCode.isEmpty() ? "GENERATION_FAILED" : outcome.errorCode,
                        outcome.errorMessage.isEmpty() ? "Generation failed."
                                : outcome.errorMessage,
                        null, null, true, null);
                return;
            }
            JSONObject result = new JSONObject();
            result.put("id", completionId);
            result.put("object", "chat.completion");
            result.put("created", created);
            result.put("model", modelName);
            JSONArray choices = new JSONArray();
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            JSONObject message = new JSONObject();
            message.put("role", "assistant");
            message.put("content", outcome.fullText);
            choice.put("message", message);
            choice.put("finish_reason", outcome.finishReason);
            choices.put(choice);
            result.put("choices", choices);
            result.put("usage", outcome.usageJson());
            result.put("mali", outcome.maliJson());
            response.sendJson(200, result);
        }
    }

    private void handleGenerate(ApiRequests.GenerateRequest generate, Response response,
                                String requestId)
            throws IOException, JSONException, ApiRequests.ApiException {
        RuntimeManager.GenerationTicket ticket =
                runtimeManager.beginRaw(generate, requestId);
        String modelName = ticket.modelEntry == null ? "" : ticket.modelEntry.name;
        long created = System.currentTimeMillis() / 1000L;
        String completionId = "gen-" + requestId;
        if (generate.options.stream) {
            try {
                response.sendSseHeaders(200);
            } catch (IOException error) {
                runtimeManager.abortTicket(ticket);
                throw error;
            }
            RuntimeManager.GenerationSink sink = text ->
                    response.sendSseData(generateChunk(completionId, created, text));
            RuntimeManager.GenerationOutcome outcome;
            try {
                outcome = runtimeManager.consumeGeneration(ticket, sink);
            } catch (ApiRequests.ApiException error) {
                runtimeManager.abortTicket(ticket);
                return;
            }
            if (outcome.clientDisconnected) {
                return;
            }
            try {
                response.sendSseData(generateFinal(completionId, created,
                        outcome.finishReason, outcome.usageJson(), outcome.maliJson()));
                response.sendSseDone();
            } catch (IOException ignored) {
            }
        } else {
            RuntimeManager.GenerationOutcome outcome =
                    runtimeManager.consumeGeneration(ticket, text -> {
                    });
            if (!outcome.ok) {
                response.sendError(500,
                        outcome.errorCode.isEmpty() ? "GENERATION_FAILED" : outcome.errorCode,
                        outcome.errorMessage.isEmpty() ? "Generation failed."
                                : outcome.errorMessage,
                        null, null, false, null);
                return;
            }
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("text", outcome.fullText);
            result.put("usage", outcome.usageJson());
            result.put("mali", outcome.maliJson());
            response.sendJson(200, result);
        }
    }

    private JSONObject openAiModelsJson() throws JSONException {
        JSONObject list = new JSONObject();
        JSONArray data = new JSONArray();
        JSONObject current = new JSONObject();
        current.put("id", "current");
        current.put("object", "model");
        current.put("created", 0);
        current.put("owned_by", "local");
        data.put(current);
        JSONObject models = runtimeManager.modelsJson();
        String loadedId = models.optString("loaded_model_id", "");
        if (!loadedId.isEmpty() && !"null".equals(loadedId)) {
            JSONObject loaded = new JSONObject();
            loaded.put("id", loadedId);
            loaded.put("object", "model");
            loaded.put("created", 0);
            loaded.put("owned_by", "local");
            data.put(loaded);
        }
        list.put("object", "list");
        list.put("data", data);
        return list;
    }

    private void serveUi(String path, Response response) throws IOException {
        String asset;
        String contentType;
        boolean html = false;
        if ("/ui".equals(path) || "/ui/".equals(path) || "/ui/index.html".equals(path)) {
            asset = "index.html";
            contentType = "text/html; charset=utf-8";
            html = true;
        } else if ("/ui/app.js".equals(path)) {
            asset = "app.js";
            contentType = "application/javascript; charset=utf-8";
        } else if ("/ui/style.css".equals(path)) {
            asset = "style.css";
            contentType = "text/css; charset=utf-8";
        } else {
            response.sendError(404, "NOT_FOUND", "Unknown UI asset.",
                    null, null, false, null);
            return;
        }
        byte[] bytes;
        try (InputStream stream = appContext.getAssets().open(asset)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = stream.read(chunk)) >= 0) {
                buffer.write(chunk, 0, read);
            }
            bytes = buffer.toByteArray();
        } catch (IOException error) {
            response.sendError(404, "NOT_FOUND", "UI asset is not packaged.",
                    null, null, false, null);
            return;
        }
        if (html) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            text = text.replace("{{CSRF_TOKEN}}", "");
            bytes = text.getBytes(StandardCharsets.UTF_8);
        }
        response.sendBody(200, contentType, bytes, null);
    }

    private JSONObject readJson(Request request, boolean allowEmpty)
            throws IOException, ApiRequests.ApiException {
        String contentLength = request.headers.get("content-length");
        if (contentLength == null) {
            if (allowEmpty) {
                return new JSONObject();
            }
            throw new ApiRequests.ApiException(400, "INVALID_REQUEST",
                    "Content-Length is required for this endpoint.");
        }
        int length;
        try {
            length = Integer.parseInt(contentLength.trim());
        } catch (NumberFormatException error) {
            throw new ApiRequests.ApiException(400, "INVALID_REQUEST",
                    "Content-Length is invalid.");
        }
        if (length < 0 || length > MAX_JSON_BYTES) {
            throw new ApiRequests.ApiException(413, "BODY_TOO_LARGE",
                    "Request body is too large.");
        }
        if (length == 0) {
            if (allowEmpty) {
                return new JSONObject();
            }
            throw new ApiRequests.ApiException(400, "INVALID_JSON",
                    "Request body must be a JSON object.");
        }
        String contentType = request.headers.get("content-type");
        if (contentType == null
                || !contentType.toLowerCase(Locale.US).startsWith("application/json")) {
            throw new ApiRequests.ApiException(415, "UNSUPPORTED_MEDIA_TYPE",
                    "Content-Type must be application/json.");
        }
        byte[] body = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = request.input.read(body, offset, length - offset);
            if (read < 0) {
                throw new ApiRequests.ApiException(400, "INVALID_REQUEST",
                        "Request body ended early.");
            }
            offset += read;
        }
        try {
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException error) {
            throw new ApiRequests.ApiException(400, "INVALID_JSON",
                    "Request body must be valid JSON.");
        }
    }

    private static JSONObject chatChunk(String id, long created, String model, String role,
                                        String content, String finishReason) {
        JSONObject chunk = new JSONObject();
        try {
            JSONObject delta = new JSONObject();
            if (role != null) {
                delta.put("role", role);
            }
            if (content != null) {
                delta.put("content", content);
            }
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("delta", delta);
            choice.put("finish_reason", finishReason == null
                    ? JSONObject.NULL : finishReason);
            JSONArray choices = new JSONArray();
            choices.put(choice);
            chunk.put("id", id);
            chunk.put("object", "chat.completion.chunk");
            chunk.put("created", created);
            chunk.put("model", model);
            chunk.put("choices", choices);
        } catch (JSONException ignored) {
        }
        return chunk;
    }

    private static JSONObject chatUsageChunk(String id, long created, String model,
                                             JSONObject usage) {
        JSONObject chunk = new JSONObject();
        try {
            chunk.put("id", id);
            chunk.put("object", "chat.completion.chunk");
            chunk.put("created", created);
            chunk.put("model", model);
            chunk.put("choices", new JSONArray());
            chunk.put("usage", usage);
        } catch (JSONException ignored) {
        }
        return chunk;
    }

    private static JSONObject generateChunk(String id, long created, String text) {
        JSONObject chunk = new JSONObject();
        try {
            chunk.put("id", id);
            chunk.put("object", "text.generation.chunk");
            chunk.put("created", created);
            chunk.put("text", text);
        } catch (JSONException ignored) {
        }
        return chunk;
    }

    private static JSONObject generateFinal(String id, long created, String finishReason,
                                            JSONObject usage, JSONObject mali) {
        JSONObject chunk = new JSONObject();
        try {
            chunk.put("id", id);
            chunk.put("object", "text.generation.completion");
            chunk.put("created", created);
            chunk.put("text", "");
            chunk.put("finish_reason", finishReason);
            chunk.put("usage", usage);
            chunk.put("mali", mali);
        } catch (JSONException ignored) {
        }
        return chunk;
    }

    private static boolean isPostOnlyPath(String path) {
        return "/api/v1/models/select".equals(path)
                || "/api/v1/models/load".equals(path)
                || "/api/v1/models/unload".equals(path)
                || "/api/v1/chat/completions".equals(path)
                || "/api/v1/generate".equals(path)
                || "/api/v1/generation/cancel".equals(path)
                || "/api/v1/context/reset".equals(path)
                || "/v1/chat/completions".equals(path);
    }

    private static boolean isGetOnlyPath(String path) {
        return "/health".equals(path)
                || "/api/v1/status".equals(path)
                || "/api/v1/devices".equals(path)
                || "/api/v1/models".equals(path)
                || "/api/v1/models/current".equals(path)
                || "/api/v1/performance".equals(path)
                || "/api/v1/diagnostics".equals(path)
                || "/api/v1/logs".equals(path)
                || "/v1/models".equals(path);
    }

    private static Map<String, String> allowHeader(String method) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Allow", method);
        return headers;
    }

    private static Map<String, String> authHeader() {
        Map<String, String> headers = new HashMap<>();
        headers.put("WWW-Authenticate", "Bearer");
        return headers;
    }

    private static int parseLimit(String query) {
        if (query == null) {
            return 200;
        }
        String[] parts = query.split("&");
        for (String part : parts) {
            if (part.startsWith("limit=")) {
                try {
                    return Integer.parseInt(part.substring("limit=".length()));
                } catch (NumberFormatException ignored) {
                    return 200;
                }
            }
        }
        return 200;
    }

    private boolean authorized(String header) {
        if (header == null) {
            return false;
        }
        String prefix = "Bearer ";
        if (header.length() < prefix.length()
                || !header.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return false;
        }
        byte[] supplied = header.substring(prefix.length()).trim()
                .getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(supplied, tokenBytes);
    }

    private static boolean isAllowedHost(String host) {
        if (host == null || host.isEmpty()) {
            return true;
        }
        String value = host.trim().toLowerCase(Locale.US);
        return value.equals("127.0.0.1:18080") || value.equals("localhost:18080");
    }

    private static boolean isAllowedOrigin(String origin) {
        if (origin == null || origin.isEmpty()) {
            return true;
        }
        String value = origin.trim().toLowerCase(Locale.US);
        return value.equals("http://127.0.0.1:18080")
                || value.equals("http://localhost:18080");
    }

    private static Request parseRequest(byte[] headerBytes, InputStream input) {
        String headerText = new String(headerBytes, StandardCharsets.ISO_8859_1);
        String[] lines = headerText.split("\r\n", -1);
        if (lines.length == 0) {
            return null;
        }
        String[] requestParts = lines[0].split(" ", 3);
        if (requestParts.length != 3) {
            return null;
        }
        String method = requestParts[0];
        String target = requestParts[1];
        String path = target;
        String query = null;
        if (target.startsWith("http://") || target.startsWith("https://")) {
            try {
                java.net.URI uri = java.net.URI.create(target);
                path = uri.getRawPath();
                query = uri.getRawQuery();
            } catch (IllegalArgumentException error) {
                return null;
            }
        } else {
            int question = target.indexOf('?');
            if (question >= 0) {
                path = target.substring(0, question);
                query = target.substring(question + 1);
            }
        }
        Map<String, String> headers = new HashMap<>();
        for (int index = 1; index < lines.length; index++) {
            if (lines[index].isEmpty()) {
                break;
            }
            int colon = lines[index].indexOf(':');
            if (colon <= 0) {
                return null;
            }
            String name = lines[index].substring(0, colon).trim().toLowerCase(Locale.US);
            String value = lines[index].substring(colon + 1).trim();
            if (headers.containsKey(name)) {
                return null;
            }
            headers.put(name, value);
        }
        return new Request(method, path, query, headers, input);
    }

    private static byte[] readHeaders(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int previous3 = -1;
        int previous2 = -1;
        int previous1 = -1;
        int count = 0;
        int value;
        while ((value = input.read()) != -1) {
            count++;
            if (count > MAX_HEADER_BYTES) {
                return null;
            }
            buffer.write(value);
            if (value == '\n' && previous1 == '\r' && previous2 == '\n'
                    && previous3 == '\r') {
                return buffer.toByteArray();
            }
            previous3 = previous2;
            previous2 = previous1;
            previous1 = value;
        }
        if (buffer.size() == 0) {
            return null;
        }
        return buffer.toByteArray();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static final class Request {
        final String method;
        final String path;
        final String query;
        final Map<String, String> headers;
        final InputStream input;

        Request(String method, String path, String query, Map<String, String> headers,
                InputStream input) {
            this.method = method;
            this.path = path == null ? "" : path;
            this.query = query;
            this.headers = headers;
            this.input = input;
        }
    }

    private static final class Response {
        private final Socket socket;
        private final OutputStream out;
        private final String requestId;
        private int status;
        private boolean headersSent;

        Response(Socket socket, String requestId) throws IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
            this.requestId = requestId;
        }

        int status() {
            return status;
        }

        boolean headersSent() {
            return headersSent;
        }

        void sendJson(int code, JSONObject body) throws IOException {
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            writeBody(code, "application/json; charset=utf-8", bytes, null);
        }

        void sendBody(int code, String contentType, byte[] bytes,
                      Map<String, String> extraHeaders) throws IOException {
            writeBody(code, contentType, bytes, extraHeaders);
        }

        void sendError(int code, String errorCode, String message, String param,
                       JSONObject extra, boolean openAi,
                       Map<String, String> extraHeaders) throws IOException {
            if (headersSent) {
                return;
            }
            JSONObject body = new JSONObject();
            try {
                JSONObject error = new JSONObject();
                error.put("code", errorCode);
                error.put("message", message == null ? "" : message);
                error.put("request_id", requestId);
                if (param != null && !param.isEmpty()) {
                    error.put("param", param);
                }
                if (openAi) {
                    error.put("type", code >= 500 ? "server_error" : "invalid_request_error");
                }
                if (extra != null) {
                    java.util.Iterator<String> keys = extra.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        if ("prompt_tokens".equals(key) || "max_tokens".equals(key)
                                || "n_ctx".equals(key)) {
                            error.put(key, extra.opt(key));
                        }
                    }
                }
                body.put("error", error);
            } catch (JSONException ignored) {
            }
            Map<String, String> headers = new HashMap<>();
            if (extraHeaders != null) {
                headers.putAll(extraHeaders);
            }
            writeBody(code, "application/json; charset=utf-8",
                    body.toString().getBytes(StandardCharsets.UTF_8), headers);
        }

        private void writeBody(int code, String contentType, byte[] body,
                               Map<String, String> extraHeaders) throws IOException {
            if (headersSent) {
                return;
            }
            StringBuilder headers = new StringBuilder();
            headers.append("HTTP/1.1 ").append(code).append(' ')
                    .append(reasonPhrase(code)).append("\r\n");
            headers.append("Content-Type: ").append(contentType).append("\r\n");
            headers.append("Content-Length: ").append(body.length).append("\r\n");
            headers.append("Cache-Control: no-store\r\n");
            headers.append("X-Content-Type-Options: nosniff\r\n");
            headers.append("X-Request-Id: ").append(requestId).append("\r\n");
            headers.append("Connection: close\r\n");
            if (extraHeaders != null) {
                for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                    headers.append(entry.getKey()).append(": ")
                            .append(entry.getValue()).append("\r\n");
                }
            }
            headers.append("\r\n");
            out.write(headers.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
            status = code;
            headersSent = true;
        }

        void sendSseHeaders(int code) throws IOException {
            if (headersSent) {
                return;
            }
            StringBuilder headers = new StringBuilder();
            headers.append("HTTP/1.1 ").append(code).append(' ')
                    .append(reasonPhrase(code)).append("\r\n");
            headers.append("Content-Type: text/event-stream; charset=utf-8\r\n");
            headers.append("Cache-Control: no-cache\r\n");
            headers.append("X-Accel-Buffering: no\r\n");
            headers.append("X-Content-Type-Options: nosniff\r\n");
            headers.append("X-Request-Id: ").append(requestId).append("\r\n");
            headers.append("Connection: close\r\n\r\n");
            out.write(headers.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            status = code;
            headersSent = true;
        }

        void sendSseData(JSONObject payload) throws IOException {
            out.write(("data: " + payload.toString() + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        void sendSseDone() throws IOException {
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private static String reasonPhrase(int code) {
            switch (code) {
                case 200: return "OK";
                case 302: return "Found";
                case 400: return "Bad Request";
                case 401: return "Unauthorized";
                case 403: return "Forbidden";
                case 404: return "Not Found";
                case 405: return "Method Not Allowed";
                case 409: return "Conflict";
                case 413: return "Payload Too Large";
                case 415: return "Unsupported Media Type";
                case 422: return "Unprocessable Entity";
                case 429: return "Too Many Requests";
                case 500: return "Internal Server Error";
                case 503: return "Service Unavailable";
                default: return "Error";
            }
        }
    }

    private static final class RateLimiter {
        private final double capacity;
        private final double refillPerSecond;
        private double tokens;
        private long lastRefillNanos;

        RateLimiter(double capacity, double refillPerSecond) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized boolean tryAcquire() {
            long now = System.nanoTime();
            double elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0;
            tokens = Math.min(capacity, tokens + elapsedSeconds * refillPerSecond);
            lastRefillNanos = now;
            if (tokens < 1.0) {
                return false;
            }
            tokens -= 1.0;
            return true;
        }
    }
}
