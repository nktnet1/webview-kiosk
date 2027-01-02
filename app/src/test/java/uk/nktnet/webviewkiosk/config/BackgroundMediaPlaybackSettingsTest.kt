package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.content.RestrictionsManager
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class BackgroundMediaPlaybackSettingsTest {
    private lateinit var context: Context
    private lateinit var settings: UserSettings
    private lateinit var restrictions: RestrictionsManager
    private val key = UserSettingsKeys.WebEngine.BACKGROUND_MEDIA_PLAYBACK

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        restrictions =
            context.getSystemService(Context.RESTRICTIONS_SERVICE)
                as RestrictionsManager
        shadowOf(restrictions).publishRestrictions(Bundle())
        settings = UserSettings(context)
    }

    @Test
    fun defaultsFalseAndPersistsAndRoundTrips() = runBlocking {
        assertFalse(settings.backgroundMediaPlayback)
        assertFalse(settings.exportJson().getBoolean(key))
        settings.backgroundMediaPlayback = true
        assertTrue(UserSettings(context).backgroundMediaPlayback)
        val exported = settings.exportJson().toString()
        settings.backgroundMediaPlayback = false
        assertTrue(settings.importJson(exported))
        assertTrue(settings.backgroundMediaPlayback)
        assertTrue(settings.importJson(JSONObject().put(key, false).toString()))
        assertFalse(UserSettings(context).backgroundMediaPlayback)
    }

    @Test
    fun olderImportsPreserveCurrentValue() = runBlocking {
        assertTrue(settings.importJson("{}"))
        assertFalse(settings.backgroundMediaPlayback)
        settings.backgroundMediaPlayback = true
        assertTrue(settings.importJson("{}"))
        assertTrue(settings.backgroundMediaPlayback)
    }

    @Test
    fun managedValuesOverridePreferencesAndCannotBeChangedLocally() = runBlocking {
        settings.backgroundMediaPlayback = true
        shadowOf(restrictions)
            .publishRestrictionsAndAwait(Bundle().apply { putBoolean(key, false) })
        assertTrue(settings.isRestricted(key))
        assertFalse(settings.backgroundMediaPlayback)
        settings.backgroundMediaPlayback = true
        assertTrue(settings.importJson(JSONObject().put(key, true).toString()))
        assertFalse(settings.exportJson().getBoolean(key))
        shadowOf(restrictions).publishRestrictionsAndAwait(Bundle())
        assertFalse(settings.isRestricted(key))
        assertTrue(settings.backgroundMediaPlayback)
    }
}
