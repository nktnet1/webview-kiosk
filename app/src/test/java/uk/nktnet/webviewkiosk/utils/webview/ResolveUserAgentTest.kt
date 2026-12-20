package uk.nktnet.webviewkiosk.utils.webview

import org.junit.Assert.assertEquals
import org.junit.Test
import uk.nktnet.webviewkiosk.BuildConfig

class ResolveUserAgentTest {
    private val defaultAgent = "Mozilla/5.0 TestWebView/123.0"
    private val appName = "Webview Kiosk"

    @Test
    fun blankAgentUsesSystemDefault() {
        for (value in listOf("", "  ", "\t\n")) {
            assertEquals(
                defaultAgent,
                resolveUserAgent(value, defaultAgent, appName),
            )
        }
    }

    @Test
    fun literalCustomAgentStillWorks() {
        assertEquals(
            "Custom/1.0",
            resolveUserAgent("Custom/1.0", defaultAgent, appName),
        )
        assertEquals(
            "  Custom/1.0  ",
            resolveUserAgent("  Custom/1.0  ", defaultAgent, appName),
        )
    }

    @Test
    fun expandsDefaultAgentAndInstalledAppVersion() {
        assertEquals(
            "$defaultAgent ${BuildConfig.VERSION_NAME}",
            resolveUserAgent(
                $$"${DEFAULT_USER_AGENT} ${APP_VERSION}",
                defaultAgent,
                appName,
            ),
        )
        assertEquals(
            "WebViewKiosk/${BuildConfig.VERSION_NAME}",
            resolveUserAgent($$"WebViewKiosk/${APP_VERSION}", defaultAgent, appName),
        )
        assertEquals(
            defaultAgent,
            resolveUserAgent($$"${DEFAULT_USER_AGENT}", defaultAgent, appName),
        )
    }

    @Test
    fun expandsAppNameAlongsideTheDefaultAgentAndVersion() {
        val template = $$"${DEFAULT_USER_AGENT} (${APP_NAME} ${APP_VERSION})"
        for (name in listOf(appName, "WK Debug")) {
            assertEquals(
                "$defaultAgent ($name ${BuildConfig.VERSION_NAME})",
                resolveUserAgent(template, defaultAgent, name),
            )
            assertEquals(
                "$name/$name",
                resolveUserAgent($$"${APP_NAME}/${APP_NAME}", defaultAgent, name),
            )
        }
    }

    @Test
    fun handlesRepeatedVariablesAndLeavesUnsupportedVariablesUnchanged() {
        assertEquals(
            " $defaultAgent ${BuildConfig.VERSION_NAME} ${BuildConfig.VERSION_NAME} " +
                $$"${USERNAME} ${APP_INSTANCE_ID} ${app_name} ${app_version} ${unknown} ",
            resolveUserAgent(
                $$" ${DEFAULT_USER_AGENT} ${APP_VERSION} ${APP_VERSION} " +
                    $$"${USERNAME} ${APP_INSTANCE_ID} ${app_name} ${app_version} ${unknown} ",
                defaultAgent,
                appName,
            ),
        )
    }

    @Test
    fun expandsAgainstTheSuppliedDefaultAgentEachTime() {
        val template = $$"${DEFAULT_USER_AGENT} ${APP_VERSION}"
        for (agent in listOf(defaultAgent, "Mozilla/5.0 TestWebView/124.0")) {
            assertEquals(
                "$agent ${BuildConfig.VERSION_NAME}",
                resolveUserAgent(template, agent, appName),
            )
        }
    }
}
