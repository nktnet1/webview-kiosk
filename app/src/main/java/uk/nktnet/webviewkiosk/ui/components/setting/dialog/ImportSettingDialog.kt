package uk.nktnet.webviewkiosk.ui.components.setting.dialog

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.ui.components.common.SystemSafeDialog as Dialog
import uk.nktnet.webviewkiosk.utils.updateDeviceSettings

private const val MAX_IMPORT_FILE_BYTES = 1024 * 1024

private fun readBoundedText(
    context: android.content.Context,
    stream: java.io.InputStream,
): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var totalBytes = 0

    while (true) {
        val bytesRead = stream.read(buffer)
        if (bytesRead < 0) {
            break
        }

        totalBytes += bytesRead
        require(totalBytes <= MAX_IMPORT_FILE_BYTES) {
            context.getString(R.string.ui_settings_file_exceeds_the_1_mib_limit)
        }
        output.write(buffer, 0, bytesRead)
    }

    return output.toString(Charsets.UTF_8.name())
}

enum class ImportTab {
    Base64,
    JSON,
}

@Composable
fun ImportSettingsDialog(
    showDialog: Boolean,
    onDismiss: () -> Unit,
) {
    if (!showDialog) {
        return
    }

    val context = LocalContext.current
    val userSettings = remember { UserSettings(context) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val activityScope = LocalLifecycleOwner.current.lifecycleScope

    var importError by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }
    var selectedTab by remember { mutableStateOf(ImportTab.Base64) }
    val tabs = ImportTab.entries.toTypedArray()
    val pendingRequest = remember { mutableStateOf<Any?>(null) }
    var saving by remember { mutableStateOf(false) }
    val enabled = pendingRequest.value == null && !saving
    val promptTitle = stringResource(R.string.ui_authentication_required)
    val promptDescription =
        stringResource(R.string.ui_please_reauthenticate_to_import_settings)

    fun dismiss() {
        if (saving) {
            return
        }
        AuthenticationManager.cancelReauthentication(pendingRequest.value)
        pendingRequest.value = null
        onDismiss()
    }

    fun showVerificationError(message: Int) {
        ToastManager.show(context, context.getString(message))
    }

    fun applyImport(text: String, tab: ImportTab) {
        if (saving) {
            return
        }
        val approved =
            AuthenticationManager.captureSettingsWriteApproval(userSettings)
                ?: return
        saving = true
        activityScope.launch {
            val success =
                try {
                    if (tab == ImportTab.Base64) {
                        userSettings.importBase64(text, approved)
                    } else {
                        userSettings.importJson(text, approved)
                    }
                } catch (e: IOException) {
                    Log.e(
                        Constants.APP_SCHEME,
                        "Could not save imported settings",
                        e,
                    )
                    ToastManager.show(
                        context,
                        context.getString(R.string.ui_settings_commit_failed),
                    )
                    return@launch
                } finally {
                    saving = false
                }
            if (success) {
                ToastManager.show(
                    context,
                    context.getString(R.string.ui_imported_settings_successfully),
                )
                dismiss()
                updateDeviceSettings(context)
            } else if (approved()) {
                importError = true
                ToastManager.show(
                    context,
                    context.getString(
                        if (tab == ImportTab.Base64) {
                            R.string
                                .ui_failed_to_import_base64_you_may_need_to_switch_tabs
                        } else {
                            R.string
                                .ui_failed_to_import_json_you_may_need_to_switch_tabs
                        },
                    ),
                )
            } else {
                showVerificationError(R.string.ui_settings_auth_verification_failed)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            AuthenticationManager.cancelReauthentication(pendingRequest.value)
        }
    }

    val fileLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri != null) {
                scope.launch {
                    try {
                        val loadedText =
                            withContext(Dispatchers.IO) {
                                context.contentResolver.openInputStream(uri)?.use {
                                    readBoundedText(context, it)
                                }
                                    ?: error(
                                        context.getString(
                                            R.string
                                                .ui_unable_to_open_selected_settings_file,
                                        ),
                                    )
                            }
                        importText = loadedText
                        importError = false
                        ToastManager.show(
                            context,
                            context.getString(R.string.ui_loaded_file_successfully),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        importError = true
                        Log.e(
                            Constants.APP_SCHEME,
                            "Loading imported file failed",
                            e,
                        )
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string.ui_failed_to_read_file_value,
                                e.message,
                            ),
                        )
                    }
                }
            }
        }

    Dialog(onDismissRequest = ::dismiss) {
        Surface(
            tonalElevation = 6.dp,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier =
                    Modifier.fillMaxWidth().heightIn(max = 600.dp).padding(16.dp),
            ) {
                Text(
                    text = stringResource(R.string.ui_import_settings),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp),
                )

                if (saving) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                PrimaryTabRow(selectedTabIndex = selectedTab.ordinal) {
                    tabs.forEach { tab ->
                        Tab(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            enabled = enabled,
                            text = { Text(tab.name) },
                            selectedContentColor = MaterialTheme.colorScheme.primary,
                            unselectedContentColor =
                                MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                Column(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    OutlinedTextField(
                        value = importText,
                        enabled = enabled,
                        onValueChange = {
                            importText = it
                            importError = false
                        },
                        placeholder = {
                            Text(
                                if (selectedTab == ImportTab.Base64) {
                                    stringResource(
                                        R.string.ui_paste_your_base64_config_string,
                                    )
                                } else {
                                    stringResource(
                                        R.string.ui_paste_your_json_string,
                                    )
                                },
                            )
                        },
                        isError = importError,
                        minLines = 4,
                        maxLines = 14,
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(top = 8.dp)
                                .verticalScroll(rememberScrollState()),
                    )

                    Spacer(Modifier.height(2.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            onClick = { importText = "" },
                            enabled = enabled,
                        ) {
                            Icon(
                                painter =
                                    painterResource(R.drawable.baseline_clear_24),
                                contentDescription =
                                    stringResource(R.string.ui_clear),
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                        IconButton(
                            enabled = enabled,
                            onClick = submit@{
                                    if (
                                        !AuthenticationManager.canSaveSettings(
                                            userSettings,
                                        )
                                    ) {
                                        return@submit
                                    }
                                    scope.launch {
                                        val clipEntry = clipboard.getClipEntry()
                                        importText =
                                            clipEntry
                                                ?.clipData
                                                ?.getItemAt(0)
                                                ?.text
                                                ?.toString() ?: ""
                                    }
                                },
                        ) {
                            Icon(
                                painter =
                                    painterResource(
                                        R.drawable.outline_content_paste_24,
                                    ),
                                contentDescription =
                                    stringResource(R.string.ui_paste),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        enabled = enabled,
                        onClick = {
                            try {
                                fileLauncher.launch(
                                    arrayOf("text/plain", "application/json"),
                                )
                                AuthenticationManager.bypassAuthForWindow()
                            } catch (e: Exception) {
                                Log.e(
                                    Constants.APP_SCHEME,
                                    "Failed to launch file picker for import",
                                    e,
                                )
                                ToastManager.show(
                                    context,
                                    context.getString(
                                        R.string.ui_error_value,
                                        e.message,
                                    ),
                                )
                            }
                        },
                        colors =
                            ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.tertiary,
                            ),
                    ) {
                        Text(stringResource(R.string.ui_from_file))
                    }

                    Row {
                        TextButton(
                            enabled = !saving,
                            onClick = ::dismiss,
                            colors =
                                ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                        ) {
                            Text(stringResource(R.string.ui_cancel))
                        }

                        Spacer(Modifier.width(8.dp))

                        TextButton(
                            enabled = enabled,
                            onClick = {
                                // Authenticate the exact snapshot that will be
                                // applied.
                                val text = importText
                                val tab = selectedTab
                                if (
                                    !userSettings
                                        .manualImportNeedsSettingsReauthentication(
                                            text,
                                            tab == ImportTab.Base64,
                                        )
                                ) {
                                    applyImport(text, tab)
                                } else {
                                    when (
                                        val request =
                                            AuthenticationManager
                                                .requestReauthentication(
                                                    title = promptTitle,
                                                    description = promptDescription,
                                                    onVerificationFailed = { failure
                                                        ->
                                                        if (
                                                            failure ==
                                                                AuthenticationManager
                                                                    .ReauthenticationFailure
                                                                    .ENDED
                                                        ) {
                                                            pendingRequest.value =
                                                                null
                                                        }
                                                        showVerificationError(
                                                            R.string
                                                                .ui_settings_auth_verification_failed,
                                                        )
                                                    },
                                                    onAuthenticated = {
                                                        pendingRequest.value = null
                                                        applyImport(text, tab)
                                                    },
                                                )
                                    ) {
                                        is AuthenticationManager.ReauthenticationRequest.Started -> {
                                            pendingRequest.value = request.token
                                        }
                                        AuthenticationManager.ReauthenticationRequest
                                            .Busy -> {
                                            showVerificationError(
                                                R.string
                                                    .ui_authentication_already_in_progress,
                                            )
                                        }
                                        AuthenticationManager.ReauthenticationRequest
                                            .NoCredentials -> {
                                            showVerificationError(
                                                R.string
                                                    .ui_authentication_not_configured,
                                            )
                                        }
                                        AuthenticationManager.ReauthenticationRequest
                                            .Unavailable -> {
                                            showVerificationError(
                                                R.string
                                                    .ui_authentication_unavailable,
                                            )
                                        }
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(R.string.ui_import))
                        }
                    }
                }
            }
        }
    }
}
