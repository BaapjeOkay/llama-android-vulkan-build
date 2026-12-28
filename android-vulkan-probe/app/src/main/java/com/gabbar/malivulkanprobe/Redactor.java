package com.gabbar.malivulkanprobe;

import java.util.regex.Pattern;

public final class Redactor {
    private static final Pattern BEARER = Pattern.compile(
            "(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern AUTHORIZATION = Pattern.compile(
            "(?i)authorization\\s*[:=]\\s*[^\\r\\n]+");
    private static final Pattern CONTENT_URI = Pattern.compile(
            "content://[^\\s\"'<>]+");
    private static final Pattern FILE_URI = Pattern.compile(
            "file://[^\\s\"'<>]+");

    private Redactor() {
    }

    public static String redact(String text, String token, String nativeLibraryDir) {
        if (text == null) {
            return "";
        }
        String value = text;
        if (token != null && !token.isEmpty()) {
            value = value.replace(token, "[redacted-token]");
        }
        value = AUTHORIZATION.matcher(value).replaceAll("Authorization: [redacted]");
        value = BEARER.matcher(value).replaceAll("Bearer [redacted]");
        value = CONTENT_URI.matcher(value).replaceAll("content://[redacted]");
        value = FILE_URI.matcher(value).replaceAll("file://[redacted]");
        if (nativeLibraryDir != null && !nativeLibraryDir.isEmpty()) {
            value = value.replace(nativeLibraryDir, "[native-library-dir]");
        }
        return value;
    }

    public static String redactUri(String uri) {
        if (uri == null || uri.isEmpty()) {
            return "";
        }
        if (uri.startsWith("content://")) {
            return "content://[redacted]";
        }
        return "[redacted-uri]";
    }
}
