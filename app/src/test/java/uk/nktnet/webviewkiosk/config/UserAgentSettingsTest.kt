@file:Suppress("UsePropertyAccessSyntax")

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
    fun blankAndLiteralUserAgentsRemainUnchanged() {
        assertEquals("", settings.userAgent)
        settings.userAgent = "  "
        assertEquals("  ", settings.userAgent)
        settings.userAgent = "Custom/1.0"
        assertEquals("Custom/1.0", settings.userAgent)
        assertEquals("Custom/1.0", settings.raw().userAgent)
    }

    @Test
    fun storesAndExportsTemplateRatherThanExpandedUserAgent() {
        settings.userAgent = template
        assertEquals(template, UserSettings(context).raw().userAgent)
        val defaultAgent = WebSettings.getDefaultUserAgent(context)
        val appName = context.getString(R.string.app_name)
        assertEquals(
            "$defaultAgent ($appName ${BuildConfig.VERSION_NAME})",
            settings.userAgent,
        )

        val exported = settings.exportJson()
        assertEquals(template, exported.getString(key))
        settings.userAgent = ""
        assertTrue(settings.importJson(exported.toString()))
        assertEquals(template, settings.raw().userAgent)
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
            settings.userAgent,
        )
        assertTrue(
            settings.importJson(JSONObject().put(key, "Other/1.0").toString()),
        )
        assertEquals(template, settings.exportJson().getString(key))
    }

    @Test
    fun onlyOptedInPreferencesExpandAndTransfersRemainRaw() {
        val instanceId = SystemSettings(context).appInstanceId
        val appName = context.getString(R.string.app_name)
        val template = $$"${APP_NAME}/${APP_VERSION}/${APP_INSTANCE_ID}"
        val expanded = "$appName/${BuildConfig.VERSION_NAME}/$instanceId"
        settings.homeUrl = template
        settings.websiteBlacklist = "  $template  "
        settings.customScriptOnPageStart = template
        settings.mqttServerHost = template
        settings.mqttUsername = template
        settings.mqttPassword = template
        settings.customAuthPassword = template
        settings.mqttHomeAssistantDeviceName = template
        settings.unifiedPushMessageForDistributor = template
        settings.searchProviderUrl = template
        settings.websiteBookmarks = template
        settings.mqttWillPayload = template
        settings.unifiedPushInstance = template
        assertEquals(template, settings.homeUrl)
        assertEquals("  $template  ", settings.websiteBlacklist)
        assertEquals(template, settings.customScriptOnPageStart)
        assertEquals(template, settings.mqttServerHost)
        assertEquals(template, settings.mqttUsername)
        assertEquals(template, settings.mqttPassword)
        assertEquals(template, settings.customAuthPassword)
        assertEquals(template, settings.mqttHomeAssistantDeviceName)
        assertEquals(template, settings.unifiedPushMessageForDistributor)
        assertEquals(template, settings.searchProviderUrl)
        assertEquals(template, settings.websiteBookmarks)
        assertEquals(expanded, settings.mqttWillPayload)
        assertEquals(expanded, settings.unifiedPushInstance)
        assertEquals(template, settings.raw().homeUrl)
        assertEquals(template, settings.raw().mqttWillPayload)
        assertTrue(
            settings.importJson(JSONObject().put(key, "Custom/1.0").toString()),
        )
        assertEquals(template, settings.raw().mqttWillPayload)
        assertEquals(
            template,
            settings.exportJson().getString(UserSettingsKeys.Mqtt.Will.PAYLOAD),
        )
        assertEquals(expanded, settings.mqttWillPayload)
    }
}
