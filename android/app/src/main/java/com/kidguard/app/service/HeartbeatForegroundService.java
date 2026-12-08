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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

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
    private static final long INTERVAL_MS = 20_000L;
    private static final long TOKEN_LIFETIME_MS = 50 * 60_000L;
    private static final String DB_URL =
            "https://kidguard-3b499-default-rtdb.asia-southeast1.firebasedatabase.app";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService io;
    private volatile boolean running;
    private volatile String cachedToken = "";
    private volatile long tokenExpiresAt;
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
                cachedToken = token.trim();
                tokenExpiresAt = System.currentTimeMillis() + TOKEN_LIFETIME_MS;
                saveToken(this, cachedToken);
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
        cachedToken = "";
        tokenExpiresAt = 0;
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

    private String resolveToken(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        if (!forceRefresh && !cachedToken.isEmpty() && now < tokenExpiresAt) {
            return cachedToken;
        }

        String stored = getToken(this);
        if (!forceRefresh && !stored.isEmpty() && now < tokenExpiresAt) {
            cachedToken = stored;
            return stored;
        }

        String refreshToken = getRefreshToken(this);
        String apiKey = getApiKey(this);
        if (!refreshToken.isEmpty() && !apiKey.isEmpty()) {
            try {
                JSONObject refreshed = refreshIdToken(apiKey, refreshToken);
                String freshToken = refreshed.optString("id_token", "");
                if (isEmailPasswordToken(freshToken, getUid(this))) {
                    cachedToken = freshToken;
                    tokenExpiresAt = System.currentTimeMillis() + TOKEN_LIFETIME_MS;
                    saveToken(this, freshToken);
                    String rotatedRefreshToken = refreshed.optString("refresh_token", "");
                    if (!rotatedRefreshToken.isEmpty()) {
                        saveRefreshToken(this, rotatedRefreshToken);
                    }
                    return freshToken;
                }
                Log.w(TAG, "Firebase token refresh did not return a valid Email & Password session.");
            } catch (IOException | JSONException error) {
                Log.w(TAG, "Unable to refresh the Firebase ID token.", error);
            }
        }

        if (!stored.isEmpty()) {
            cachedToken = stored;
            return stored;
        }
        return "";
    }

    private JSONObject refreshIdToken(String apiKey, String refreshToken)
            throws IOException, JSONException {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(
                    "https://securetoken.googleapis.com/v1/token?key=" +
                            URLEncoder.encode(apiKey, StandardCharsets.UTF_8.name())
            );
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setDoOutput(true);
            connection.setRequestProperty(
                    "Content-Type",
                    "application/x-www-form-urlencoded"
            );

            String formBody = "grant_type=refresh_token&refresh_token=" +
                    URLEncoder.encode(refreshToken, StandardCharsets.UTF_8.name());
            try (OutputStream output = connection.getOutputStream()) {
                output.write(formBody.getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("Firebase token refresh failed with HTTP " + status + ".");
            }
            JSONObject tokens = new JSONObject(readAll(connection.getInputStream()));
            if (!getUid(this).equals(tokens.optString("user_id")) ||
                    !isEmailPasswordToken(tokens.optString("id_token"), getUid(this))) {
                throw new IOException("Firebase refresh token does not belong to this Email & Password user.");
            }
            return tokens;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void sendHeartbeatAsync(String deviceId) {
        if (io == null || io.isShutdown()) {
            io = Executors.newSingleThreadExecutor();
        }
        try {
            io.execute(() -> {
                if (!running) return;
                String token = resolveToken(false);
                if (!running) return;
                if (!isEmailPasswordToken(token, getUid(this))) {
                    Log.w(TAG, "Skipping heartbeat without a valid Email & Password Firebase session.");
                    return;
                }
                int status = patchHeartbeat(deviceId, token);
                if (status == 401 || status == 403) {
                    if (!running) return;
                    token = resolveToken(true);
                    if (!running) return;
                    status = patchHeartbeat(deviceId, token);
                }
                if (status < 200 || status >= 300) {
                    Log.w(TAG, "Heartbeat request failed with HTTP status " + status + ".");
                    return;
                }
                if (!running) return;
                String parentUid = getParentUid(this);
                if (!parentUid.isEmpty()) {
                    int parentStatus = patchParentPresence(parentUid, deviceId, token);
                    if (parentStatus < 200 || parentStatus >= 300) {
                        Log.w(TAG, "Parent device presence request failed with HTTP status " + parentStatus + ".");
                    }
                }
            });
        } catch (RejectedExecutionException error) {
            if (running) Log.w(TAG, "Heartbeat request could not be queued.", error);
        }
    }

    private int patchHeartbeat(String deviceId, String token) {
        long now = System.currentTimeMillis();
        String body = "{\"online\":true,\"isOnline\":true,\"lastHeartbeat\":" + now +
                ",\"ts\":" + now +
                ",\"presence\":{\"online\":true,\"heartbeatAt\":" + now + ",\"lastSeen\":" + now + "}}";
        return patchJson("devices/" + deviceId, token, body);
    }

    private int patchParentPresence(String parentUid, String deviceId, String token) {
        long now = System.currentTimeMillis();
        String body = "{\"online\":true,\"isOnline\":true,\"lastHeartbeat\":" + now +
                ",\"lastSeen\":" + now + ",\"ts\":" + now +
                ",\"presence\":{\"online\":true,\"heartbeatAt\":" + now + ",\"lastSeen\":" + now + "}}";
        return patchJson(
                "parents/" + parentUid + "/children/" + deviceId,
                token,
                body
        );
    }

    private int patchJson(String path, String token, String body) {
        HttpURLConnection connection = null;
        try {
            String query = token.isEmpty()
                    ? ""
                    : "?auth=" + URLEncoder.encode(token, StandardCharsets.UTF_8.name());
            String databaseURL = getDatabaseURL(this);
            URL url = new URL(
                    databaseURL.replaceAll("/+$", "") + "/" + path + ".json" + query
            );
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setDoOutput(true);
            connection.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.getBytes(StandardCharsets.UTF_8));
            }
            return connection.getResponseCode();
        } catch (IOException error) {
            Log.w(TAG, "Unable to send the device heartbeat.", error);
            return -1;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String readAll(InputStream input) throws IOException {
        if (input == null) return "";
        StringBuilder result = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                result.append(line);
            }
        }
        return result.toString();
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
