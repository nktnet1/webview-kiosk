package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.device

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.ui.components.common.SystemSafeAlertDialog as AlertDialog
import uk.nktnet.webviewkiosk.ui.components.setting.fields.TextSettingFieldItem
import uk.nktnet.webviewkiosk.ui.components.setting.fields.saveVerified
import uk.nktnet.webviewkiosk.ui.screens.settingDefinition
import uk.nktnet.webviewkiosk.utils.maskPasswordAccessibilityText
import uk.nktnet.webviewkiosk.utils.normaliseInfoText
import uk.nktnet.webviewkiosk.utils.requestFocusWhenPlaced

@Composable
fun CustomAuthPasswordSetting() {
    val context = LocalContext.current
    val userSettings = remember { UserSettings(context) }
    val settingKey = UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD

    val restricted = userSettings.isRestricted(settingKey)
    val maxCharacters = 128
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }

    var showConfirmationDialog by remember { mutableStateOf(false) }

    var showRemovePasswordDialog by remember { mutableStateOf(false) }

    var pendingPassword by remember { mutableStateOf("") }
    var pendingCommit by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingRemoveCommit by remember { mutableStateOf<(() -> Unit)?>(null) }
    val pendingVerification = remember { mutableStateOf<Any?>(null) }

    val promptTitle = stringResource(R.string.ui_authentication_required)
    val promptDescription =
        stringResource(R.string.ui_please_reauthenticate_to_change_custom_password)

    fun cancelVerification() {
        AuthenticationManager.cancelReauthentication(pendingVerification.value)
        pendingVerification.value = null
    }

    DisposableEffect(Unit) {
        onDispose {
            AuthenticationManager.cancelReauthentication(pendingVerification.value)
        }
    }

    fun applyPasswordChange(
        password: String,
        commit: (() -> Unit)?,
        onApplied: () -> Unit,
    ) {
        if (commit == null || !AuthenticationManager.canSaveSettings(userSettings)) {
            return
        }

        val apply = apply@{
            if (!AuthenticationManager.canSaveSettings(userSettings)) {
                return@apply
            }
            if (userSettings.isRestricted(settingKey)) {
                ToastManager.show(
                    context,
                    context.getString(
                        R.string.ui_this_setting_is_managed_by_your_it_admin,
                    ),
                )
            } else if (!saving) {
                saving = true
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        if (
                            userSettings.saveVerified(
                                stringPreferencesKey(settingKey),
                                password,
                            )
                        ) {
                            commit()
                            onApplied()
                        }
                    } finally {
                        saving = false
                    }
                }
            }
        }

        if (
            !userSettings.requiresReauthenticationToChangeCustomAuthPassword(
                password,
            )
        ) {
            apply()
            return
        }

        val showError: (Int) -> Unit = {
            ToastManager.show(context, context.getString(it))
        }
        when (
            val request =
                AuthenticationManager.requestReauthentication(
                    title = promptTitle,
                    description = promptDescription,
                    onVerificationFailed = { failure ->
                        if (
                            failure ==
                                AuthenticationManager.ReauthenticationFailure.ENDED
                        ) {
                            pendingVerification.value = null
                        }
                        showError(R.string.ui_settings_auth_verification_failed)
                    },
                    onAuthenticated = {
                        pendingVerification.value = null
                        apply()
                    },
                )
        ) {
            is AuthenticationManager.ReauthenticationRequest.Started -> {
                pendingVerification.value = request.token
            }
            AuthenticationManager.ReauthenticationRequest.Busy -> {
                showError(R.string.ui_authentication_already_in_progress)
            }
            AuthenticationManager.ReauthenticationRequest.NoCredentials -> {
                showError(R.string.ui_authentication_not_configured)
            }
            AuthenticationManager.ReauthenticationRequest.Unavailable -> {
                showError(R.string.ui_authentication_unavailable)
            }
        }
    }

    val blankCredentialsLabel = stringResource(R.string.ui_blank_device_credentials)

    TextSettingFieldItem(
        infoText =
            stringResource(
                settingDefinition(settingKey).descriptionRes,
                Constants.DOCUMENTATION_URL,
            ),
        placeholder = stringResource(R.string.ui_blank_device_credentials),
        initialValue = userSettings.customAuthPassword,
        settingKey = settingKey,
        restricted = restricted,
        isMultiline = false,
        isPassword = true,
        validator = {
            it.length <= maxCharacters
        },
        validationMessage =
            stringResource(
                R.string.ui_please_enter_fewer_than_value_characters,
                maxCharacters,
            ),
        descriptionFormatter = { value ->
            if (value.isNotBlank()) {
                "*".repeat(20)
            } else {
                blankCredentialsLabel
            }
        },
        saveText = stringResource(R.string.ui_next),
        onSaveDeferred = { password, commit ->
            if (password.isBlank()) {
                pendingRemoveCommit = commit
                showRemovePasswordDialog = true
            } else {
                pendingPassword = password
                pendingCommit = commit
                showConfirmationDialog = true
            }
        },
    )

    if (showConfirmationDialog) {
        val confirmPassword = remember { TextFieldState() }
        val focusRequester = remember { FocusRequester() }
        var showPassword by remember { mutableStateOf(false) }
        var rejectedConfirmation by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(confirmPassword) {
            snapshotFlow { confirmPassword.text.toString() }
                .collect { text ->
                    if (rejectedConfirmation != text) {
                        rejectedConfirmation = null
                    }
                }
        }

        AlertDialog(
            onDismissRequest = {
                if (saving) {
                    return@AlertDialog
                }
                cancelVerification()
                showConfirmationDialog = false
                pendingCommit = null
            },
            title = {
                Text(
                    style = MaterialTheme.typography.titleMedium,
                    text = stringResource(R.string.ui_re_enter_password),
                )
            },
            text = {
                Column {
                    OutlinedSecureTextField(
                        state = confirmPassword,
                        enabled = !saving,
                        label = {
                            Text(stringResource(R.string.ui_confirm_password))
                        },
                        textObfuscationMode =
                            if (showPassword) {
                                TextObfuscationMode.Visible
                            } else {
                                TextObfuscationMode.Hidden
                            },
                        trailingIcon = {
                            IconButton(
                                onClick = { confirmPassword.clearText() },
                                enabled = confirmPassword.text.isNotEmpty(),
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
                        },
                        modifier =
                            Modifier.maskPasswordAccessibilityText(
                                    confirmPassword,
                                    visible = showPassword,
                                )
                                .requestFocusWhenPlaced(
                                    focusRequester = focusRequester,
                                    enabled = showConfirmationDialog,
                                    requestKey = showConfirmationDialog,
                                ),
                    )

                    Spacer(modifier = Modifier.height(2.dp))

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = showPassword,
                            onCheckedChange = {
                                showPassword = it
                            },
                        )

                        Text(
                            text = stringResource(R.string.ui_show_password),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier =
                                Modifier.combinedClickable(
                                    interactionSource =
                                        remember {
                                            MutableInteractionSource()
                                        },
                                    indication = null,
                                    onClick = {
                                        showPassword = !showPassword
                                    },
                                ),
                        )
                    }

                    if (rejectedConfirmation == confirmPassword.text.toString()) {
                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text =
                                stringResource(R.string.ui_passwords_do_not_match),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !saving && pendingVerification.value == null,
                    onClick = {
                        val confirmation = confirmPassword.text.toString()
                        if (confirmation == pendingPassword) {
                            applyPasswordChange(pendingPassword, pendingCommit) {
                                pendingCommit = null
                                showConfirmationDialog = false
                            }
                        } else {
                            rejectedConfirmation = confirmation
                        }
                    },
                ) {
                    Text(stringResource(R.string.ui_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        cancelVerification()
                        showConfirmationDialog = false
                        pendingCommit = null
                    },
                ) {
                    Text(stringResource(R.string.ui_cancel))
                }
            },
        )
    }

    if (showRemovePasswordDialog) {
        AlertDialog(
            onDismissRequest = {
                if (saving) {
                    return@AlertDialog
                }
                cancelVerification()
                showRemovePasswordDialog = false
                pendingRemoveCommit = null
            },
            title = {
                Text(
                    style = MaterialTheme.typography.titleMedium,
                    text = stringResource(R.string.ui_remove_custom_password),
                )
            },
            text = {
                Text(
                    normaliseInfoText(
                        stringResource(
                            R.string.ui_remove_custom_password_confirmation,
                        ),
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !saving && pendingVerification.value == null,
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    onClick = {
                        applyPasswordChange("", pendingRemoveCommit) {
                            pendingRemoveCommit = null
                            showRemovePasswordDialog = false
                        }
                    },
                ) {
                    Text(stringResource(R.string.ui_remove))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        cancelVerification()
                        showRemovePasswordDialog = false
                        pendingRemoveCommit = null
                    },
                ) {
                    Text(stringResource(R.string.ui_cancel))
                }
            },
        )
    }
}
