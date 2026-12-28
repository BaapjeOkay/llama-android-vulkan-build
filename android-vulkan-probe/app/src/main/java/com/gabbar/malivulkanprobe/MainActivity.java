package com.gabbar.malivulkanprobe;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final String TAG = "MaliVulkanProbe";
    private static final int REQUEST_NOTIFICATIONS = 1001;
    private static final int REQUEST_OPEN_MODEL = 2001;
    private static final String PREFS_NAME = "mali_vulkan_probe";
    private static final String PREF_MODEL_URI = "model_uri";
    private static final String PREF_MODEL_NAME = "model_name";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView serviceStatusView;
    private TextView tokenView;
    private TextView backendSummaryView;
    private TextView backendLogsView;
    private TextView probeView;
    private TextView rawView;
    private TextView rawBackendView;
    private Button startButton;
    private Button stopButton;
    private Button rerunButton;
    private Button copyButton;
    private Button selectModelButton;
    private Button runSavedButton;
    private Button stopModelButton;
    private Button unloadModelButton;
    private Button copyDiagnosticsButton;
    private TextView modelSummaryView;
    private TextView modelEvidenceView;
    private TextView modelLogsView;
    private TextView rawModelView;
    private Runnable pendingPermissionAction;

    private final Runnable uiTick = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        loadSavedModelSelection();
        buildUi();
        refreshUi();
    }

    private void buildUi() {
        ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(18);
        root.setPadding(padding, padding, padding, padding);
        scrollView.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        setContentView(scrollView);

        addText(root, "Mali Vulkan Probe (M1-M3)", 23f, true, false);
        addText(root,
                "Milestone 1 + 2 feasibility gate, plus the Milestone 3 on-device GPU inference "
                        + "test. Start the foreground service, then test "
                        + "GET http://127.0.0.1:18080/health from Andronix with "
                        + "Authorization: Bearer <token>. The token is regenerated each time "
                        + "the service starts and is never put in shared storage.",
                14f, false, false);

        serviceStatusView = addText(root, "", 14f, true, false);
        addText(root,
                "HTTP endpoint: http://127.0.0.1:18080/health\n"
                        + "Listener is bound only to 127.0.0.1 (loopback).",
                13f, false, false);

        startButton = makeButton("Start service", view -> {
            requestNotificationPermissionThen(() -> startProbeService(ProbeService.ACTION_START));
        });
        stopButton = makeButton("Stop service", view -> stopProbeService());
        rerunButton = makeButton("Run probe again", view -> {
            requestNotificationPermissionThen(() -> startProbeService(ProbeService.ACTION_PROBE));
        });
        copyButton = makeButton("Copy token", view -> copyToken());
        addButtonRow(root, startButton, stopButton);
        addButtonRow(root, rerunButton, copyButton);

        addText(root, "Bearer token (service session only)", 14f, true, false);
        tokenView = addText(root, "(service not running)", 14f, false, true);
        tokenView.setTextIsSelectable(true);

        addText(root, "Milestone 3 - on-device GPU inference", 17f, true, false);
        addText(root,
                "Select the GGUF once through Android's file picker (SAF). The app then loads it "
                        + "using the explicit Mali-G615 MC2 Vulkan device, offloads 8 layers, "
                        + "runs one short prompt, and unloads automatically. The staged model is "
                        + "Documents/Andronix/LFM2.5-1.2B-JP-202606-Q5_K_M.gguf. No storage "
                        + "permission is required.",
                13f, false, false);
        selectModelButton = makeButton("Select model & run GPU test", view -> pickModel());
        runSavedButton = makeButton("Run saved test", view -> runSavedModelTest());
        stopModelButton = makeButton("Stop test", view -> stopModelTest());
        unloadModelButton = makeButton("Unload model", view -> unloadModel());
        copyDiagnosticsButton = makeButton("Copy Full Diagnostics", view -> copyDiagnostics());
        addButtonRow(root, selectModelButton, runSavedButton);
        addButtonRow(root, stopModelButton, unloadModelButton);
        addFullWidthButton(root, copyDiagnosticsButton);

        modelSummaryView = addText(root, "No model test result yet.", 14f, false, true);
        addText(root, "GPU offload / compute evidence", 14f, true, false);
        modelEvidenceView = addText(root, "(no M3 evidence yet)", 12f, false, true);
        modelEvidenceView.setTextIsSelectable(true);
        addText(root, "Milestone 3 llama.cpp logs (tail)", 14f, true, false);
        modelLogsView = addText(root, "", 11f, false, true);
        modelLogsView.setTextIsSelectable(true);
        addText(root, "Raw model test result", 14f, true, false);
        rawModelView = addText(root, "", 11f, false, true);
        rawModelView.setTextIsSelectable(true);

        addText(root, "Milestone 2 - llama.cpp Vulkan backend", 17f, true, false);
        backendSummaryView = addText(root, "No backend result yet.", 14f, false, true);

        addText(root, "GGML backend logs", 14f, true, false);
        backendLogsView = addText(root, "", 11f, false, true);
        backendLogsView.setTextIsSelectable(true);

        addText(root, "Vulkan probe results", 17f, true, false);
        probeView = addText(root, "No probe result yet.", 14f, false, true);

        addText(root, "Raw native result", 14f, true, false);
        rawView = addText(root, "", 11f, false, true);
        rawView.setTextIsSelectable(true);

        addText(root, "Raw backend result", 14f, true, false);
        rawBackendView = addText(root, "", 11f, false, true);
        rawBackendView.setTextIsSelectable(true);
    }

    private TextView addText(LinearLayout parent, String text, float sizeSp,
                             boolean bold, boolean monospace) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        } else if (monospace) {
            view.setTypeface(Typeface.MONOSPACE);
        }
        view.setPadding(0, dp(5), 0, dp(5));
        parent.addView(view, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        return view;
    }

    private Button makeButton(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(listener);
        return button;
    }

    private void addButtonRow(LinearLayout parent, Button left, Button right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams leftParams = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
        );
        leftParams.setMargins(0, dp(3), dp(3), dp(3));
        LinearLayout.LayoutParams rightParams = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
        );
        rightParams.setMargins(dp(3), dp(3), 0, dp(3));
        row.addView(left, leftParams);
        row.addView(right, rightParams);
        parent.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
    }

    private void addFullWidthButton(LinearLayout parent, Button button) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        params.setMargins(0, dp(3), 0, dp(3));
        parent.addView(button, params);
    }

    private void loadSavedModelSelection() {
        SharedPreferences preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        ProbeState.selectedModelUri = preferences.getString(PREF_MODEL_URI, null);
        String name = preferences.getString(PREF_MODEL_NAME, null);
        ProbeState.selectedModelName = name == null ? "" : name;
    }

    private void saveModelSelection(String uri, String name) {
        SharedPreferences preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        preferences.edit()
                .putString(PREF_MODEL_URI, uri)
                .putString(PREF_MODEL_NAME, name)
                .apply();
    }

    private void pickModel() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_OPEN_MODEL);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_OPEN_MODEL || resultCode != RESULT_OK || data == null) {
            return;
        }
        Uri uri = data.getData();
        if (uri == null) {
            Toast.makeText(this, "No model file was returned.", Toast.LENGTH_SHORT).show();
            return;
        }
        int flags = data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
        try {
            getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not persist model URI permission", e);
        }
        String modelName = queryModelName(uri);
        saveModelSelection(uri.toString(), modelName);
        ProbeState.selectedModelUri = uri.toString();
        ProbeState.selectedModelName = modelName;
        Toast.makeText(this, "Selected " + modelName + ". Starting GPU test...",
                Toast.LENGTH_SHORT).show();
        requestNotificationPermissionThen(() -> startModelTest(uri.toString(), modelName));
    }

    private String queryModelName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Model display-name query failed", e);
        }
        String lastSegment = uri.getLastPathSegment();
        return lastSegment == null || lastSegment.isEmpty() ? "model.gguf" : lastSegment;
    }

    private void runSavedModelTest() {
        String uri = ProbeState.selectedModelUri;
        String name = ProbeState.selectedModelName == null
                ? "" : ProbeState.selectedModelName;
        if (uri == null || uri.isEmpty()) {
            Toast.makeText(this, "Select a GGUF model first.", Toast.LENGTH_SHORT).show();
            return;
        }
        requestNotificationPermissionThen(() -> startModelTest(uri, name));
    }

    private void startModelTest(String uri, String name) {
        Intent intent = new Intent(this, ProbeService.class);
        intent.setAction(ProbeService.ACTION_RUN_MODEL_TEST);
        intent.putExtra(ProbeService.EXTRA_MODEL_URI, uri);
        intent.putExtra(ProbeService.EXTRA_MODEL_NAME, name);
        startForegroundService(intent);
    }

    private void stopModelTest() {
        if (!ProbeState.serviceRunning) {
            Toast.makeText(this, "No model test is running.", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(this, ProbeService.class);
        intent.setAction(ProbeService.ACTION_STOP_MODEL_TEST);
        startService(intent);
    }

    private void unloadModel() {
        if (!ProbeState.serviceRunning) {
            Toast.makeText(this,
                    "No model is loaded. Each M3 test unloads automatically.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(this, ProbeService.class);
        intent.setAction(ProbeService.ACTION_UNLOAD_MODEL);
        startService(intent);
        Toast.makeText(this,
                "Unload requested. Any running test will stop and release resources.",
                Toast.LENGTH_SHORT).show();
    }

    private void requestNotificationPermissionThen(Runnable action) {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            pendingPermissionAction = action;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
            return;
        }
        action.run();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_NOTIFICATIONS) {
            return;
        }
        Runnable action = pendingPermissionAction;
        pendingPermissionAction = null;
        if (grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (action != null) {
                action.run();
            }
        } else {
            Toast.makeText(this,
                    "Notification permission is required for the foreground service notification.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void startProbeService(String action) {
        Intent intent = new Intent(this, ProbeService.class);
        intent.setAction(action);
        startForegroundService(intent);
    }

    private void stopProbeService() {
        stopService(new Intent(this, ProbeService.class));
        Toast.makeText(this, "Probe service stopping.", Toast.LENGTH_SHORT).show();
    }

    private void copyToken() {
        String token = ProbeState.token;
        if (token == null) {
            Toast.makeText(this, "No token: start the service first.", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("Mali Vulkan probe bearer token", token));
        Toast.makeText(this, "Token copied to clipboard.", Toast.LENGTH_SHORT).show();
    }

    private void copyDiagnostics() {
        StringBuilder out = new StringBuilder();
        out.append("MALI VULKAN PROBE - MILESTONE 3 FULL DIAGNOSTICS\n");
        out.append("generated: ")
                .append(new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
                        .format(new Date()))
                .append('\n');
        out.append("selected_model_name: ")
                .append(nullToEmpty(ProbeState.selectedModelName)).append('\n');
        out.append("selected_model_uri: ")
                .append(nullToEmpty(ProbeState.selectedModelUri)).append('\n');
        out.append("nativeLibraryDir: ")
                .append(nullToEmpty(ProbeState.nativeLibraryDir)).append('\n');
        out.append("service_running: ").append(ProbeState.serviceRunning).append('\n');
        out.append("server_running: ").append(ProbeState.serverRunning).append('\n');
        out.append("model_test_running: ").append(ProbeState.modelTestRunning).append('\n');
        out.append("model_test_stop_requested: ")
                .append(ProbeState.modelTestStopRequested).append('\n');

        out.append("\n=== M1 raw Vulkan probe JSON ===\n");
        ProbeResult m1 = ProbeState.result;
        out.append(m1 != null && m1.rawJson != null ? m1.rawJson : "(not available)")
                .append('\n');

        out.append("\n=== M2 raw backend JSON ===\n");
        BackendResult m2 = ProbeState.backendResult;
        out.append(m2 != null && m2.rawJson != null ? m2.rawJson : "(not available)")
                .append('\n');

        out.append("\n=== M2 backend log lines ===\n");
        if (m2 != null && !m2.logs.isEmpty()) {
            for (String line : m2.logs) {
                out.append(line).append('\n');
            }
        } else {
            out.append("(not available)\n");
        }

        out.append("\n=== M3 raw model test JSON ===\n");
        ModelTestResult m3 = ProbeState.modelTestResult;
        out.append(m3 != null && m3.rawJson != null ? m3.rawJson : "(not available)")
                .append('\n');

        out.append("\n=== M3 model test error ===\n");
        out.append(nullToEmpty(ProbeState.modelTestError)).append('\n');
        out.append("\nBearer token intentionally excluded from diagnostics.\n");

        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(
                ClipData.newPlainText("Mali Vulkan Probe diagnostics", out.toString()));
        Toast.makeText(this,
                "Full diagnostics copied (bearer token not included).",
                Toast.LENGTH_SHORT).show();
    }

    private void refreshUi() {
        boolean running = ProbeState.serviceRunning;
        boolean serverRunning = ProbeState.serverRunning;
        String token = ProbeState.token;
        String serverError = ProbeState.serverError;
        String lastError = ProbeState.lastError;
        boolean probeRunning = ProbeState.probeRunning;
        ProbeResult result = ProbeState.result;
        BackendResult backendResult = ProbeState.backendResult;
        String nativeLibraryDir = ProbeState.nativeLibraryDir;
        boolean modelRunning = ProbeState.modelTestRunning;
        boolean modelStopping = ProbeState.modelTestStopRequested;
        ModelTestResult modelResult = ProbeState.modelTestResult;
        String modelError = ProbeState.modelTestError;
        String selectedModelUri = ProbeState.selectedModelUri;
        String selectedModelName = ProbeState.selectedModelName;

        StringBuilder status = new StringBuilder();
        status.append("Service: ").append(running ? "RUNNING" : "STOPPED");
        status.append("\nHTTP server: ").append(serverRunning
                ? "LISTENING on 127.0.0.1:18080" : "NOT LISTENING");
        if (serverError != null && !serverError.isEmpty()) {
            status.append("\nServer error: ").append(serverError);
        }
        setTextIfChanged(serviceStatusView, status.toString());

        setTextIfChanged(tokenView, token != null
                ? token : "(service not running)");
        copyButton.setEnabled(token != null);
        startButton.setEnabled(!running);
        stopButton.setEnabled(running);
        rerunButton.setEnabled(running && !probeRunning);
        selectModelButton.setEnabled(!modelRunning);
        runSavedButton.setEnabled(!modelRunning
                && selectedModelUri != null && !selectedModelUri.isEmpty());
        stopModelButton.setEnabled(modelRunning);
        unloadModelButton.setEnabled(modelRunning);
        copyDiagnosticsButton.setEnabled(true);

        StringBuilder modelSummary = new StringBuilder();
        modelSummary.append("Selected model: ");
        if (selectedModelUri == null || selectedModelUri.isEmpty()) {
            modelSummary.append("(none - select a GGUF)");
        } else {
            modelSummary.append(selectedModelName == null || selectedModelName.isEmpty()
                    ? "(unnamed)" : selectedModelName);
        }
        modelSummary.append('\n');
        if (selectedModelUri != null && !selectedModelUri.isEmpty()) {
            modelSummary.append("Model URI: ").append(selectedModelUri).append('\n');
        }
        modelSummary.append("Test status: ").append(modelRunning
                ? (modelStopping ? "STOPPING (stop requested)" : "RUNNING")
                : "IDLE").append('\n');
        modelSummary.append("Auto-unload: model, context, sampler and FD are released "
                + "when the test ends.\n");
        if (modelResult != null) {
            modelSummary.append(formatModelTest(modelResult, selectedModelUri, selectedModelName));
        } else if (modelRunning) {
            modelSummary.append("Loading/running model test...\n");
        } else {
            modelSummary.append("No model test result yet.\n");
        }
        if (modelResult == null && modelError != null && !modelError.isEmpty()) {
            modelSummary.append("Error: ").append(modelError).append('\n');
        }
        setTextIfChanged(modelSummaryView, modelSummary.toString());
        setTextIfChanged(modelEvidenceView, formatModelEvidence(modelResult));
        setTextIfChanged(modelLogsView, formatModelLogs(modelResult));
        setTextIfChanged(rawModelView,
                modelResult != null && modelResult.rawJson != null
                        ? modelResult.rawJson : "");

        StringBuilder probe = new StringBuilder();
        if (probeRunning) {
            probe.append("Probe running...\n");
        }
        if (result != null) {
            probe.append(formatResult(result));
        } else if (!probeRunning) {
            probe.append("No probe result yet.");
        }
        if (lastError != null && !lastError.isEmpty()) {
            probe.append("\nLast error: ").append(lastError);
        }
        setTextIfChanged(probeView, probe.toString());
        setTextIfChanged(rawView, result != null && result.rawJson != null
                ? result.rawJson : "");

        StringBuilder backendSummary = new StringBuilder();
        if (probeRunning) {
            backendSummary.append("Backend probe running...\n");
        }
        if (backendResult != null) {
            backendSummary.append(formatBackend(result, backendResult, nativeLibraryDir));
        } else if (!probeRunning) {
            backendSummary.append("No backend result yet.\n");
        }
        setTextIfChanged(backendSummaryView, backendSummary.toString());
        setTextIfChanged(backendLogsView, formatBackendLogs(backendResult));
        setTextIfChanged(rawBackendView,
                backendResult != null && backendResult.rawJson != null
                        ? backendResult.rawJson : "");
    }

    private static String formatResult(ProbeResult result) {
        StringBuilder out = new StringBuilder();
        out.append("1. Vulkan loader loaded: ").append(yesNo(result.loaderOk));
        if (result.loaderVersion != null && !result.loaderVersion.isEmpty()) {
            out.append(" (loader ").append(result.loaderVersion).append(")");
        }
        if (result.loaderError != null && !result.loaderError.isEmpty()) {
            out.append(" - ").append(result.loaderError);
        }
        out.append('\n');

        out.append("2. vkCreateInstance succeeded: ").append(yesNo(result.instanceOk));
        if (result.requestedApiVersion != null && !result.requestedApiVersion.isEmpty()) {
            out.append(" (requested API ").append(result.requestedApiVersion).append(")");
        }
        if (result.instanceError != null && !result.instanceError.isEmpty()) {
            out.append(" - ").append(result.instanceError);
        }
        out.append('\n');

        out.append("3. Physical devices enumerated: ").append(yesNo(result.enumerationOk))
                .append(" (count=").append(result.deviceCount).append(")");
        if (result.enumerationError != null && !result.enumerationError.isEmpty()) {
            out.append(" - ").append(result.enumerationError);
        }
        out.append('\n');

        out.append("4. Mali device identified: ").append(yesNo(result.maliDeviceIdentified))
                .append('\n');
        out.append("   Mali-G615 MC2 exact name match: ")
                .append(yesNo(result.maliG615Mc2Identified)).append('\n');

        if (result.topError != null && !result.topError.isEmpty()) {
            out.append("Top-level error: ").append(result.topError).append('\n');
        }

        out.append("Devices:\n");
        if (result.devices.isEmpty()) {
            out.append("  none\n");
        } else {
            for (int index = 0; index < result.devices.size(); index++) {
                ProbeResult.DeviceInfo device = result.devices.get(index);
                out.append("  [").append(index).append("] ")
                        .append(device.name).append('\n');
                out.append("      vendorID=").append(device.vendorId)
                        .append(" deviceID=").append(device.deviceId)
                        .append(" apiVersion=").append(device.apiVersion)
                        .append(" driverVersion=").append(device.driverVersion)
                        .append(" type=").append(device.deviceType).append('\n');
                out.append("      software=").append(device.software)
                        .append(" mali=").append(device.mali)
                        .append(" g615=").append(device.maliG615)
                        .append(" mc2=").append(device.maliG615Mc2).append('\n');
            }
        }
        return out.toString();
    }

    private static String yesNo(boolean value) {
        return value ? "YES" : "NO";
    }

    private static String passFail(boolean value) {
        return value ? "PASS" : "FAIL";
    }

    private static String formatBackend(ProbeResult androidResult, BackendResult backend,
                                        String nativeLibraryDir) {
        boolean androidProbePass = androidResult != null
                && androidResult.loaderOk
                && androidResult.instanceOk
                && androidResult.enumerationOk
                && androidResult.maliG615Mc2Identified;
        boolean maliBackendMatch = backend.matchesMaliDevice(androidResult);
        String offload = "UNKNOWN";
        if (backend.gpuOffloadSupported != null) {
            offload = backend.gpuOffloadSupported ? "YES" : "NO";
        }

        StringBuilder out = new StringBuilder();
        out.append("Android Vulkan probe: ").append(passFail(androidProbePass)).append('\n');
        out.append("llama.cpp libraries loaded: ").append(passFail(backend.librariesLoaded))
                .append('\n');
        out.append("GGML backend plugin loaded: ").append(passFail(backend.vulkanPluginLoaded))
                .append(" (Vulkan=").append(yesNo(backend.vulkanPluginLoaded))
                .append(", CPU=").append(yesNo(backend.cpuPluginLoaded)).append(")\n");
        out.append("Vulkan GGML device enumerated: ")
                .append(passFail(backend.vulkanDeviceEnumerated)).append('\n');
        out.append("Mali device/backend match: ").append(passFail(maliBackendMatch)).append('\n');
        out.append("GPU offload support reported: ").append(offload).append('\n');
        out.append("nativeLibraryDir: ")
                .append(nativeLibraryDir == null ? "(unknown)" : nativeLibraryDir).append('\n');

        if (backend.librariesError != null && !backend.librariesError.isEmpty()) {
            out.append("Libraries error: ").append(backend.librariesError).append('\n');
        }
        if (backend.error != null && !backend.error.isEmpty()) {
            out.append("Backend error: ").append(backend.error).append('\n');
        }
        if (!backend.registryNames.isEmpty()) {
            out.append("GGML backend registries: ")
                    .append(String.join(", ", backend.registryNames)).append('\n');
        }

        out.append("GGML backend devices:\n");
        if (backend.devices.isEmpty()) {
            out.append("  none\n");
        } else {
            for (int index = 0; index < backend.devices.size(); index++) {
                BackendResult.Device device = backend.devices.get(index);
                out.append("  [").append(index).append("] backend=").append(device.registry)
                        .append(" name=").append(device.name)
                        .append(" description=").append(device.description).append('\n');
                out.append("      type=").append(device.type)
                        .append(" memory_free=").append(device.memoryFree)
                        .append(" (").append(formatBytes(device.memoryFree)).append(")")
                        .append(" memory_total=").append(device.memoryTotal)
                        .append(" (").append(formatBytes(device.memoryTotal)).append(")")
                        .append(" vulkan=").append(device.vulkan).append('\n');
            }
        }
        return out.toString();
    }

    private static String formatBackendLogs(BackendResult backend) {
        if (backend == null || backend.logs.isEmpty()) {
            return "(no backend logs yet)";
        }
        int start = Math.max(0, backend.logs.size() - 80);
        StringBuilder out = new StringBuilder();
        for (int index = start; index < backend.logs.size(); index++) {
            if (index > start) {
                out.append('\n');
            }
            out.append(backend.logs.get(index));
        }
        return out.toString();
    }

    private static String formatModelTest(ModelTestResult result, String selectedUri,
                                          String selectedName) {
        StringBuilder out = new StringBuilder();
        out.append("Model file: ").append(nullToEmpty(selectedName)).append('\n');
        if (selectedUri != null && !selectedUri.isEmpty()) {
            out.append("Model URI: ").append(selectedUri).append('\n');
        }
        out.append("Overall M3 gate (load + explicit Vulkan + offload + GPU buffers + tokens + ")
                .append("unload): ").append(passFail(result.ok)).append('\n');
        out.append("Strict GPU inference proof (also requires Vulkan scheduler compute evidence): ")
                .append(passFail(result.gpuInferenceVerified)).append('\n');
        out.append("File size: ").append(result.fileSize).append(" bytes (")
                .append(formatBytes(result.fileSize)).append(")\n");
        out.append("Architecture: ").append(nullToEmpty(result.architecture))
                .append("   Quantization: ").append(nullToEmpty(result.quantization)).append('\n');
        out.append("Model desc: ").append(nullToEmpty(result.modelDesc)).append('\n');
        out.append("Model size: ").append(result.modelSize).append(" bytes (")
                .append(formatBytes(result.modelSize)).append("); params: ")
                .append(result.modelParams).append('\n');
        out.append("Total transformer layers: ").append(result.totalLayers).append('\n');
        out.append("Requested GPU layers: ").append(result.requestedGpuLayers).append('\n');
        out.append("Actual GPU-offloaded layers: ").append(result.actualGpuLayers)
                .append(" / ").append(result.loaderDenominator)
                .append("  (CPU-resident: ").append(result.cpuResidentLayers).append(")\n");
        out.append("Repeating layers offloaded: ").append(result.repeatingLayersOffloaded)
                .append("; output layer offloaded: ")
                .append(yesNo(result.outputLayerOffloaded)).append('\n');
        out.append("Selected GGML backend: ").append(nullToEmpty(result.selectedDeviceRegistry))
                .append("; device: ").append(nullToEmpty(result.selectedDeviceName))
                .append(" (").append(nullToEmpty(result.selectedDeviceDescription)).append(")")
                .append("; type: ").append(nullToEmpty(result.selectedDeviceType)).append('\n');
        out.append("Vulkan device selected explicitly: ")
                .append(yesNo(result.vulkanDeviceSelected))
                .append("; Mali-G615 MC2 match: ")
                .append(yesNo(result.maliDeviceSelected)).append('\n');
        out.append("gpu_offload_supported reported: ")
                .append(result.gpuOffloadSupported == null
                        ? "UNKNOWN" : yesNo(result.gpuOffloadSupported)).append('\n');
        out.append("GPU memory before load: free ")
                .append(formatBytes(result.gpuMemoryFreeBefore))
                .append(" / total ").append(formatBytes(result.gpuMemoryTotalBefore)).append('\n');
        out.append("GPU memory after load: free ")
                .append(formatBytes(result.gpuMemoryFreeAfterLoad))
                .append(" / total ").append(formatBytes(result.gpuMemoryTotalAfterLoad)).append('\n');
        out.append("GPU memory after context: free ")
                .append(formatBytes(result.gpuMemoryFreeAfterContext))
                .append(" / total ").append(formatBytes(result.gpuMemoryTotalAfterContext))
                .append('\n');
        out.append("GPU buffer allocation evidence: ")
                .append(passFail(result.gpuBufferEvidence)).append('\n');
        out.append("Vulkan compute (scheduler SPLIT) evidence: ")
                .append(passFail(result.vulkanComputeEvidence))
                .append(" (").append(result.vulkanSplitCount)
                .append(" Vulkan split lines during inference)\n");
        out.append("Load duration: ").append(formatSeconds(result.loadSeconds)).append(" s\n");
        out.append("Prompt: \"").append(nullToEmpty(result.prompt)).append("\"\n");
        out.append("Prompt tokens: ").append(result.promptTokens)
                .append("; prompt eval: ").append(formatSeconds(result.promptEvalSeconds))
                .append(" s\n");
        out.append("Generated tokens: ").append(result.generatedTokens).append('\n');
        out.append("Generation duration: ").append(formatSeconds(result.generationSeconds))
                .append(" s; speed: ").append(formatNumber(result.tokensPerSecond))
                .append(" tokens/s\n");
        out.append("Total inference: ").append(formatSeconds(result.totalInferenceSeconds))
                .append(" s\n");
        out.append("Output: ").append(nullToEmpty(result.output)).append('\n');
        out.append("Stopped: ").append(yesNo(result.stopped))
                .append("; Unloaded: ").append(yesNo(result.unloaded))
                .append("; Model loaded: ").append(yesNo(result.modelLoaded))
                .append("; Context created: ").append(yesNo(result.contextCreated)).append('\n');
        if (result.error != null && !result.error.isEmpty()) {
            out.append("Error: ").append(result.error).append('\n');
        }
        if (result.warning != null && !result.warning.isEmpty()) {
            out.append("Warning: ").append(result.warning).append('\n');
        }
        return out.toString();
    }

    private static String formatModelEvidence(ModelTestResult result) {
        if (result == null) {
            return "(no M3 evidence yet)";
        }
        StringBuilder out = new StringBuilder();
        out.append("Offload log lines:\n");
        if (result.offloadLines.isEmpty()) {
            out.append("  (none)\n");
        } else {
            for (String line : result.offloadLines) {
                out.append("  ").append(trimLogLine(line)).append('\n');
            }
        }
        out.append("Vulkan model buffer lines:\n");
        if (result.gpuBufferLines.isEmpty()) {
            out.append("  (none)\n");
        } else {
            for (String line : result.gpuBufferLines) {
                out.append("  ").append(trimLogLine(line)).append('\n');
            }
        }
        out.append("Vulkan scheduler SPLIT lines (inference only):\n");
        if (result.vulkanSplitLines.isEmpty()) {
            out.append("  (none)\n");
        } else {
            for (String line : result.vulkanSplitLines) {
                out.append("  ").append(trimLogLine(line)).append('\n');
            }
        }
        return out.toString();
    }

    private static String formatModelLogs(ModelTestResult result) {
        if (result == null || result.logs.isEmpty()) {
            return "(no M3 logs yet)";
        }
        int start = Math.max(0, result.logs.size() - 200);
        StringBuilder out = new StringBuilder();
        for (int index = start; index < result.logs.size(); index++) {
            if (index > start) {
                out.append('\n');
            }
            out.append(result.logs.get(index));
        }
        return out.toString();
    }

    private static String trimLogLine(String line) {
        if (line == null) {
            return "";
        }
        return line.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static String formatSeconds(double value) {
        return String.format(Locale.US, "%.3f", value);
    }

    private static String formatNumber(double value) {
        return String.format(Locale.US, "%.3f", value);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 0) {
            return "unknown";
        }
        double value = bytes;
        String[] units = {"B", "KiB", "MiB", "GiB", "TiB"};
        int unit = 0;
        while (value >= 1024.0 && unit < units.length - 1) {
            value /= 1024.0;
            unit++;
        }
        return String.format(java.util.Locale.US, "%.1f %s", value, units[unit]);
    }

    private static void setTextIfChanged(TextView view, String text) {
        String current = view.getText() == null ? "" : view.getText().toString();
        if (!current.equals(text)) {
            view.setText(text);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onStart() {
        super.onStart();
        handler.removeCallbacks(uiTick);
        handler.post(uiTick);
    }

    @Override
    protected void onStop() {
        super.onStop();
        handler.removeCallbacks(uiTick);
    }
}
