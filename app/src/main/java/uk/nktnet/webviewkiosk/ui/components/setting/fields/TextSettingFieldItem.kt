package uk.nktnet.webviewkiosk.ui.components.setting.fields

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.GlobalVariableName
import uk.nktnet.webviewkiosk.config.GlobalVariableSettings
import uk.nktnet.webviewkiosk.ui.components.setting.dialog.GenericSettingFieldDialog
import uk.nktnet.webviewkiosk.ui.screens.settingDefinition
import uk.nktnet.webviewkiosk.utils.GlobalVariableResolver
import uk.nktnet.webviewkiosk.utils.maskPasswordAccessibilityText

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
    resolveForValidation: ((String) -> String)? = null,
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
    val context = LocalContext.current
    val supportsVariables = GlobalVariableSettings.supports(settingKey)
    val variables =
        remember(context, supportsVariables) {
            if (supportsVariables) {
                GlobalVariableResolver(context)
            } else {
                null
            }
        }
    fun valid(value: String): Boolean =
        validator(
            resolveForValidation?.invoke(value)
                ?: variables?.replace(value, trimResult = false)
                ?: value,
        )

    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    var showDialog by remember { mutableStateOf(false) }
    var value by remember { mutableStateOf(initialValue) }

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
        onClick = { showDialog = true },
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
        val passwordState =
            if (isPassword) {
                remember { TextFieldState(value) }
            } else {
                null
            }
        val textDraft =
            if (isPassword) {
                null
            } else {
                remember { mutableStateOf(value) }
            }

        fun currentDraft(): String =
            passwordState?.text?.toString() ?: textDraft?.value.orEmpty()

        fun updateDraft(text: String) {
            passwordState?.setTextAndPlaceCursorAtEnd(text)
            textDraft?.value = text
        }

        GenericSettingFieldDialog(
            title = label,
            infoText =
                if (supportsVariables) {
                    infoText +
                        "\n\n" +
                        stringResource(
                            R.string.ui_global_variables_help,
                            GlobalVariableName.helpList,
                        )
                } else {
                    infoText
                },
            settingKey = settingKey,
            restricted = restricted,
            onDismiss = { showDialog = false },
            saveText = saveText,
            onSave = {
                val submitted = currentDraft()
                if (valid(submitted)) {
                    if (onSaveDeferred != null) {
                        onSaveDeferred(submitted) {
                            value = submitted
                            showDialog = false
                        }
                    } else {
                        onSave?.invoke(submitted)
                        value = submitted
                        showDialog = false
                    }
                }
            },
        ) {
            val draftValue = currentDraft()
            val draftError = remember(draftValue, validator) { !valid(draftValue) }
            val multiline = passwordState == null && isMultiline

            Column(modifier = Modifier.fillMaxWidth()) {
                val placeholderContent: @Composable () -> Unit = {
                    Text(
                        placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic,
                        maxLines =
                            if (multiline) {
                                Constants.MAX_INT_SETTING
                            } else {
                                1
                            },
                        overflow =
                            if (multiline) {
                                TextOverflow.Visible
                            } else {
                                TextOverflow.Ellipsis
                            },
                    )
                }
                val clearIcon: (@Composable () -> Unit)? =
                    if (
                        !multiline &&
                            !restricted &&
                            (passwordState == null || !readOnly)
                    ) {
                        {
                            IconButton(
                                onClick = { updateDraft("") },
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
                    }
                if (passwordState != null) {
                    val fieldState =
                        if (restricted) {
                            val hasPassword = draftValue.isNotEmpty()
                            remember(hasPassword) {
                                TextFieldState(
                                    if (hasPassword) {
                                        "*".repeat(20)
                                    } else {
                                        ""
                                    },
                                )
                            }
                        } else {
                            passwordState
                        }
                    OutlinedSecureTextField(
                        state = fieldState,
                        enabled = !restricted && !readOnly,
                        isError = draftError,
                        placeholder = placeholderContent,
                        trailingIcon = clearIcon,
                        textObfuscationMode = TextObfuscationMode.Hidden,
                        modifier =
                            modifier
                                .fillMaxWidth()
                                .maskPasswordAccessibilityText(fieldState),
                    )
                } else {
                    OutlinedTextField(
                        value = draftValue,
                        onValueChange = ::updateDraft,
                        enabled = !restricted,
                        readOnly = readOnly,
                        keyboardOptions =
                            KeyboardOptions(keyboardType = KeyboardType.Text),
                        isError = draftError,
                        placeholder = placeholderContent,
                        singleLine = !multiline,
                        modifier =
                            if (!multiline) {
                                modifier.fillMaxWidth()
                            } else {
                                modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 200.dp)
                                    .heightIn(max = 400.dp)
                            },
                        trailingIcon = clearIcon,
                    )
                }

                if (multiline && !restricted) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(
                            enabled = draftValue.isNotEmpty(),
                            onClick = { updateDraft("") },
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
                                    updateDraft(pasteData)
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
                extraContent?.invoke(draftValue, ::updateDraft)
            }
        }
    }
}
