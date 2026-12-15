package com.nutomic.syncthingandroid.smsbackup;
import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.ContactsContract;
import androidx.core.content.ContextCompat;
import java.io.*;
import org.json.JSONObject;

public final class BackupHealth {
    private BackupHealth() {}
    static void checkResources(Context c) throws IOException {
        if(Thread.currentThread().isInterrupted()) throw new IOException("Backup interrupted");
        PowerManager pm=(PowerManager)c.getSystemService(Context.POWER_SERVICE);
        if(Build.VERSION.SDK_INT>=29 && pm!=null && pm.getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_SEVERE) throw new IOException("Backup paused: device too hot");
        android.os.BatteryManager bm=(android.os.BatteryManager)c.getSystemService(Context.BATTERY_SERVICE);
        if(bm!=null) { int level=bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY); if(level>=0 && level<15 && !bm.isCharging()) throw new IOException("Backup paused: low battery"); }
    }
    static void cleanStages(File dir) {
        File[] files=dir.listFiles(); if(files==null)return;
        for(File f:files) {
            if(f.isDirectory()) cleanStages(f);
            else if(f.getName().startsWith(".syncthing.") && f.getName().endsWith(".tmp")) f.delete();
        }
    }
    static void exportContacts(Context c) throws Exception {
        if(ContextCompat.checkSelfPermission(c,Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED)return;
        File dir=new File(SmsMmsBackupExporter.getBackupFolder(),"Contacts");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Cannot create Contacts folder");
        File stage=new File(dir,".syncthing.contacts.vcf.tmp");
        File target=new File(dir,"contacts.vcf");
        try {
            try(Cursor rows=c.getContentResolver().query(ContactsContract.Contacts.CONTENT_URI,new String[]{ContactsContract.Contacts.LOOKUP_KEY},null,null,null);
                FileOutputStream out=new FileOutputStream(stage)) {
                if(rows==null)throw new IOException("Contacts provider unavailable");
                byte[] buffer=new byte[65536];
                while(rows.moveToNext()) {
                    checkResources(c);
                    Uri uri=Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI,rows.getString(0));
                    try(InputStream in=c.getContentResolver().openInputStream(uri)) {
                        if(in==null)throw new IOException("Contact export unavailable");
                        int n; while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
                        out.write('\n');
                    }
                }
                out.getFD().sync();
            }
            android.system.Os.rename(stage.getAbsolutePath(),target.getAbsolutePath());
        } finally {stage.delete();}
    }
    public static void recordFolderSync(Context c) {
        c.getSharedPreferences("bg_incremental",Context.MODE_PRIVATE).edit().putLong("folderSyncObserved",System.currentTimeMillis()).apply();
        BackupAlerts.check(c);
    }
    static void publish(Context c) {
        try {
            android.content.SharedPreferences p=c.getSharedPreferences("bg_incremental",Context.MODE_PRIVATE);
            File root=SmsMmsBackupExporter.getBackupFolder();
            if(!root.isDirectory()&&!root.mkdirs())return;
            JSONObject j=new JSONObject();
            j.put("schema",1); j.put("lastLocalExport",p.getLong("last",0)); j.put("firstLocalVerified",p.getLong("firstVerified",0));
            j.put("folderSyncObserved",p.getLong("folderSyncObserved",0)); j.put("freeBytes",root.getUsableSpace());
            j.put("smsPermission",SmsMmsBackupExporter.hasReadSmsPermission(c));
            j.put("contactsPermission",ContextCompat.checkSelfPermission(c,Manifest.permission.READ_CONTACTS)==PackageManager.PERMISSION_GRANTED);
            j.put("localError",p.getString("error","")); j.put("generatedAt",System.currentTimeMillis());
            File stage=new File(root,".syncthing.health.json.tmp");
            try(FileOutputStream out=new FileOutputStream(stage)){out.write(j.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));out.getFD().sync();}
            android.system.Os.rename(stage.getAbsolutePath(),new File(root,"health.json").getAbsolutePath());
        } catch(Exception e){android.util.Log.w("BackupHealth","Health manifest failed",e);}
    }
}
