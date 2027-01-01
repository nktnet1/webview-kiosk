package uk.nktnet.webviewkiosk.utils

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import org.json.JSONObject
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.GlobalVariableSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.mqtt.MqttVariableName
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.services.MqttForegroundService

internal fun resolveMqttVariables(
    context: Context,
    value: String,
    username: String,
    appInstanceId: String? = null,
    additionalReplacementMap: Map<String, String> = emptyMap(),
): String =
    GlobalVariableResolver(context, appInstanceId)
        .replace(
            value,
            mapOf(MqttVariableName.USERNAME.name to username) +
                additionalReplacementMap,
        )

// The editor must use the saved username even before the client reconnects.
internal fun UserSettings.resolveMqttTopic(template: String): String =
    resolveMqttVariables(context, template, mqttUsername)

// Clearing the field restores its default. A nonblank template must resolve to
// a valid topic, including when the broker accepts anonymous connections.
internal fun UserSettings.isValidMqttPublishTopicTemplate(
    template: String,
): Boolean =
    template.isBlank() || isValidMqttPublishTopic(resolveMqttTopic(template))

internal fun UserSettings.isValidMqttSubscribeTopicTemplate(
    template: String,
): Boolean =
    template.isBlank() || isValidMqttSubscribeTopic(resolveMqttTopic(template))

fun isValidMqttPublishTopic(topic: String): Boolean {
    return topic.matches(Regex("^[^\\u0000+#]+$"))
}

fun isValidMqttSubscribeTopic(topic: String): Boolean {
    if (topic.isEmpty()) {
        return false
    }
    if (topic.contains('\u0000')) {
        return false
    }

    val levels = topic.split('/')
    levels.forEachIndexed { i, level ->
        if (level.contains('#') && i != levels.lastIndex) {
            return false
        }
        if (level != "#" && level.contains('#')) {
            return false
        }
        if (level != "+" && level.contains('+')) {
            return false
        }
    }
    return true
}

private val ALLOW_PARSED_AS_ARRAY_SETTING_KEYS =
    setOf(
        UserSettingsKeys.WebContent.WEBSITE_BLACKLIST,
        UserSettingsKeys.WebContent.WEBSITE_WHITELIST,
        UserSettingsKeys.WebContent.WEBSITE_BOOKMARKS,
    )

fun filterSettingsJson(
    context: Context,
    settings: JSONObject,
    filterKeys: Array<JsonElement> = emptyArray(),
): JsonObject {
    fun getJsonValue(value: Any?): JsonElement =
        when (value) {
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is String -> JsonPrimitive(value)
            else -> JsonPrimitive(value.toString())
        }

    if (filterKeys.isEmpty()) {
        return buildJsonObject {
            for (key in settings.keys()) {
                val value = settings.get(key)
                put(key, getJsonValue(value))
            }
        }
    }

    return buildJsonObject {
        val variables by lazy { GlobalVariableResolver(context) }
        // An active connection keeps its old username until reconnect. Evaluate
        // settings against the same snapshot as the rest of the response.
        val mqttVariables by lazy {
            val key = UserSettingsKeys.Mqtt.Connection.USERNAME
            val username =
                if (settings.has(key)) {
                    settings.getString(key)
                } else {
                    UserSettings(context).mqttUsername
                }
            mapOf(MqttVariableName.USERNAME.name to username)
        }
        for (keyElem in filterKeys) {
            val keyStr =
                when (keyElem) {
                    is JsonPrimitive -> keyElem.content
                    is JsonObject ->
                        (keyElem["key"] as? JsonPrimitive)?.content ?: continue
                    else -> continue
                }

            if (!settings.has(keyStr)) {
                continue
            }

            val options = keyElem as? JsonObject
            val rawValue = settings.get(keyStr)
            val evaluateVariables =
                (options?.get("evaluateVariables") as? JsonPrimitive)
                    ?.booleanOrNull == true

            val value =
                if (
                    evaluateVariables &&
                        rawValue is String &&
                        GlobalVariableSettings.supports(keyStr)
                ) {
                    if (GlobalVariableSettings.supportsMqttContext(keyStr)) {
                        variables.replace(rawValue, mqttVariables)
                    } else {
                        variables.replace(rawValue, trimResult = false)
                    }
                } else {
                    rawValue
                }

            val parseAsArray =
                ((options?.get("parseAsArray") as? JsonPrimitive)?.booleanOrNull ==
                    true &&
                    value is String &&
                    keyStr in ALLOW_PARSED_AS_ARRAY_SETTING_KEYS)

            if (parseAsArray) {
                val array =
                    value
                        .split("\n")
                        .filter { it.isNotEmpty() }
                        .map { JsonPrimitive(it) }
                put(keyStr, JsonArray(array))
            } else {
                put(keyStr, getJsonValue(value))
            }
        }
    }
}

fun initMqttForegroundService(context: Context, start: Boolean) {
    val intent = Intent(context, MqttForegroundService::class.java)
    try {
        if (start) {
            intent.putExtra(
                MqttForegroundService.EXTRA_START_GENERATION,
                MqttManager.serviceStartGeneration,
            )
            val component =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            MqttManager.recordServiceStart(queued = component != null)
        } else {
            MqttManager.recordServiceStart(queued = false)
            context.stopService(intent)
        }
    } catch (e: Exception) {
        MqttManager.recordServiceStart(queued = false)
        val errorMessage =
            "Failed to ${if (start) {
"start"
} else {
"stop"
}} MQTT foreground service"
        Log.e(
            Constants.APP_SCHEME,
            errorMessage,
            e,
        )
        ToastManager.show(context, errorMessage)
    }
}
