package com.kidguard.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.kidguard.app.receiver.BootCompletedReceiver;
import com.kidguard.app.R;

import java.util.concurrent.ExecutionException;

public class HeartbeatRecoveryWorker extends Worker {
    private static final String TAG = "HeartbeatRecoveryWorker";
    private static final String CHANNEL_ID = "hb_recovery";
    private static final int NOTIFICATION_ID = 1043;

    public HeartbeatRecoveryWorker(Context context, WorkerParameters parameters) {
        super(context, parameters);
    }

    @Override
    public Result doWork() {
        Context context = getApplicationContext();
        if (isStopped() || !HeartbeatForegroundService.isRecoveryEnabled(context)) {
            return Result.success();
        }
        if (!HeartbeatForegroundService.hasValidRecoverySession(context)) {
            return Result.success();
        }

        try {
            setForegroundAsync(foregroundInfo()).get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Result.retry();
        } catch (ExecutionException | RuntimeException error) {
            Log.w(TAG, "Could not start the foreground recovery worker.", error);
            return Result.retry();
        }

        if (!HeartbeatForegroundService.isRunning()) {
            if (isStopped() ||
                    !BootCompletedReceiver.startHeartbeatService(context, "work-recovery")) {
                return Result.retry();
            }
        }

        if (!CameraForegroundService.restartSavedStream(context, "camera") ||
                !CameraForegroundService.restartSavedStream(context, "audio")) {
            return Result.retry();
        }
        return Result.success();
    }

    private ForegroundInfo foregroundInfo() {
        Context context = getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Background recovery",
                    NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager manager =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.createNotificationChannel(channel);
        }

        Notification notification = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("KidGuard protection active")
                .setContentText("Restoring the signed-in child connection")
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new ForegroundInfo(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            );
        }
        return new ForegroundInfo(NOTIFICATION_ID, notification);
    }
}
