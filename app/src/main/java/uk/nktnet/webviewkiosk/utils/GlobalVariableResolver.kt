package uk.nktnet.webviewkiosk.utils

import android.content.Context
import android.util.Log
import android.webkit.WebSettings
import uk.nktnet.webviewkiosk.BuildConfig
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.GlobalVariableName
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.utils.webview.withWebViewProvider

internal class GlobalVariableResolver(
    private val appInstanceId: () -> String,
    private val appName: () -> String,
    private val defaultUserAgent: () -> String?,
) {
    constructor(
        context: Context,
        appInstanceId: String? = null,
    ) : this(
        appInstanceId = { appInstanceId ?: SystemSettings(context).appInstanceId },
        appName = { context.getString(R.string.app_name) },
        defaultUserAgent = {
            try {
                withWebViewProvider { WebSettings.getDefaultUserAgent(context) }
            } catch (e: RuntimeException) {
                // MQTT and UnifiedPush can run without a working WebView provider.
                Log.w(
                    Constants.APP_SCHEME,
                    "Unable to resolve DEFAULT_USER_AGENT",
                    e,
                )
                null
            }
        },
    )

    companion object {
        val userAgentToken = $$"${$${GlobalVariableName.DEFAULT_USER_AGENT.name}}"
    }

    // Capture only provider-dependent values on a worker. Other variables
    // remain live, and replacements still expand in a single pass.
    fun webViewVariables(): Map<String, String> =
        mapOf(
            GlobalVariableName.DEFAULT_USER_AGENT.name to
                (defaultUserAgent() ?: userAgentToken),
        )

    fun replace(
        value: String,
        additionalReplacementMap: Map<String, String> = emptyMap(),
        trimResult: Boolean = true,
    ): String {
        if (!value.contains($$"${")) {
            return if (trimResult) {
                value.trim()
            } else {
                value
            }
        }

        // Resolve values on demand and at most once per template. In particular,
        // unrelated settings must not initialise Android WebView.
        val instanceId by lazy(LazyThreadSafetyMode.NONE) { appInstanceId() }
        val name by lazy(LazyThreadSafetyMode.NONE) { appName() }
        val agent by lazy(LazyThreadSafetyMode.NONE) { defaultUserAgent() }
        return replaceVariables(value, trimResult) { key ->
            additionalReplacementMap[key]
                ?: when (key) {
                    GlobalVariableName.APP_INSTANCE_ID.name -> instanceId
                    GlobalVariableName.APP_NAME.name -> name
                    GlobalVariableName.APP_VERSION.name -> BuildConfig.VERSION_NAME
                    GlobalVariableName.DEFAULT_USER_AGENT.name -> agent
                    else -> null
                }
        }
    }
}
