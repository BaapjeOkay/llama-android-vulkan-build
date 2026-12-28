package com.gabbar.malivulkanprobe;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class EngineActivity extends Activity {
    private static final String TAG = "MaliVulkanProbe";
    private static final int REQUEST_PICK_MODEL = 3001;
    private static final int REQUEST_FILE_CHOOSER = 3002;
    private static final int REQUEST_NOTIFICATIONS = 3003;
    private static final String UI_URL = "http://127.0.0.1:18080/ui/";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService modelExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mali-model-picker");
        thread.setDaemon(true);
        return thread;
    });
    private WebView webView;
    private RuntimeManager runtimeManager;
    private ValueCallback<Uri[]> fileChooserCallback;
    private boolean modelPickerOpen;
    private volatile boolean destroyed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        runtimeManager = RuntimeManager.getInstance(this);
        WebView.setWebContentsDebuggingEnabled(false);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0c121c"));
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0c121c"));
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setMediaPlaybackRequiresUserGesture(true);
        webView.addJavascriptInterface(new MaliBridge(), "MaliBridge");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) {
                    return true;
                }
                String scheme = uri.getScheme();
                String host = uri.getHost();
                int port = uri.getPort();
                return !("http".equals(scheme)
                        && ("127.0.0.1".equals(host) || "localhost".equals(host))
                        && (port == 18080 || port == -1));
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             WebChromeClient.FileChooserParams params) {
                if (fileChooserCallback != null) {
                    fileChooserCallback.onReceiveValue(null);
                }
                fileChooserCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                try {
                    startActivityForResult(intent, REQUEST_FILE_CHOOSER);
                } catch (ActivityNotFoundException error) {
                    fileChooserCallback = null;
                    callback.onReceiveValue(null);
                    return false;
                }
                return true;
            }
        });

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        }
        if (!ProbeState.serviceRunning) {
            startEngineService();
        }
        waitForServer(0);
    }

    private void startEngineService() {
        try {
            startForegroundService(new Intent(this, ProbeService.class)
                    .setAction(ProbeService.ACTION_START));
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not start engine service", error);
        }
    }

    private void waitForServer(int attempt) {
        if (destroyed || isFinishing()) {
            return;
        }
        if (ProbeState.serverRunning) {
            webView.loadUrl(UI_URL);
            return;
        }
        if (attempt >= 75) {
            showOffline("The local engine did not start on 127.0.0.1:18080."
                    + (ProbeState.serverError == null || ProbeState.serverError.isEmpty()
                    ? "" : " " + ProbeState.serverError));
            return;
        }
        handler.postDelayed(() -> waitForServer(attempt + 1), 200);
    }

    private void showOffline(String message) {
        if (webView == null) {
            return;
        }
        String html = "<!DOCTYPE html><html><head><meta name=\"viewport\" "
                + "content=\"width=device-width,initial-scale=1\"><style>"
                + "body{margin:0;background:#0c121c;color:#e7edf6;font:15px Arial;padding:24px}"
                + "button{padding:14px 18px;border:0;border-radius:9px;"
                + "background:#167c58;color:#fff;font-weight:bold;margin-top:16px}"
                + ".card{background:#172333;border:1px solid #34465b;border-radius:12px;"
                + "padding:18px;max-width:520px;margin:auto}</style></head><body>"
                + "<div class=\"card\"><h2>Local engine unavailable</h2><p>"
                + escapeHtml(message) + "</p><button onclick=\"retry()\">Retry</button>"
                + "</div><script>function retry(){try{MaliBridge.startService();}"
                + "catch(e){}setTimeout(function(){location.href='" + UI_URL
                + "';},1500);}</script></body></html>";
        webView.loadDataWithBaseURL("http://127.0.0.1:18080/", html,
                "text/html", "UTF-8", null);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PICK_MODEL) {
            modelPickerOpen = false;
            Uri uri = data == null ? null : data.getData();
            if (resultCode != RESULT_OK || uri == null) {
                notifyModelPicked(false,
                        "{\"ok\":false,\"error_code\":\"CANCELLED\","
                                + "\"error\":\"Model selection cancelled.\"}");
                return;
            }
            int flags = data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
            try {
                getContentResolver().takePersistableUriPermission(uri, flags);
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not persist model URI permission", error);
            }
            final String displayName = queryDisplayName(uri);
            modelExecutor.execute(() -> {
                String resultJson;
                boolean ok = false;
                try {
                    JSONObject result = runtimeManager.registerModelFromUri(uri, displayName, true);
                    resultJson = result.toString();
                    ok = true;
                } catch (ApiRequests.ApiException error) {
                    JSONObject failure = new JSONObject();
                    try {
                        failure.put("ok", false);
                        failure.put("error_code", error.code);
                        failure.put("error", error.getMessage());
                        failure.put("status", error.status);
                    } catch (Exception ignored) {
                    }
                    resultJson = failure.toString();
                } catch (Throwable error) {
                    JSONObject failure = new JSONObject();
                    try {
                        failure.put("ok", false);
                        failure.put("error_code", "MODEL_PICK_FAILED");
                        failure.put("error", error.getClass().getSimpleName());
                    } catch (Exception ignored) {
                    }
                    resultJson = failure.toString();
                }
                final String finalJson = resultJson;
                final boolean finalOk = ok;
                runOnUiThread(() -> notifyModelPicked(finalOk, finalJson));
            });
        } else if (requestCode == REQUEST_FILE_CHOOSER) {
            ValueCallback<Uri[]> callback = fileChooserCallback;
            fileChooserCallback = null;
            if (callback == null) {
                return;
            }
            Uri uri = data == null ? null : data.getData();
            if (resultCode != RESULT_OK || uri == null) {
                callback.onReceiveValue(null);
                return;
            }
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not persist attachment URI permission", error);
            }
            callback.onReceiveValue(new Uri[]{uri});
        }
    }

    private void notifyModelPicked(boolean ok, String json) {
        if (webView == null || destroyed) {
            return;
        }
        String script = "window.maliOnModelPicked && window.maliOnModelPicked("
                + (ok ? "true" : "false") + ", " + JSONObject.quote(json) + ");";
        webView.evaluateJavascript(script, null);
    }

    private String queryDisplayName(Uri uri) {
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String value = cursor.getString(index);
                    if (value != null && !value.isEmpty()) {
                        return value;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        String last = uri.getLastPathSegment();
        return last == null ? "" : last;
    }

    private static String escapeHtml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private String saveTextFile(String requestedName, String text) {
        String safeName = requestedName == null ? "" : requestedName.replaceAll(
                "[^A-Za-z0-9._-]", "_");
        if (safeName.isEmpty() || ".".equals(safeName) || "..".equals(safeName)) {
            safeName = "mali-export.json";
        }
        if (safeName.length() > 96) {
            safeName = safeName.substring(0, 96);
        }
        JSONObject result = new JSONObject();
        try {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    throw new IOException("MediaStore insert returned null");
                }
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) {
                        throw new IOException("openOutputStream returned null");
                    }
                    out.write(bytes);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
                result.put("ok", true);
                result.put("name", safeName);
                result.put("location", "Downloads");
            } else {
                File directory = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (directory == null) {
                    directory = getFilesDir();
                }
                File target = new File(directory, safeName);
                try (FileOutputStream out = new FileOutputStream(target)) {
                    out.write(bytes);
                }
                result.put("ok", true);
                result.put("name", safeName);
                result.put("location", target.getAbsolutePath());
            }
        } catch (Throwable error) {
            try {
                result.put("ok", false);
                result.put("error", error.getClass().getSimpleName() + ": "
                        + error.getMessage());
            } catch (Exception ignored) {
            }
        }
        return result.toString();
    }

    public final class MaliBridge {
        @JavascriptInterface
        public String getToken() {
            return ProbeState.token == null ? "" : ProbeState.token;
        }

        @JavascriptInterface
        public boolean isServiceRunning() {
            return ProbeState.serviceRunning && ProbeState.serverRunning;
        }

        @JavascriptInterface
        public String getVersion() {
            return RuntimeManager.VERSION;
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager clipboard = (ClipboardManager) getSystemService(
                        Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText(
                            "Mali AI Workstation", text == null ? "" : text));
                    Toast.makeText(EngineActivity.this, "Copied to clipboard.",
                            Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void pickModel() {
            runOnUiThread(() -> {
                if (modelPickerOpen) {
                    return;
                }
                modelPickerOpen = true;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                try {
                    startActivityForResult(intent, REQUEST_PICK_MODEL);
                } catch (ActivityNotFoundException error) {
                    modelPickerOpen = false;
                    notifyModelPicked(false,
                            "{\"ok\":false,\"error_code\":\"NO_PICKER\","
                                    + "\"error\":\"No document picker is available.\"}");
                }
            });
        }

        @JavascriptInterface
        public void openDiagnostics() {
            runOnUiThread(() -> startActivity(
                    new Intent(EngineActivity.this, MainActivity.class)));
        }

        @JavascriptInterface
        public void startService() {
            runOnUiThread(EngineActivity.this::startEngineService);
        }

        @JavascriptInterface
        public void stopService() {
            runOnUiThread(() -> EngineActivity.this.stopService(new Intent(
                    EngineActivity.this, ProbeService.class)));
        }

        @JavascriptInterface
        public String saveText(String name, String text) {
            return saveTextFile(name, text);
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        modelExecutor.shutdownNow();
        if (webView != null) {
            ViewGroup parent = (ViewGroup) webView.getParent();
            if (parent != null) {
                parent.removeView(webView);
            }
            webView.removeJavascriptInterface("MaliBridge");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
