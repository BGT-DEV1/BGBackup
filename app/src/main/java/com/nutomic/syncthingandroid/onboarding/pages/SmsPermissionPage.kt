package com.nutomic.syncthingandroid.onboarding.pages

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.nutomic.syncthingandroid.onboarding.OnboardingIcon
import com.nutomic.syncthingandroid.onboarding.OnboardingScaffold
import com.nutomic.syncthingandroid.onboarding.OnboardingUiState

@Composable
fun SmsPermissionPage(
    uiState: OnboardingUiState,
    pageIndex: Int,
    requestTvFocus: Boolean,
    onBack: () -> Unit,
    onGrant: () -> Unit,
    onFinish: () -> Unit,
) {
    val contactsLauncher = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    OnboardingScaffold(
        icon = OnboardingIcon.Vector(Icons.Outlined.Notifications),
        title = "SMS and MMS backup",
        description = if (uiState.hasSmsPermission)
            "SMS access granted. Finish to enable message backup to your configured server."
        else "Optional: allow SMS access to back up messages and MMS attachments to your configured server. Android App Info will open after the permission request. Under Permissions, allow SMS if available. If Android restricts the permission, check the App Info menu for Allow restricted settings, if offered. Return here to finish or skip.",
        pageIndex = pageIndex,
        pageCount = uiState.pages.size,
        nextLabel = if (uiState.hasSmsPermission) "Enable and finish" else "Skip",
        nextEnabled = true,
        requestTvFocus = requestTvFocus,
        onBack = onBack,
        onNext = onFinish,
        action = {
            androidx.compose.foundation.layout.Column {
            Button(onClick = onGrant) {
                Text(if (uiState.hasSmsPermission) "Open app settings" else "Grant SMS permission")
            }
            Button(onClick = { contactsLauncher.launch(android.Manifest.permission.READ_CONTACTS) }) { Text("Allow contact backup (optional)") }
            }
        },
    )
}
