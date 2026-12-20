package uk.nktnet.webviewkiosk.utils.webview

import org.junit.Assert.assertEquals
import org.junit.Test
import uk.nktnet.webviewkiosk.BuildConfig

class ResolveUserAgentTest {
    private val defaultAgent = "Mozilla/5.0 TestWebView/123.0"

    @Test
    fun blankAgentUsesSystemDefault() {
        for (value in listOf("", "  ", "\t\n")) {
            assertEquals(defaultAgent, resolveUserAgent(value, defaultAgent))
        }
    }

    @Test
    fun literalCustomAgentStillWorks() {
        assertEquals("Custom/1.0", resolveUserAgent("Custom/1.0", defaultAgent))
        assertEquals(
            "  Custom/1.0  ",
            resolveUserAgent("  Custom/1.0  ", defaultAgent),
        )
    }

    @Test
    fun expandsDefaultAgentAndInstalledAppVersion() {
        assertEquals(
            "$defaultAgent ${BuildConfig.VERSION_NAME}",
            resolveUserAgent($$"${DEFAULT_USER_AGENT} ${APP_VERSION}", defaultAgent),
        )
        assertEquals(
            "WebViewKiosk/${BuildConfig.VERSION_NAME}",
            resolveUserAgent($$"WebViewKiosk/${APP_VERSION}", defaultAgent),
        )
        assertEquals(
            defaultAgent,
            resolveUserAgent($$"${DEFAULT_USER_AGENT}", defaultAgent),
        )
    }

    @Test
    fun handlesRepeatedVariablesAndLeavesUnsupportedVariablesUnchanged() {
        assertEquals(
            " $defaultAgent ${BuildConfig.VERSION_NAME} ${BuildConfig.VERSION_NAME} " +
                $$"${USERNAME} ${APP_INSTANCE_ID} ${app_version} ${unknown} ",
            resolveUserAgent(
                $$" ${DEFAULT_USER_AGENT} ${APP_VERSION} ${APP_VERSION} " +
                    $$"${USERNAME} ${APP_INSTANCE_ID} ${app_version} ${unknown} ",
                defaultAgent,
            ),
        )
    }

    @Test
    fun expandsAgainstTheSuppliedDefaultAgentEachTime() {
        val template = $$"${DEFAULT_USER_AGENT} ${APP_VERSION}"
        for (agent in listOf(defaultAgent, "Mozilla/5.0 TestWebView/124.0")) {
            assertEquals(
                "$agent ${BuildConfig.VERSION_NAME}",
                resolveUserAgent(template, agent),
            )
        }
    }
}
