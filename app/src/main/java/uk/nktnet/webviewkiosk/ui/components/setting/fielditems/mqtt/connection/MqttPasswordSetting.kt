package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.mqtt.connection

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.ui.components.setting.fields.TextSettingFieldItem

@Composable
fun MqttPasswordSetting() {
    val context = LocalContext.current
    val userSettings = remember { UserSettings(context).raw() }
    val settingKey = UserSettingsKeys.Mqtt.Connection.PASSWORD

    TextSettingFieldItem(
        placeholder = stringResource(R.string.ui_e_g),
        initialValue = userSettings.mqttPassword,
        settingKey = settingKey,
        restricted = userSettings.isRestricted(settingKey),
        isMultiline = false,
        isPassword = true,
        descriptionFormatter = { v ->
            if (v.isNotBlank()) {
                "*".repeat(20)
            } else {
                "(blank)"
            }
        },
        onSave = { userSettings.mqttPassword = it },
    )
}
