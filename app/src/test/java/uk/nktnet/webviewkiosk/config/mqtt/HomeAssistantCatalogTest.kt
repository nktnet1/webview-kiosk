package uk.nktnet.webviewkiosk.config.mqtt

import android.content.RestrictionEntry
import android.os.Build
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundRequestMessage

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class HomeAssistantCatalogTest {
    private val context
        get() = RuntimeEnvironment.getApplication()

    private val discovery = HomeAssistantDiscovery("instance-a", "homeassistant")

    private fun payload() =
        discovery.payload(
            "Kitchen",
            "Example",
            "Tablet",
            "1",
            HomeAssistantSetting.load(context),
        )

    @Test
    fun everyExportedSettingHasATypedControlWithTheRealEnumValues() {
        val settings = HomeAssistantSetting.load(context)
        val exported = UserSettings(context).exportJson()
        val expectedSettingKeys =
            exported.keys().asSequence().toSet() + HomeAssistantSetting.passwordKeys
        assertEquals(expectedSettingKeys.size, settings.size)
        assertEquals(
            expectedSettingKeys,
            settings.map { it.key }.toSet(),
        )
        val payload = payload()
        val components = payload.getValue("components").jsonObject
        val settingControls = components.filterKeys { it.startsWith("setting_") }
        assertEquals(expectedSettingKeys.size, settingControls.size)
        assertEquals(
            expectedSettingKeys.map { "setting_${it.replace('.', '_')}" }.toSet(),
            settingControls.keys,
        )
        val ids =
            components.values.map {
                it.jsonObject.getValue("unique_id").jsonPrimitive.content
            }
        assertEquals(ids.size, ids.toSet().size)
        components.values.forEach {
            assertEquals(
                "true",
                it.jsonObject["enabled_by_default"]?.jsonPrimitive?.content,
            )
        }
        settings.forEach { setting ->
            val entity = components.getValue(setting.componentId).jsonObject
            val platform = entity.getValue("platform").jsonPrimitive.content
            when (setting.type) {
                RestrictionEntry.TYPE_BOOLEAN -> assertEquals("switch", platform)
                RestrictionEntry.TYPE_INTEGER -> assertEquals("number", platform)
                RestrictionEntry.TYPE_CHOICE -> {
                    assertEquals("select", platform)
                    assertTrue(
                        setting.options.contains(exported.getString(setting.key)),
                    )
                }
                RestrictionEntry.TYPE_STRING,
                RestrictionEntry.TYPE_MULTI_SELECT -> assertEquals("text", platform)
                else -> throw AssertionError("Unmapped setting type: ${setting.key}")
            }
        }
        // Optional fixture for validating the actual generated Jinja with HA tools.
        System.getProperty("haDiscoveryReport")?.let { path ->
            File(path).apply {
                parentFile?.mkdirs()
                writeText(payload.toString())
            }
        }
    }

    @Test
    fun settingsAuthRequirementHasARemoteChoiceWithBothEnumValues() {
        val key = "device.settings_auth_requirement"
        val setting = HomeAssistantSetting.load(context).single { it.key == key }
        assertEquals(RestrictionEntry.TYPE_CHOICE, setting.type)
        assertEquals(listOf("OFF", "REQUIRE"), setting.options)
        assertEquals(
            "select",
            payload()
                .getValue("components")
                .jsonObject
                .getValue(setting.componentId)
                .jsonObject
                .getValue("platform")
                .jsonPrimitive
                .content,
        )
    }

    @Test
    fun settingTemplatesHandleMissingKeysWithoutUndefinedValues() {
        val components = payload().getValue("components").jsonObject
        HomeAssistantSetting.load(context).forEach { setting ->
            val entity = components.getValue(setting.componentId).jsonObject
            val key = JsonPrimitive(setting.key).toString()
            val availability =
                entity
                    .getValue("availability")
                    .jsonArray[1]
                    .jsonObject
                    .getValue("value_template")
                    .jsonPrimitive
                    .content
            assertTrue(
                availability.contains("$key not in value_json.get('managed', {})"),
            )
            if (setting.isPassword) {
                // Passwords are deliberately absent from the public settings map.
                assertEquals(
                    "{{ '' }}",
                    entity.getValue("value_template").jsonPrimitive.content,
                )
                assertFalse(
                    availability.contains(
                        "$key not in value_json.get('settings', {})",
                    ),
                )
            } else {
                assertTrue(
                    availability.contains(
                        "$key not in value_json.get('settings', {})",
                    ),
                )
                assertTrue(
                    entity
                        .getValue("value_template")
                        .jsonPrimitive
                        .content
                        .contains("value_json.get('settings', {}).get($key, "),
                )
                val attributes =
                    entity.getValue("json_attributes_template").jsonPrimitive.content
                assertTrue(
                    attributes.contains("value_json.get('settings', {}).get($key)"),
                )
                assertTrue(
                    attributes.contains(
                        "value_json.get('managed', {}).get($key, false)",
                    ),
                )
            }
        }
    }

    @Test
    fun allWireCommandsAndRequestsHaveDiscoveredControls() {
        val components = payload().getValue("components").jsonObject
        val commandNames = variants(InboundCommandMessage.serializer().descriptor)
        val requestNames = variants(InboundRequestMessage.serializer().descriptor)
        assertEquals(18, commandNames.size)
        assertEquals(5, requestNames.size)
        assertTrue(
            components.keys.containsAll(
                (commandNames - setOf("lock", "unlock")).map {
                    when (it) {
                        "toast" -> "toast_message"
                        "notify" -> "notification_message"
                        "set_volume" -> "media_volume"
                        else -> it
                    }
                },
            ),
        )
        assertTrue(components.containsKey("kiosk_lock"))
        assertTrue(components.keys.containsAll(requestNames))
        requestNames.forEach { assertTrue(components.containsKey("${it}_result")) }
    }

    @Test
    fun passwordInputsHaveBlankStateWithoutCredentialAttributes() {
        val components = payload().getValue("components").jsonObject
        HomeAssistantSetting.load(context)
            .filter { it.isPassword }
            .forEach {
                val entity: JsonObject =
                    components.getValue(it.componentId).jsonObject
                assertEquals(
                    "password",
                    entity.getValue("mode").jsonPrimitive.content,
                )
                assertEquals(
                    discovery.settingsStateTopic,
                    entity["state_topic"]?.jsonPrimitive?.content,
                )
                assertEquals(
                    "{{ '' }}",
                    entity["value_template"]?.jsonPrimitive?.content,
                )
                assertFalse(entity.containsKey("json_attributes_topic"))
            }
    }

    @Test
    fun numberBoundsMatchTheEffectiveSettingsImportBounds() = runBlocking {
        val settings = UserSettings(context)
        HomeAssistantSetting.load(context)
            .filter { it.type == RestrictionEntry.TYPE_INTEGER }
            .forEach {
                assertTrue(
                    settings.importJson(
                        JSONObject().put(it.key, Int.MIN_VALUE).toString(),
                    ),
                )
                assertEquals(
                    it.key,
                    it.range.first,
                    settings.exportJson().getInt(it.key),
                )
                assertTrue(
                    settings.importJson(
                        JSONObject().put(it.key, Int.MAX_VALUE).toString(),
                    ),
                )
                assertEquals(
                    it.key,
                    it.range.last,
                    settings.exportJson().getInt(it.key),
                )
            }
    }

    private fun variants(descriptor: SerialDescriptor): Set<String> {
        val types = descriptor.getElementDescriptor(1)
        return (0 until types.elementsCount)
            .map { types.getElementDescriptor(it).serialName }
            .toSet() - "error"
    }
}
