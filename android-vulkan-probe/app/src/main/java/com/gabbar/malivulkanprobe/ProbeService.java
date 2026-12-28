package com.gabbar.malivulkanprobe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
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
    public static final String ACTION_RUN_MODEL_TEST =
            "com.gabbar.malivulkanprobe.action.RUN_MODEL_TEST";
    public static final String ACTION_STOP_MODEL_TEST =
            "com.gabbar.malivulkanprobe.action.STOP_MODEL_TEST";
    public static final String ACTION_UNLOAD_MODEL =
            "com.gabbar.malivulkanprobe.action.UNLOAD_MODEL";
    public static final String EXTRA_MODEL_URI =
            "com.gabbar.malivulkanprobe.extra.MODEL_URI";
    public static final String EXTRA_MODEL_NAME =
            "com.gabbar.malivulkanprobe.extra.MODEL_NAME";

    private static final int REQUESTED_GPU_LAYERS = 8;
    private static final int MAX_TOKENS = 64;

    private EngineHttpServer apiServer;
    private RuntimeManager runtimeManager;
    private ExecutorService probeExecutor;
    private final AtomicBoolean probeInFlight = new AtomicBoolean(false);
    private final AtomicBoolean modelTestInFlight = new AtomicBoolean(false);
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
        ProbeState.modelTestRunning = false;
        ProbeState.modelTestStopRequested = false;

        runtimeManager = RuntimeManager.getInstance(this);
        runtimeManager.onServiceStart();
        try {
            apiServer = new EngineHttpServer(this, ProbeState.token, runtimeManager);
            apiServer.start();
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
        } else if (ACTION_RUN_MODEL_TEST.equals(action)) {
            String modelUri = intent == null ? null : intent.getStringExtra(EXTRA_MODEL_URI);
            String modelName = intent == null ? null : intent.getStringExtra(EXTRA_MODEL_NAME);
            runModelTestIfIdle(modelUri, modelName);
        } else if (ACTION_STOP_MODEL_TEST.equals(action)) {
            requestModelStop();
        } else if (ACTION_UNLOAD_MODEL.equals(action)) {
            requestModelUnload();
        }
        return START_NOT_STICKY;
    }

    private void showForegroundNotification() {
        Intent launchIntent = new Intent(this, EngineActivity.class);
        launchIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Mali AI Workstation engine running")
                .setContentText("Local API 127.0.0.1:18080 - token shown in app")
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

    private void runModelTestIfIdle(String modelUri, String modelName) {
        if (destroyed) {
            return;
        }
        if (modelUri == null || modelUri.isEmpty()) {
            ProbeState.modelTestError = "No model URI was provided";
            return;
        }
        if (runtimeManager != null && runtimeManager.isBusyForLegacyTest()) {
            String message = "The M4 engine has a loaded model or active request. "
                    + "Unload it in the AI Workstation screen before running the legacy M3 test.";
            ProbeState.modelTestError = message;
            ProbeState.modelTestResult = ModelTestResult.failure(message, null);
            return;
        }
        if (!modelTestInFlight.compareAndSet(false, true)) {
            ProbeState.modelTestError = "A model test is already running";
            return;
        }
        ProbeState.modelTestRunning = true;
        ProbeState.modelTestStopRequested = false;
        ProbeState.modelTestResult = null;
        ProbeState.modelTestError = null;
        ProbeState.selectedModelUri = modelUri;
        ProbeState.selectedModelName = modelName == null ? "" : modelName;
        try {
            NativeBridge.resetStopModelTest();
        } catch (Throwable error) {
            Log.w(TAG, "resetStopModelTest failed", error);
        }
        try {
            probeExecutor.execute(() -> runModelTest(modelUri,
                    modelName == null ? "" : modelName));
        } catch (RejectedExecutionException e) {
            modelTestInFlight.set(false);
            ProbeState.modelTestRunning = false;
            ProbeState.modelTestError = "Model test executor unavailable: " + e.getMessage();
            ProbeState.modelTestResult = ModelTestResult.failure(
                    ProbeState.modelTestError, null);
        }
    }

    private void runModelTest(String modelUri, String modelName) {
        ParcelFileDescriptor descriptor = null;
        try {
            if (destroyed) {
                return;
            }
            if (ProbeState.result == null) {
                try {
                    ProbeState.result = ProbeResult.parse(NativeBridge.probeVulkan());
                } catch (Throwable error) {
                    Log.w(TAG, "M1 probe during model test failed", error);
                }
            }
            if (ProbeState.backendResult == null) {
                try {
                    ProbeState.backendResult = BackendResult.parse(
                            NativeBridge.probeBackend(nativeLibraryDir));
                } catch (Throwable error) {
                    Log.w(TAG, "M2 probe during model test failed", error);
                }
            }
            Uri uri = Uri.parse(modelUri);
            descriptor = getContentResolver().openFileDescriptor(uri, "r");
            if (descriptor == null) {
                throw new IOException("openFileDescriptor returned null for " + modelUri);
            }
            String json = NativeBridge.runModelTest(nativeLibraryDir, descriptor.getFd(),
                    modelName, REQUESTED_GPU_LAYERS, MAX_TOKENS);
            ModelTestResult result = ModelTestResult.parse(json);
            if (!destroyed) {
                ProbeState.modelTestResult = result;
                if (result.error != null && !result.error.isEmpty()) {
                    ProbeState.modelTestError = result.error;
                }
            }
        } catch (Throwable error) {
            Log.e(TAG, "Model test failed", error);
            if (!destroyed) {
                String message = "Model test failed: " + error;
                ProbeState.modelTestError = message;
                ProbeState.modelTestResult = ModelTestResult.failure(message, null);
            }
        } finally {
            if (descriptor != null) {
                try {
                    descriptor.close();
                } catch (Throwable error) {
                    Log.w(TAG, "Model FD close failed", error);
                }
            }
            ProbeState.modelTestRunning = false;
            ProbeState.modelTestStopRequested = false;
            modelTestInFlight.set(false);
        }
    }

    private void requestModelStop() {
        if (ProbeState.modelTestRunning) {
            ProbeState.modelTestStopRequested = true;
        }
        try {
            NativeBridge.requestStopModelTest();
        } catch (Throwable error) {
            Log.w(TAG, "requestStopModelTest failed", error);
        }
    }

    private void requestModelUnload() {
        if (ProbeState.modelTestRunning) {
            ProbeState.modelTestStopRequested = true;
        }
        try {
            NativeBridge.unloadModel();
        } catch (Throwable error) {
            Log.w(TAG, "unloadModel failed", error);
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
        if (apiServer != null) {
            apiServer.stop();
            apiServer = null;
        }
        try {
            NativeBridge.requestStopModelTest();
        } catch (Throwable error) {
            Log.w(TAG, "Native model stop failed", error);
        }
        if (probeExecutor != null) {
            probeExecutor.shutdownNow();
        }
        if (runtimeManager != null) {
            runtimeManager.shutdownBlocking(10000);
        }
        try {
            NativeBridge.shutdownBackend();
        } catch (Throwable error) {
            Log.w(TAG, "Native backend shutdown failed", error);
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
        ProbeState.modelTestRunning = false;
        ProbeState.modelTestStopRequested = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
