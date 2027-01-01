package uk.nktnet.webviewkiosk.utils

import android.os.Build
import androidx.webkit.WebViewFeature
import java.security.KeyPairGenerator
import java.security.spec.NamedParameterSpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.utils.webview.KioskWebViewClient

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk =
        [
            Build.VERSION_CODES.LOLLIPOP,
            Build.VERSION_CODES.LOLLIPOP_MR1,
            Build.VERSION_CODES.M,
        ],
)
class LegacyWebViewSdkCompatibilityTest {
    @Test
    fun hostTlsKeyGenerationWorksAfterLegacySandboxStarts() {
        // SDK downloads use the host TLS provider after earlier sandboxes run.
        val generator = KeyPairGenerator.getInstance("XDH")
        generator.initialize(NamedParameterSpec.X25519)
        val keyPair = generator.generateKeyPair()
        assertNotNull(keyPair.public)
        assertNotNull(keyPair.private)
    }

    @Test
    fun lollipopAndMarshmallowKeepCompatNavigationAndNetworkErrors() {
        for (version in listOf("67.0.3396.87", "95.0.4638.74")) {
            val client = KioskWebViewClient { version }
            val callbacks = compatCallbacks(client).supportedFeatures
            assertTrue(WebViewFeature.SHOULD_OVERRIDE_WITH_REDIRECTS in callbacks)
            assertTrue(WebViewFeature.RECEIVE_WEB_RESOURCE_ERROR in callbacks)
            assertFalse(WebViewFeature.RECEIVE_HTTP_ERROR in callbacks)
        }
    }
}
