package uk.nktnet.webviewkiosk.ui.components.setting.fields

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.ui.components.setting.dialog.GenericSettingFieldDialog
import uk.nktnet.webviewkiosk.ui.screens.settingDefinition

@Composable
fun TextSettingFieldItem(
    settingKey: String,
    modifier: Modifier = Modifier,
    label: String = stringResource(settingDefinition(settingKey).titleRes),
    infoText: String = stringResource(settingDefinition(settingKey).descriptionRes),
    placeholder: String,
    initialValue: String,
    isMultiline: Boolean,
    restricted: Boolean,
    onLongClick: ((value: String) -> Unit)? = null,
    validator: (String) -> Boolean = { true },
    validationMessage: String? = null,
    onSave: ((String) -> Unit)? = null,
    onSaveDeferred: ((String, () -> Unit) -> Unit)? = null,
    readOnly: Boolean = false,
    isPassword: Boolean = false,
    descriptionFormatter: ((String) -> String)? = null,
    descriptionStyle: @Composable (String) -> TextStyle = { v ->
        if (v.isBlank()) {
            MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic)
        } else {
            MaterialTheme.typography.bodyMedium
        }
    },
    saveText: String? = null,
    extraContent:
        (@Composable
        ((
            draftValue: String,
            setValue: (String) -> Unit,
        ) -> Unit))? =
        null,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    var showDialog by remember { mutableStateOf(false) }
    var value by remember { mutableStateOf(initialValue) }
    var draftValue by remember { mutableStateOf(initialValue) }
    var draftError by remember { mutableStateOf(false) }

    GenericSettingFieldItem(
        settingKey = settingKey,
        label = label,
        value = value,
        restricted = restricted,
        onLongClick =
            onLongClick
                ?: if (isPassword || value.isEmpty()) {
                    { /* Do nothing */ }
                } else {
                    null
                },
        onClick = {
            draftValue = value
            draftError = !validator(value)
            showDialog = true
        },
    ) { v ->
        val description =
            descriptionFormatter?.invoke(v)
                ?: run {
                    if (isMultiline) {
                        v.split("\n").joinToString(" | ").ifBlank {
                            stringResource(R.string.ui_blank)
                        }
                    } else {
                        v.ifBlank { stringResource(R.string.ui_blank) }
                    }
                }

        Text(
            text = description,
            style = descriptionStyle(v),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (showDialog) {
        GenericSettingFieldDialog(
            title = label,
            infoText = infoText,
            settingKey = settingKey,
            restricted = restricted,
            onDismiss = { showDialog = false },
            saveText = saveText,
            onSave = {
                if (!draftError) {
                    if (onSaveDeferred != null) {
                        onSaveDeferred(draftValue) {
                            value = draftValue
                            showDialog = false
                        }
                    } else {
                        onSave?.invoke(draftValue)
                        value = draftValue
                        showDialog = false
                    }
                }
            },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value =
                        if (restricted && isPassword && draftValue.isNotEmpty()) {
                            "*".repeat(20)
                        } else {
                            draftValue
                        },
                    enabled = !restricted,
                    readOnly = readOnly,
                    visualTransformation =
                        if (isPassword) {
                            PasswordVisualTransformation()
                        } else {
                            VisualTransformation.None
                        },
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType =
                                if (isPassword) {
                                    KeyboardType.Password
                                } else {
                                    KeyboardType.Text
                                },
                        ),
                    onValueChange = {
                        draftValue = it
                        draftError = !validator(it)
                    },
                    isError = draftError,
                    placeholder = {
                        Text(
                            placeholder,
                            style = MaterialTheme.typography.bodyMedium,
                            fontStyle = FontStyle.Italic,
                            maxLines =
                                if (isMultiline) {
                                    Constants.MAX_INT_SETTING
                                } else {
                                    1
                                },
                            overflow =
                                if (isMultiline) {
                                    TextOverflow.Visible
                                } else {
                                    TextOverflow.Ellipsis
                                },
                        )
                    },
                    singleLine = !isMultiline,
                    modifier =
                        if (!isMultiline) {
                            modifier.fillMaxWidth()
                        } else {
                            modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 200.dp)
                                .heightIn(max = 400.dp)
                        },
                    trailingIcon =
                        if (!isMultiline && !restricted) {
                            {
                                IconButton(
                                    onClick = {
                                        draftValue = ""
                                        draftError = !validator("")
                                    },
                                    enabled = draftValue.isNotEmpty(),
                                ) {
                                    Icon(
                                        painter =
                                            painterResource(
                                                R.drawable.baseline_clear_24,
                                            ),
                                        contentDescription =
                                            stringResource(R.string.ui_clear),
                                    )
                                }
                            }
                        } else {
                            null
                        },
                )

                if (isMultiline && !restricted) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            enabled = draftValue.isNotEmpty(),
                            onClick = {
                                draftValue = ""
                                draftError = !validator("")
                            },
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
                            onClick = {
                                scope.launch {
                                    val clipEntry = clipboard.getClipEntry()
                                    val pasteData =
                                        clipEntry
                                            ?.clipData
                                            ?.getItemAt(0)
                                            ?.text
                                            ?.toString() ?: ""
                                    draftValue = pasteData
                                    draftError = !validator(pasteData)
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
                extraContent?.invoke(draftValue) {
                    draftValue = it
                    draftError = !validator(it)
                }
            }
        }
    }
}
