package uk.nktnet.webviewkiosk.utils

import android.os.Build
import androidx.webkit.WebViewClientCompat
import java.security.KeyPairGenerator
import java.security.spec.NamedParameterSpec
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.utils.webview.forWebViewRegistration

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
    fun lollipopAndMarshmallowKeepCompatNavigation() {
        val client = WebViewClientCompat()
        val registered = client.forWebViewRegistration {
            throw AssertionError("API 21-23 should skip provider lookup")
        }
        assertSame(client, registered)
    }
}
