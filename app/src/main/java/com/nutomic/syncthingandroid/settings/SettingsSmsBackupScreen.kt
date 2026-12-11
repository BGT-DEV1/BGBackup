package com.nutomic.syncthingandroid.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateUtils
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.navigation3.runtime.EntryProviderScope
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.rememberPermissionState
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.smsbackup.SmsBackupScheduler
import com.nutomic.syncthingandroid.smsbackup.SmsMmsBackupExporter
import me.zhanghai.compose.preference.Preference
import me.zhanghai.compose.preference.PreferenceCategory
import me.zhanghai.compose.preference.SwitchPreference
import me.zhanghai.compose.preference.rememberPreferenceState

fun EntryProviderScope<SettingsRoute>.settingsSmsBackupEntry() {
    entry<SettingsRoute.SmsBackup> {
        SettingsSmsBackupScreen()
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun SettingsSmsBackupScreen() {
    val context = LocalContext.current

    var enabled by rememberPreferenceState(Constants.PREF_SMS_BACKUP_ENABLED, false)
    val lastRunTime by rememberPreferenceState(Constants.PREF_SMS_BACKUP_LAST_RUN_TIME, 0L)
    val lastSuccess by rememberPreferenceState(Constants.PREF_SMS_BACKUP_LAST_SUCCESS, false)
    val lastMessage by rememberPreferenceState(Constants.PREF_SMS_BACKUP_LAST_MESSAGE, "")
    val lastSmsCount by rememberPreferenceState(Constants.PREF_SMS_BACKUP_LAST_SMS_COUNT, 0)
    val lastMmsCount by rememberPreferenceState(Constants.PREF_SMS_BACKUP_LAST_MMS_COUNT, 0)

    var isRunning by remember { mutableStateOf(false) }

    val permissionState = rememberPermissionState(Manifest.permission.READ_SMS) { isGranted ->
        if (isGranted) {
            enabled = true
            isRunning = true
            SmsBackupScheduler.runNowAndSchedule(context) { isRunning = false }
        }
    }
    val isPermissionGranted = permissionState.status == PermissionStatus.Granted

    fun triggerBackupNow() {
        isRunning = true
        SmsBackupScheduler.runNowAndSchedule(context) { isRunning = false }
    }

    SettingsScaffold(
        title = stringResource(R.string.sms_backup_title),
        description = stringResource(R.string.sms_backup_summary),
    ) {
        if (!isPermissionGranted) {
            item {
                PreferenceCategory(title = { Text(stringResource(R.string.sms_backup_title)) })
            }
            item {
                Preference(
                    title = { Text(stringResource(R.string.sms_backup_grant_permission)) },
                    summary = { Text(stringResource(R.string.sms_backup_permission_rationale)) },
                    onClick = { permissionState.launchPermissionRequest() },
                )
            }
            item {
                Preference(
                    title = { Text(stringResource(R.string.sms_backup_open_app_settings)) },
                    summary = { Text(stringResource(R.string.sms_backup_permission_denied)) },
                    onClick = {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", context.packageName, null)
                        }
                        context.startActivity(intent)
                    },
                )
            }
        } else {
            item {
                PreferenceCategory(title = { Text(stringResource(R.string.sms_backup_title)) })
            }
            item {
                SwitchPreference(
                    title = { Text(stringResource(R.string.sms_backup_enable_title)) },
                    summary = {
                        Text(
                            stringResource(
                                R.string.sms_backup_enable_summary,
                                SmsMmsBackupExporter.getBackupZipFile().absolutePath
                            )
                        )
                    },
                    value = enabled,
                    onValueChange = { newValue ->
                        enabled = newValue
                        if (newValue) {
                            isRunning = true
                            SmsBackupScheduler.runNowAndSchedule(context) { isRunning = false }
                        } else {
                            SmsBackupScheduler.cancel(context)
                        }
                    },
                )
            }
            item {
                Preference(
                    title = { Text(stringResource(R.string.sms_backup_back_up_now)) },
                    summary = {
                        Text(
                            if (isRunning) {
                                stringResource(R.string.sms_backup_backing_up)
                            } else {
                                backupStatusSummary(context, lastRunTime, lastSuccess, lastMessage, lastSmsCount, lastMmsCount)
                            }
                        )
                    },
                    enabled = enabled && !isRunning,
                    onClick = { triggerBackupNow() },
                )
            }
            item {
                Preference(
                    title = { Text(stringResource(R.string.sms_backup_location_title)) },
                    summary = { Text(SmsMmsBackupExporter.getBackupZipFile().absolutePath) },
                    enabled = false,
                    onClick = {},
                )
            }
        }
    }
}

private fun backupStatusSummary(
    context: Context,
    lastRunTime: Long,
    lastSuccess: Boolean,
    lastMessage: String,
    smsCount: Int,
    mmsCount: Int,
): String {
    if (lastRunTime == 0L) {
        return context.getString(R.string.sms_backup_status_never)
    }
    val relativeTime = DateUtils.getRelativeTimeSpanString(lastRunTime).toString()
    return if (lastSuccess) {
        context.getString(R.string.sms_backup_status_success, relativeTime, smsCount, mmsCount)
    } else {
        context.getString(R.string.sms_backup_status_failed, lastMessage)
    }
}
