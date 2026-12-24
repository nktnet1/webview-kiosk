package uk.nktnet.webviewkiosk.ui.components.setting.dialog

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.data.AdminAppInfo
import uk.nktnet.webviewkiosk.managers.AppFlowManager
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.ui.components.apps.AppIcon
import uk.nktnet.webviewkiosk.ui.components.common.SystemSafeAlertDialog as AlertDialog

@RequiresApi(Build.VERSION_CODES.P)
@Composable
fun DeviceAdminReceiverListDialog(
    showDialog: Boolean,
    onDismiss: () -> Unit,
) {
    if (!showDialog) {
        return
    }

    val context = LocalContext.current
    var selectedApp by remember { mutableStateOf<AdminAppInfo?>(null) }
    var showConfirmDialog by remember { mutableStateOf(false) }

    var apps by remember { mutableStateOf<List<AdminAppInfo>>(emptyList()) }
    var progress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        AppFlowManager.getDeviceAdminReceiversFlow(context).collect { state ->
            apps = apps + state.apps
            progress = state.progress
        }
    }

    BaseAppListDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.ui_transfer_ownership),
        apps = apps,
        progress = progress,
        getDescription = { it.admin.className },
        getKey = { it.admin.className },
        appFilter = { app, query ->
            (app.name.contains(query, ignoreCase = true) ||
                app.admin.className.contains(query, ignoreCase = true)) &&
                (app.packageName != context.packageName)
        },
        onSelectApp = {
            selectedApp = it
            showConfirmDialog = true
        },
    )

    ConfirmTransferDialog(
        show = showConfirmDialog,
        selectedAdminReceiver = selectedApp,
        onDismiss = {
            showConfirmDialog = false
            selectedApp = null
        },
        onConfirm = {
            showConfirmDialog = false
            selectedApp = null
            onDismiss()
        },
    )
}

@RequiresApi(Build.VERSION_CODES.P)
@Composable
private fun ConfirmTransferDialog(
    show: Boolean,
    selectedAdminReceiver: AdminAppInfo?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (!show || selectedAdminReceiver == null) {
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var transferring by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(selectedAdminReceiver.icon, modifier = Modifier.size(40.dp))
                Spacer(Modifier.width(12.dp))
                Text(
                    selectedAdminReceiver.name,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        },
        text = {
            Column(
                modifier =
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            ) {
                Text(
                    stringResource(
                        R.string
                            .ui_are_you_sure_you_want_to_transfer_ownership_to_value,
                        selectedAdminReceiver.name,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    stringResource(R.string.ui_this_action_cannot_be_undone),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(14.dp))
                HorizontalDivider()
                Spacer(Modifier.height(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AdminLabelValueRow(
                        stringResource(R.string.ui_app),
                        selectedAdminReceiver.name,
                    )
                    AdminLabelValueRow(
                        stringResource(R.string.ui_package),
                        selectedAdminReceiver.packageName,
                    )
                    AdminLabelValueRow(
                        stringResource(R.string.ui_receiver),
                        selectedAdminReceiver.admin.className,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !transferring,
                onClick = {
                    if (
                        !AuthenticationManager.canSaveSettings(UserSettings(context))
                    ) {
                        return@TextButton
                    }
                    if (transferring) {
                        return@TextButton
                    }
                    transferring = true
                    scope.launch {
                        try {
                            val transferred = DeviceOwnerManager.withPolicy {
                                if (
                                    !AuthenticationManager
                                        .hasSettingsWritePermission(
                                            UserSettings(context),
                                        )
                                ) {
                                    return@withPolicy false
                                }
                                check(
                                    DeviceOwnerManager.getCapabilities(context)
                                        .transferOwnership,
                                ) {
                                    context.getString(
                                        R.string
                                            .ui_error_owner_permission_is_not_granted,
                                    )
                                }
                                val dpm =
                                    context.getSystemService(
                                        Context.DEVICE_POLICY_SERVICE,
                                    ) as DevicePolicyManager
                                dpm.transferOwnership(
                                    DeviceOwnerManager.DAR,
                                    selectedAdminReceiver.admin,
                                    null,
                                )
                                DeviceOwnerManager.initBlocking(
                                    context.applicationContext,
                                )
                                true
                            }
                            if (transferred) {
                                onConfirm()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ToastManager.show(
                                context,
                                context.getString(
                                    R.string.ui_error_value,
                                    e.message,
                                ),
                            )
                        } finally {
                            transferring = false
                        }
                    }
                },
            ) {
                Text(
                    stringResource(R.string.ui_transfer),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_cancel))
            }
        },
    )
}

@Composable
private fun AdminLabelValueRow(label: String, value: String) {
    Row {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(3f),
        )
    }
}
