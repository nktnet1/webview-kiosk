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
import uk.nktnet.webviewkiosk.managers.MqttManager.mqttVariableReplacement
import uk.nktnet.webviewkiosk.ui.components.setting.fields.TextSettingFieldItem
import uk.nktnet.webviewkiosk.ui.screens.settingDefinition
import uk.nktnet.webviewkiosk.utils.GlobalVariableResolver
import uk.nktnet.webviewkiosk.utils.isValidMqttPublishTopic

@Composable
fun MqttWillTopicSetting() {
    val context = LocalContext.current
    val userSettings = remember { UserSettings(context).raw() }
    val settingKey = UserSettingsKeys.Mqtt.Will.TOPIC

    TextSettingFieldItem(
        infoText =
            stringResource(
                settingDefinition(settingKey).descriptionRes,
                MqttVariableName.USERNAME.name,
                GlobalVariableName.APP_INSTANCE_ID.name,
            ),
        placeholder = stringResource(R.string.ui_e_g_wk_will),
        initialValue = userSettings.mqttWillTopic,
        settingKey = settingKey,
        restricted = userSettings.isRestricted(settingKey),
        resolveForValidation = {
            GlobalVariableResolver(context)
                .replace(
                    it,
                    mapOf(
                        MqttVariableName.USERNAME.name to
                            UserSettings(context).mqttUsername,
                    ),
                )
        },
        validator = { it.isEmpty() || isValidMqttPublishTopic(it) },
        descriptionFormatter = {
            mqttVariableReplacement(it)
        },
        isMultiline = false,
        onSave = { userSettings.mqttWillTopic = it },
    )
}
