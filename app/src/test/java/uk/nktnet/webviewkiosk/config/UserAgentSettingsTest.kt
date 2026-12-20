package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.content.RestrictionsManager
import android.os.Build
import android.os.Bundle
import android.webkit.WebSettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.BuildConfig
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.utils.webview.resolveUserAgent

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class UserAgentSettingsTest {
    private lateinit var context: Context
    private lateinit var settings: UserSettings
    private lateinit var restrictions: RestrictionsManager
    private val key = UserSettingsKeys.WebEngine.USER_AGENT
    private val template = $$"${DEFAULT_USER_AGENT} (${APP_NAME} ${APP_VERSION})"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences(UserSettingsKeys.PREFS_NAME, 0)
            .edit()
            .clear()
            .commit()
        restrictions =
            context.getSystemService(Context.RESTRICTIONS_SERVICE)
                as RestrictionsManager
        shadowOf(restrictions).setApplicationRestrictions(Bundle())
        settings = UserSettings(context)
    }

    @Test
    fun storesAndExportsTemplateRatherThanExpandedUserAgent() {
        settings.userAgent = template
        assertEquals(template, UserSettings(context).userAgent)
        val defaultAgent = WebSettings.getDefaultUserAgent(context)
        val appName = context.getString(R.string.app_name)
        assertEquals(
            "$defaultAgent ($appName ${BuildConfig.VERSION_NAME})",
            resolveUserAgent(context, settings.userAgent),
        )

        val exported = settings.exportJson()
        assertEquals(template, exported.getString(key))
        settings.userAgent = ""
        assertTrue(settings.importJson(exported.toString()))
        assertEquals(template, settings.userAgent)
    }

    @Test
    fun managedTemplateIsResolvedWithoutChangingTheRestrictedSetting() {
        settings.userAgent = "Custom/1.0"
        shadowOf(restrictions)
            .setApplicationRestrictions(Bundle().apply { putString(key, template) })
        assertTrue(settings.isRestricted(key))
        val defaultAgent = WebSettings.getDefaultUserAgent(context)
        val appName = context.getString(R.string.app_name)
        assertEquals(
            "$defaultAgent ($appName ${BuildConfig.VERSION_NAME})",
            resolveUserAgent(context, settings.userAgent),
        )
        assertTrue(
            settings.importJson(JSONObject().put(key, "Other/1.0").toString()),
        )
        assertEquals(template, settings.exportJson().getString(key))
    }
}
