package com.gabbar.malivulkanprobe;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private static final int REQUEST_NOTIFICATIONS = 1001;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView serviceStatusView;
    private TextView tokenView;
    private TextView probeView;
    private TextView rawView;
    private Button startButton;
    private Button stopButton;
    private Button rerunButton;
    private Button copyButton;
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

        addText(root, "Mali Vulkan Probe", 23f, true, false);
        addText(root,
                "Milestone 1 feasibility gate. Start the foreground service, then test "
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

        addText(root, "Vulkan probe results", 17f, true, false);
        probeView = addText(root, "No probe result yet.", 14f, false, true);

        addText(root, "Raw native result", 14f, true, false);
        rawView = addText(root, "", 11f, false, true);
        rawView.setTextIsSelectable(true);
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
        button.setAllCaps(false);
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

    private void refreshUi() {
        boolean running = ProbeState.serviceRunning;
        boolean serverRunning = ProbeState.serverRunning;
        String token = ProbeState.token;
        String serverError = ProbeState.serverError;
        String lastError = ProbeState.lastError;
        boolean probeRunning = ProbeState.probeRunning;
        ProbeResult result = ProbeState.result;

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
