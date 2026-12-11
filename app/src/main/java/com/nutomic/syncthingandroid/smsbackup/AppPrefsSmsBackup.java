package com.nutomic.syncthingandroid.smsbackup;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

import com.nutomic.syncthingandroid.service.Constants;

/**
 * Preference getters/setters for the SMS/MMS backup feature, mirroring the style
 * of {@link com.nutomic.syncthingandroid.service.AppPrefs}.
 */
public final class AppPrefsSmsBackup {

    private AppPrefsSmsBackup() { }

    public static boolean isEnabled(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(Constants.PREF_SMS_BACKUP_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putBoolean(Constants.PREF_SMS_BACKUP_ENABLED, enabled)
                .apply();
    }

    public static long getLastRunTime(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getLong(Constants.PREF_SMS_BACKUP_LAST_RUN_TIME, 0L);
    }

    public static boolean getLastRunSuccess(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(Constants.PREF_SMS_BACKUP_LAST_SUCCESS, false);
    }

    public static String getLastRunMessage(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getString(Constants.PREF_SMS_BACKUP_LAST_MESSAGE, null);
    }

    public static int getLastSmsCount(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getInt(Constants.PREF_SMS_BACKUP_LAST_SMS_COUNT, 0);
    }

    public static int getLastMmsCount(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getInt(Constants.PREF_SMS_BACKUP_LAST_MMS_COUNT, 0);
    }

    /** Persists the outcome of an export so the settings screen can show it. No-op for a skipped (not-yet-stale) check. */
    public static void saveResult(Context context, SmsMmsBackupExporter.Result result) {
        if (result.skipped) {
            return;
        }
        PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putLong(Constants.PREF_SMS_BACKUP_LAST_RUN_TIME, System.currentTimeMillis())
                .putBoolean(Constants.PREF_SMS_BACKUP_LAST_SUCCESS, result.success)
                .putString(Constants.PREF_SMS_BACKUP_LAST_MESSAGE, result.message)
                .putInt(Constants.PREF_SMS_BACKUP_LAST_SMS_COUNT, result.smsCount)
                .putInt(Constants.PREF_SMS_BACKUP_LAST_MMS_COUNT, result.mmsCount)
                .apply();
    }
}
