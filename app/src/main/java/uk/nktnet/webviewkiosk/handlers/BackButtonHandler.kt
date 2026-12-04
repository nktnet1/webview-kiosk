package uk.nktnet.webviewkiosk.handlers

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.option.BackButtonHoldActionOption
import uk.nktnet.webviewkiosk.states.BackButtonStateSingleton
import uk.nktnet.webviewkiosk.utils.webview.WebViewNavigation

@Composable
fun BackPressHandler(
    customLoadUrl: (newUrl: String) -> Unit,
    canHandleEvents: () -> Boolean,
) {
    val context = LocalContext.current
    val userSettings = remember { UserSettings(context) }
    val systemSettings = remember { SystemSettings(context) }
    val currentLoadUrl by rememberUpdatedState(customLoadUrl)
    val currentCanHandleEvents by rememberUpdatedState(canHandleEvents)

    val scope = rememberCoroutineScope()
    var enableBack by remember { mutableStateOf(true) }

    LaunchedEffect(userSettings.allowBackwardsNavigation) {
        BackButtonStateSingleton.shortPressEvents.collect {
            if (
                currentCanHandleEvents() &&
                    userSettings.allowBackwardsNavigation &&
                    enableBack
            ) {
                WebViewNavigation.goBack(
                    currentLoadUrl,
                    systemSettings,
                    currentCanHandleEvents,
                )
            }
        }
    }

    LaunchedEffect(userSettings.backButtonHoldAction) {
        if (
            userSettings.backButtonHoldAction != BackButtonHoldActionOption.DISABLED
        ) {
            BackButtonStateSingleton.longPressEvents.collect {
                if (!currentCanHandleEvents()) {
                    return@collect
                }
                enableBack = false
                if (
                    userSettings.backButtonHoldAction ==
                        BackButtonHoldActionOption.GO_HOME
                ) {
                    WebViewNavigation.goHome(
                        currentLoadUrl,
                        systemSettings,
                        userSettings,
                    )
                }
                scope.launch {
                    delay(1000.milliseconds)
                    enableBack = true
                }
            }
        }
    }
}
