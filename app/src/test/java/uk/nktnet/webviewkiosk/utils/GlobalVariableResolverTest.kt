package uk.nktnet.webviewkiosk.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import uk.nktnet.webviewkiosk.BuildConfig

class GlobalVariableResolverTest {
    private val instanceId = "instance-id"
    private val appName = "Webview Kiosk"
    private val agent = "Mozilla/5.0 TestWebView/123.0"
    private val resolver =
        GlobalVariableResolver({ instanceId }, { appName }, { agent })

    @Test
    fun expandsEveryGlobalVariableTogetherWithContextVariables() {
        assertEquals(
            " $instanceId/$appName/${BuildConfig.VERSION_NAME}/$agent/user/ " +
                $$"${UNKNOWN}/${app_name} ",
            resolver.replace(
                $$" ${APP_INSTANCE_ID}/${APP_NAME}/${APP_VERSION}/${DEFAULT_USER_AGENT}/${USERNAME}/ " +
                    $$"${UNKNOWN}/${app_name} ",
                mapOf("USERNAME" to "user"),
                trimResult = false,
            ),
        )
    }

    @Test
    fun leavesContextVariablesUnchangedWithoutContext() {
        assertEquals(
            $$"${USERNAME} ${EVENT_TYPE}",
            resolver.replace($$"${USERNAME} ${EVENT_TYPE}"),
        )
    }

    @Test
    fun evaluatesOnlyReferencedProvidersAndOnlyOncePerExpansion() {
        var calls = 0
        val resolver =
            GlobalVariableResolver(
                { error("unexpected instance ID lookup") },
                {
                    ++calls
                    appName
                },
                { error("unexpected WebView lookup") },
            )
        assertEquals("plain", resolver.replace("plain"))
        assertEquals(0, calls)
        assertEquals(
            "$appName/$appName",
            resolver.replace($$"${APP_NAME}/${APP_NAME}"),
        )
        assertEquals(1, calls)
    }

    @Test
    fun missingWebViewDoesNotPreventOtherVariablesFromResolving() {
        val resolver = GlobalVariableResolver({ instanceId }, { appName }, { null })
        assertEquals(
            "$appName " + $$"${DEFAULT_USER_AGENT}",
            resolver.replace($$"${APP_NAME} ${DEFAULT_USER_AGENT}"),
        )
    }

    @Test
    fun replacementsAreLiteralAndNonRecursive() {
        val resolver =
            GlobalVariableResolver(
                { instanceId },
                { $$"${APP_VERSION}" },
                { agent },
            )
        assertEquals(
            $$"${APP_VERSION}",
            resolver.replace($$"${APP_NAME}"),
        )
    }
}
