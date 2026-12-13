package uk.nktnet.webviewkiosk.ui.components.auth

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.ui.components.common.SystemSafeDialog as Dialog
import uk.nktnet.webviewkiosk.utils.maskPasswordAccessibilityText
import uk.nktnet.webviewkiosk.utils.requestFocusWhenPlaced

@Composable
fun CustomAuthPasswordDialog() {
    if (!AuthenticationManager.showCustomAuth.value) {
        return
    }
    val request = AuthenticationManager.customAuthRequest.value ?: return
    key(request) {
        CustomAuthPasswordDialogContent(request)
    }
}

@Composable
private fun CustomAuthPasswordDialogContent(request: Any) {
    val context = LocalContext.current
    val userSettings = remember(context) { UserSettings(context) }
    val focusRequester = remember { FocusRequester() }
    val password = remember { TextFieldState() }
    var showPassword by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var waiting by remember { mutableStateOf(false) }
    var rejectedPassword by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(password) {
        snapshotFlow { password.text.toString() }
            .collect { text ->
                if (rejectedPassword != text) {
                    rejectedPassword = null
                }
            }
    }

    Dialog(onDismissRequest = { AuthenticationManager.customAuthCancel(request) }) {
        val focusManager = LocalFocusManager.current
        val keyboardController = LocalSoftwareKeyboardController.current
        val needsLegacyImeCleanup = Build.VERSION.SDK_INT == Build.VERSION_CODES.M

        fun dismissKeyboard() {
            if (needsLegacyImeCleanup) {
                keyboardController?.hide()
                focusManager.clearFocus(force = true)
            }
        }

        if (needsLegacyImeCleanup) {
            DisposableEffect(Unit) {
                onDispose {
                    keyboardController?.hide()
                    focusManager.clearFocus(force = true)
                }
            }
        }

        fun handleUnlock() {
            if (
                waiting || !AuthenticationManager.isCurrentCustomAuthRequest(request)
            ) {
                return
            }
            waiting = true
            val enteredPassword = password.text.toString()
            scope.launch {
                val start = System.currentTimeMillis()
                try {
                    if (!AuthenticationManager.isCurrentCustomAuthRequest(request)) {
                        return@launch
                    }
                    if (enteredPassword == userSettings.customAuthPassword) {
                        password.clearText()
                        dismissKeyboard()
                        AuthenticationManager.customAuthSuccess(request)
                    } else {
                        val remaining = 1000L - (System.currentTimeMillis() - start)
                        if (remaining > 0) {
                            delay(remaining.milliseconds)
                        }
                        if (
                            !AuthenticationManager.isCurrentCustomAuthRequest(
                                request,
                            )
                        ) {
                            return@launch
                        }
                        rejectedPassword = enteredPassword
                        ToastManager.show(
                            context,
                            context.getString(R.string.ui_incorrect_password),
                        )
                    }
                } finally {
                    waiting = false
                }
            }
        }

        Box(
            modifier =
                Modifier.background(
                        MaterialTheme.colorScheme.background.copy(alpha = 0.95f),
                    )
                    .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(32.dp).fillMaxWidth(),
            ) {
                Spacer(modifier = Modifier.height(4.dp))

                val isNumeric = userSettings.customAuthPassword.all { it.isDigit() }

                OutlinedSecureTextField(
                    state = password,
                    inputTransformation =
                        InputTransformation {
                            if (waiting) {
                                revertAllChanges()
                            }
                        },
                    isError = rejectedPassword == password.text.toString(),
                    label = { Text(stringResource(R.string.ui_password)) },
                    placeholder = {
                        Text(stringResource(R.string.ui_enter_your_password))
                    },
                    textObfuscationMode =
                        if (showPassword) {
                            TextObfuscationMode.Visible
                        } else {
                            TextObfuscationMode.Hidden
                        },
                    keyboardOptions =
                        KeyboardOptions(
                            autoCorrectEnabled = false,
                            keyboardType =
                                if (isNumeric) {
                                    KeyboardType.NumberPassword
                                } else {
                                    KeyboardType.Password
                                },
                            imeAction = ImeAction.Done,
                        ),
                    onKeyboardAction = { handleUnlock() },
                    modifier =
                        Modifier.fillMaxWidth()
                            .maskPasswordAccessibilityText(
                                password,
                                visible = showPassword,
                            )
                            .defaultMinSize(minWidth = 1.dp, minHeight = 1.dp)
                            .requestFocusWhenPlaced(focusRequester),
                    trailingIcon = {
                        IconButton(
                            onClick = { password.clearText() },
                            enabled = password.text.isNotEmpty() && !waiting,
                        ) {
                            Icon(
                                painter =
                                    painterResource(R.drawable.baseline_clear_24),
                                contentDescription =
                                    stringResource(R.string.ui_clear),
                            )
                        }
                    },
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier =
                        Modifier.fillMaxWidth().padding(top = 2.dp, start = 2.dp),
                ) {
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

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        onClick = {
                            password.clearText()
                            dismissKeyboard()
                            AuthenticationManager.customAuthCancel(request)
                        },
                        modifier = Modifier.weight(1f),
                        colors =
                            ButtonDefaults.buttonColors(
                                containerColor =
                                    MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondary,
                            ),
                        enabled = !waiting,
                    ) {
                        Text(stringResource(R.string.ui_cancel))
                    }

                    Button(
                        onClick = { handleUnlock() },
                        modifier = Modifier.weight(1f),
                        enabled = !waiting,
                    ) {
                        Text(stringResource(R.string.ui_unlock))
                    }
                }
            }
        }
    }
}
