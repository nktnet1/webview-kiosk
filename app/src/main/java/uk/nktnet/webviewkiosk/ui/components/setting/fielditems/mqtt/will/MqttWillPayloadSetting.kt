package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.mqtt.will

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.GlobalVariableName
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.mqtt.MqttVariableName
import uk.nktnet.webviewkiosk.ui.components.setting.fields.TextSettingFieldItem
import uk.nktnet.webviewkiosk.ui.screens.settingDefinition
import uk.nktnet.webviewkiosk.utils.resolveMqttVariables

@Composable
fun MqttWillPayloadSetting() {
    val context = LocalContext.current
    val userSettings = remember { UserSettings(context).raw() }
    val settingKey = UserSettingsKeys.Mqtt.Will.PAYLOAD

    TextSettingFieldItem(
        infoText =
            stringResource(
                settingDefinition(settingKey).descriptionRes,
                MqttVariableName.USERNAME.name,
                GlobalVariableName.APP_INSTANCE_ID.name,
            ),
        placeholder =
            stringResource(
                R.string.ui_mqtt_will_payload_example,
                GlobalVariableName.APP_INSTANCE_ID.name,
            ),
        initialValue = userSettings.mqttWillPayload,
        settingKey = settingKey,
        restricted = userSettings.isRestricted(settingKey),
        isMultiline = true,
        descriptionFormatter = {
            resolveMqttVariables(context, it, userSettings.mqttUsername)
        },
        onSave = { userSettings.mqttWillPayload = it },
    )
}
