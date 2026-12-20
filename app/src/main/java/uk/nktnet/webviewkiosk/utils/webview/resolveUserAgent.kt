package uk.nktnet.webviewkiosk.utils.webview

import android.content.Context
import android.webkit.WebSettings
import uk.nktnet.webviewkiosk.BuildConfig
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserAgentVariableName
import uk.nktnet.webviewkiosk.utils.replaceVariables

fun resolveUserAgent(context: Context, value: String): String =
    resolveUserAgent(
        value,
        WebSettings.getDefaultUserAgent(context),
        context.getString(R.string.app_name),
    )

fun resolveUserAgent(
    value: String,
    defaultUserAgent: String,
    appName: String,
): String =
    replaceVariables(
            value,
            mapOf(
                UserAgentVariableName.APP_NAME.name to appName,
                UserAgentVariableName.APP_VERSION.name to BuildConfig.VERSION_NAME,
                UserAgentVariableName.DEFAULT_USER_AGENT.name to defaultUserAgent,
            ),
            trimResult = false,
        )
        .ifBlank { defaultUserAgent }
