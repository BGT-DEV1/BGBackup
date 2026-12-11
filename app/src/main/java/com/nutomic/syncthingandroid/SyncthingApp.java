package com.nutomic.syncthingandroid;

import android.app.Application;
import android.os.StrictMode;

import androidx.preference.PreferenceManager;

import com.nutomic.syncthingandroid.util.RecentTasksController;

import javax.inject.Inject;

public class SyncthingApp extends Application {

    @Inject DaggerComponent mComponent;

    // SharedPreferences keeps weak listener references, so retain the controller for this process.
    private RecentTasksController mRecentTasksController;

    @Override
    public void onCreate() {
        super.onCreate();

        // Apply backup defaults once, including upgrades from earlier BGBackup builds.
        android.content.SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        if (!prefs.getBoolean("bgbackup_run_defaults_v1", false)) {
            prefs.edit()
                    .putBoolean(com.nutomic.syncthingandroid.service.Constants.PREF_START_SERVICE_ON_BOOT, true)
                    .putBoolean(com.nutomic.syncthingandroid.service.Constants.PREF_RUN_ON_WIFI, true)
                    .putBoolean(com.nutomic.syncthingandroid.service.Constants.PREF_RUN_ON_MOBILE_DATA, true)
                    .putBoolean("bgbackup_run_defaults_v1", true)
                    .commit();
        }

        DaggerDaggerComponent.builder()
                .syncthingModule(new SyncthingModule(this))
                .build()
                .inject(this);

        mRecentTasksController = new RecentTasksController(this,
                PreferenceManager.getDefaultSharedPreferences(this));
        mRecentTasksController.start();

        // Set VM policy to avoid crash when sending folder URI to file manager.
        StrictMode.VmPolicy vmPolicy = new StrictMode.VmPolicy.Builder()
                .detectAll()
                .penaltyLog()
                .build();
        StrictMode.setVmPolicy(vmPolicy);

        /*
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P)
        {
            StrictMode.ThreadPolicy threadPolicy = new StrictMode.ThreadPolicy.Builder()
                .permitAll()
                .build();
            StrictMode.setThreadPolicy(threadPolicy);
        }
        */
    }

    public DaggerComponent component() {
        return mComponent;
    }
}
