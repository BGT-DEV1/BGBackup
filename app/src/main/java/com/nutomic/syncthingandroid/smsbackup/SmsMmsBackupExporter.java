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


import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.BufferedOutputStream;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.Deflater;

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
        int smsCount;
        int mmsCount;
        ContentResolver resolver = context.getContentResolver();
        try {
            new File(folder, ".nomedia").createNewFile();
            try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(stagedZip), 65536))) {
                out.setLevel(Deflater.BEST_SPEED);
                out.putNextEntry(new ZipEntry(SmsBackupConstants.XML_ENTRY_NAME));
                XmlSerializer serializer = Xml.newSerializer();
                serializer.setOutput(out, "UTF-8");
                serializer.startDocument("UTF-8", true);
                serializer.startTag(null, "messages");
                notifyProgress(context, "Exporting SMS", 10, false);
                smsCount = writeSms(resolver, serializer);
                notifyProgress(context, "Loading MMS parts", 35, false);
                mmsCount = writeMms(context, resolver, serializer);
                serializer.endTag(null, "messages");
                serializer.endDocument();
                serializer.flush();
                out.closeEntry();
                exportAttachments(context, resolver, out);
            }
            notifyProgress(context, "Saving backup archive", 95, false);
            android.system.Os.rename(stagedZip.getAbsolutePath(), zip.getAbsolutePath());
        } catch (Exception e) {
            Log.e(TAG, "Message backup failed", e);
            return Result.failure("Message backup failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            stagedZip.delete();
        }

        Log.i(TAG, "export: wrote " + smsCount + " SMS and " + mmsCount + " MMS to " + zip.getAbsolutePath());
        if (mmsCount == 0) return new Result(true, false, smsCount, 0, "Backed up " + smsCount + " SMS; no MMS exposed by Android");
        return Result.success(smsCount, mmsCount);
    }

    private static int writeSms(ContentResolver resolver, XmlSerializer serializer) throws IOException {
        int count = 0;
        Uri uri = Telephony.Sms.CONTENT_URI;
        try (Cursor cursor = resolver.query(uri, new String[]{"address","date","date_sent","type","body","read","status","protocol","service_center","locked","thread_id"}, null, null, null)) {
            if (cursor == null) throw new IOException("Message provider returned no cursor");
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
        Map<String, List<String[]>> parts = loadRows(resolver, "content://mms/part", new String[]{"mid", "ct", "name", "text"});
        notifyProgress(context, "Loading MMS addresses", 45, false);
        Map<String, List<String[]>> addresses = loadRows(resolver, "content://mms/addr", new String[]{"msg_id", "type", "address"});
        Uri uri = Telephony.Mms.CONTENT_URI;
        try (Cursor cursor = resolver.query(uri, new String[]{"_id", "thread_id", "date", "date_sent", "msg_box", "read", "sub"}, null, null, null)) {
            if (cursor == null) throw new IOException("Message provider returned no cursor");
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
                if (addresses == null || !addresses.containsKey(id)) writeMmsAddresses(resolver, serializer, id);
                else writeRows(serializer, "addr", new String[]{"type", "address"}, addresses.get(id));
                serializer.endTag(null, "addrs");

                serializer.startTag(null, "parts");
                if (parts == null || !parts.containsKey(id)) writeMmsParts(resolver, serializer, id);
                else writeRows(serializer, "part", new String[]{"ct", "name", "text"}, parts.get(id));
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

    // Some OEM providers reject global address/part queries. Fall back to per-message URIs.
    private static Map<String, List<String[]>> loadRows(ContentResolver resolver, String uri, String[] columns) {
        Map<String, List<String[]>> rows = new HashMap<>();
        try (Cursor cursor = resolver.query(Uri.parse(uri), columns, null, null, null)) {
            if (cursor == null) return null;
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                String[] values = new String[columns.length - 1];
                for (int i = 1; i < columns.length; i++) values[i - 1] = cursor.getString(i);
                List<String[]> group = rows.get(id);
                if (group == null) { group = new ArrayList<>(); rows.put(id, group); }
                group.add(values);
            }
            // An empty global result may mean this URI is unsupported.
            return rows.isEmpty() ? null : rows;
        } catch (RuntimeException e) {
            Log.w(TAG, "Bulk MMS query unavailable; using per-message fallback", e);
            return null;
        }
    }

    private static void writeRows(XmlSerializer serializer, String tag, String[] names, List<String[]> rows) throws IOException {
        if (rows == null) return;
        for (String[] row : rows) {
            serializer.startTag(null, tag);
            for (int i = 0; i < names.length; i++) {
                if ("text".equals(names[i]) && !"text/plain".equals(row[0])) continue;
                writeAttr(serializer, names[i], row[i]);
            }
            serializer.endTag(null, tag);
        }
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

    private static void exportAttachments(Context context, ContentResolver resolver, ZipOutputStream out) throws IOException {
        notifyProgress(context, "Exporting MMS attachments", 80, false);
        int count = 0;
        byte[] buffer = new byte[65536];
        try (Cursor cursor = resolver.query(Uri.parse("content://mms/part"),
                new String[]{"_id", "mid", "ct", "_data"}, null, null, null)) {
            if (cursor == null) throw new IOException("MMS attachment provider unavailable");
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                String mid = cursor.getString(1);
                String type = cursor.getString(2);
                if (cursor.isNull(3) || "text/plain".equals(type) || "application/smil".equals(type)) continue;
                if (id == null || mid == null || !id.matches("[0-9]+") || !mid.matches("[0-9]+")) continue;
                String ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
                if (ext == null || !ext.matches("[a-zA-Z0-9]+")) ext = "bin";
                try (InputStream in = resolver.openInputStream(Uri.parse("content://mms/part/" + id))) {
                    if (in == null) throw new IOException("MMS attachment unavailable");
                    out.putNextEntry(new ZipEntry("attachments/" + mid + "/" + id + "." + ext));
                    int n;
                    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                    out.closeEntry();
                }
                count++;
                if (count % 25 == 0) notifyProgress(context, "Exported " + count + " MMS attachments", 85, false);
            }
        }
        notifyProgress(context, "Exported " + count + " MMS attachments", 90, false);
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
