package com.kidguard.app.service;

import android.content.Context;
import android.util.Log;

import androidx.work.BackoffPolicy;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;

public final class HeartbeatWorkScheduler {
    private static final String TAG = "HeartbeatWorkScheduler";
    private static final String RECOVERY_WORK = "kidguard-heartbeat-recovery";
    private static final String PERIODIC_WORK = "kidguard-heartbeat-periodic";

    private HeartbeatWorkScheduler() {}

    public static void ensureScheduled(Context context) {
        if (context == null) return;
        try {
            WorkManager workManager = WorkManager.getInstance(context.getApplicationContext());
            PeriodicWorkRequest periodic = new PeriodicWorkRequest.Builder(
                    HeartbeatRecoveryWorker.class,
                    15,
                    TimeUnit.MINUTES
            ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build();
            workManager.enqueueUniquePeriodicWork(
                    PERIODIC_WORK,
                    ExistingPeriodicWorkPolicy.KEEP,
                    periodic
            );

            OneTimeWorkRequest recovery = new OneTimeWorkRequest.Builder(
                    HeartbeatRecoveryWorker.class
            ).setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build();
            workManager.enqueueUniqueWork(RECOVERY_WORK, ExistingWorkPolicy.REPLACE, recovery);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to schedule child-service recovery work.", error);
        }
    }

    public static void cancel(Context context) {
        if (context == null) return;
        try {
            WorkManager workManager = WorkManager.getInstance(context.getApplicationContext());
            workManager.cancelUniqueWork(RECOVERY_WORK);
            workManager.cancelUniqueWork(PERIODIC_WORK);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to cancel child-service recovery work.", error);
        }
    }
}
