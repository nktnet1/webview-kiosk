package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.content.RestrictionsManager
import android.os.Build
import android.os.Bundle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class KioskControlPanelTapsSettingsTest {
    private lateinit var context: Context
    private lateinit var settings: UserSettings
    private lateinit var restrictions: RestrictionsManager
    private val key = UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_TAPS

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences(UserSettingsKeys.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        restrictions =
            context.getSystemService(Context.RESTRICTIONS_SERVICE)
                as RestrictionsManager
        setManagedRestrictions(Bundle())
        settings = UserSettings(context)
    }

    // The shadow exposes a public setter and a protected getter.
    @Suppress("UsePropertyAccessSyntax")
    private fun setManagedRestrictions(bundle: Bundle) {
        shadowOf(restrictions).setApplicationRestrictions(bundle)
    }

    @Test
    fun defaultsToTenAndRoundTripsAsAnInteger() {
        assertEquals(10, settings.kioskControlPanelRequiredTaps)
        assertTrue(settings.importJson("{}"))
        assertEquals(10, settings.kioskControlPanelRequiredTaps)

        settings.kioskControlPanelRequiredTaps = 18
        assertEquals(18, UserSettings(context).kioskControlPanelRequiredTaps)
        val exported = settings.exportJson()
        assertEquals(18, exported.get(key))
        settings.kioskControlPanelRequiredTaps = 22
        assertTrue(settings.importJson(exported.toString()))
        assertTrue(settings.importJson("{}"))
        assertEquals(18, settings.kioskControlPanelRequiredTaps)
    }

    @Test
    fun clampsLocalWritesAndImportedIntegers() {
        settings.kioskControlPanelRequiredTaps = 0
        assertEquals(10, settings.kioskControlPanelRequiredTaps)
        settings.kioskControlPanelRequiredTaps = 31
        assertEquals(30, settings.kioskControlPanelRequiredTaps)

        assertTrue(
            settings.importJson(JSONObject().put(key, Long.MIN_VALUE).toString()),
        )
        assertEquals(10, settings.kioskControlPanelRequiredTaps)
        assertTrue(
            settings.importJson(JSONObject().put(key, Long.MAX_VALUE).toString()),
        )
        assertEquals(30, settings.kioskControlPanelRequiredTaps)
    }

    @Test
    fun importsWholeNumbersAndIgnoresInvalidTapCounts() {
        settings.kioskControlPanelRequiredTaps = 27
        for (value in listOf(19.9, "19", true, JSONObject.NULL)) {
            assertTrue(settings.importJson(JSONObject().put(key, value).toString()))
            assertEquals(27, settings.kioskControlPanelRequiredTaps)
        }

        assertTrue(settings.importJson("""{"$key":19.0}"""))
        assertEquals(19, settings.kioskControlPanelRequiredTaps)
    }

    @Test
    fun managedValuesOverrideLocalWritesAndImportsUntilPolicyIsRemoved() {
        settings.kioskControlPanelRequiredTaps = 18
        setManagedRestrictions(Bundle().apply { putInt(key, 45) })
        assertTrue(settings.isRestricted(key))
        assertEquals(30, settings.kioskControlPanelRequiredTaps)

        settings.kioskControlPanelRequiredTaps = 22
        assertTrue(settings.importJson(JSONObject().put(key, 25).toString()))
        assertEquals(30, settings.exportJson().getInt(key))

        setManagedRestrictions(
            Bundle().apply {
                putString(key, "20")
                putString(UserSettingsKeys.Mqtt.Connection.SERVER_PORT, "8883")
            },
        )
        assertEquals(10, settings.kioskControlPanelRequiredTaps)
        assertEquals(1, settings.mqttServerPort)

        setManagedRestrictions(Bundle())
        assertFalse(settings.isRestricted(key))
        assertEquals(18, settings.kioskControlPanelRequiredTaps)
    }
}
