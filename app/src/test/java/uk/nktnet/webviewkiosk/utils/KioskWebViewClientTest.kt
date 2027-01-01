package uk.nktnet.webviewkiosk.utils

import android.os.Build
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewFeature
import org.chromium.support_lib_boundary.WebViewClientBoundaryInterface
import org.chromium.support_lib_boundary.util.BoundaryInterfaceReflectionUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.utils.webview.KioskWebViewClient

// Use the same proxy and feature lookup as the provider. Calling the app's
// onReceivedHttpError directly would miss a crash during response construction.
internal fun compatCallbacks(
    client: WebViewClientCompat,
): WebViewClientBoundaryInterface =
    requireNotNull(
        BoundaryInterfaceReflectionUtil.castToSuppLibClass(
            WebViewClientBoundaryInterface::class.java,
            BoundaryInterfaceReflectionUtil.createInvocationHandlerFor(client),
        ),
    )

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.R])
class KioskWebViewClientTest {
    @Test
    fun onlyAffectedClientsDeclineOnlyHttpErrors() {
        val stock = WebViewClientCompat()
        val original = compatCallbacks(stock).supportedFeatures.toList()
        assertTrue(WebViewFeature.RECEIVE_HTTP_ERROR in original)
        val filtered = original - WebViewFeature.RECEIVE_HTTP_ERROR
        val modern = KioskWebViewClient { "105.0.5195.68" }
        for (version in
            listOf(
                "67.0.3396.87",
                "72.0.3626.105",
                "73.0.3683.90",
                "104.0.5112.97",
            )) {
            val affected = KioskWebViewClient { version }
            assertEquals(
                version,
                filtered,
                compatCallbacks(affected).supportedFeatures.toList(),
            )
            assertEquals(original, compatCallbacks(stock).supportedFeatures.toList())
            assertEquals(
                original,
                compatCallbacks(modern).supportedFeatures.toList(),
            )
        }
    }

    @Test
    fun unaffectedAndUnavailableProvidersKeepEveryCallback() {
        val original =
            compatCallbacks(WebViewClientCompat()).supportedFeatures.toList()
        for (version in
            listOf(
                "66.0.3359.158",
                "105.0.5195.68",
                "130.0.6723.73",
                null,
                "",
                "unknown",
                "0",
            )) {
            val client = KioskWebViewClient { version }
            assertEquals(
                version,
                original,
                compatCallbacks(client).supportedFeatures.toList(),
            )
        }
        for (failure in listOf(SecurityException(), NoClassDefFoundError())) {
            val client = KioskWebViewClient { throw failure }
            assertEquals(
                original,
                compatCallbacks(client).supportedFeatures.toList(),
            )
        }
    }
}
