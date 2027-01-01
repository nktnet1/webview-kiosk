package uk.nktnet.webviewkiosk.utils

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import uk.nktnet.webviewkiosk.BuildConfig
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.managers.MqttManager

@RunWith(RobolectricTestRunner::class)
class FilterSettingsJsonTest {
    @Test
    fun unfilteredSettingsPreservePrimitiveTypes() {
        val settings =
            JSONObject().put("text", "value").put("enabled", true).put("count", 42)

        assertEquals(
            buildJsonObject {
                put("text", "value")
                put("enabled", true)
                put("count", 42)
            },
            filterSettingsJson(RuntimeEnvironment.getApplication(), settings),
        )
    }

    @Test
    fun skipsUnknownKeysAndMalformedFilterElements() {
        val settings = JSONObject().put("enabled", true).put("count", 42)
        val filters =
            arrayOf(
                JsonPrimitive("enabled"),
                buildJsonObject { put("key", "count") },
                JsonPrimitive("unknown"),
                JsonNull,
                JsonArray(emptyList()),
                buildJsonObject { put("key", JsonArray(emptyList())) },
                buildJsonObject { put("parseAsArray", true) },
            )

        assertEquals(
            buildJsonObject {
                put("enabled", true)
                put("count", 42)
            },
            filterSettingsJson(
                RuntimeEnvironment.getApplication(),
                settings,
                filters,
            ),
        )
    }

    @Test
    fun parsesMultilineArraysOnlyForSupportedSettings() {
        val key = UserSettingsKeys.WebContent.WEBSITE_BLACKLIST
        val settings =
            JSONObject().put(key, "first\n\nsecond\n").put("other", "first\nsecond")
        val filters =
            arrayOf<JsonElement>(
                buildJsonObject {
                    put("key", key)
                    put("parseAsArray", true)
                },
                buildJsonObject {
                    put("key", "other")
                    put("parseAsArray", true)
                },
            )

        assertEquals(
            buildJsonObject {
                put(
                    key,
                    JsonArray(
                        listOf(JsonPrimitive("first"), JsonPrimitive("second")),
                    ),
                )
                put("other", "first\nsecond")
            },
            filterSettingsJson(
                RuntimeEnvironment.getApplication(),
                settings,
                filters,
            ),
        )
    }

    @Test
    fun nonPrimitiveOptionsAreIgnoredWithoutCrashing() {
        val key = UserSettingsKeys.WebContent.WEBSITE_BOOKMARKS
        val settings = JSONObject().put(key, "first\nsecond")
        val filters =
            arrayOf<JsonElement>(
                buildJsonObject {
                    put("key", key)
                    put("parseAsArray", JsonArray(emptyList()))
                    put("evaluateVariables", buildJsonObject {})
                },
            )

        assertEquals(
            buildJsonObject { put(key, "first\nsecond") },
            filterSettingsJson(
                RuntimeEnvironment.getApplication(),
                settings,
                filters,
            ),
        )
    }

    @Test
    fun evaluateVariablesWorksOnlyForOptedInSettingsAndPreservesOtherTypes() {
        val key = UserSettingsKeys.WebEngine.USER_AGENT
        val template = $$"https://example.com/${APP_VERSION}/${UNKNOWN}"
        val settings =
            JSONObject()
                .put(key, template)
                .put("newSetting", template)
                .put(UserSettingsKeys.WebContent.HOME_URL, template)
                .put("enabled", true)
        val filters =
            arrayOf<JsonElement>(
                buildJsonObject {
                    put("key", key)
                    put("evaluateVariables", true)
                },
                buildJsonObject {
                    put("key", "newSetting")
                    put("evaluateVariables", true)
                },
                buildJsonObject {
                    put("key", UserSettingsKeys.WebContent.HOME_URL)
                    put("evaluateVariables", true)
                },
                buildJsonObject {
                    put("key", "enabled")
                    put("evaluateVariables", true)
                },
            )
        val expected =
            "https://example.com/${BuildConfig.VERSION_NAME}/" + $$"${UNKNOWN}"
        assertEquals(
            buildJsonObject {
                put(key, expected)
                put("newSetting", template)
                put(UserSettingsKeys.WebContent.HOME_URL, template)
                put("enabled", true)
            },
            filterSettingsJson(
                RuntimeEnvironment.getApplication(),
                settings,
                filters,
            ),
        )
    }

    @Test
    fun evaluatedMqttSettingsUseTheExportedUsernameWithoutChangingTheLiveClient() {
        val context = RuntimeEnvironment.getApplication()
        val settings = UserSettings(context)
        settings.mqttUsername = "connected"
        MqttManager.updateConfig(context, rebuildClient = false)
        settings.mqttUsername = $$"saved-${APP_VERSION}"
        val template = $$"wk/${USERNAME}/${APP_VERSION}/${EVENT_TYPE}"
        settings.mqttPublishEventTopic = template
        val exported = settings.exportJson()
        settings.mqttUsername = "newer"
        val key = UserSettingsKeys.Mqtt.Topics.Publish.Event.TOPIC
        val filter = buildJsonObject {
            put("key", key)
            put("evaluateVariables", true)
        }
        val evaluated = filterSettingsJson(context, exported, arrayOf(filter))
        assertEquals(
            JsonPrimitive(
                $$"wk/saved-${APP_VERSION}/" +
                    BuildConfig.VERSION_NAME +
                    $$"/${EVENT_TYPE}",
            ),
            evaluated[key],
        )
        assertEquals(template, exported.getString(key))
        assertEquals(
            "connected",
            MqttManager.mqttVariableReplacement($$"${USERNAME}"),
        )
    }

    @Test
    fun mqttContextUsesLiteralUsernameAndGlobalVariablesInTheSamePass() {
        val context = RuntimeEnvironment.getApplication()
        val userSettings = UserSettings(context)
        userSettings.mqttUsername = $$"kiosk-${APP_VERSION}"
        MqttManager.updateConfig(context, rebuildClient = false)
        val key = UserSettingsKeys.Mqtt.Topics.Subscribe.Request.TOPIC
        val template = $$"wk/${USERNAME}/${APP_VERSION}/${EVENT_TYPE}"
        val resolved =
            $$"wk/kiosk-${APP_VERSION}/" +
                "${BuildConfig.VERSION_NAME}/" +
                $$"${EVENT_TYPE}"
        assertEquals(resolved, MqttManager.mqttVariableReplacement(template))
        val filters =
            arrayOf<JsonElement>(
                buildJsonObject {
                    put("key", key)
                    put("evaluateVariables", true)
                },
            )
        assertEquals(
            buildJsonObject { put(key, resolved) },
            filterSettingsJson(context, JSONObject().put(key, template), filters),
        )
    }
}
