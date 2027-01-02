package uk.nktnet.webviewkiosk.ui.components.setting.fields

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.ui.components.common.DropdownSelector
import uk.nktnet.webviewkiosk.ui.components.setting.dialog.GenericSettingFieldDialog
import uk.nktnet.webviewkiosk.ui.screens.settingDefinition

@Composable
fun <T> DropdownSettingFieldItem(
    settingKey: String,
    label: String = stringResource(settingDefinition(settingKey).titleRes),
    infoText: String = stringResource(settingDefinition(settingKey).descriptionRes),
    options: List<T>,
    initialValue: T,
    restricted: Boolean,
    disabledReason: String? = null,
    extraContent: (@Composable ((setValue: (T) -> Unit) -> Unit))? = null,
    extraContentForValue: (@Composable (T) -> Unit)? = null,
    validator: (value: T) -> Boolean = { true },
    validationMessage: String? = null,
    onSave: (T) -> Unit = {},
    persist: (suspend (T) -> Boolean)? = null,
    // Optional deferred approval (e.g. a fresh credential prompt). The value
    // is committed only if the callback invokes approve.
    requestSaveApproval: ((T, approve: () -> Unit) -> Unit)? = null,
    onDialogDismiss: () -> Unit = {},
    itemText: @Composable (T) -> String,
) {
    val context = LocalContext.current
    val userSettings = remember(context) { UserSettings(context) }
    var saving by remember { mutableStateOf(false) }
    val canEdit = !restricted && disabledReason == null && !saving
    var showDialog by remember { mutableStateOf(false) }
    var value by remember { mutableStateOf(initialValue) }
    var draftValue by remember { mutableStateOf(initialValue) }
    var draftError by remember { mutableStateOf(false) }
    var approvalGeneration by remember { mutableLongStateOf(0L) }

    GenericSettingFieldItem(
        settingKey = settingKey,
        label = label,
        value = itemText(value),
        restricted = restricted,
        disabledReason = disabledReason,
        onClick = {
            draftValue = value
            draftError = !validator(value)
            approvalGeneration++
            showDialog = true
        },
    ) {
        Text(
            text = itemText(value),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (showDialog) {
        val scope = rememberCoroutineScope()
        GenericSettingFieldDialog(
            title = label,
            infoText = infoText,
            onDismiss = {
                if (!saving) {
                    approvalGeneration++
                    onDialogDismiss()
                    showDialog = false
                }
            },
            settingKey = settingKey,
            restricted = restricted,
            disabledReason = disabledReason,
            saving = saving,
            onSave = {
                if (canEdit && !saving && !draftError) {
                    val requestedValue = draftValue
                    val generation = ++approvalGeneration
                    val approve = {
                        if (
                            showDialog &&
                                generation == approvalGeneration &&
                                draftValue == requestedValue &&
                                AuthenticationManager.canSaveSettings(userSettings)
                        ) {
                            fun apply() {
                                value = requestedValue
                                onSave(requestedValue)
                                showDialog = false
                            }
                            if (persist == null) {
                                apply()
                            } else if (!saving) {
                                saving = true
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    try {
                                        if (persist(requestedValue)) {
                                            apply()
                                        }
                                    } finally {
                                        saving = false
                                    }
                                }
                            }
                        }
                    }
                    if (requestSaveApproval == null) {
                        approve()
                    } else {
                        requestSaveApproval(requestedValue, approve)
                    }
                }
            },
        ) {
            DropdownSelector(
                options = options,
                selected = draftValue,
                enabled = canEdit,
                onSelectedChange = {
                    if (canEdit) {
                        draftValue = it
                        draftError = !validator(it)
                    }
                },
            ) { option ->
                val isSelected = option == draftValue
                Text(
                    text = itemText(option),
                    style = MaterialTheme.typography.bodyMedium,
                    color =
                        if (restricted) {
                            MaterialTheme.colorScheme.error
                        } else if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
            }
            if (draftError) {
                Text(
                    text =
                        validationMessage
                            ?: stringResource(R.string.ui_invalid_input),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            extraContentForValue?.invoke(draftValue)
            extraContent?.invoke {
                if (canEdit) {
                    draftValue = it
                }
            }
        }
    }
}
