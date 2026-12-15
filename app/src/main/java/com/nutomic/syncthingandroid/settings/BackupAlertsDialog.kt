package com.nutomic.syncthingandroid.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.nutomic.syncthingandroid.smsbackup.BackupAlerts
import com.nutomic.syncthingandroid.smsbackup.SmsBackupScheduler

@Composable
fun BackupAlertsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val enabled = remember { mutableStateListOf<Boolean>().apply { repeat(3) { add(BackupAlerts.enabled(context, it)) } } }
    val days = remember { mutableStateListOf<String>().apply { repeat(3) { add(BackupAlerts.days(context, it).toString()) } } }
    val valid = days.indices.all { !enabled[it] || (days[it].toIntOrNull() ?: 0) in 1..3650 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Backup notifications") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Notify when no successful server folder synchronization has been observed for the selected number of days. Each alert fires once until synchronization resumes.")
                repeat(3) { i ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = enabled[i], onCheckedChange = { enabled[i] = it })
                        Spacer(Modifier.width(8.dp))
                        OutlinedTextField(
                            value = days[i], onValueChange = { days[i] = it.filter(Char::isDigit).take(4) },
                            label = { Text("Alert ${i + 1}: days") },
                            enabled = enabled[i], singleLine = true,
                            isError = enabled[i] && (days[i].toIntOrNull() ?: 0) !in 1..3650,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Text("Android notification permission must be enabled.")
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = {
            repeat(3) { i -> BackupAlerts.save(context, i, enabled[i], days[i].toIntOrNull()?.coerceIn(1,3650) ?: BackupAlerts.days(context,i)) }
            SmsBackupScheduler.scheduleIfEnabled(context)
            BackupAlerts.check(context)
            onDismiss()
        }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
