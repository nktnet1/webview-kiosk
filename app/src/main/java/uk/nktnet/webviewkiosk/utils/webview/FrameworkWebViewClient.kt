package uk.nktnet.webviewkiosk.utils.webview

import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.webkit.ClientCertRequest
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import androidx.webkit.WebViewClientCompat

/**
 * WebView 67-104 constructs a public WebResourceResponse before calling the AndroidX
 * HTTP error callback. It rejects status codes above 599. WebView 67-72 also fails
 * on empty reason phrases (crbug.com/925887). The framework path skips this
 * validation, as does the AndroidX path from stable WebView 105.
 * https://chromium.googlesource.com/chromium/src/+/509be3a549fe30c31e31d81b54a2493fe0be1de2
 *
 * On API 21-23 only compat can distinguish iframes in shouldOverrideUrlLoading. Keep
 * compat there and when the provider version is unknown.
 */
internal fun WebViewClientCompat.forWebViewRegistration(
    providerVersion: () -> String?,
): WebViewClient {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
        return this
    }
    val version =
        try {
            withWebViewProvider(providerVersion)
        } catch (_: Exception) {
            null
        }
    val major = version?.substringBefore('.')?.trim()?.toIntOrNull()
    return if (major in 67..104) {
        FrameworkWebViewClient(this)
    } else {
        this
    }
}

// Keep these forwarders in sync with the callbacks in createCustomWebview.
private class FrameworkWebViewClient(private val delegate: WebViewClientCompat) :
    WebViewClient() {
    override fun onReceivedClientCertRequest(
        view: WebView?,
        request: ClientCertRequest?,
    ) = delegate.onReceivedClientCertRequest(view, request)

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) =
        delegate.onPageStarted(view, url, favicon)

    override fun onPageFinished(view: WebView?, url: String?) =
        delegate.onPageFinished(view, url)

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?,
    ): WebResourceResponse? = delegate.shouldInterceptRequest(view, request)

    override fun shouldOverrideUrlLoading(
        view: WebView,
        request: WebResourceRequest,
    ): Boolean = delegate.shouldOverrideUrlLoading(view, request)

    @Suppress("DEPRECATION")
    @Deprecated("For API < 24")
    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean =
        delegate.shouldOverrideUrlLoading(view, url)

    override fun doUpdateVisitedHistory(
        view: WebView?,
        url: String?,
        isReload: Boolean,
    ) = delegate.doUpdateVisitedHistory(view, url, isReload)

    override fun onReceivedHttpAuthRequest(
        view: WebView?,
        handler: HttpAuthHandler?,
        host: String?,
        realm: String?,
    ) = delegate.onReceivedHttpAuthRequest(view, handler, host, realm)

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse,
    ) = delegate.onReceivedHttpError(view, request, errorResponse)

    @RequiresApi(Build.VERSION_CODES.M)
    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError,
    ) = delegate.onReceivedError(view, request, error)

    @Suppress("DEPRECATION")
    @Deprecated("For API < 23")
    override fun onReceivedError(
        view: WebView?,
        errorCode: Int,
        description: String?,
        failingUrl: String?,
    ) = delegate.onReceivedError(view, errorCode, description, failingUrl)

    override fun onReceivedSslError(
        view: WebView?,
        handler: SslErrorHandler?,
        error: SslError?,
    ) = delegate.onReceivedSslError(view, handler, error)

    @RequiresApi(Build.VERSION_CODES.M)
    override fun onPageCommitVisible(view: WebView, url: String) =
        delegate.onPageCommitVisible(view, url)

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    override fun onSafeBrowsingHit(
        view: WebView,
        request: WebResourceRequest,
        threatType: Int,
        callback: SafeBrowsingResponse,
    ) = delegate.onSafeBrowsingHit(view, request, threatType, callback)

    @RequiresApi(Build.VERSION_CODES.O)
    override fun onRenderProcessGone(
        view: WebView,
        detail: RenderProcessGoneDetail,
    ): Boolean = delegate.onRenderProcessGone(view, detail)
}
