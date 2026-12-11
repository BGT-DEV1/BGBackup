package com.nutomic.syncthingandroid.smsbackup;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.Telephony;
import android.util.Log;
import android.util.Xml;

import androidx.core.content.ContextCompat;

import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.model.ZipParameters;
import net.lingala.zip4j.model.enums.CompressionLevel;
import net.lingala.zip4j.model.enums.CompressionMethod;

import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Exports SMS and MMS messages on the device to a single zip file that another app
 * (the "backup app") can pick up and sync elsewhere.
 *
 * The zip lives at /storage/emulated/0/.BGBackup/sms_mms_backup.zip (see
 * {@link SmsBackupConstants}) and contains one XML file listing every SMS and MMS
 * message currently on the device. The zip is rotated after two days, with atomic replacement of the old archive. Call {@link #rotateIfNeeded} from a periodic
 * job so this happens automatically; call {@link #export} directly to force a
 * rebuild regardless of age (e.g. right after the user enables the feature).
 *
 * Note: MMS attachments (images, audio, etc.) are not embedded in the export, only
 * their metadata and any plain-text parts. Reading full MMS binary parts reliably
 * requires the app to be the user's default SMS app, which this feature does not
 * require.
 */
public final class SmsMmsBackupExporter {

    private static final String TAG = "SmsMmsBackupExporter";

    private SmsMmsBackupExporter() { }

    static void notifyProgress(Context context, String message, int progress, boolean finished) {
        Log.i(TAG, message);
        try {
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(new NotificationChannel("sms_backup", "SMS/MMS backup", NotificationManager.IMPORTANCE_LOW));
            }
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, "sms_backup")
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("Boy Genius Backup: SMS/MMS")
                    .setContentText(message)
                    .setOnlyAlertOnce(true)
                    .setOngoing(!finished)
                    .setAutoCancel(finished);
            if (!finished) builder.setProgress(100, progress, progress == 0);
            manager.notify(8317, builder.build());
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to show backup notification", e);
        }
    }

    public static final class Result {
        public final boolean success;
        public final boolean skipped;
        public final int smsCount;
        public final int mmsCount;
        public final String message;

        private Result(boolean success, boolean skipped, int smsCount, int mmsCount, String message) {
            this.success = success;
            this.skipped = skipped;
            this.smsCount = smsCount;
            this.mmsCount = mmsCount;
            this.message = message;
        }

        static Result skipped() {
            return new Result(true, true, 0, 0, "Existing backup is still fresh, nothing to do");
        }

        static Result success(int smsCount, int mmsCount) {
            return new Result(true, false, smsCount, mmsCount, "Backed up " + smsCount + " SMS and " + mmsCount + " MMS messages");
        }

        static Result failure(String message) {
            return new Result(false, false, 0, 0, message);
        }
    }

    public static File getBackupFolder() {
        return new File(Environment.getExternalStorageDirectory(), SmsBackupConstants.BACKUP_FOLDER_NAME);
    }

    public static File getBackupZipFile() {
        return new File(getBackupFolder(), SmsBackupConstants.BACKUP_FILE_NAME);
    }

    public static boolean hasReadSmsPermission(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Rebuilds the backup zip only if it is missing or older than
     * {@link SmsBackupConstants#MAX_BACKUP_AGE_MILLIS}. Safe to call frequently.
     */
    public static synchronized Result rotateIfNeeded(Context context) {
        File zip = getBackupZipFile();
        if (zip.exists()) {
            long ageMillis = System.currentTimeMillis() - zip.lastModified();
            if (ageMillis >= 0 && ageMillis < SmsBackupConstants.MAX_BACKUP_AGE_MILLIS) {
                return Result.skipped();
            }
        }
        return export(context);
    }

    /**
     * Rebuilds the backup zip in a temporary file, preserving the old archive on failure.
     */
    public static synchronized Result export(Context context) {
        notifyProgress(context, "Preparing message backup", 0, false);
        Result result;
        try {
            result = exportInternal(context);
        } catch (RuntimeException e) {
            Log.e(TAG, "Backup failed", e);
            result = Result.failure(e.toString());
        }
        notifyProgress(context, result.success ? result.message : "Backup failed: " + result.message, 100, true);
        return result;
    }

    private static Result exportInternal(Context context) {
        if (!hasReadSmsPermission(context)) {
            return Result.failure("READ_SMS permission not granted");
        }

        File folder = getBackupFolder();
        if (!folder.exists() && !folder.mkdirs()) {
            return Result.failure("Could not create backup folder " + folder.getAbsolutePath());
        }

        File zip = getBackupZipFile();
        // Stage on the same filesystem for atomic replacement.
        File stageFolder = folder;
        File stagedZip = new File(stageFolder, ".syncthing.sms_mms_backup.zip.tmp");
        File tempXml = new File(context.getCacheDir(), SmsBackupConstants.XML_ENTRY_NAME);
        try {
            new File(folder, ".nomedia").createNewFile();
        } catch (IOException e) {
            Log.w(TAG, "Unable to create .nomedia", e);
        }

        int smsCount;
        int mmsCount;
        ContentResolver resolver = context.getContentResolver();
        try (FileOutputStream fos = new FileOutputStream(tempXml)) {
            XmlSerializer serializer = Xml.newSerializer();
            serializer.setOutput(fos, "UTF-8");
            serializer.startDocument("UTF-8", true);
            serializer.startTag(null, "messages");

            notifyProgress(context, "Reading SMS messages", 20, false);
            smsCount = writeSms(resolver, serializer);
            notifyProgress(context, "Reading MMS messages", 45, false);
            mmsCount = writeMms(context, resolver, serializer);

            serializer.endTag(null, "messages");
            serializer.endDocument();
            serializer.flush();
        } catch (IOException e) {
            Log.e(TAG, "export: failed to read messages or write XML", e);
            tempXml.delete();
            return Result.failure("Failed to read messages: " + e.getMessage());
        } catch (RuntimeException e) {
            Log.e(TAG, "export: message provider or XML error", e);
            tempXml.delete();
            return Result.failure("Message export failed: " + e.getMessage());
        }

        // Build a fresh archive first. Never delete the last good backup on failure.
        if (stagedZip.exists() && !stagedZip.delete()) {
            tempXml.delete();
            return Result.failure("Could not clear staged archive");
        }
        try {
            notifyProgress(context, "Compressing message archive", 75, false);
            ZipParameters parameters = new ZipParameters();
            parameters.setCompressionMethod(CompressionMethod.DEFLATE);
            parameters.setCompressionLevel(CompressionLevel.NORMAL);
            parameters.setFileNameInZip(SmsBackupConstants.XML_ENTRY_NAME);

            ZipFile zipFile = new ZipFile(stagedZip);
            zipFile.addFile(tempXml, parameters);
            if (!stagedZip.isFile() || stagedZip.length() == 0L) {
                throw new IOException("Empty staged archive");
            }
            notifyProgress(context, "Saving backup archive", 95, false);
            android.system.Os.rename(stagedZip.getAbsolutePath(), zip.getAbsolutePath());
        } catch (Exception e) {
            Log.e(TAG, "export: failed to replace backup zip", e);
            return Result.failure("Failed to create backup: " + e.getMessage());
        } finally {
            tempXml.delete();
            stagedZip.delete();
        }

        Log.i(TAG, "export: wrote " + smsCount + " SMS and " + mmsCount + " MMS to " + zip.getAbsolutePath());
        return Result.success(smsCount, mmsCount);
    }

    private static int writeSms(ContentResolver resolver, XmlSerializer serializer) throws IOException {
        int count = 0;
        Uri uri = Telephony.Sms.CONTENT_URI;
        try (Cursor cursor = resolver.query(uri, null, null, null, Telephony.Sms.DATE + " ASC")) {
            if (cursor == null) {
                return 0;
            }
            int idxAddress = cursor.getColumnIndex(Telephony.Sms.ADDRESS);
            int idxDate = cursor.getColumnIndex(Telephony.Sms.DATE);
            int idxDateSent = cursor.getColumnIndex(Telephony.Sms.DATE_SENT);
            int idxType = cursor.getColumnIndex(Telephony.Sms.TYPE);
            int idxBody = cursor.getColumnIndex(Telephony.Sms.BODY);
            int idxRead = cursor.getColumnIndex(Telephony.Sms.READ);
            int idxStatus = cursor.getColumnIndex(Telephony.Sms.STATUS);
            int idxProtocol = cursor.getColumnIndex(Telephony.Sms.PROTOCOL);
            int idxServiceCenter = cursor.getColumnIndex(Telephony.Sms.SERVICE_CENTER);
            int idxLocked = cursor.getColumnIndex(Telephony.Sms.LOCKED);
            int idxThreadId = cursor.getColumnIndex(Telephony.Sms.THREAD_ID);

            while (cursor.moveToNext()) {
                serializer.startTag(null, "sms");
                writeAttr(serializer, "address", getString(cursor, idxAddress));
                writeAttr(serializer, "date", getString(cursor, idxDate));
                writeAttr(serializer, "date_sent", getString(cursor, idxDateSent));
                writeAttr(serializer, "type", getString(cursor, idxType));
                writeAttr(serializer, "read", getString(cursor, idxRead));
                writeAttr(serializer, "status", getString(cursor, idxStatus));
                writeAttr(serializer, "protocol", getString(cursor, idxProtocol));
                writeAttr(serializer, "service_center", getString(cursor, idxServiceCenter));
                writeAttr(serializer, "locked", getString(cursor, idxLocked));
                writeAttr(serializer, "thread_id", getString(cursor, idxThreadId));
                writeAttr(serializer, "body", getString(cursor, idxBody));
                serializer.endTag(null, "sms");
                count++;
            }
        }
        return count;
    }

    private static int writeMms(Context context, ContentResolver resolver, XmlSerializer serializer) throws IOException {
        int count = 0;
        Uri uri = Telephony.Mms.CONTENT_URI;
        try (Cursor cursor = resolver.query(uri, new String[]{"_id", "thread_id", "date", "date_sent", "msg_box", "read", "sub"}, null, null, Telephony.Mms.DATE + " ASC")) {
            if (cursor == null) {
                return 0;
            }
            int total = cursor.getCount();
            notifyProgress(context, "Reading MMS: 0 / " + total, 45, false);
            int idxId = cursor.getColumnIndex(Telephony.Mms._ID);
            int idxThreadId = cursor.getColumnIndex(Telephony.Mms.THREAD_ID);
            int idxDate = cursor.getColumnIndex(Telephony.Mms.DATE);
            int idxDateSent = cursor.getColumnIndex(Telephony.Mms.DATE_SENT);
            int idxBox = cursor.getColumnIndex(Telephony.Mms.MESSAGE_BOX);
            int idxRead = cursor.getColumnIndex(Telephony.Mms.READ);
            int idxSubject = cursor.getColumnIndex(Telephony.Mms.SUBJECT);

            while (cursor.moveToNext()) {
                String id = getString(cursor, idxId);
                serializer.startTag(null, "mms");
                writeAttr(serializer, "id", id);
                writeAttr(serializer, "thread_id", getString(cursor, idxThreadId));
                writeAttr(serializer, "date", getString(cursor, idxDate));
                writeAttr(serializer, "date_sent", getString(cursor, idxDateSent));
                writeAttr(serializer, "msg_box", getString(cursor, idxBox));
                writeAttr(serializer, "read", getString(cursor, idxRead));
                writeAttr(serializer, "subject", getString(cursor, idxSubject));

                serializer.startTag(null, "addrs");
                writeMmsAddresses(resolver, serializer, id);
                serializer.endTag(null, "addrs");

                serializer.startTag(null, "parts");
                writeMmsParts(resolver, serializer, id);
                serializer.endTag(null, "parts");

                serializer.endTag(null, "mms");
                count++;
                if (count == 1 || count % 100 == 0 || count == total) {
                    notifyProgress(context, "Reading MMS: " + count + " / " + total, 45 + (int)(29L * count / Math.max(1, total)), false);
                }
            }
        }
        return count;
    }

    private static void writeMmsAddresses(ContentResolver resolver, XmlSerializer serializer, String mmsId) throws IOException {
        if (mmsId == null) {
            return;
        }
        Uri addrUri = Uri.parse("content://mms/" + mmsId + "/addr");
        try (Cursor cursor = resolver.query(addrUri, new String[]{"address", "type"}, null, null, null)) {
            if (cursor == null) {
                return;
            }
            int idxAddress = cursor.getColumnIndex("address");
            int idxType = cursor.getColumnIndex("type");
            while (cursor.moveToNext()) {
                serializer.startTag(null, "addr");
                writeAttr(serializer, "type", getString(cursor, idxType));
                writeAttr(serializer, "address", getString(cursor, idxAddress));
                serializer.endTag(null, "addr");
            }
        }
    }

    private static void writeMmsParts(ContentResolver resolver, XmlSerializer serializer, String mmsId) throws IOException {
        if (mmsId == null) {
            return;
        }
        Uri partUri = Uri.parse("content://mms/" + mmsId + "/part");
        try (Cursor cursor = resolver.query(partUri, new String[]{"ct", "name", "text"}, null, null, null)) {
            if (cursor == null) {
                return;
            }
            int idxContentType = cursor.getColumnIndex("ct");
            int idxName = cursor.getColumnIndex("name");
            int idxText = cursor.getColumnIndex("text");
            while (cursor.moveToNext()) {
                String contentType = getString(cursor, idxContentType);
                serializer.startTag(null, "part");
                writeAttr(serializer, "ct", contentType);
                writeAttr(serializer, "name", getString(cursor, idxName));
                // Only plain-text parts are embedded; binary attachments (images, audio, ...)
                // are intentionally left out to keep the export small and self-contained.
                if ("text/plain".equals(contentType)) {
                    writeAttr(serializer, "text", getString(cursor, idxText));
                }
                serializer.endTag(null, "part");
            }
        }
    }

    private static void writeAttr(XmlSerializer serializer, String name, String value) throws IOException {
        serializer.attribute(null, name, value != null ? value : "");
    }

    private static String getString(Cursor cursor, int index) {
        if (index < 0) {
            return null;
        }
        return cursor.getString(index);
    }
}
