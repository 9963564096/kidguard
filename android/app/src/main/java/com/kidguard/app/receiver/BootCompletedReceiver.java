package com.kidguard.app.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.kidguard.app.service.HeartbeatForegroundService;
import com.kidguard.app.service.HeartbeatWorkScheduler;

public class BootCompletedReceiver extends BroadcastReceiver {
    private static final String TAG = "BootCompletedReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || intent.getAction() == null) return;
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()) ||
                "android.intent.action.QUICKBOOT_POWERON".equals(intent.getAction()) ||
                Intent.ACTION_REBOOT.equals(intent.getAction())) {
            if (HeartbeatForegroundService.isRecoveryEnabled(context) &&
                    HeartbeatForegroundService.hasValidRecoverySession(context)) {
                HeartbeatWorkScheduler.ensureScheduled(context);
            }
        }
        startHeartbeatService(context, intent.getAction());
    }

    public static boolean startHeartbeatService(Context context, String action) {
        if (context == null || action == null ||
                !HeartbeatForegroundService.isRecoveryEnabled(context)) return false;

        String deviceId = HeartbeatForegroundService.getDeviceId(context);
        String uid = HeartbeatForegroundService.getUid(context);
        if (!deviceId.matches("[A-Z0-9_-]{4,128}") ||
                !uid.matches("[A-Za-z0-9_-]{1,128}") ||
                HeartbeatForegroundService.getToken(context).isEmpty() ||
                HeartbeatForegroundService.getRefreshToken(context).isEmpty()) {
            Log.w(TAG, "Skipping service start on action=" + action +
                    ": invalid or missing deviceId.");
            return false;
        }

        Context appContext = context.getApplicationContext();
        Intent serviceIntent = new Intent(appContext, HeartbeatForegroundService.class)
                .setAction(HeartbeatForegroundService.ACTION_START)
                .putExtra(HeartbeatForegroundService.EXTRA_DEVICE_ID, deviceId)
                .putExtra(HeartbeatForegroundService.EXTRA_UID, uid)
                .putExtra(
                        HeartbeatForegroundService.EXTRA_PARENT_UID,
                        HeartbeatForegroundService.getParentUid(context)
                )
                .putExtra(
                        HeartbeatForegroundService.EXTRA_TOKEN,
                        HeartbeatForegroundService.getToken(context)
                )
                .putExtra(
                        HeartbeatForegroundService.EXTRA_REFRESH_TOKEN,
                        HeartbeatForegroundService.getRefreshToken(context)
                )
                .putExtra(
                        HeartbeatForegroundService.EXTRA_API_KEY,
                        HeartbeatForegroundService.getApiKey(context)
                )
                .putExtra(
                        HeartbeatForegroundService.EXTRA_DATABASE_URL,
                        HeartbeatForegroundService.getDatabaseURL(context)
                );
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(appContext, serviceIntent);
            } else {
                appContext.startService(serviceIntent);
            }
            Log.i(TAG, "HeartbeatForegroundService start requested on action=" + action +
                    " for deviceId=" + deviceId);
            return true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Failed to start HeartbeatForegroundService on action=" + action +
                    " (will retry on unlock/app launch).", error);
            return false;
        }
    }
}
