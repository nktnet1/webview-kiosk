package uk.nktnet.webviewkiosk.config

/**
 * The settings which intentionally accept variable templates.
 *
 * Share this list between preference reads, setting editors and MQTT's optional
 * evaluation of exported settings.
 */
internal object GlobalVariableSettings {
    private val mqttContextualKeys =
        setOf(
            UserSettingsKeys.Mqtt.Connection.CLIENT_ID,
            UserSettingsKeys.Mqtt.Topics.Publish.Event.TOPIC,
            UserSettingsKeys.Mqtt.Topics.Publish.Response.TOPIC,
            UserSettingsKeys.Mqtt.Topics.Subscribe.Command.TOPIC,
            UserSettingsKeys.Mqtt.Topics.Subscribe.Request.TOPIC,
            UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.TOPIC,
            UserSettingsKeys.Mqtt.Will.TOPIC,
            UserSettingsKeys.Mqtt.Will.PAYLOAD,
        )

    private val supportedKeys =
        mqttContextualKeys +
            setOf(
                UserSettingsKeys.WebEngine.USER_AGENT,
                UserSettingsKeys.UnifiedPush.INSTANCE,
            )

    fun supports(key: String): Boolean = key in supportedKeys

    fun supportsMqttContext(key: String): Boolean = key in mqttContextualKeys
}
