package com.nutomic.syncthingandroid.smsbackup;

/**
 * Constants for the SMS/MMS backup feature.
 *
 * The feature periodically exports the device's SMS and MMS messages to a single
 * zip file stored at {@link #getBackupFolder} so that another app (the "backup app")
 * can pick the file up and sync/upload it elsewhere. The zip is rotated: once it is
 * older than {@link #MAX_BACKUP_AGE_MILLIS}, it is deleted and rebuilt from scratch.
 */
public final class SmsBackupConstants {

    private SmsBackupConstants() { }

    /** Hidden folder created on internal (shared) storage, e.g. /storage/emulated/0/.BGBackup */
    public static final String BACKUP_FOLDER_NAME = ".BGBackup";

    /** Name of the zip file written into {@link #BACKUP_FOLDER_NAME}. */
    public static final String BACKUP_FILE_NAME = "sms_mms_backup.zip";

    /** Name of the XML entry stored inside the zip. */
    public static final String XML_ENTRY_NAME = "sms_mms_backup.xml";

    /** A zip older than this is deleted and rebuilt on the next check. */
    public static final long MAX_BACKUP_AGE_MILLIS = 2L * 24 * 60 * 60 * 1000; // 2 days

    /** How often the JobScheduler wakes up to check whether the zip needs rotating. */
    public static final long JOB_CHECK_INTERVAL_MILLIS = 6L * 60 * 60 * 1000; // 6 hours

    /** JobScheduler job id. Must not collide with other jobs scheduled by this app (SyncTriggerJobService uses 0). */
    public static final int JOB_ID = 1001;
}
