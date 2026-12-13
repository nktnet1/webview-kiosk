package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.webbrowsing

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.ui.components.setting.fields.NumberSettingFieldItem

@Composable
fun KioskControlPanelTapsSetting() {
    val context = LocalContext.current
    val userSettings = remember { UserSettings(context) }
    val settingKey = UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_TAPS

    NumberSettingFieldItem(
        placeholder =
            stringResource(
                R.string.ui_e_g_value,
                Constants.DEFAULT_KIOSK_CONTROL_PANEL_TAPS,
            ),
        initialValue = userSettings.kioskControlPanelRequiredTaps,
        settingKey = settingKey,
        restricted = userSettings.isRestricted(settingKey),
        min = Constants.MIN_KIOSK_CONTROL_PANEL_TAPS,
        max = Constants.MAX_KIOSK_CONTROL_PANEL_TAPS,
        allowZero = false,
        stripNonDigits = false,
        onSave = { userSettings.kioskControlPanelRequiredTaps = it },
    )
}
