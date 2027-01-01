package uk.nktnet.webviewkiosk.utils.webview

import android.annotation.SuppressLint
import android.content.Context
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * WebView 67-104 can throw before dispatching onReceivedHttpError to AndroidX for
 * statuses above 599 or, before 73, empty reason phrases. Decline only that
 * callback. Chromium uses the unchecked framework path on API 23+ and skips HTTP
 * error delivery on API 21-22. Keep request-aware navigation on every API so an
 * iframe cannot be mistaken for the main document.
 *
 * https://chromium.googlesource.com/chromium/src/+/509be3a549fe30c31e31d81b54a2493fe0be1de2
 */
internal open class KioskWebViewClient(providerVersion: () -> String?) :
    WebViewClientCompat() {
    constructor(
        context: Context,
    ) : this({
        WebViewCompat.getCurrentWebViewPackage(context)?.versionName
    })

    private val skipCompatHttpError: Boolean

    init {
        val version =
            try {
                withWebViewProvider(providerVersion)
            } catch (_: Exception) {
                null
            }
        skipCompatHttpError =
            version?.substringBefore('.')?.trim()?.toIntOrNull() in 67..104
    }

    // This is AndroidX's internal contract with Chromium. OpenWebViewClientFeatures
    // verifies and opens this getter at build time. Never change the shared array.
    @SuppressLint("RestrictedApi")
    final override fun getSupportedFeatures(): Array<String> {
        val features = super.getSupportedFeatures()
        if (!skipCompatHttpError) {
            return features
        }
        return features
            .filterNot { it == WebViewFeature.RECEIVE_HTTP_ERROR }
            .toTypedArray()
    }
}
