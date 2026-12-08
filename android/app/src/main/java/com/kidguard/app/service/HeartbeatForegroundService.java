package com.kidguard.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

public class HeartbeatForegroundService extends Service {
    public static final String ACTION_START = "com.kidguard.app.heartbeat.START";
    public static final String ACTION_STOP = "com.kidguard.app.heartbeat.STOP";
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DEVICE_ID = "deviceId";
    public static final String EXTRA_UID = "uid";
    public static final String EXTRA_PARENT_UID = "parentUid";
    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_REFRESH_TOKEN = "refreshToken";
    public static final String EXTRA_API_KEY = "apiKey";
    public static final String EXTRA_DATABASE_URL = "databaseURL";

    private static final String TAG = "KidGuardHeartbeat";
    private static final String CHANNEL_ID = "hb";
    private static final int NOTIFICATION_ID = 1042;
    private static final String RECOVERY_ENABLED_KEY = "recoveryEnabled";
    private static final long INTERVAL_MS = 15_000L;
    private static final String DB_URL =
            "https://kidguard-3b499-default-rtdb.asia-southeast1.firebasedatabase.app";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService io;
    private volatile boolean running;
    private volatile FirebaseRtdbRestClient database;
    private final AtomicBoolean heartbeatPending = new AtomicBoolean();
    private static volatile boolean serviceRunning;

    private final Runnable heartbeatLoop = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            String deviceId = getDeviceId(HeartbeatForegroundService.this);
            if (!isValidDeviceId(deviceId)) {
                stopServiceCleanly();
                return;
            }
            sendHeartbeatAsync(deviceId);
            handler.postDelayed(this, INTERVAL_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        io = Executors.newSingleThreadExecutor();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopServiceCleanly();
            return START_NOT_STICKY;
        }

