package com.nutomic.syncthingandroid.activities;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.Log;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.ActionBarDrawerToggle;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentStatePagerAdapter;
import androidx.viewpager.widget.ViewPager;

import com.annimon.stream.function.Consumer;
import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.android.material.tabs.TabLayout;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.fragments.DeviceIdDialogFragment;
import com.nutomic.syncthingandroid.fragments.DeviceListFragment;
import com.nutomic.syncthingandroid.fragments.DrawerFragment;
import com.nutomic.syncthingandroid.fragments.FolderListFragment;
import com.nutomic.syncthingandroid.fragments.StatusFragment;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.onboarding.OnboardingActivity;
import com.nutomic.syncthingandroid.service.AppPrefs;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.RestApi;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.service.SyncthingServiceBinder;
import com.nutomic.syncthingandroid.util.ConfigRouter;
import com.nutomic.syncthingandroid.util.PermissionUtil;
import com.nutomic.syncthingandroid.util.Util;

import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.inject.Inject;

/**
 * Shows {@link FolderListFragment} and
 * {@link DeviceListFragment} in different tabs, and
 * {@link DrawerFragment} in the navigation drawer.
 */
public class MainActivity extends SyncthingActivity
        implements SyncthingService.OnServiceStateChangeListener {

    private static final String TAG = "MainActivity";

    private static final int REQUEST_BG_SMS_PERMISSION = 5912;
    private android.widget.FrameLayout guardianOverlay;

    private void offerOptionalMessageBackup() {
        if (mPreferences.getBoolean("bg_sms_consent_prompt_v1", false)) return;
        mPreferences.edit().putBoolean("bg_sms_consent_prompt_v1", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("Optional message backup")
                .setMessage("Back up SMS and MMS message text, phone numbers and message metadata? "
                        + "A ZIP will be stored on this device and synchronized to your configured backup server. "
                        + "MMS media attachments and some RCS messages are not included. "
                        + "You can turn this off using Backup Settings (long-press the app icon).")
                .setPositiveButton("Enable", (dialog, which) -> {
                    if (androidx.core.content.ContextCompat.checkSelfPermission(this,
                            android.Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
                        enableMessageBackup();
                    } else {
                        androidx.core.app.ActivityCompat.requestPermissions(this,
                                new String[]{android.Manifest.permission.READ_SMS},
                                REQUEST_BG_SMS_PERMISSION);
                    }
                })
                .setNegativeButton("Not now", (dialog, which) -> {})
                .show();
    }

    private void enableMessageBackup() {
        com.nutomic.syncthingandroid.smsbackup.AppPrefsSmsBackup.setEnabled(this, true);
        com.nutomic.syncthingandroid.smsbackup.SmsBackupScheduler.runNowAndSchedule(this, null);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BG_SMS_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                enableMessageBackup();
            } else {
                Toast.makeText(this, "Message backup disabled. You can enable it in Backup Settings.", Toast.LENGTH_LONG).show();
            }
        }
    }
    private int adminTaps;
    private long lastAdminTap;
    private void adminEntrance() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastAdminTap > 2500) adminTaps = 0;
        lastAdminTap = now;
        if (++adminTaps < 13) return;
        adminTaps = 0;
        guardianOverlay.setVisibility(View.GONE);
        mDrawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED);
        Toast.makeText(this, "Advanced settings", Toast.LENGTH_SHORT).show();
    }

    private TextView guardianStatus, guardianLast, guardianBytes, guardianMessages;
    private Button guardianBackup;
    private boolean guardianBusy;
    private long guardianSequence = -1;
    private static final int ACID = 0xff81ff00;
    private static final String BACKUP_PEER = "AZ4MMD5-K5WSI6M-6M4HIBC-PWIPVES-EMH66OE-ST33ZFA-GYR72YB-TMIWDQ6";

    private TextView guardianText(android.widget.LinearLayout parent, String value, int size, int color) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(android.view.Gravity.CENTER);
        t.setPadding(0, 12, 0, 12);
        parent.addView(t, new android.widget.LinearLayout.LayoutParams(-1, -2));
        return t;
    }

    private void showGuardian() {
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        guardianOverlay = new android.widget.FrameLayout(this);
        scroll.setBackgroundColor(android.graphics.Color.BLACK);
        scroll.setFillViewport(true);
        android.widget.LinearLayout panel = new android.widget.LinearLayout(this);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        panel.setGravity(android.view.Gravity.CENTER);
        int pad = (int)(24 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, pad);
        scroll.addView(panel);
        guardianText(panel, "BOY GENIUS BACKUP", 23, ACID);
        android.widget.ImageView atom = new android.widget.ImageView(this);
        atom.setImageResource(R.drawable.bgbackup_icon);
        int iconSize = (int)(160 * getResources().getDisplayMetrics().density);
        panel.addView(atom, new android.widget.LinearLayout.LayoutParams(iconSize, iconSize));
        guardianStatus = guardianText(panel, "Starting backup service…", 22, ACID);
        guardianMessages = guardianText(panel, "Message backup not verified", 15, -1);
        guardianText(panel, "LAST BACKUP", 13, 0xffaaaaaa);
        guardianLast = guardianText(panel, "Not yet verified", 18, -1);
        guardianText(panel, "DATA PROTECTED", 13, 0xffaaaaaa);
        guardianBytes = guardianText(panel, "Unknown", 30, ACID);
        guardianBackup = new Button(this);
        guardianBackup.setText("BACKUP NOW");
        guardianBackup.setTextColor(0xff000000);
        guardianBackup.setBackgroundTintList(android.content.res.ColorStateList.valueOf(ACID));
        guardianBackup.setEnabled(false);
        panel.addView(guardianBackup, new android.widget.LinearLayout.LayoutParams(-1, -2));
        guardianBackup.setOnClickListener(v -> {
            if (com.nutomic.syncthingandroid.smsbackup.AppPrefsSmsBackup.isEnabled(this)) com.nutomic.syncthingandroid.smsbackup.SmsBackupScheduler.runNowAndSchedule(this, null);
            RestApi api = getApi();
            if (api != null && api.isConfigLoaded()) {
                api.rescanAll();
                guardianStatus.setText("Backup scan requested");
            }
        });
        guardianText(panel, "Continuous backup • Send only", 13, 0xffaaaaaa);
        guardianText(panel, "Device ID (tap to copy)", 13, ACID).setOnClickListener(v -> {
            String id = mPreferences.getString(Constants.PREF_LOCAL_DEVICE_ID, "");
            if (!id.isEmpty()) {
                android.content.ClipboardManager clipboard = (android.content.ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Device ID", id));
                Toast.makeText(this, "Device ID copied", Toast.LENGTH_SHORT).show();
            }
        });
        guardianLast.setText(mPreferences.getString("bg_last_backup", "Not yet verified"));
        guardianBytes.setText(mPreferences.getString("bg_protected_bytes", "Unknown"));
        guardianOverlay.addView(scroll, new android.widget.FrameLayout.LayoutParams(-1, -1));
        View corner = new View(this);
        int target = (int)(96 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout.LayoutParams cornerParams =
                new android.widget.FrameLayout.LayoutParams(target, target, android.view.Gravity.TOP | android.view.Gravity.RIGHT);
        corner.setOnClickListener(v -> adminEntrance());
        guardianOverlay.addView(corner, cornerParams);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(guardianOverlay, (v, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            cornerParams.topMargin = bars.top;
            cornerParams.rightMargin = bars.right;
            corner.setLayoutParams(cornerParams);
            return insets;
        });
        addContentView(guardianOverlay, new android.view.ViewGroup.LayoutParams(-1, -1));
        androidx.core.view.ViewCompat.requestApplyInsets(guardianOverlay);
        scroll.setClickable(true);
        mDrawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED);
    }

    private void refreshGuardian() {
        if (guardianMessages != null) guardianMessages.setText(com.nutomic.syncthingandroid.smsbackup.AppPrefsSmsBackup.isEnabled(this) ? com.nutomic.syncthingandroid.smsbackup.SmsMmsBackupExporter.verificationStatus(this) : "Message backup disabled");
        if (guardianStatus == null || guardianBusy) return;
        RestApi api = getApi();
        boolean ready = api != null && api.isConfigLoaded()
                && mSyncthingServiceState == SyncthingService.State.ACTIVE;
        guardianBackup.setEnabled(ready);
        if (!ready) {
            guardianStatus.setText("Backup service unavailable");
            return;
        }
        if (!api.getRemoteDeviceStatus(BACKUP_PEER).connected) {
            guardianStatus.setText("Waiting for server");
            return;
        }
        com.nutomic.syncthingandroid.model.FolderStatus folder = api.getFolderStatus("Backup").getKey();
        if (folder.stateChanged.isEmpty() || !"idle".equals(folder.state)) {
            guardianStatus.setText("Scanning or synchronizing");
            return;
        }
        if (!folder.error.isEmpty() || !folder.invalid.isEmpty()) {
            guardianStatus.setText("Backup needs attention");
            return;
        }
        guardianBusy = true;
        new com.nutomic.syncthingandroid.http.GetRequest(this, api.getUrl(),
            com.nutomic.syncthingandroid.http.GetRequest.URI_DB_COMPLETION, api.getApiKey(),
            com.google.common.collect.ImmutableMap.of("folder", "Backup", "device", BACKUP_PEER),
            result -> {
                guardianBusy = false;
                try {
                    org.json.JSONObject data = new org.json.JSONObject(result);
                    long total = data.optLong("globalBytes", -1);
                    long need = data.optLong("needBytes", -1);
                    if (total < 0 || need < 0 || !data.has("needItems") || !data.has("needDeletes")
                        || !api.getRemoteDeviceStatus(BACKUP_PEER).connected) {
                        guardianStatus.setText("Awaiting backup confirmation");
                        return;
                    }
                    String bytes = android.text.format.Formatter.formatFileSize(this, Math.max(0, total - need));
                    guardianBytes.setText(bytes);
                    if (folder.errors == 0 && data.optDouble("completion", -1) >= 100 && need == 0
                        && data.optLong("needItems", -1) == 0 && data.optLong("needDeletes", -1) == 0) {
                        guardianStatus.setText("Backup complete");
                        com.nutomic.syncthingandroid.smsbackup.BackupHealth.recordFolderSync(this);
                        if (guardianSequence != folder.sequence || !bytes.equals(mPreferences.getString("bg_protected_bytes", ""))) {
                            guardianSequence = folder.sequence;
                            String date = java.text.DateFormat.getDateTimeInstance().format(new Date());
                            guardianLast.setText(date);
                            mPreferences.edit().putString("bg_last_backup", date).putString("bg_protected_bytes", bytes).apply();
                        }
                    } else if (data.optDouble("completion", -1) >= 97 && folder.errors > 0
                            && data.optLong("needDeletes", -1) == 0) {
                        guardianBusy = true;
                        new com.nutomic.syncthingandroid.http.GetRequest(this, api.getUrl(),
                            "/rest/folder/errors", api.getApiKey(),
                            com.google.common.collect.ImmutableMap.of("folder", "Backup", "page", "1", "perpage", "10000"),
                            response -> {
                                guardianBusy = false;
                                try {
                                    org.json.JSONArray errors = new org.json.JSONObject(response).getJSONArray("errors");
                                    boolean protectedOnly = errors.length() > 0 && errors.length() == folder.errors;
                                    for (int i = 0; i < errors.length(); i++) {
                                        org.json.JSONObject item = errors.getJSONObject(i);
                                        String path = item.optString("path");
                                        String reason = item.optString("error").toLowerCase(java.util.Locale.ROOT);
                                        protectedOnly &= (path.equals("Android/data") || path.startsWith("Android/data/")
                                            || path.equals("Android/obb") || path.startsWith("Android/obb/")
                                            || path.equals(".android_secure") || path.startsWith(".android_secure/"))
                                            && (reason.contains("permission denied") || reason.contains("operation not permitted"));
                                    }
                                    boolean noPending = need == 0 && data.optLong("needItems", -1) == 0;
                                    guardianStatus.setText(protectedOnly && noPending
                                        ? "Backup complete (Android-protected files skipped)"
                                        : "Backup needs attention");
                                } catch (Exception e) {
                                    guardianStatus.setText("Backup needs attention");
                                }
                            }, error -> {
                                guardianBusy = false;
                                guardianStatus.setText("Backup needs attention");
                            });
                    } else {
                        guardianStatus.setText(folder.errors > 0 ? "Backup needs attention" : "Synchronizing");
                    }
                } catch (Exception e) {
                    guardianStatus.setText("Backup status unavailable");
                }
            }, error -> {
                guardianBusy = false;
                guardianStatus.setText("Awaiting backup confirmation");
            });
    }


    private Boolean ENABLE_VERBOSE_LOG = false;

    private static final int FOLDER_FRAGMENT_ID = 0;
    private static final int DEVICE_FRAGMENT_ID = 1;
    private static final int STATUS_FRAGMENT_ID = 2;
    
    /**
     * Intent action to exit app.
     */
    public static final String ACTION_EXIT =
            ".MainActivity.EXIT";

    /**
     * Time after first start when usage reporting dialog should be shown.
     * See {@link #showUsageReportingDialog}
     */
    private static final long USAGE_REPORTING_DIALOG_DELAY = TimeUnit.DAYS.toMillis(3);
    private static final Boolean DEBUG_FORCE_USAGE_REPORTING_DIALOG = false;

    private AlertDialog mUsageReportingDialog;
    private Dialog mRestartDialog;

    private SyncthingService.State mSyncthingServiceState = SyncthingService.State.INIT;

    private ViewPager mViewPager;

    private FolderListFragment mFolderListFragment;
    private DeviceListFragment mDeviceListFragment;
    private StatusFragment     mStatusFragment;
    private DrawerFragment     mDrawerFragment;

    private ActionBarDrawerToggle mDrawerToggle;
    private DrawerLayout          mDrawerLayout;
    private FloatingActionButton  mExitFab;

    private Intent mLastIntent;
    private Boolean oneTimeShot = true;

    @Inject public SharedPreferences mPreferences;
    private ConfigRouter mConfig;
    private final Handler mUIRefreshHandler = new Handler();

    private OnBackPressedCallback mBackPressedCallback = new OnBackPressedCallback(true) {
        @Override
        public void handleOnBackPressed() {
            if (guardianOverlay != null && guardianOverlay.getVisibility() == View.GONE) {
                closeDrawer();
                mDrawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED);
                guardianOverlay.setVisibility(View.VISIBLE);
                return;
            }
            if (mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
                // Close drawer on back button press.
                closeDrawer();
            } else {
                /**
                 * Leave MainActivity in its state as the home button was pressed.
                 * This will avoid waiting for the loading spinner when getting back
                 * and give changes to do UI updates based on EventProcessor in the future.
                 */
                moveTaskToBack(true);
            }
        }
    };

    private Runnable mUIRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            onTimerEvent();
            mUIRefreshHandler.postDelayed(this, Constants.GUI_UPDATE_INTERVAL);
        }
    };

    /**
     * Handles various dialogs based on current state.
     */
    @Override
    public void onServiceStateChange(SyncthingService.State currentState) {
        mSyncthingServiceState = currentState;
        if (oneTimeShot) {
            updateViewPager();
            oneTimeShot = false;
        }

        // Update status light indicating if syncthing is running.
        Button btnDisabled = (Button) findViewById(R.id.btnDisabled);
        Button btnStarting = (Button) findViewById(R.id.btnStarting);
        Button btnActive = (Button) findViewById(R.id.btnActive);
        if (btnDisabled != null && btnStarting != null && btnActive != null) {
            btnActive.setVisibility(currentState == SyncthingService.State.ACTIVE ? View.VISIBLE : View.GONE);
            btnStarting.setVisibility(currentState == SyncthingService.State.STARTING ? View.VISIBLE : View.GONE);
            btnDisabled.setVisibility(currentState != SyncthingService.State.ACTIVE && currentState != SyncthingService.State.STARTING ? View.VISIBLE : View.GONE);
        }

        switch (currentState) {
            case ACTIVE:
                // Check if the usage reporting minimum delay passed by.
                Boolean usageReportingDelayPassed = (new Date().getTime() > getFirstStartTime() + USAGE_REPORTING_DIALOG_DELAY);
                RestApi restApi = getApi();
                if (        (
                                DEBUG_FORCE_USAGE_REPORTING_DIALOG
                            ) || (
                                usageReportingDelayPassed &&
                                restApi != null &&
                                restApi.isConfigLoaded() &&
                                !restApi.isUsageReportingDecided()
                            )) {
                    showUsageReportingDialog(restApi);
                }
                break;
            case ERROR:
                finish();
                break;
        }
        updateTotalSyncProgressBar();
    }

    /**
     * Returns the unix timestamp at which the app was first installed.
     */
    private long getFirstStartTime() {
        PackageManager pm = getPackageManager();
        long firstInstallTime = 0;
        try {
            firstInstallTime = pm.getPackageInfo(getPackageName(), 0).firstInstallTime;
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, "This should never happen", e);
        }
        return firstInstallTime;
    }

    /**
     * Initializes tab navigation.
     */
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ((SyncthingApp) getApplication()).component().inject(this);
        mConfig = new ConfigRouter(MainActivity.this);
        ENABLE_VERBOSE_LOG = AppPrefs.getPrefVerboseLog(mPreferences);
        if (ENABLE_VERBOSE_LOG) {
            Util.testPathEllipsis();
        }

        setContentView(R.layout.activity_main);
        mDrawerLayout = findViewById(R.id.drawer_layout);
        mViewPager = findViewById(R.id.pager);
        
        // Initialize the exit FloatingActionButton
        mExitFab = findViewById(R.id.fabExit);
        mExitFab.setOnClickListener(v -> doExit());
        
        // Update FAB visibility based on service configuration
        updateExitFabVisibility();

        FragmentManager fm = getSupportFragmentManager();
        if (savedInstanceState != null) {
            mFolderListFragment = (FolderListFragment) fm.getFragment(
                    savedInstanceState, FolderListFragment.class.getName());
            mDeviceListFragment = (DeviceListFragment) fm.getFragment(
                    savedInstanceState, DeviceListFragment.class.getName());
            mStatusFragment = (StatusFragment) fm.getFragment(
                    savedInstanceState, StatusFragment.class.getName());
            mDrawerFragment = (DrawerFragment) fm.getFragment(
                    savedInstanceState, DrawerFragment.class.getName());
        }
        if (mFolderListFragment == null) {
            mFolderListFragment = new FolderListFragment();
        }
        if (mDeviceListFragment == null) {
            mDeviceListFragment = new DeviceListFragment();
        }
        if (mStatusFragment == null) {
            mStatusFragment = new StatusFragment();
        }
        if (mDrawerFragment == null) {
            mDrawerFragment = new DrawerFragment();
        }

        fm.beginTransaction().replace(R.id.drawer, mDrawerFragment).commitAllowingStateLoss();
        mDrawerToggle = new Toggle(this, mDrawerLayout, mDrawerFragment);
        mDrawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED);
        mDrawerLayout.addDrawerListener(mDrawerToggle);

        /**
         * SyncthingService needs to be started from this activity as the user
         * can directly launch this activity from the recent activity switcher.
         */
        Intent serviceIntent = new Intent(this, SyncthingService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }

        onNewIntent(getIntent());

        // Register OnBackPressedCallback
        getOnBackPressedDispatcher().addCallback(this, mBackPressedCallback);
        showGuardian();
        com.nutomic.syncthingandroid.smsbackup.BackupAlerts.check(this);
        com.nutomic.syncthingandroid.smsbackup.SmsBackupScheduler.scheduleIfEnabled(this);

    }
    
    
    @Override
    protected void onNewIntent(Intent intent) {
        mLastIntent = intent;
        super.onNewIntent(intent);
    };


    /**
     * Updates the ViewPager to show tabs depending on the service state.
     */
    private void updateViewPager() {
        final int numPages = 3;
        FragmentStatePagerAdapter mSectionsPagerAdapter =
                new FragmentStatePagerAdapter(getSupportFragmentManager()) {

            @Override
            public Fragment getItem(int position) {
                switch (position) {
                    case FOLDER_FRAGMENT_ID:
                        return mFolderListFragment;
                    case DEVICE_FRAGMENT_ID:
                        return mDeviceListFragment;
                    case STATUS_FRAGMENT_ID:
                        return mStatusFragment;
                    default:
                        return null;
                }
            }

            @Override
            public int getItemPosition(Object object) {
                return this.POSITION_NONE;
            }

            @Override
            public int getCount() {
                return numPages;
            }

            @Override
            public CharSequence getPageTitle(int position) {
                switch (position) {
                    case FOLDER_FRAGMENT_ID:
                        return getResources().getString(R.string.folders_fragment_title);
                    case DEVICE_FRAGMENT_ID:
                        return getResources().getString(R.string.devices_fragment_title);
                    case STATUS_FRAGMENT_ID:
                        return getResources().getString(R.string.status_fragment_title);
                    default:
                        return String.valueOf(position);
                }
            }
        };
        try {
            mViewPager.setAdapter(mSectionsPagerAdapter);
        } catch (IllegalStateException e) {
            /**
             * IllegalStateException happens due to a bug in FragmentStatePagerAdapter.
             * For more information see:
             * - https://issuetracker.google.com/issues/36956111
             */
            Log.e(TAG, "updateViewPager: IllegalStateException in setAdapter.", e);
            new AlertDialog.Builder(this)
                    .setMessage(getString(R.string.exception_known_bug_notice, getString(R.string.issue_tracker_url), "108"))
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok, (dialog, which) -> {})
                    .show();
        }
        TabLayout tabLayout = findViewById(R.id.tabContainer);
        tabLayout.setupWithViewPager(mViewPager);
    }

    @Override
    public void onPause() {
        stopUIRefreshHandler();
        super.onPause();
    }

    @Override
    public void onResume() {
        // Check if storage permission has been revoked at runtime.
        if (!PermissionUtil.haveStoragePermission(this)) {
            startActivity(new Intent(this, OnboardingActivity.class));
            this.finish();
            super.onResume();
            return;
        }
        if (!PermissionUtil.haveLocalNetworkPermission(this)) {
            startActivity(new Intent(this, OnboardingActivity.class));
            this.finish();
            super.onResume();
            return;
        }

        // Evaluate run conditions to detect changes made to the metered wifi flags.
        SyncthingService mSyncthingService = getService();
        if (mSyncthingService != null) {
            mSyncthingService.evaluateRunConditions();
        }

        startUIRefreshHandler();

        // Update FAB visibility in case settings changed
        updateExitFabVisibility();

        String action = mLastIntent.getAction();
        if (action != null) {
            if (ACTION_EXIT.equals(action)) {
                Log.i(TAG, "Exit app requested by notification action");
                stopService(new Intent(this, SyncthingService.class));
                finishAndRemoveTask();
            }
        }
        
        super.onResume();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        SyncthingService mSyncthingService = getService();
        if (mSyncthingService != null) {
            mSyncthingService.unregisterOnServiceStateChangeListener(this);
            mSyncthingService.unregisterOnServiceStateChangeListener(mDrawerFragment);
            mSyncthingService.unregisterOnServiceStateChangeListener(mFolderListFragment);
            mSyncthingService.unregisterOnServiceStateChangeListener(mDeviceListFragment);
            mSyncthingService.unregisterOnServiceStateChangeListener(mStatusFragment);
        }
    }

    @Override
    public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
        super.onServiceConnected(componentName, iBinder);
        SyncthingServiceBinder syncthingServiceBinder = (SyncthingServiceBinder) iBinder;
        SyncthingService syncthingService = syncthingServiceBinder.getService();
        syncthingService.registerOnServiceStateChangeListener(this);
        syncthingService.registerOnServiceStateChangeListener(mDrawerFragment);
        syncthingService.registerOnServiceStateChangeListener(mFolderListFragment);
        syncthingService.registerOnServiceStateChangeListener(mDeviceListFragment);
        syncthingService.registerOnServiceStateChangeListener(mStatusFragment);
    }

    /**
     * Saves current tab index and fragment states.
     */
    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);

        FragmentManager fm = getSupportFragmentManager();
        fm.executePendingTransactions();
        Consumer<Fragment> putFragment = fragment -> {
            if (fragment != null && fragment.isAdded()) {
                fm.putFragment(outState, fragment.getClass().getName(), fragment);
            }
        };
        putFragment.accept(mFolderListFragment);
        putFragment.accept(mDeviceListFragment);
        putFragment.accept(mStatusFragment);

        Util.dismissDialogSafe(mRestartDialog, this);
        Util.dismissDialogSafe(mUsageReportingDialog, this);
    }

    @Override
    protected void onPostCreate(Bundle savedInstanceState) {
        super.onPostCreate(savedInstanceState);

        Toolbar toolbar = (Toolbar) findViewById(R.id.toolbar);
        if (toolbar != null) {
            toolbar.setNavigationIcon(R.drawable.btn_menu);
            toolbar.setNavigationOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        mDrawerLayout.openDrawer(GravityCompat.START);
                    }
            });
        }

        mDrawerToggle.syncState();

        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) {
            actionBar.setHomeButtonEnabled(true);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        mDrawerToggle.onConfigurationChanged(newConfig);
    }

    private void startUIRefreshHandler() {
        LogV("startUIRefreshHandler");
        mUIRefreshHandler.removeCallbacks(mUIRefreshRunnable);
        mUIRefreshHandler.post(mUIRefreshRunnable);
    }

    private void stopUIRefreshHandler() {
        LogV("stopUIRefreshHandler");
        mUIRefreshHandler.removeCallbacks(mUIRefreshRunnable);
    }

    public void showRestartDialog(){
        mRestartDialog = new AlertDialog.Builder(this)
                .setMessage(R.string.dialog_confirm_restart)
                .setPositiveButton(android.R.string.yes, (dialogInterface, i1) -> this.startService(new Intent(this, SyncthingService.class)
                        .setAction(SyncthingService.ACTION_RESTART)))
                .setNegativeButton(android.R.string.no, null)
                .create();
        mRestartDialog.show();
    }

    public void showQrCodeDialog() {
        String deviceId = mPreferences.getString(Constants.PREF_LOCAL_DEVICE_ID, "");
        if (TextUtils.isEmpty(deviceId)) {
            Toast.makeText(this, R.string.could_not_access_deviceid, Toast.LENGTH_SHORT).show();
            return;
        }
        RestApi restApi = getApi();
        List<Device> devices = mConfig.getDevices(restApi, true);
        String deviceName = "";

        for (Device d : devices) {
            if (d.deviceID.equals(deviceId)) {
                deviceName = d.getDisplayName();
                break;
            }
        }

        DeviceIdDialogFragment.Companion.show(
                getSupportFragmentManager(),
                deviceName.trim(),
                deviceId,
                true
        );
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        return mDrawerToggle.onOptionsItemSelected(item) || super.onOptionsItemSelected(item);
    }

    /**
     * Handles drawer opened and closed events, toggling option menu state.
     */
    private static class Toggle extends ActionBarDrawerToggle {

        private final DrawerFragment drawerFragment;

        public Toggle(AppCompatActivity activity, DrawerLayout drawerLayout, DrawerFragment drawerFragment) {
            super(activity, drawerLayout, R.string.open_main_menu, R.string.close_main_menu);
            setDrawerIndicatorEnabled(false);
            this.drawerFragment = drawerFragment;
        }

        @Override
        public void onDrawerOpened(View drawerView) {
            super.onDrawerOpened(drawerView);
            drawerFragment.drawerOpened();
        }

        @Override
        public void onDrawerSlide(View drawerView, float slideOffset) {
            super.onDrawerSlide(drawerView, 0);
        }
    }

    /**
     * Closes the drawer. Use when navigating away from activity.
     */
    public void closeDrawer() {
        mDrawerLayout.closeDrawer(GravityCompat.START);
    }

    /**
     * Toggles the drawer on menu button press.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (!mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
                mDrawerLayout.openDrawer(GravityCompat.START);
            } else {
                closeDrawer();
            }
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
            closeDrawer();
            return true;
        }
        return super.onKeyDown(keyCode, e);
    }

    /**
     * Displays dialog asking user to accept/deny usage reporting.
     */
    private void showUsageReportingDialog(RestApi restApi) {
        Log.v(TAG, "showUsageReportingDialog triggered.");
        final DialogInterface.OnClickListener listener = (dialog, which) -> {
            try {
                switch (which) {
                    case DialogInterface.BUTTON_POSITIVE:
                        restApi.setUsageReporting(true);
                        restApi.sendConfig();
                        break;
                    case DialogInterface.BUTTON_NEGATIVE:
                        restApi.setUsageReporting(false);
                        restApi.sendConfig();
                        break;
                    case DialogInterface.BUTTON_NEUTRAL:
                        final Intent intent = new Intent(MainActivity.this, WebViewActivity.class);
                        intent.putExtra(WebViewActivity.EXTRA_WEB_URL, getString(R.string.syncthing_usage_stats_url));
                        startActivity(intent);
                        break;
                }
            } catch (Exception e) {
                Log.e(TAG, "showUsageReportingDialog:OnClickListener", e);
            }
        };

        restApi.getUsageReport(report -> {
            @SuppressLint("InflateParams")
            View v = LayoutInflater.from(MainActivity.this)
                    .inflate(R.layout.dialog_usage_reporting, null);
            TextView tv = v.findViewById(R.id.example);
            tv.setText(report);
            Util.dismissDialogSafe(mUsageReportingDialog, MainActivity.this);
            mUsageReportingDialog = new AlertDialog.Builder(MainActivity.this)
                    .setTitle(R.string.usage_reporting_dialog_title)
                    .setView(v)
                    .setPositiveButton(R.string.yes, listener)
                    .setNegativeButton(R.string.no, listener)
                    .setNeutralButton(R.string.open_website, listener)
                    .show();
        });
    }

    // The timer is periodically triggering while the user is looking at the UI.
    private void onTimerEvent() {
        refreshGuardian();
        updateTotalSyncProgressBar();
    }

    @SuppressLint("SetTextI18n")
    private void updateTotalSyncProgressBar() {
        View topRelTotalSyncProgress = (View) findViewById(R.id.topRelTotalSyncProgress);
        ProgressBar pbTotalSyncComplete = (ProgressBar) findViewById(R.id.pbTotalSyncComplete);
        TextView tvTotalSyncComplete = (TextView) findViewById(R.id.tvTotalSyncComplete);
        if (topRelTotalSyncProgress == null ||
                pbTotalSyncComplete == null ||
                tvTotalSyncComplete == null) {
            return;
        }

        RestApi restApi = getApi();
        if (restApi == null || !restApi.isConfigLoaded()) {
            topRelTotalSyncProgress.setVisibility(View.GONE);
            return;
        }

        int totalSyncCompletePercent = restApi.getTotalSyncCompletion();
        Boolean showTotalSyncProgress = (
                (mSyncthingServiceState == SyncthingService.State.ACTIVE) &&
                (totalSyncCompletePercent != -1)
        );
        if (!showTotalSyncProgress) {
            topRelTotalSyncProgress.setVisibility(View.GONE);
            return;
        }
        topRelTotalSyncProgress.setVisibility(View.VISIBLE);
        pbTotalSyncComplete.setProgress(totalSyncCompletePercent);
        tvTotalSyncComplete.setText(Integer.toString(totalSyncCompletePercent));
    }

    /**
     * Updates the visibility of the exit FAB based on service configuration.
     * FAB is hidden when app is configured to run as a service to avoid confirmation dialogs.
     */
     private void updateExitFabVisibility() {
        if (mExitFab != null && mPreferences != null) {
            boolean runAsService = mPreferences.getBoolean(Constants.PREF_START_SERVICE_ON_BOOT, false);
            boolean showQuickExitButton = mPreferences.getBoolean(Constants.PREF_SHOW_QUICK_EXIT_BUTTON, true);
            mExitFab.setVisibility(runAsService || !showQuickExitButton ? View.GONE : View.VISIBLE);
        }
    }

    /**
     * Exits the application by stopping the service and finishing the activity.
     * This method is called directly from the FAB since it's only visible when safe to exit.
     * Also called from drawer's exit button
     */
    public void doExit() {
        if (isFinishing()) {
            return;
        }
        Log.i(TAG, "Exiting app on user request");
        stopService(new Intent(this, SyncthingService.class));
        finishAndRemoveTask();
    }

    private void LogV(String logMessage) {
        if (ENABLE_VERBOSE_LOG) {
            Log.v(TAG, logMessage);
        }
    }

}
