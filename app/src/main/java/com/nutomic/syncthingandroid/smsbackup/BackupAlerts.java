package com.nutomic.syncthingandroid.smsbackup;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

public final class BackupAlerts {
    private static final long DAY=86400000L;
    private static final int[] DEFAULTS={3,7,14};
    private static SharedPreferences prefs(Context c){return c.getSharedPreferences("bg_backup_alerts",Context.MODE_PRIVATE);}
    public static boolean enabled(Context c,int i){return prefs(c).getBoolean("enabled"+i,true);}
    public static int days(Context c,int i){return prefs(c).getInt("days"+i,DEFAULTS[i]);}
    public static boolean anyEnabled(Context c){for(int i=0;i<3;i++)if(enabled(c,i))return true;return false;}
    public static void save(Context c,int i,boolean enabled,int days){
        SharedPreferences p=prefs(c);
        boolean changed=enabled!=enabled(c,i)||days!=days(c,i);
        SharedPreferences.Editor e=p.edit().putBoolean("enabled"+i,enabled).putInt("days"+i,days);
        if(changed)e.remove("sent"+i);
        e.apply();
        if(changed){NotificationManager nm=(NotificationManager)c.getSystemService(Context.NOTIFICATION_SERVICE);if(nm!=null)nm.cancel(8320+i);}
    }
    public static synchronized void recordConnectionEvent(Context c, String timestamp){
        // Replayed events must not reset the clock to the current time.
        try {
            long when;
            if (Build.VERSION.SDK_INT >= 26) when = java.time.Instant.parse(timestamp).toEpochMilli();
            else {
                java.text.SimpleDateFormat format = new java.text.SimpleDateFormat("yyyy-MM-dd\u0027T\u0027HH:mm:ss", java.util.Locale.US);
                // Older Android: normalize RFC3339 offset and discard fractional seconds.
                String normalized = timestamp.replaceFirst("\\.\\d+", "").replaceFirst("Z$", "+0000").replaceFirst("([+-]\\d{2}):(\\d{2})$", "$1$2");
                format = new java.text.SimpleDateFormat("yyyy-MM-dd\u0027T\u0027HH:mm:ssZ", java.util.Locale.US);
                when = format.parse(normalized).getTime();
            }
            if (when > prefs(c).getLong("lastServerConnection",0) && when <= System.currentTimeMillis()) {
                prefs(c).edit().putLong("lastServerConnection",when).apply();
                check(c);
            }
        } catch (Exception ex) { android.util.Log.w("BackupAlerts","Cannot parse connection event timestamp",ex); }
    }
    public static synchronized void recordConnection(Context c){
        prefs(c).edit().putLong("lastServerConnection",System.currentTimeMillis()).apply();
        check(c);
    }
    public static synchronized void check(Context c){
        long now=System.currentTimeMillis();
        SharedPreferences p=prefs(c);
        long start=p.getLong("start",0);
        if(start==0){start=now;p.edit().putLong("start",start).commit();}
        long last=p.getLong("lastServerConnection",0);
        long baseline=last>0?last:start;
        NotificationManager nm=(NotificationManager)c.getSystemService(Context.NOTIFICATION_SERVICE);
        if(nm==null)return;
        if(Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(c,android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return;
        if(!androidx.core.app.NotificationManagerCompat.from(c).areNotificationsEnabled())return;
        if(Build.VERSION.SDK_INT>=26){
            nm.createNotificationChannel(new NotificationChannel("backup_overdue","Overdue backups",NotificationManager.IMPORTANCE_DEFAULT));
            NotificationChannel channel=nm.getNotificationChannel("backup_overdue");
            if(channel!=null && channel.getImportance()==NotificationManager.IMPORTANCE_NONE)return;
        }
        for(int i=0;i<3;i++){
            if(!enabled(c,i)||now-baseline<days(c,i)*DAY){nm.cancel(8320+i);continue;}
            if(p.getLong("sent"+i,-1)==baseline)continue;
            String message="No server connection observed for "+days(c,i)+" days. Open BGBackup to check protection.";
            nm.notify(8320+i,new NotificationCompat.Builder(c,"backup_overdue").setSmallIcon(android.R.drawable.stat_notify_error).setContentTitle("Boy Genius Backup: server disconnected").setContentText(message).setStyle(new NotificationCompat.BigTextStyle().bigText(message)).setAutoCancel(true).build());
            p.edit().putLong("sent"+i,baseline).apply();
        }
    }
}
