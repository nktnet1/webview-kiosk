package uk.nktnet.webviewkiosk.utils.webview

import android.os.Build
import android.security.KeyChainException
import java.security.PrivateKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk =
        [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.M, Build.VERSION_CODES.P],
)
class MutualTlsDiagnosticsTest {
    private val key =
        object : PrivateKey {
            override fun getAlgorithm() = "RSA"

            override fun getFormat() = "PKCS#8"

            override fun getEncoded() = byteArrayOf()
        }

    @Before
    fun clearLogs() {
        ShadowLog.clear()
    }

    @Test
    fun requestStartIncludesBootTimeAndLockStateWithDistinctRequestIds() {
        repeat(2) {
            MutualTlsDiagnostics().start(RuntimeEnvironment.getApplication(), false)
        }
        val logs = messages()
        assertEquals(2, logs.size)
        logs.forEach {
            assertTrue(it.contains("elapsedRealtimeMs="))
            assertTrue(it.contains("sdk=${Build.VERSION.SDK_INT}"))
            assertTrue(it.contains("keyguardLocked="))
            assertTrue(it.contains("deviceLocked="))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                assertTrue(it.contains("deviceLocked=null"))
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                assertTrue(it.contains("userUnlocked=null"))
            }
        }
        assertFalse(logs[0].substringBefore(' ') == logs[1].substringBefore(' '))
    }

    @Test
    fun privateKeyFailureReportsCauseAndSafeHintWithoutExceptionMessages() {
        val result =
            loadMutualTlsCredentials(
                MutualTlsDiagnostics(),
                {
                    throw KeyChainException(
                        "sensitive-alias",
                        IllegalStateException(
                            "uid 123 doesn't have permission to access the requested alias sensitive-alias",
                        ),
                    )
                },
                { error("Certificate lookup must not run after a key failure") },
            )
        assertNull(result)
        val log = messages().joinToString("\n")
        assertTrue(log.contains("getPrivateKey failed"))
        assertTrue(log.contains("android.security.KeyChainException"))
        assertTrue(log.contains("java.lang.IllegalStateException:missing-grant"))
        assertFalse(log.contains("sensitive-alias"))
        assertFalse(log.contains("getCertificateChain start"))
        assertTrue(ShadowLog.getLogsForTag("MutualTls").all { it.throwable == null })
    }

    @Test
    fun certificateChainFailureIsDistinguishedFromPrivateKeyFailure() {
        val result =
            loadMutualTlsCredentials(
                MutualTlsDiagnostics(),
                { key },
                {
                    throw KeyChainException(
                        IllegalStateException("keystore is LOCKED"),
                    )
                },
            )
        assertNull(result)
        val log = messages().joinToString("\n")
        assertTrue(log.contains("getPrivateKey present=true"))
        assertTrue(log.contains("getCertificateChain failed"))
        assertTrue(log.contains("java.lang.IllegalStateException:keystore-locked"))
        assertFalse(log.contains("getPrivateKey failed"))
    }

    @Test
    fun recognisesMarshmallowKeystoreFailureMessages() {
        val reasons =
            mapOf(
                "keystore had a problem" to "keystore-request-failed",
                "User authentication required" to "authentication-required",
                "Keystore not initialized" to "keystore-uninitialized",
                "Permission denied" to "permission-denied",
                "Key not found" to "key-not-found",
                "Key blob corrupted" to "key-corrupted",
                "Operation requires authorization" to "authorization-required",
                "System error" to "system-error",
            )
        reasons.forEach { (message, hint) ->
            MutualTlsDiagnostics()
                .failure("getPrivateKey", KeyChainException(message))
            val log = messages().last()
            assertTrue(log.contains("android.security.KeyChainException:$hint"))
            assertFalse(log.contains(message))
        }
    }

    @Test
    fun nullPrivateKeyAndEmptyChainKeepOriginalLookupOrderAndResult() {
        var chainLookups = 0
        val result =
            loadMutualTlsCredentials(
                MutualTlsDiagnostics(),
                { null },
                {
                    chainLookups++
                    emptyArray()
                },
            )
        assertNull(result)
        assertEquals(1, chainLookups)
        val log = messages().joinToString("\n")
        assertTrue(log.contains("getPrivateKey present=false"))
        assertTrue(
            log.contains("getCertificateChain count=0 credentialsAvailable=false"),
        )
    }

    @Test
    fun nullChainIsLoggedSeparatelyFromAnEmptyChain() {
        assertNull(
            loadMutualTlsCredentials(MutualTlsDiagnostics(), { key }, { null }),
        )
        assertTrue(
            messages().any {
                it.contains(
                    "getCertificateChain count=null credentialsAvailable=false",
                )
            },
        )
    }

    private fun messages() = ShadowLog.getLogsForTag("MutualTls").map { it.msg }
}
