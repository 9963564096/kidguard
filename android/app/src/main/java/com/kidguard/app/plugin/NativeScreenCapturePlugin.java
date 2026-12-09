package com.kidguard.app.plugin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.Manifest;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import androidx.activity.result.ActivityResult;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.getcapacitor.PermissionState;
import com.kidguard.app.service.CameraForegroundService;
import com.kidguard.app.service.AudioForegroundService;
import com.kidguard.app.service.HeartbeatForegroundService;
import com.kidguard.app.service.HeartbeatWorkScheduler;
import com.kidguard.app.service.MediaProjectionForegroundService;
import com.kidguard.app.service.NativeStreamBridge;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

@CapacitorPlugin(
    name = "NativeScreenCapture",
    permissions = {
        @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS }),
        @Permission(alias = "streaming", strings = {
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        }),
        @Permission(alias = "audio", strings = { Manifest.permission.RECORD_AUDIO })
    }
)
public class NativeScreenCapturePlugin extends Plugin {

    private static final String TAG = "NativeScreenCapturePlugin";

    private BroadcastReceiver screenCaptureReceiver;
    private boolean projectionStartPending;

    @Override
    public void load() {
        IntentFilter filter = new IntentFilter(MediaProjectionForegroundService.ACTION_EVENT);
        filter.addAction(MediaProjectionForegroundService.ACTION_FRAME);
        filter.addAction(CameraForegroundService.ACTION_EVENT);
        screenCaptureReceiver =
            new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (CameraForegroundService.ACTION_EVENT.equals(intent.getAction())) {
                        JSObject event = new JSObject();
                        event.put("status", intent.getStringExtra(CameraForegroundService.EXTRA_STATUS));
                        String message = intent.getStringExtra("message");
                        if (message != null) event.put("message", message);
                        String commandId = intent.getStringExtra("commandId");
                        if (commandId != null) event.put("commandId", commandId);
                        String cameraFacing = intent.getStringExtra(CameraForegroundService.EXTRA_CAMERA_FACING);
                        if (cameraFacing != null) event.put("cameraFacing", cameraFacing);
                        String mode = intent.getStringExtra(CameraForegroundService.EXTRA_MODE);
                        if (mode != null) event.put("mode", mode);
                        notifyListeners("cameraStatus", event);
                        return;
                    }
                    if (MediaProjectionForegroundService.ACTION_FRAME.equals(intent.getAction())) {
                        JSObject frame = new JSObject();
                        String jpeg = intent.getStringExtra(MediaProjectionForegroundService.EXTRA_FRAME);
                        frame.put("dataUrl", "data:image/jpeg;base64," + jpeg);
                        frame.put("timestamp", intent.getLongExtra(MediaProjectionForegroundService.EXTRA_TIMESTAMP, 0));
                        notifyListeners("frame", frame);
                        return;
                    }

                    JSObject event = new JSObject();
                    String status = intent.getStringExtra(MediaProjectionForegroundService.EXTRA_STATUS);
                    if ("started".equals(status) || "error".equals(status) || "stopped".equals(status)) {
                        projectionStartPending = false;
                    }
                    event.put("status", status);
                    String message = intent.getStringExtra(MediaProjectionForegroundService.EXTRA_MESSAGE);
                    if (message != null) event.put("message", message);
                    notifyListeners("status", event);
                }
            };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getContext().registerReceiver(screenCaptureReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            getContext().registerReceiver(screenCaptureReceiver, filter);
        }
    }

    @PluginMethod
    public void requestCameraNotificationPermission(PluginCall call) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            JSObject result = new JSObject();
            result.put("granted", true);
            call.resolve(result);
            return;
        }
        if (getPermissionState("notifications") == PermissionState.GRANTED) {
            JSObject result = new JSObject();
            result.put("granted", true);
            call.resolve(result);
            return;
        }
        requestPermissionForAlias("notifications", call, "cameraNotificationPermissionResult");
    }

    @PermissionCallback
    private void cameraNotificationPermissionResult(PluginCall call) {
        JSObject result = new JSObject();
        result.put("granted", getPermissionState("notifications") == PermissionState.GRANTED);
        call.resolve(result);
    }

    @PluginMethod
    public void requestStreamingPermissions(PluginCall call) {
        if (getPermissionState("streaming") == PermissionState.GRANTED) {
            JSObject result = new JSObject();
            result.put("granted", true);
            call.resolve(result);
            return;
        }
        requestPermissionForAlias("streaming", call, "streamingPermissionResult");
    }

    @PermissionCallback
    private void streamingPermissionResult(PluginCall call) {
        JSObject result = new JSObject();
        result.put("granted", getPermissionState("streaming") == PermissionState.GRANTED);
        call.resolve(result);
    }

    @PluginMethod
    public void requestAudioPermission(PluginCall call) {
        if (getPermissionState("audio") == PermissionState.GRANTED) {
            JSObject result = new JSObject();
            result.put("granted", true);
            call.resolve(result);
            return;
        }
        requestPermissionForAlias("audio", call, "audioPermissionResult");
    }

    @PluginMethod
    public void getBackgroundSetupStatus(PluginCall call) {
        Context context = getContext();
        PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        boolean locationGranted =
                context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED;
        boolean locationAlwaysGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                ? locationGranted
                : context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED;

        JSObject result = new JSObject();
        result.put(
                "batteryOptimizationIgnored",
                Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                        (powerManager != null && powerManager.isIgnoringBatteryOptimizations(context.getPackageName()))
        );
        result.put("cameraGranted", isPermissionGranted(context, Manifest.permission.CAMERA));
        result.put("microphoneGranted", isPermissionGranted(context, Manifest.permission.RECORD_AUDIO));
        result.put("locationAlwaysGranted", locationAlwaysGranted);
        result.put(
                "notificationsGranted",
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                        isPermissionGranted(context, Manifest.permission.POST_NOTIFICATIONS)
        );
        call.resolve(result);
    }

    @PluginMethod
    public void requestBatteryOptimizationExemption(PluginCall call) {
        Context context = getContext();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            call.resolve();
            return;
        }

        PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (powerManager != null &&
                powerManager.isIgnoringBatteryOptimizations(context.getPackageName())) {
            call.resolve();
            return;
        }

        try {
            Intent request = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + context.getPackageName()));
            getActivity().startActivity(request);
            call.resolve();
        } catch (RuntimeException requestError) {
            try {
                getActivity().startActivity(
                        new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                );
                call.resolve();
            } catch (RuntimeException settingsError) {
                settingsError.addSuppressed(requestError);
                call.reject(
                        "Unable to open Android battery optimization settings: " + settingsError.getMessage(),
                        settingsError
                );
            }
        }
    }

    @PluginMethod
    public void openAppSettings(PluginCall call) {
        try {
            Intent settingsIntent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:" + getContext().getPackageName()));
            getActivity().startActivity(settingsIntent);
            call.resolve();
        } catch (RuntimeException error) {
            call.reject("Unable to open KidGuard app settings: " + error.getMessage(), error);
        }
    }

    private static boolean isPermissionGranted(Context context, String permission) {
        return context.checkSelfPermission(permission) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    @PermissionCallback
    private void audioPermissionResult(PluginCall call) {
        JSObject result = new JSObject();
        result.put("granted", getPermissionState("audio") == PermissionState.GRANTED);
        call.resolve(result);
    }

    @PluginMethod
    public void startCameraService(PluginCall call) {
        startMediaService(call, CameraForegroundService.class, "camera");
    }

    @PluginMethod
    public void startAudioService(PluginCall call) {
        startMediaService(call, AudioForegroundService.class, "audio");
    }

    private void startMediaService(
            PluginCall call,
            Class<? extends CameraForegroundService> serviceClass,
            String mode
    ) {
        if (call.getString("deviceId") == null ||
                !isValidFirebaseUid(call.getString("uid")) ||
                call.getString("apiKey") == null ||
                call.getString("databaseURL") == null ||
                call.getString("refreshToken") == null ||
                call.getString("iceServers") == null) {
            call.reject("Authenticated camera-stream configuration is missing.");
            return;
        }
        Context context = getContext();
        if ("camera".equals(mode) &&
                !isPermissionGranted(context, Manifest.permission.CAMERA)) {
            call.reject("Camera permission is required to start camera streaming.");
            return;
        }
        boolean hasMic = isPermissionGranted(context, Manifest.permission.RECORD_AUDIO);
        boolean requireAudio = Boolean.TRUE.equals(call.getBoolean("requireAudioPermission", false));
        if (("audio".equals(mode) || requireAudio) && !hasMic) {
            call.reject("Microphone permission is required to start audio streaming.");
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !isPermissionGranted(context, Manifest.permission.POST_NOTIFICATIONS)) {
            Log.w(TAG, "Notification permission is not granted on Android 13+.");
        }
        try {
            Map<String, Object> args = getStreamArguments(call);
            args.put(CameraForegroundService.EXTRA_HAS_AUDIO_PERMISSION, hasMic);
            boolean started = serviceClass == AudioForegroundService.class
                    ? NativeStreamBridge.startAudioService(context, args)
                    : NativeStreamBridge.startCameraService(context, args);
            if (!started) {
                call.reject("Unable to start the native " + mode + " stream service.");
                return;
            }
            call.resolve();
        } catch (RuntimeException error) {
            call.reject("Unable to keep the media stream active in the background: " + error.getMessage(), error);
        }
    }

    private Map<String, Object> getStreamArguments(PluginCall call) {
        Map<String, Object> args = new HashMap<>();
        args.put("deviceId", call.getString("deviceId"));
        args.put("uid", call.getString("uid"));
        args.put("parentUid", call.getString("parentUid"));
        args.put("apiKey", call.getString("apiKey"));
        args.put("databaseURL", call.getString("databaseURL"));
        args.put("refreshToken", call.getString("refreshToken"));
        args.put("iceServers", call.getString("iceServers"));
        args.put("cameraFacing", call.getString("cameraFacing"));
        return args;
    }

    @PluginMethod
    public void stopCameraService(PluginCall call) {
        requestMediaServiceStop(call, CameraForegroundService.class, "camera");
    }

    @PluginMethod
    public void stopAudioService(PluginCall call) {
        requestMediaServiceStop(call, AudioForegroundService.class, "audio");
    }

    private void requestMediaServiceStop(
            PluginCall call,
            Class<? extends CameraForegroundService> serviceClass,
            String mode
    ) {
        Context context = getContext();
        CameraForegroundService.clearSavedStreamConfiguration(context, mode);
        try {
            boolean stopped = serviceClass == AudioForegroundService.class
                    ? NativeStreamBridge.stopAudioService(context)
                    : NativeStreamBridge.stopCameraService(context);
            if (!stopped) {
                call.reject("Unable to stop the native " + mode + " stream service.");
                return;
            }
            call.resolve();
        } catch (RuntimeException error) {
            call.reject("Unable to stop the native " + mode + " stream cleanly: " + error.getMessage(), error);
        }
    }

    @PluginMethod
    public void getActiveStreams(PluginCall call) {
        String rawDeviceId = call.getString("deviceId");
        String deviceId = rawDeviceId == null
                ? ""
                : rawDeviceId.trim().toUpperCase(Locale.ROOT);
        JSObject result = new JSObject();
        result.put("camera", CameraForegroundService.isStreamingFor("camera", deviceId));
        result.put("audio", CameraForegroundService.isStreamingFor("audio", deviceId));
        result.put("screen", MediaProjectionForegroundService.isCaptureActiveFor(deviceId));
        call.resolve(result);
    }

    @PluginMethod
    public void startHeartbeatService(PluginCall call) {
        String pairingCode = call.getString("pairingCode");
        String deviceId = call.getString("deviceId");
        String uid = call.getString("uid");
        String idToken = call.getString("idToken");
        String refreshToken = call.getString("refreshToken");
        String apiKey = call.getString("apiKey");
        String databaseURL = call.getString("databaseURL");
        if (deviceId == null || !deviceId.trim().matches("[A-Za-z0-9_-]{4,128}") ||
                !isValidFirebaseUid(uid) ||
                idToken == null || idToken.trim().isEmpty() ||
                refreshToken == null || refreshToken.trim().isEmpty() ||
                apiKey == null || apiKey.trim().isEmpty() ||
                databaseURL == null || databaseURL.trim().isEmpty()) {
            call.reject("A stable device ID and authenticated heartbeat configuration are required.");
            return;
        }

        Intent serviceIntent = new Intent(getContext(), HeartbeatForegroundService.class);
        serviceIntent.setAction(HeartbeatForegroundService.ACTION_START);
        putStringExtra(call, serviceIntent, HeartbeatForegroundService.EXTRA_CODE, "pairingCode");
        serviceIntent.putExtra(HeartbeatForegroundService.EXTRA_DEVICE_ID, deviceId.trim());
        serviceIntent.putExtra(HeartbeatForegroundService.EXTRA_UID, uid.trim());
        String parentUid = call.getString("parentUid");
        serviceIntent.putExtra(
                HeartbeatForegroundService.EXTRA_PARENT_UID,
                parentUid == null ? "" : parentUid.trim()
        );
        serviceIntent.putExtra(HeartbeatForegroundService.EXTRA_TOKEN, idToken);
        serviceIntent.putExtra(HeartbeatForegroundService.EXTRA_REFRESH_TOKEN, refreshToken);
        serviceIntent.putExtra(HeartbeatForegroundService.EXTRA_API_KEY, apiKey);
        serviceIntent.putExtra(HeartbeatForegroundService.EXTRA_DATABASE_URL, databaseURL);
        putStringExtra(call, serviceIntent, HeartbeatForegroundService.EXTRA_ICE_SERVERS, "iceServers");
        try {
            HeartbeatForegroundService.setRecoveryEnabled(getContext(), true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(getContext(), serviceIntent);
            } else {
                getContext().startService(serviceIntent);
            }
            HeartbeatWorkScheduler.ensureScheduled(getContext());
            call.resolve();
        } catch (RuntimeException error) {
            HeartbeatForegroundService.setRecoveryEnabled(getContext(), false);
            call.reject("Unable to start the device heartbeat service: " + error.getMessage(), error);
        }
    }

    @PluginMethod
    public void stopHeartbeatService(PluginCall call) {
        stopAllChildServices();
        call.resolve();
    }

    @PluginMethod
    public void stopAllChildServices(PluginCall call) {
        stopAllChildServices();
        call.resolve();
    }

    private void stopAllChildServices() {
        Context context = getContext();
        HeartbeatForegroundService.setRecoveryEnabled(context, false);
        HeartbeatWorkScheduler.cancel(context);
        CameraForegroundService.clearSavedStreamConfigurations(context);
        requestStopService(context, CameraForegroundService.class, CameraForegroundService.ACTION_STOP);
        requestStopService(context, AudioForegroundService.class, CameraForegroundService.ACTION_STOP);
        requestStopService(
                context,
                MediaProjectionForegroundService.class,
                MediaProjectionForegroundService.ACTION_STOP
        );
        requestStopService(context, HeartbeatForegroundService.class, HeartbeatForegroundService.ACTION_STOP);
        Context storageContext = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
            ? context.createDeviceProtectedStorageContext()
            : context;
        storageContext.getSharedPreferences("hb", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("recoveryEnabled", false)
            .remove("t")
            .remove("rt")
            .remove("uid")
            .remove("iceServers")
            .commit();
    }

    private void requestStopService(Context context, Class<?> serviceClass, String action) {
        Intent serviceIntent = new Intent(context, serviceClass).setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, serviceIntent);
            } else {
                context.startService(serviceIntent);
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to deliver explicit stop to " + serviceClass.getSimpleName() + ".", error);
            context.stopService(new Intent(context, serviceClass));
        }
    }

    private static boolean isValidFirebaseUid(String uid) {
        return uid != null && uid.trim().matches("[A-Za-z0-9_-]{1,128}");
    }

    @PluginMethod
    public void switchCamera(PluginCall call) {
        String cameraFacing = call.getString("cameraFacing");
        if (!"front".equals(cameraFacing) && !"back".equals(cameraFacing)) {
            call.reject("A valid camera facing is required.");
            return;
        }
        String deviceId = call.getString("deviceId");
        String normalizedDeviceId = deviceId == null
                ? ""
                : deviceId.trim().toUpperCase(Locale.ROOT);
        if (!normalizedDeviceId.matches("[A-Z0-9_-]{4,128}")) {
            call.reject("A valid device ID is required to switch the camera.");
            return;
        }
        if (!CameraForegroundService.isStreamingFor("camera", normalizedDeviceId)) {
            call.reject("The camera stream is not active for this device.");
            return;
        }
        try {
            Map<String, Object> args = new HashMap<>();
            args.put("deviceId", normalizedDeviceId);
            args.put("cameraFacing", cameraFacing);
            args.put("commandId", call.getString("commandId"));
            if (!NativeStreamBridge.switchCamera(getContext(), args)) {
                call.reject("Unable to request a native camera switch.");
                return;
            }
            call.resolve();
        } catch (RuntimeException error) {
            call.reject("Unable to request a native camera switch: " + error.getMessage(), error);
        }
    }

    @PluginMethod
    public void startCapture(PluginCall call) {
        String deviceId = call.getString("deviceId");
        String normalizedDeviceId = deviceId == null
                ? ""
                : deviceId.trim().toUpperCase(Locale.ROOT);
        if (!normalizedDeviceId.matches("[A-Z0-9_-]{4,128}") ||
                !isValidFirebaseUid(call.getString("uid")) ||
                !hasText(call.getString("apiKey")) ||
                !hasText(call.getString("databaseURL")) ||
                !hasText(call.getString("refreshToken")) ||
                !hasText(call.getString("iceServers"))) {
            call.reject("Authenticated screen-stream configuration is missing.");
            return;
        }
        if (projectionStartPending) {
            call.reject("A screen capture request is already in progress.");
            return;
        }
        if (MediaProjectionForegroundService.isCaptureActive()) {
            if (!MediaProjectionForegroundService.isCaptureActiveFor(normalizedDeviceId)) {
                call.reject("A screen capture is already active for another device.");
                return;
            }
            JSObject started = new JSObject();
            started.put("started", true);
            started.put("status", "started");
            call.resolve(started);
            return;
        }
        MediaProjectionManager manager =
            (MediaProjectionManager) getContext().getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager == null) {
            call.reject("Android screen capture is unavailable on this device.");
            return;
        }
        projectionStartPending = true;
        try {
            startActivityForResult(call, manager.createScreenCaptureIntent(), "handleProjectionConsent");
        } catch (RuntimeException error) {
            projectionStartPending = false;
            call.reject("Unable to request Android screen capture consent: " + error.getMessage(), error);
        }
    }

    @ActivityCallback
    private void handleProjectionConsent(PluginCall call, ActivityResult result) {
        if (call == null) {
            projectionStartPending = false;
            return;
        }
        if (result == null ||
                result.getResultCode() != android.app.Activity.RESULT_OK ||
                result.getData() == null) {
            projectionStartPending = false;
            JSObject denied = new JSObject();
            denied.put("started", false);
            denied.put("status", "denied");
            call.resolve(denied);
            notifyStatus("denied", null);
            return;
        }

        Intent serviceIntent = new Intent(getContext(), MediaProjectionForegroundService.class);
        serviceIntent.setAction(MediaProjectionForegroundService.ACTION_START);
        serviceIntent.putExtra(MediaProjectionForegroundService.EXTRA_RESULT_CODE, result.getResultCode());
        serviceIntent.putExtra(MediaProjectionForegroundService.EXTRA_RESULT_DATA, result.getData());
        serviceIntent.putExtra(CameraForegroundService.EXTRA_DEVICE_ID,
                call.getString("deviceId").trim().toUpperCase(Locale.ROOT));
        putStringExtra(call, serviceIntent, CameraForegroundService.EXTRA_UID, "uid");
        putStringExtra(call, serviceIntent, CameraForegroundService.EXTRA_PARENT_UID, "parentUid");
        putStringExtra(call, serviceIntent, CameraForegroundService.EXTRA_API_KEY, "apiKey");
        putStringExtra(call, serviceIntent, CameraForegroundService.EXTRA_DATABASE_URL, "databaseURL");
        putStringExtra(call, serviceIntent, CameraForegroundService.EXTRA_REFRESH_TOKEN, "refreshToken");
        putStringExtra(call, serviceIntent, CameraForegroundService.EXTRA_ICE_SERVERS, "iceServers");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(getContext(), serviceIntent);
            } else {
                getContext().startService(serviceIntent);
            }
            JSObject started = new JSObject();
            started.put("started", true);
            started.put("status", "starting");
            call.resolve(started);
        } catch (RuntimeException error) {
            projectionStartPending = false;
            call.reject("Unable to start screen sharing: " + error.getMessage(), error);
        }
    }

    @PluginMethod
    public void stopCapture(PluginCall call) {
        Intent serviceIntent = new Intent(getContext(), MediaProjectionForegroundService.class);
        serviceIntent.setAction(MediaProjectionForegroundService.ACTION_STOP);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(getContext(), serviceIntent);
            } else {
                getContext().startService(serviceIntent);
            }
            call.resolve();
        } catch (RuntimeException error) {
            call.reject("Unable to stop screen capture cleanly: " + error.getMessage(), error);
        }
    }

    private void notifyStatus(String status, String message) {
        JSObject event = new JSObject();
        event.put("status", status);
        if (message != null) event.put("message", message);
        notifyListeners("status", event);
    }

    private void putStringExtra(PluginCall call, Intent intent, String extra, String key) {
        String value = call.getString(key);
        if (value != null) intent.putExtra(extra, value);
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    @Override
    protected void handleOnDestroy() {
        projectionStartPending = false;
        if (screenCaptureReceiver != null) {
            getContext().unregisterReceiver(screenCaptureReceiver);
            screenCaptureReceiver = null;
        }
    }
}
