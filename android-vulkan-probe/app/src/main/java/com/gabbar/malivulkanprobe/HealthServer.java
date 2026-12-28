package com.gabbar.malivulkanprobe;

import android.util.Log;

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
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class HealthServer {
    private static final String TAG = "MaliVulkanProbe";
    private static final String SERVICE_NAME = "mali-vulkan-probe";
    private static final int API_VERSION = 1;
    private static final int MAX_HEADER_BYTES = 4096;
    private static final int SOCKET_TIMEOUT_MS = 3000;

    private final ServerSocket serverSocket;
    private final ExecutorService executor;
    private final byte[] tokenBytes;
    private final RateLimiter rateLimiter = new RateLimiter(10.0, 1.0);
    private final Thread acceptThread;
    private volatile boolean running;

    public HealthServer(String token) throws IOException {
        this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(
                InetAddress.getByName(ProbeState.SERVER_HOST), ProbeState.SERVER_PORT), 8);
        this.serverSocket = socket;
        this.executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "probe-http");
            thread.setDaemon(true);
            return thread;
        });
        this.acceptThread = new Thread(this::acceptLoop, "probe-http-accept");
        this.acceptThread.setDaemon(true);
    }

    public void start() {
        running = true;
        acceptThread.start();
        Log.i(TAG, "HTTP server listening on " + ProbeState.SERVER_HOST + ":" + ProbeState.SERVER_PORT);
    }

    public void stop() {
        running = false;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
        }
        executor.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                executor.execute(() -> handle(client));
            } catch (SocketException e) {
                if (running) {
                    Log.w(TAG, "HTTP accept failed: " + e.getMessage());
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "HTTP accept failed: " + e.getMessage());
                }
            } catch (RuntimeException e) {
                if (running) {
                    Log.w(TAG, "HTTP accept executor failed: " + e.getMessage());
                }
            }
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            try {
                byte[] headerBytes = readHeaders(socket.getInputStream());
                if (headerBytes == null) {
                    return;
                }
                Request request = parseRequest(headerBytes);
                if (request == null) {
                    respond(socket, 400, "Bad Request", "{\"error\":\"bad_request\"}", "");
                    return;
                }
                if (!rateLimiter.tryAcquire()) {
                    respond(socket, 429, "Too Many Requests", "{\"error\":\"rate_limited\"}", "");
                    return;
                }
                if (!"GET".equals(request.method)) {
                    respond(socket, 405, "Method Not Allowed",
                            "{\"error\":\"method_not_allowed\"}", "Allow: GET\r\n");
                    return;
                }
                if (!"/health".equals(request.path)) {
                    respond(socket, 404, "Not Found", "{\"error\":\"not_found\"}", "");
                    return;
                }
                if (!authorized(request.headers.get("authorization"))) {
                    respond(socket, 401, "Unauthorized", "{\"error\":\"unauthorized\"}",
                            "WWW-Authenticate: Bearer\r\n");
                    return;
                }
                respond(socket, 200, "OK", healthJson(), "");
            } catch (HeaderTooLargeException e) {
                respond(socket, 431, "Request Header Fields Too Large",
                        "{\"error\":\"request_too_large\"}", "");
            } catch (IOException e) {
                Log.w(TAG, "HTTP request failed: " + e.getMessage());
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "HTTP socket failed: " + e.getMessage());
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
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
        byte[] supplied = header.substring(prefix.length()).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(supplied, tokenBytes);
    }

    private String healthJson() {
        ProbeResult result = ProbeState.result;
        BackendResult backend = ProbeState.backendResult;
        boolean loaderOk = result != null && result.loaderOk;
        boolean instanceOk = result != null && result.instanceOk;
        boolean enumerationOk = result != null && result.enumerationOk;
        boolean maliDevice = result != null && result.maliDeviceIdentified;
        boolean maliG615Mc2 = result != null && result.maliG615Mc2Identified;
        int deviceCount = result == null ? 0 : result.deviceCount;
        boolean androidVulkanProbePass = loaderOk && instanceOk && enumerationOk && maliG615Mc2;
        boolean librariesLoaded = backend != null && backend.librariesLoaded;
        boolean backendInitialized = backend != null && backend.backendInitialized;
        boolean pluginsLoaded = backend != null && backend.pluginsLoaded;
        boolean vulkanPluginLoaded = backend != null && backend.vulkanPluginLoaded;
        boolean cpuPluginLoaded = backend != null && backend.cpuPluginLoaded;
        boolean vulkanDeviceEnumerated = backend != null && backend.vulkanDeviceEnumerated;
        boolean maliBackendMatch = backend != null && backend.matchesMaliDevice(result);
        String gpuOffload = "null";
        if (backend != null && backend.gpuOffloadSupported != null) {
            gpuOffload = backend.gpuOffloadSupported ? "true" : "false";
        }
        BackendResult.Device vulkanDevice = backend == null
                ? null : backend.firstVulkanDevice();

        StringBuilder out = new StringBuilder();
        out.append("{\"ok\":true,\"service\":\"").append(SERVICE_NAME)
                .append("\",\"version\":").append(API_VERSION);
        out.append(",\"android_vulkan_probe_pass\":").append(androidVulkanProbePass);
        out.append(",\"probe\":{\"loader_ok\":").append(loaderOk)
                .append(",\"instance_ok\":").append(instanceOk)
                .append(",\"enumeration_ok\":").append(enumerationOk)
                .append(",\"mali_device_identified\":").append(maliDevice)
                .append(",\"mali_g615_mc2_identified\":").append(maliG615Mc2)
                .append(",\"device_count\":").append(deviceCount)
                .append("}");
        out.append(",\"backend\":{\"libraries_loaded\":").append(librariesLoaded)
                .append(",\"backend_initialized\":").append(backendInitialized)
                .append(",\"plugins_loaded\":").append(pluginsLoaded)
                .append(",\"vulkan_plugin_loaded\":").append(vulkanPluginLoaded)
                .append(",\"cpu_plugin_loaded\":").append(cpuPluginLoaded)
                .append(",\"vulkan_device_enumerated\":").append(vulkanDeviceEnumerated)
                .append(",\"mali_device_backend_match\":").append(maliBackendMatch)
                .append(",\"gpu_offload_supported\":").append(gpuOffload)
                .append(",\"ggml_vulkan_device_name\":")
                .append(jsonString(vulkanDevice == null ? "" : vulkanDevice.name))
                .append(",\"ggml_vulkan_device_description\":")
                .append(jsonString(vulkanDevice == null ? "" : vulkanDevice.description))
                .append("}}");
        return out.toString();
    }

    private static String jsonString(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder("\"");
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (character < 0x20) {
                        out.append(String.format(Locale.US, "\\u%04x", (int) character));
                    } else {
                        out.append(character);
                    }
                    break;
            }
        }
        out.append('"');
        return out.toString();
    }

    private void respond(Socket socket, int code, String reason, String json, String extraHeaders)
            throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n"
                + extraHeaders
                + "\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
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
                throw new HeaderTooLargeException();
            }
            buffer.write(value);
            if (value == '\n' && previous1 == '\r' && previous2 == '\n' && previous3 == '\r') {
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

    private static Request parseRequest(byte[] headerBytes) {
        String headerText = new String(headerBytes, StandardCharsets.ISO_8859_1);
        String[] lines = headerText.split("\r\n", -1);
        if (lines.length == 0) {
            return null;
        }
        String[] requestParts = lines[0].split(" ", 3);
        if (requestParts.length != 3) {
            return null;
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
        return new Request(requestParts[0], requestParts[1], headers);
    }

    private static final class Request {
        final String method;
        final String path;
        final Map<String, String> headers;

        Request(String method, String path, Map<String, String> headers) {
            this.method = method;
            this.path = path;
            this.headers = headers;
        }
    }

    private static final class HeaderTooLargeException extends IOException {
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
