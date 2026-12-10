package com.kidguard.app.service;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import org.json.JSONObject;

public final class CrashReporter {
    private static final String TAG = "KidGuardCrashReporter";

    private CrashReporter() {}

    public static void install(Context context) {
        Context appContext = context.getApplicationContext();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                if (!HeartbeatForegroundService.hasValidRecoverySession(appContext)) {
                    Log.w(TAG, "Skipping crash upload because no authenticated session is available.");
                } else {
                    String uid = HeartbeatForegroundService.getUid(appContext);
                    FirebaseRtdbRestClient database = new FirebaseRtdbRestClient(
                            HeartbeatForegroundService.getApiKey(appContext),
                            HeartbeatForegroundService.getDatabaseURL(appContext),
                            HeartbeatForegroundService.getRefreshToken(appContext),
                            uid,
                            1,
                            4_000,
                            4_000
                    );
                    try {
                        JSONObject crashLog = new JSONObject()
                                .put("message", truncate(throwable.toString(), 2_000))
                                .put("stack", truncate(Log.getStackTraceString(throwable), 20_000))
                                .put("time", System.currentTimeMillis());
                        database.post("crash_logs/" + uid, crashLog);
                    } finally {
                        String refreshedToken = database.getRefreshToken();
                        if (!refreshedToken.isEmpty()) {
                            HeartbeatForegroundService.saveRefreshToken(appContext, refreshedToken);
                        }
                        database.clearCredentials();
                    }
                }
            } catch (Exception error) {
                Log.e(TAG, "Unable to upload the crash report.", error);
            } finally {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        });
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
