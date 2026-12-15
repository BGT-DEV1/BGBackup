package com.nutomic.syncthingandroid.smsbackup;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.os.AsyncTask;
import android.util.Log;

/**
 * Runs on a schedule (see {@link SmsBackupScheduler}) and asks
 * {@link SmsMmsBackupExporter} to rotate the SMS/MMS backup zip if it has become
 * stale. The actual file/DB work happens off the main thread since JobService
 * callbacks run on the main thread by default.
 */
public class SmsBackupJobService extends JobService {

    private static final String TAG = "SmsBackupJobService";

    private BackupTask mRunningTask;

    @Override
    public boolean onStartJob(JobParameters params) {
        Context context = getApplicationContext();

        BackupAlerts.check(context);
        if (SmsMmsBackupExporter.isStalled()) {
            SmsMmsBackupExporter.notifyProgress(context,"Backup stalled; waiting for recovery",0,true);
            return false;
        }
        if (!AppPrefsSmsBackup.isEnabled(context)) {
            // Feature got disabled since this job was scheduled; nothing to do.
            return false;
        }

        mRunningTask = new BackupTask(context, params);
        mRunningTask.execute();
        return true; // work continues in the background
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        if (mRunningTask != null) {
            mRunningTask.cancel(true);
        }
        return true; // reschedule if the system stopped us early
    }

    private class BackupTask extends AsyncTask<Void, Void, SmsMmsBackupExporter.Result> {

        private final Context mContext;
        private final JobParameters mParams;

        BackupTask(Context context, JobParameters params) {
            mContext = context;
            mParams = params;
        }

        @Override
        protected SmsMmsBackupExporter.Result doInBackground(Void... voids) {
            return SmsMmsBackupExporter.rotateIfNeeded(mContext);
        }

        @Override
        protected void onPostExecute(SmsMmsBackupExporter.Result result) {
            AppPrefsSmsBackup.saveResult(mContext, result);
            if (!result.success) {
                Log.w(TAG, "SMS/MMS backup job failed: " + result.message);
            }
            jobFinished(mParams, false);
        }

        @Override
        protected void onCancelled() {
            jobFinished(mParams, true);
        }
    }
}
