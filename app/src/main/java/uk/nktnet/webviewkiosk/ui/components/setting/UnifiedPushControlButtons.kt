package uk.nktnet.webviewkiosk.ui.components.setting

import android.content.ClipData
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.unifiedpush.UnifiedPushEndpoint
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.managers.UnifiedPushManager
import uk.nktnet.webviewkiosk.ui.components.common.SystemSafeAlertDialog as AlertDialog
import uk.nktnet.webviewkiosk.utils.normaliseInfoText

@Composable
fun UnifiedPushControlButtons() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val userSettings = remember { UserSettings(context) }
    val systemSettings = remember { SystemSettings(context) }

    var savedDistributor by remember {
        mutableStateOf(UnifiedPushManager.getSavedDistributor(context))
    }
    var ackDistributor by remember {
        mutableStateOf(UnifiedPushManager.getAckDistributor(context))
    }
    var endpoint by remember {
        mutableStateOf(systemSettings.unifiedpushEndpoint)
    }
    var expanded by remember { mutableStateOf(false) }
    var showValuesCheckbox by remember { mutableStateOf(false) }

    var showUnregisterConfirm by remember { mutableStateOf(false) }
    var redactTarget by remember { mutableStateOf<UnifiedPushEndpoint?>(null) }
    var saving by remember { mutableStateOf(false) }

    val isRedacted = endpoint?.redacted == true
    val showValues = isRedacted || showValuesCheckbox

    suspend fun trySaveEndpoint(save: suspend () -> Unit): Boolean {
        return try {
            save()
            true
        } catch (_: IOException) {
            ToastManager.show(
                context,
                context.getString(R.string.ui_settings_commit_failed),
            )
            false
        }
    }

    LaunchedEffect(Unit) {
        var failedRemoval: UnifiedPushEndpoint? = null
        while (true) {
            delay(1000.milliseconds)
            savedDistributor = UnifiedPushManager.getSavedDistributor(context)
            ackDistributor = UnifiedPushManager.getAckDistributor(context)
            val saved = systemSettings.unifiedpushEndpoint
            if (ackDistributor.isNullOrBlank() && saved != null) {
                // Avoid an endless save and toast loop if storage is unavailable.
                // A new registration or reopening the screen permits another try.
                if (saved != failedRemoval && !saving) {
                    val success = trySaveEndpoint {
                        UnifiedPushManager.clearUnacknowledgedEndpoint(
                            systemSettings,
                            saved,
                        )
                    }
                    // A skipped stale poll is safe to retry on the next tick.
                    if (!success) {
                        failedRemoval = saved
                    }
                }
                endpoint = systemSettings.unifiedpushEndpoint
            } else {
                failedRemoval = null
                endpoint = saved
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier =
                Modifier.fillMaxWidth()
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outline,
                        shape = MaterialTheme.shapes.small,
                    ),
            shape = MaterialTheme.shapes.small,
            tonalElevation = 1.dp,
        ) {
            Column(
                modifier =
                    Modifier.animateContentSize()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val status =
                    when {
                        savedDistributor.isNullOrBlank() -> ""
                        savedDistributor != ackDistributor -> " (pending)"
                        else ->
                            if (endpoint?.temporary ?: false) {
                                " (ready, temporary)"
                            } else {
                                " (ready)"
                            }
                    }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text =
                                stringResource(R.string.ui_distributorvalue, status),
                            style =
                                MaterialTheme.typography.titleSmall.copy(
                                    fontWeight = FontWeight.Bold,
                                ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(2.dp))
                        SelectionContainer {
                            Text(
                                text =
                                    savedDistributor
                                        ?: stringResource(R.string.ui_none),
                                style =
                                    MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    IconButton(onClick = { expanded = !expanded }) {
                        Icon(
                            painter =
                                painterResource(
                                    if (expanded) {
                                        R.drawable.keyboard_arrow_up_24
                                    } else {
                                        R.drawable.keyboard_arrow_down_24
                                    },
                                ),
                            contentDescription = null,
                        )
                    }
                }

                if (expanded) {
                    HorizontalDivider(Modifier.padding(top = 6.dp, bottom = 12.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        InfoRow(
                            label = stringResource(R.string.ui_endpoint_url),
                            value = endpoint?.url,
                            showValues = showValues,
                        )
                        InfoRow(
                            label = stringResource(R.string.ui_endpoint_public_key),
                            value = endpoint?.pubKeySet?.pubKey,
                            showValues = showValues,
                        )
                        InfoRow(
                            label = stringResource(R.string.ui_endpoint_auth_secret),
                            value = endpoint?.pubKeySet?.auth,
                            showValues = showValues,
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                enabled = !saving && endpoint != null && !isRedacted,
                                colors =
                                    ButtonDefaults.textButtonColors(
                                        contentColor =
                                            MaterialTheme.colorScheme.error,
                                    ),
                                onClick = { redactTarget = endpoint },
                            ) {
                                Text(stringResource(R.string.ui_redact))
                            }

                            Spacer(modifier = Modifier.weight(1f))

                            Checkbox(
                                enabled = !isRedacted,
                                checked = isRedacted || showValuesCheckbox,
                                onCheckedChange = { showValuesCheckbox = it },
                            )
                            Text(
                                text = stringResource(R.string.ui_show_values),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier =
                                    Modifier.clickable(
                                        indication = null,
                                        interactionSource =
                                            remember { MutableInteractionSource() },
                                    ) {
                                        if (!isRedacted) {
                                            showValuesCheckbox = !showValuesCheckbox
                                        }
                                    },
                            )
                        }
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(
                enabled = !saving,
                onClick = { showUnregisterConfirm = true },
                modifier = Modifier.weight(1f),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
            ) {
                Text(stringResource(R.string.ui_unregister))
            }
            Button(
                enabled = !saving,
                onClick = { UnifiedPushManager.register(context) },
                modifier = Modifier.weight(1f),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
            ) {
                Text(stringResource(R.string.ui_register))
            }
        }

        if (showUnregisterConfirm) {
            AlertDialog(
                onDismissRequest = { showUnregisterConfirm = false },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showUnregisterConfirm = false
                            saving = true
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    UnifiedPushManager.unregister(context)
                                    endpoint = systemSettings.unifiedpushEndpoint
                                } finally {
                                    saving = false
                                }
                            }
                        },
                    ) {
                        Text(
                            stringResource(R.string.ui_unregister),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showUnregisterConfirm = false }) {
                        Text(stringResource(R.string.ui_cancel))
                    }
                },
                title = {
                    Text(stringResource(R.string.ui_unregister))
                },
                text = {
                    Text(
                        normaliseInfoText(
                            stringResource(
                                R.string.ui_unifiedpush_unregister_confirmation,
                                userSettings.unifiedPushDistributor,
                                UnifiedPushManager.getInstance(context),
                            ),
                        ),
                    )
                },
            )
        }

        redactTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { redactTarget = null },
                confirmButton = {
                    TextButton(
                        onClick = {
                            redactTarget = null
                            saving = true
                            showValuesCheckbox = false
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    trySaveEndpoint {
                                        systemSettings.replaceEndpoint(
                                            target,
                                            UnifiedPushEndpoint.createRedactEndpoint(
                                                target.temporary,
                                            ),
                                        )
                                    }
                                    endpoint = systemSettings.unifiedpushEndpoint
                                } finally {
                                    saving = false
                                }
                            }
                        },
                    ) {
                        Text(
                            stringResource(R.string.ui_redact),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { redactTarget = null }) {
                        Text(stringResource(R.string.ui_cancel))
                    }
                },
                title = {
                    Text(stringResource(R.string.ui_redact))
                },
                text = {
                    Text(
                        normaliseInfoText(
                            stringResource(
                                R.string.ui_unifiedpush_redact_confirmation,
                                stringResource(R.string.app_name),
                            ),
                        ),
                    )
                },
            )
        }
    }
}

@Composable
private fun InfoRow(
    label: String,
    value: String?,
    showValues: Boolean,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val displayValue =
        if (value.isNullOrEmpty()) {
            stringResource(R.string.ui_none)
        } else if (!showValues) {
            "*".repeat(value.length)
        } else {
            value
        }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectionContainer {
                Text(
                    text = displayValue,
                    style =
                        MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow =
                        if (showValues) {
                            TextOverflow.Ellipsis
                        } else {
                            TextOverflow.Clip
                        },
                )
            }
        }

        IconButton(
            enabled = !value.isNullOrBlank(),
            modifier = Modifier.size(24.dp),
            onClick = {
                scope.launch {
                    val clipData = ClipData.newPlainText(label, value)
                    clipboard.setClipEntry(clipData.toClipEntry())
                }
            },
        ) {
            Icon(
                painter = painterResource(R.drawable.baseline_content_copy_24),
                contentDescription = null,
            )
        }
    }
}
