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
        long last = context.getSharedPreferences("bg_incremental", Context.MODE_PRIVATE).getLong("last", 0);
        if (last > 0 && !context.getSharedPreferences("bg_incremental", Context.MODE_PRIVATE).getBoolean("running", false) && !context.getSharedPreferences("bg_incremental", Context.MODE_PRIVATE).contains("error")) {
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

    private static volatile boolean running;
    private static volatile long heartbeat;
    static void beat() { heartbeat = android.os.SystemClock.elapsedRealtime(); }
    public static boolean isStalled() { return running && android.os.SystemClock.elapsedRealtime()-heartbeat > 30*60*1000L; }
    public static String verificationStatus(Context context) {
        android.content.SharedPreferences p = context.getSharedPreferences("bg_incremental", Context.MODE_PRIVATE);
        if (isStalled()) return "Message backup stalled; waiting for worker recovery";
        if (running) return "Message backup running";
        if (!hasReadSmsPermission(context)) return "SMS permission missing";
        if (p.getBoolean("running", false)) return "Message backup interrupted; will resume";
        if (p.getString("error", null) != null) return "Message backup failed: " + p.getString("error", "");
        if (p.getLong("firstVerified", 0) == 0) return "First message backup not verified";
        return "Message archives verified locally";
    }

    private static Result exportInternal(Context context) {
        if (!hasReadSmsPermission(context)) return Result.failure("READ_SMS permission not granted");
        android.content.SharedPreferences prefs = context.getSharedPreferences("bg_incremental", Context.MODE_PRIVATE);
        File root = new File(getBackupFolder(), "Messages");
        beat();
        running = true;
        try (BackupIndex index = new BackupIndex(context)) {
            if (!prefs.edit().putBoolean("running", true).remove("error").commit()) throw new IOException("Cannot persist checkpoint");
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Cannot create message folder");
            BackupHealth.cleanStages(root);
            BackupHealth.checkResources(context);
            ContentResolver resolver = context.getContentResolver();
            java.text.SimpleDateFormat month = new java.text.SimpleDateFormat("yyyy-MM", java.util.Locale.US);
            month.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            java.util.Map<String, java.util.List<String>> groups = new java.util.TreeMap<>();
            java.util.Map<String, String> signatures = new java.util.HashMap<>();
            for (boolean mms : new boolean[]{false, true}) {
                String kind = mms ? "m" : "s";
                String[] columns = mms ? new String[]{"_id","thread_id","date","read","sub","msg_box"} : new String[]{"_id","thread_id","date","read","body","type","address"};
                try (Cursor c = resolver.query(mms ? Telephony.Mms.CONTENT_URI : Telephony.Sms.CONTENT_URI, columns, null, null, "_id ASC")) {
                    if (c == null) throw new IOException("Message provider unavailable");
                    while (c.moveToNext()) {
                        beat();
                        if (Thread.currentThread().isInterrupted()) throw new IOException("Interrupted");
                        String id = c.getString(0), thread = c.getString(1);
                        if (id == null || thread == null || !id.matches("[0-9]+") || !thread.matches("[0-9]+")) throw new IOException("Invalid message ID");
                        String period = month.format(new java.util.Date(c.getLong(2) * (mms ? 1000L : 1L)));
                        String key = kind + id;
                        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
                        for (int i=0;i<columns.length;i++) {
                            String value = c.getString(i);
                            byte[] bytes = (value == null ? "" : value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                            digest.update(bytes);
                        }
                        String sig = hex(digest.digest());
                        if (index.matches(key, sig)) continue;
                        signatures.put(key, sig);
                        String group = thread + "/" + period;
                        if (!groups.containsKey(group)) groups.put(group, new ArrayList<>());
                        groups.get(group).add(key);
                    }
                }
            }
            int smsCount=0, mmsCount=0, done=0;
            for (Map.Entry<String,List<String>> group : groups.entrySet()) {
                String[] path = group.getKey().split("/");
                File dir = new File(root, "Thread " + path[0] + "/" + path[1].substring(0,4) + "/" + path[1]);
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create conversation folder");
                List<String> records = group.getValue();
                for (int offset=0; offset<records.size(); offset+=100) {
                    List<String> batch = records.subList(offset, Math.min(offset+100,records.size()));
                    java.util.Set<String> sms = new java.util.HashSet<>(), mms = new java.util.HashSet<>();
                    for (String id : batch) (id.startsWith("s") ? sms : mms).add(id.substring(1));
                    String token = java.util.UUID.randomUUID().toString();
                    File stage = new File(dir, ".syncthing." + token + ".zip.tmp");
                    File zip = new File(dir, "increment-" + System.currentTimeMillis() + "-" + token + ".zip");
                    try {
                        BackupHealth.checkResources(context);
                    if (dir.getUsableSpace() < RESERVE) throw new IOException("Less than 5 GB free");
                        int sc, mc;
                        try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(stage),65536))) {
                            out.setLevel(Deflater.BEST_SPEED);
                            out.putNextEntry(new ZipEntry("messages.xml"));
                            XmlSerializer xml = Xml.newSerializer();
                            xml.setOutput(out,"UTF-8");
                            xml.startDocument("UTF-8",true); xml.startTag(null,"messages");
                            sc=writeSms(resolver,xml,sms); mc=writeMms(context,resolver,xml,mms);
                            xml.endTag(null,"messages"); xml.endDocument(); xml.flush(); out.closeEntry();
                            if (sc != sms.size() || mc != mms.size()) throw new IOException("Message count changed during export; retry");
                            exportAttachments(context,resolver,out,mms,dir);
                        }
                        String manifest = verifyZip(stage);
                        // Publish only after reading every entry and checking its CRC.
                        android.system.Os.rename(stage.getAbsolutePath(),zip.getAbsolutePath());
                        File manifestStage = new File(dir,".syncthing."+token+".sha256.tmp");
                        try {
                            try (FileOutputStream out = new FileOutputStream(manifestStage)) {
                                out.write(manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                out.getFD().sync();
                            }
                            android.system.Os.rename(manifestStage.getAbsolutePath(),zip.getAbsolutePath()+".sha256");
                        } finally { manifestStage.delete(); }
                        index.checkpoint(batch, signatures, zip);
                        smsCount+=sc; mmsCount+=mc;
                    } finally { stage.delete(); }
                }
                notifyProgress(context,"Verified conversation groups: "+(++done)+" / "+groups.size(),10+85*done/Math.max(1,groups.size()),false);
            }
            BackupHealth.exportContacts(context);
            ArchiveMaintenance.run(context, root);
            long now=System.currentTimeMillis();
            if (!prefs.edit().putLong("last",now).putLong("firstVerified",prefs.getLong("firstVerified",now)).putBoolean("running",false).commit()) throw new IOException("Cannot save completion");
            BackupHealth.publish(context);
            return Result.success(smsCount,mmsCount);
        } catch (Exception e) {
            prefs.edit().putBoolean("running",false).putString("error",e.toString()).commit();
            BackupHealth.publish(context);
            return Result.failure(e.toString());
        } finally { running=false; }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result=new StringBuilder();
        for(byte b:bytes) result.append(String.format(java.util.Locale.US,"%02x",b & 255));
        return result.toString();
    }

    static String verifyZip(File file) throws Exception {
        StringBuilder manifest=new StringBuilder();
        byte[] buffer=new byte[65536];
        try(java.util.zip.ZipFile zip=new java.util.zip.ZipFile(file)) {
            if(zip.getEntry("messages.xml")==null) throw new IOException("Missing message XML");
            java.util.Enumeration<? extends ZipEntry> entries=zip.entries();
            while(entries.hasMoreElements()) {
                ZipEntry entry=entries.nextElement();
                java.util.zip.CRC32 crc=new java.util.zip.CRC32();
                java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");
                long size=0;
                try(InputStream in=zip.getInputStream(entry)) {
                    int n; while((n=in.read(buffer))!=-1) { beat(); if(Thread.currentThread().isInterrupted()) throw new IOException("Interrupted"); crc.update(buffer,0,n); digest.update(buffer,0,n); size+=n; }
                }
                if(size!=entry.getSize() || crc.getValue()!=entry.getCrc()) throw new IOException("Corrupt entry "+entry.getName());
                manifest.append(hex(digest.digest())).append("  ").append(entry.getName()).append('\n');
            }
        }
        return manifest.toString();
    }

    private static String selection(java.util.Set<String> ids) {
        return ids.isEmpty() ? "1=0" : "_id IN (" + android.text.TextUtils.join(",",ids) + ")";
    }

    private static int writeSms(ContentResolver resolver, XmlSerializer serializer, java.util.Set<String> ids) throws IOException {
        int count = 0;
        Uri uri = Telephony.Sms.CONTENT_URI;
        try (Cursor cursor = resolver.query(uri, new String[]{"_id","address","date","date_sent","type","body","read","status","protocol","service_center","locked","thread_id"}, selection(ids), null, null)) {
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
                beat();
                serializer.startTag(null, "sms");
                writeAttr(serializer, "id", cursor.getString(cursor.getColumnIndexOrThrow("_id")));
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

    private static int writeMms(Context context, ContentResolver resolver, XmlSerializer serializer, java.util.Set<String> ids) throws IOException {
        int count = 0;
        Map<String, List<String[]>> parts = null;
        notifyProgress(context, "Loading MMS addresses", 45, false);
        Map<String, List<String[]>> addresses = null;
        Uri uri = Telephony.Mms.CONTENT_URI;
        try (Cursor cursor = resolver.query(uri, new String[]{"_id", "thread_id", "date", "date_sent", "msg_box", "read", "sub"}, selection(ids), null, null)) {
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

    private static void exportAttachments(Context context, ContentResolver resolver, ZipOutputStream out, java.util.Set<String> ids, File dir) throws IOException {
        notifyProgress(context, "Exporting MMS attachments", 80, false);
        int count = 0;
        byte[] buffer = new byte[65536];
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
                        beat();
                        BackupHealth.checkResources(context);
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
