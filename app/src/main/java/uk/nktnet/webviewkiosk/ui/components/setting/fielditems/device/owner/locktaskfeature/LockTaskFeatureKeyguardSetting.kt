package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.device.owner.locktaskfeature

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys

@Composable
fun LockTaskFeatureKeyguardSetting(disabledReason: String?) {
    val context = LocalContext.current
    val userSettings = UserSettings(context)
    val settingKey = UserSettingsKeys.Device.Owner.LockTaskFeature.KEYGUARD

    LockTaskFeatureSettingField(
        initialValue = userSettings.lockTaskFeatureKeyguard,
        settingKey = settingKey,
        restricted = userSettings.isRestricted(settingKey),
        disabledReason = disabledReason,
        onSave = { userSettings.lockTaskFeatureKeyguard = it },
    )
}
