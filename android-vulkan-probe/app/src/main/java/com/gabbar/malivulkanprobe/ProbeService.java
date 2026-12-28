package com.gabbar.malivulkanprobe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ProbeService extends Service {
    private static final String TAG = "MaliVulkanProbe";
    private static final String CHANNEL_ID = "probe";
    private static final int NOTIFICATION_ID = 1;

    public static final String ACTION_START =
            "com.gabbar.malivulkanprobe.action.START";
    public static final String ACTION_PROBE =
            "com.gabbar.malivulkanprobe.action.PROBE";

    private HealthServer healthServer;
    private ExecutorService probeExecutor;
    private final AtomicBoolean probeInFlight = new AtomicBoolean(false);
    private volatile boolean destroyed;
    private String nativeLibraryDir;

    @Override
    public void onCreate() {
        super.onCreate();
        destroyed = false;
        nativeLibraryDir = getApplicationInfo().nativeLibraryDir;
        ProbeState.nativeLibraryDir = nativeLibraryDir;
        createNotificationChannel();

        ProbeState.token = newToken();
        ProbeState.serviceRunning = true;
        ProbeState.serverRunning = false;
        ProbeState.serverError = null;
        ProbeState.result = null;
        ProbeState.backendResult = null;
        ProbeState.probeRunning = false;
        ProbeState.lastError = null;

        try {
            healthServer = new HealthServer(ProbeState.token);
            healthServer.start();
            ProbeState.serverRunning = true;
        } catch (IOException e) {
            ProbeState.serverRunning = false;
            ProbeState.serverError = "HTTP server bind failed on "
                    + ProbeState.SERVER_HOST + ":" + ProbeState.SERVER_PORT + ": " + e.getMessage();
            Log.e(TAG, "HTTP server bind failed", e);
        }

        probeExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "vulkan-probe");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        showForegroundNotification();
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_START.equals(action) || ACTION_PROBE.equals(action)) {
            runProbeIfIdle();
        }
        return START_NOT_STICKY;
    }

    private void showForegroundNotification() {
        Intent launchIntent = new Intent(this, MainActivity.class);
        launchIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Mali Vulkan Probe running")
                .setContentText("HTTP 127.0.0.1:18080 - token shown in app")
                .setSmallIcon(R.drawable.ic_stat_probe)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void runProbeIfIdle() {
        if (destroyed || !probeInFlight.compareAndSet(false, true)) {
            return;
        }
        ProbeState.probeRunning = true;
        ProbeState.result = null;
        ProbeState.backendResult = null;
        ProbeState.lastError = null;
        try {
            probeExecutor.execute(this::runProbe);
        } catch (RejectedExecutionException e) {
            probeInFlight.set(false);
            ProbeState.probeRunning = false;
            ProbeState.lastError = "Probe executor unavailable: " + e.getMessage();
        }
    }

    private void runProbe() {
        try {
            try {
                String json = NativeBridge.probeVulkan();
                ProbeResult result = ProbeResult.parse(json);
                if (!destroyed) {
                    ProbeState.result = result;
                    if (result.topError != null && !result.topError.isEmpty()) {
                        ProbeState.lastError = result.topError;
                    }
                }
            } catch (Throwable error) {
                Log.e(TAG, "Native Vulkan probe failed", error);
                if (!destroyed) {
                    String message = "Native Vulkan probe failed: " + error;
                    ProbeState.result = ProbeResult.failure(message, null);
                    ProbeState.lastError = message;
                }
            }

            if (!destroyed) {
                try {
                    String backendJson = NativeBridge.probeBackend(nativeLibraryDir);
                    ProbeState.backendResult = BackendResult.parse(backendJson);
                } catch (Throwable error) {
                    Log.e(TAG, "Native backend probe failed", error);
                    ProbeState.backendResult = BackendResult.failure(
                            "Native backend probe failed: " + error, null);
                }
            }
        } finally {
            ProbeState.probeRunning = false;
            probeInFlight.set(false);
        }
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void createNotificationChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Vulkan probe service",
                NotificationManager.IMPORTANCE_LOW
        );
        manager.createNotificationChannel(channel);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (healthServer != null) {
            healthServer.stop();
            healthServer = null;
        }
        try {
            NativeBridge.shutdownBackend();
        } catch (Throwable error) {
            Log.w(TAG, "Native backend shutdown failed", error);
        }
        if (probeExecutor != null) {
            probeExecutor.shutdownNow();
        }
        ProbeState.serviceRunning = false;
        ProbeState.serverRunning = false;
        ProbeState.token = null;
        ProbeState.serverError = null;
        ProbeState.result = null;
        ProbeState.backendResult = null;
        ProbeState.nativeLibraryDir = null;
        ProbeState.probeRunning = false;
        ProbeState.lastError = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
