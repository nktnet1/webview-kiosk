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
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.services.MqttForegroundService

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

private val MQTT_CONTEXTUAL_VARIABLE_SETTING_KEYS =
    setOf(
        UserSettingsKeys.Mqtt.Connection.CLIENT_ID,
        UserSettingsKeys.Mqtt.Topics.Publish.Event.TOPIC,
        UserSettingsKeys.Mqtt.Topics.Publish.Response.TOPIC,
        UserSettingsKeys.Mqtt.Topics.Subscribe.Command.TOPIC,
        UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.TOPIC,
        UserSettingsKeys.Mqtt.Topics.Subscribe.Request.TOPIC,
        UserSettingsKeys.Mqtt.Will.TOPIC,
        UserSettingsKeys.Mqtt.Will.PAYLOAD,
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
        val variables = GlobalVariableResolver(context)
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
                if (evaluateVariables && rawValue is String) {
                    if (keyStr in MQTT_CONTEXTUAL_VARIABLE_SETTING_KEYS) {
                        MqttManager.mqttVariableReplacement(rawValue)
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } else {
            context.stopService(intent)
        }
    } catch (e: Exception) {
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
