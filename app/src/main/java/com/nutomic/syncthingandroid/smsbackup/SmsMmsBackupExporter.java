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
        long last = context.getSharedPreferences("bg_monthly", Context.MODE_PRIVATE).getLong("last", 0);
        if (last > 0) {
            long ageMillis = System.currentTimeMillis() - last;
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

    private static final long RESERVE = 5L * 1024 * 1024 * 1024;
    private static final long YEAR = 365L * 24 * 60 * 60 * 1000;

    private static Result exportInternal(Context context) {
        if (!hasReadSmsPermission(context)) return Result.failure("READ_SMS permission not granted");
        File root = new File(getBackupFolder(), "Messages");
        android.content.SharedPreferences prefs = context.getSharedPreferences("bg_monthly", Context.MODE_PRIVATE);
        ContentResolver resolver = context.getContentResolver();
        try {
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Cannot create message folder");
            java.util.Map<String, String[]> groups = new java.util.TreeMap<>();
            java.util.Map<String, String> fingerprints = new java.util.HashMap<>();
            java.text.SimpleDateFormat month = new java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.US);
            month.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            for (boolean mms : new boolean[]{false, true}) {
                try (Cursor cursor = resolver.query(mms ? Telephony.Mms.CONTENT_URI : Telephony.Sms.CONTENT_URI,
                        new String[]{"_id", "thread_id", "date", "read"}, null, null, "_id ASC")) {
                    if (cursor == null) throw new IOException("Message provider unavailable");
                    while (cursor.moveToNext()) {
                        String thread = cursor.getString(1);
                        if (thread == null || !thread.matches("[0-9]+")) throw new IOException("Invalid thread ID");
                        String period = month.format(new java.util.Date(cursor.getLong(2) * (mms ? 1000L : 1L)));
                        String key = thread + "/" + period;
                        groups.put(key, new String[]{thread, period});
                        String prior = fingerprints.get(key);
                        fingerprints.put(key, Integer.toHexString((prior == null ? 0 : prior.hashCode()) * 31
                            + (mms + ":" + cursor.getString(0) + ":" + cursor.getString(2) + ":" + cursor.getString(3)).hashCode()));
                    }
                }
            }
            long now = System.currentTimeMillis();
            if (now - prefs.getLong("annual", 0) >= YEAR) {
                clearArchives(root);
                if (!prefs.edit().clear().putLong("annual", now).commit()) throw new IOException("Cannot save rebuild state");
            }
            File legacy = getBackupZipFile();
            if (legacy.exists() && !legacy.delete()) throw new IOException("Cannot remove legacy archive");
            int smsCount = 0, mmsCount = 0, done = 0;
            for (java.util.Map.Entry<String, String[]> group : groups.entrySet()) {
                String key = group.getKey(), thread = group.getValue()[0], period = group.getValue()[1];
                File dir = new File(root, "Thread " + thread);
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create thread folder");
                File zip = new File(dir, period + ".zip");
                String fingerprint = fingerprints.get(key);
                if (zip.isFile() && fingerprint.equals(prefs.getString(key, ""))) { done++; continue; }
                if (dir.getUsableSpace() < RESERVE) throw new IOException("Less than 5 GB free");
                java.util.Calendar cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
                cal.setTime(month.parse(period));
                long from = cal.getTimeInMillis();
                cal.add(java.util.Calendar.MONTH, 1);
                long to = cal.getTimeInMillis();
                File stage = new File(dir, ".syncthing." + period + ".zip.tmp");
                try {
                    try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(stage), 65536))) {
                        out.setLevel(Deflater.BEST_SPEED);
                        out.putNextEntry(new ZipEntry(SmsBackupConstants.XML_ENTRY_NAME));
                        XmlSerializer xml = Xml.newSerializer();
                        xml.setOutput(out, "UTF-8");
                        xml.startDocument("UTF-8", true);
                        xml.startTag(null, "messages");
                        smsCount += writeSms(resolver, xml, thread, from, to);
                        mmsCount += writeMms(context, resolver, xml, thread, from, to);
                        xml.endTag(null, "messages");
                        xml.endDocument();
                        xml.flush();
                        out.closeEntry();
                        exportAttachments(context, resolver, out, thread, from, to, dir);
                    }
                    android.system.Os.rename(stage.getAbsolutePath(), zip.getAbsolutePath());
                    prefs.edit().putString(key, fingerprint).apply();
                } finally { stage.delete(); }
                notifyProgress(context, "Conversation archives: " + (++done) + " / " + groups.size(), 10 + 85 * done / Math.max(1, groups.size()), false);
            }
            prefs.edit().putLong("last", now).apply();
            return Result.success(smsCount, mmsCount);
        } catch (Exception e) {
            Log.e(TAG, "Monthly export failed", e);
            return Result.failure(e.toString());
        }
    }

    private static void clearArchives(File directory) throws IOException {
        File[] files = directory.listFiles();
        if (files == null) throw new IOException("Cannot list archive directory");
        for (File file : files) {
            if (file.isDirectory()) clearArchives(file);
            else if (file.getName().matches("[0-9]{4}-[0-9]{2}\\.zip") && !file.delete())
                throw new IOException("Cannot remove old archive");
        }
    }

    private static int writeSms(ContentResolver resolver, XmlSerializer serializer, String thread, long from, long to) throws IOException {
        int count = 0;
        Uri uri = Telephony.Sms.CONTENT_URI;
        try (Cursor cursor = resolver.query(uri, new String[]{"address","date","date_sent","type","body","read","status","protocol","service_center","locked","thread_id"}, "thread_id=? AND date>=? AND date<?", new String[]{thread, Long.toString(from), Long.toString(to)}, null)) {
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

    private static int writeMms(Context context, ContentResolver resolver, XmlSerializer serializer, String thread, long from, long to) throws IOException {
        int count = 0;
        Map<String, List<String[]>> parts = null;
        notifyProgress(context, "Loading MMS addresses", 45, false);
        Map<String, List<String[]>> addresses = null;
        Uri uri = Telephony.Mms.CONTENT_URI;
        try (Cursor cursor = resolver.query(uri, new String[]{"_id", "thread_id", "date", "date_sent", "msg_box", "read", "sub"}, "thread_id=? AND date>=? AND date<?", new String[]{thread, Long.toString(from/1000), Long.toString(to/1000)}, null)) {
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

    private static void exportAttachments(Context context, ContentResolver resolver, ZipOutputStream out, String thread, long from, long to, File dir) throws IOException {
        notifyProgress(context, "Exporting MMS attachments", 80, false);
        int count = 0;
        byte[] buffer = new byte[65536];
        java.util.Set<String> ids = new java.util.HashSet<>();
        try (Cursor headers = resolver.query(Telephony.Mms.CONTENT_URI, new String[]{"_id"}, "thread_id=? AND date>=? AND date<?", new String[]{thread, Long.toString(from/1000), Long.toString(to/1000)}, null)) {
            if (headers == null) throw new IOException("MMS headers unavailable");
            while (headers.moveToNext()) ids.add(headers.getString(0));
        }
        if (ids.isEmpty()) return;
        try (Cursor cursor = resolver.query(Uri.parse("content://mms/part"),
                new String[]{"_id", "mid", "ct", "_data"}, null, null, null)) {
            if (cursor == null) throw new IOException("MMS attachment provider unavailable");
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                String mid = cursor.getString(1);
                if (!ids.contains(mid)) continue;
                String type = cursor.getString(2);
                if (cursor.isNull(3) || "text/plain".equals(type) || "application/smil".equals(type)) continue;
                if (id == null || mid == null || !id.matches("[0-9]+") || !mid.matches("[0-9]+")) continue;
                String ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
                if (ext == null || !ext.matches("[a-zA-Z0-9]+")) ext = "bin";
                try (InputStream in = resolver.openInputStream(Uri.parse("content://mms/part/" + id))) {
                    if (in == null) throw new IOException("MMS attachment unavailable");
                    String category = type != null && type.startsWith("image/") ? "Images" : type != null && type.startsWith("video/") ? "Videos" : type != null && type.startsWith("audio/") ? "Audio" : "Other";
                    out.putNextEntry(new ZipEntry(category + "/" + mid + "_" + id + "." + ext));
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        if (dir.getUsableSpace() < RESERVE) throw new IOException("Storage reserve reached");
                        out.write(buffer, 0, n);
                    }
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
