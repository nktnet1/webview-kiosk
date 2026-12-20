package uk.nktnet.webviewkiosk.utils.webview

import uk.nktnet.webviewkiosk.BuildConfig
import uk.nktnet.webviewkiosk.config.UserAgentVariableName
import uk.nktnet.webviewkiosk.utils.replaceVariables

fun resolveUserAgent(value: String, defaultUserAgent: String): String =
    replaceVariables(
            value,
            mapOf(
                UserAgentVariableName.APP_VERSION.name to BuildConfig.VERSION_NAME,
                UserAgentVariableName.DEFAULT_USER_AGENT.name to defaultUserAgent,
            ),
            trimResult = false,
        )
        .ifBlank { defaultUserAgent }
