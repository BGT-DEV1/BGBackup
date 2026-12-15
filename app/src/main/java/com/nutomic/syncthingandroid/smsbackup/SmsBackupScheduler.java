package com.nutomic.syncthingandroid.smsbackup;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import android.util.Log;

/**
 * Schedules/cancels the periodic {@link SmsBackupJobService} that keeps the
 * SMS/MMS backup zip rotated, following the same JobScheduler pattern used by
 * {@link com.nutomic.syncthingandroid.util.JobUtils}.
 */
public final class SmsBackupScheduler {

    private static final String TAG = "SmsBackupScheduler";

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicBoolean QUEUED = new java.util.concurrent.atomic.AtomicBoolean();
    private SmsBackupScheduler() { }

    /** (Re)schedules the periodic rotation check. Safe to call repeatedly. */
    public static void schedule(Context context) {
        ComponentName serviceComponent = new ComponentName(context, SmsBackupJobService.class);
        JobInfo.Builder builder = new JobInfo.Builder(SmsBackupConstants.JOB_ID, serviceComponent)
                .setPeriodic(SmsBackupConstants.JOB_CHECK_INTERVAL_MILLIS)
                .setPersisted(true);
        if (android.os.Build.VERSION.SDK_INT >= 26) builder.setRequiresBatteryNotLow(true);

        JobScheduler jobScheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (jobScheduler == null) {
            Log.w(TAG, "schedule: JobScheduler unavailable");
            return;
        }
        jobScheduler.schedule(builder.build());
        Log.i(TAG, "schedule: SMS/MMS backup job scheduled every " +
                (SmsBackupConstants.JOB_CHECK_INTERVAL_MILLIS / 1000 / 60) + " minutes");
    }

    public static void cancel(Context context) {
        JobScheduler jobScheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (jobScheduler == null) {
            return;
        }
        jobScheduler.cancel(SmsBackupConstants.JOB_ID);
    }

    /** Schedules the job only if the feature is currently enabled. Call this on boot/app start. */
    public static void scheduleIfEnabled(Context context) {
        if (BackupAlerts.anyEnabled(context) || (AppPrefsSmsBackup.isEnabled(context) && SmsMmsBackupExporter.hasReadSmsPermission(context))) {
            schedule(context);
        }
    }

    /**
     * Forces a fresh export right away (e.g. right after the user enables the feature or
     * taps "Back up now"), off the calling thread, then (re)schedules the periodic check.
     */
    public static void runNowAndSchedule(Context context, Runnable onDone) {
        Context appContext = context.getApplicationContext();
        Log.i(TAG, "Manual SMS backup requested");
        if (!QUEUED.compareAndSet(false,true)) {
            if (onDone != null) new Handler(Looper.getMainLooper()).post(onDone);
            return;
        }
        WORKER.execute(() -> {
            SmsMmsBackupExporter.Result result;
            try {
                result = SmsMmsBackupExporter.export(appContext);
            } catch (RuntimeException e) {
                Log.e(TAG, "Manual backup failed", e);
                result = SmsMmsBackupExporter.Result.failure(e.toString());
            }
            final SmsMmsBackupExporter.Result completed = result;
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    AppPrefsSmsBackup.saveResult(appContext, completed);
                    scheduleIfEnabled(appContext);
                } catch (RuntimeException e) {
                    Log.e(TAG, "Backup completion failed", e);
                } finally {
                    QUEUED.set(false);
                    if (onDone != null) onDone.run();
                }
            });
        });
    }
}