        if (!isRecoveryEnabled(this)) {
            stopServiceCleanly();
            return START_NOT_STICKY;
        }
        startForegroundSafe(notification());
        if (intent != null) {
            String code = intent.getStringExtra(EXTRA_CODE);
            String deviceId = intent.getStringExtra(EXTRA_DEVICE_ID);
            String uid = intent.getStringExtra(EXTRA_UID);
            String parentUid = intent.getStringExtra(EXTRA_PARENT_UID);
            String token = intent.getStringExtra(EXTRA_TOKEN);
            String refreshToken = intent.getStringExtra(EXTRA_REFRESH_TOKEN);
            String apiKey = intent.getStringExtra(EXTRA_API_KEY);
            String databaseURL = intent.getStringExtra(EXTRA_DATABASE_URL);

            if (code != null && !code.trim().isEmpty()) {
                saveCode(this, code.trim());
            }
            if (deviceId != null && !deviceId.trim().isEmpty()) {
                saveDeviceId(this, deviceId.trim());
            }
            if (uid != null && !uid.trim().isEmpty()) {
                saveUid(this, uid.trim());
            }
            if (parentUid != null) {
                saveParentUid(this, parentUid);
            }
            if (token != null && !token.trim().isEmpty()) {
                saveToken(this, token.trim());
            }
            if (refreshToken != null && !refreshToken.trim().isEmpty()) {
                saveRefreshToken(this, refreshToken.trim());
            }
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                saveApiKey(this, apiKey.trim());
            }
            if (databaseURL != null && !databaseURL.trim().isEmpty()) {
                saveDatabaseURL(this, databaseURL.trim());
            }
        }

        if (!isValidDeviceId(getDeviceId(this)) || !isValidUid(getUid(this)) ||
                !isEmailPasswordToken(getToken(this), getUid(this)) ||
                getRefreshToken(this).isEmpty()) {
            stopServiceCleanly();
            return START_NOT_STICKY;
        }
        try {
            database = new FirebaseRtdbRestClient(
                    getApiKey(this),
                    getDatabaseURL(this),
                    getRefreshToken(this),
                    getUid(this)
            );
        } catch (IllegalArgumentException error) {
            Log.e(TAG, "Invalid Firebase heartbeat configuration.", error);
            stopServiceCleanly();
            return START_NOT_STICKY;
        }
        if (io == null || io.isShutdown()) {
            io = Executors.newSingleThreadExecutor();
        }
        running = true;
        serviceRunning = true;
        handler.removeCallbacks(heartbeatLoop);
        handler.post(heartbeatLoop);
        return START_STICKY;
    }

    private void startForegroundSafe(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void stopServiceCleanly() {
        running = false;
        serviceRunning = false;
        handler.removeCallbacks(heartbeatLoop);
        database = null;
        boolean sessionCleared = preferences(this).edit()
                .putBoolean(RECOVERY_ENABLED_KEY, false)
                .remove("t")
                .remove("rt")
                .remove("uid")
                .commit();
        if (!sessionCleared) {
            Log.e(TAG, "Unable to durably clear heartbeat recovery credentials.");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private void sendHeartbeatAsync(String deviceId) {
        if (io == null || io.isShutdown()) {
            io = Executors.newSingleThreadExecutor();
        }
        FirebaseRtdbRestClient client = database;
        if (client == null) {
            Log.w(TAG, "Skipping heartbeat because the Firebase client is not initialized.");
            return;
        }
        if (!heartbeatPending.compareAndSet(false, true)) return;
        try {
            io.execute(() -> {
                try {
                    if (!running) return;
                    JSONObject heartbeat = heartbeatPayload(System.currentTimeMillis());
                    client.patch("devices/" + deviceId, heartbeat);
                    if (!running) return;
                    String parentUid = getParentUid(this);
                    if (!parentUid.isEmpty()) {
                        client.patch(
                                "parents/" + parentUid + "/children/" + deviceId,
                                heartbeat
                        );
                    }
                } catch (IOException | JSONException error) {
                    Log.w(TAG, "Unable to send the device heartbeat.", error);
                } finally {
                    String rotatedRefreshToken = client.getRefreshToken();
                    if (running && !rotatedRefreshToken.isEmpty()) {
                        saveRefreshToken(this, rotatedRefreshToken);
                    }
                    heartbeatPending.set(false);
                }
            });
        } catch (RejectedExecutionException error) {
            heartbeatPending.set(false);
            if (running) Log.w(TAG, "Heartbeat request could not be queued.", error);
        }
    }

    private static JSONObject heartbeatPayload(long now) throws JSONException {
        JSONObject presence = new JSONObject()
                .put("online", true)
                .put("heartbeatAt", now)
                .put("lastSeen", now);
        return new JSONObject()
                .put("online", true)
                .put("isOnline", true)
                .put("lastHeartbeat", now)
                .put("lastSeen", now)
                .put("ts", now)
                .put("presence", presence);
    }

    private static SharedPreferences preferences(Context context) {
        Context storageContext = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                ? context.createDeviceProtectedStorageContext()
                : context;
        return storageContext.getSharedPreferences("hb", Context.MODE_PRIVATE);
    }

    public static void saveCode(Context context, String code) {
        if (context == null || code == null) return;
        preferences(context).edit().putString("c", code.trim()).apply();
    }

    public static String getCode(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("c", "");
        return value != null ? value.trim() : "";
    }

    public static void saveDeviceId(Context context, String deviceId) {
        if (context == null || deviceId == null) return;
        preferences(context).edit().putString("deviceId", deviceId.trim().toUpperCase()).apply();
    }

    public static String getDeviceId(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("deviceId", "");
        return value != null ? value.trim().toUpperCase() : "";
    }

    public static boolean isRunning() {
        return serviceRunning;
    }

    public static void setRecoveryEnabled(Context context, boolean enabled) {
        if (context == null) return;
        preferences(context).edit().putBoolean(RECOVERY_ENABLED_KEY, enabled).commit();
    }

    public static boolean isRecoveryEnabled(Context context) {
        return context != null &&
                preferences(context).getBoolean(RECOVERY_ENABLED_KEY, true);
    }

    public static boolean hasValidRecoverySession(Context context) {
        return context != null &&
                isValidDeviceId(getDeviceId(context)) &&
                isValidUid(getUid(context)) &&
                isEmailPasswordToken(getToken(context), getUid(context)) &&
                !getRefreshToken(context).isEmpty();
    }

    public static void saveUid(Context context, String uid) {
        if (context == null || uid == null) return;
        preferences(context).edit().putString("uid", uid.trim()).apply();
    }

    public static String getUid(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("uid", "");
        return value != null ? value.trim() : "";
    }

    public static void saveParentUid(Context context, String parentUid) {
        if (context == null || parentUid == null) return;
        preferences(context).edit().putString("parentUid", parentUid.trim()).apply();
    }

    public static String getParentUid(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("parentUid", "");
        return value != null ? value.trim() : "";
    }

    public static void saveToken(Context context, String token) {
        if (context == null || token == null) return;
        preferences(context).edit().putString("t", token.trim()).apply();
    }

    public static String getToken(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("t", "");
        return value != null ? value.trim() : "";
    }

    public static void saveRefreshToken(Context context, String refreshToken) {
        if (context == null || refreshToken == null) return;
        preferences(context).edit().putString("rt", refreshToken.trim()).apply();
    }

    public static String getRefreshToken(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("rt", "");
        return value != null ? value.trim() : "";
    }

    public static void saveApiKey(Context context, String apiKey) {
        if (context == null || apiKey == null) return;
        preferences(context).edit().putString("ak", apiKey.trim()).apply();
    }

    public static String getApiKey(Context context) {
        if (context == null) return "";
        String value = preferences(context).getString("ak", "");
        return value != null ? value.trim() : "";
    }

    public static void saveDatabaseURL(Context context, String databaseURL) {
        if (context == null || databaseURL == null) return;
        preferences(context).edit().putString("dbUrl", databaseURL.trim()).apply();
    }

    public static String getDatabaseURL(Context context) {
        if (context == null) return DB_URL;
        String value = preferences(context).getString("dbUrl", DB_URL);
        if (value == null || value.trim().isEmpty()) return DB_URL;

        String databaseURL = value.trim();
        if (!isValidDatabaseURL(databaseURL)) {
            Log.w(TAG, "Invalid Firebase database URL; using the default database URL.");
            return DB_URL;
        }
        return databaseURL.replaceAll("/+$", "");
    }

    private static boolean isValidDatabaseURL(String databaseURL) {
        try {
            URL url = new URL(databaseURL);
            String protocol = url.getProtocol();
            return ("https".equalsIgnoreCase(protocol) || "http".equalsIgnoreCase(protocol))
                    && !url.getHost().isEmpty();
        } catch (IOException error) {
            return false;
        }
    }

    private static boolean isValidDeviceId(String deviceId) {
        return deviceId != null && deviceId.matches("[A-Z0-9_-]{4,128}");
    }

    private static boolean isValidUid(String uid) {
        return uid != null && uid.matches("[A-Za-z0-9_-]{1,128}");
    }

    private static boolean isEmailPasswordToken(String token, String uid) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3 || !isValidUid(uid)) return false;
            byte[] payload = Base64.decode(
                    parts[1],
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING
            );
            JSONObject claims = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            JSONObject firebase = claims.optJSONObject("firebase");
            return uid.equals(claims.optString("sub")) &&
                    !claims.optString("email").isEmpty() &&
                    firebase != null &&
                    "password".equals(firebase.optString("sign_in_provider"));
        } catch (Exception error) {
            return false;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "KidGuard Sync",
                    NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager manager =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    private Notification notification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("KidGuard Active")
                .setContentText("Online sync running")
                .setOngoing(true)
                .build();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (isRecoveryEnabled(this) && hasValidRecoverySession(this)) {
            Log.i(TAG, "Task removed; ensuring heartbeat recovery is scheduled.");
            HeartbeatWorkScheduler.ensureScheduled(this);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onTimeout(int startId, int foregroundServiceType) {
        super.onTimeout(startId, foregroundServiceType);
        if ((foregroundServiceType & ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) == 0) return;
        Log.w(TAG, "Android ended the dataSync foreground service time allowance.");
        running = false;
        serviceRunning = false;
        handler.removeCallbacks(heartbeatLoop);
        database = null;
        if (isRecoveryEnabled(this) && hasValidRecoverySession(this)) {
            HeartbeatWorkScheduler.ensureScheduled(this);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf(startId);
    }

    @Override
    public void onDestroy() {
        running = false;
        serviceRunning = false;
        handler.removeCallbacks(heartbeatLoop);
        database = null;
        if (io != null) {
            io.shutdownNow();
            io = null;
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
