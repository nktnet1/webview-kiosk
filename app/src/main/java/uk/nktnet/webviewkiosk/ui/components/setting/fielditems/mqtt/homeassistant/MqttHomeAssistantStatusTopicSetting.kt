package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.mqtt.homeassistant

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.ui.components.setting.fields.TextSettingFieldItem
import uk.nktnet.webviewkiosk.utils.isValidMqttPublishTopic

@Composable
fun MqttHomeAssistantStatusTopicSetting() {
    val context = LocalContext.current
    val userSettings = remember { UserSettings(context).raw() }
    val settingKey = UserSettingsKeys.Mqtt.HomeAssistant.STATUS_TOPIC

    TextSettingFieldItem(
        placeholder = stringResource(R.string.ui_homeassistant_status),
        initialValue = userSettings.mqttHomeAssistantStatusTopic,
        validator = ::isValidMqttPublishTopic,
        validationMessage =
            stringResource(R.string.ui_enter_a_non_empty_mqtt_topic_without_or),
        settingKey = settingKey,
        restricted = userSettings.isRestricted(settingKey),
        isMultiline = false,
        onSave = { userSettings.mqttHomeAssistantStatusTopic = it },
    )
}
