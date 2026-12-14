package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.device.owner

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.ui.components.setting.fields.BooleanSettingFieldItem

@Composable
fun NetworkWatchdogSetting() {
    val context = LocalContext.current
    val userSettings = UserSettings(context)
    val settingKey = UserSettingsKeys.Device.Owner.NETWORK_WATCHDOG

    BooleanSettingFieldItem(
        initialValue = userSettings.networkWatchdog,
        settingKey = settingKey,
        restricted = userSettings.isRestricted(settingKey),
        onSave = { userSettings.networkWatchdog = it },
    )
}
