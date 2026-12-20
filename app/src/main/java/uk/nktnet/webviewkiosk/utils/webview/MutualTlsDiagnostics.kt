package uk.nktnet.webviewkiosk.utils.webview

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Correlate concurrent client certificate requests without logging site names,
 * aliases, certificate contents or potentially sensitive exception messages.
 */
internal class MutualTlsDiagnostics {
    private val requestId = nextRequestId.incrementAndGet()

    fun start(context: Context, pdf: Boolean) {
        val keyguard = runCatching {
            context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        }
            .getOrNull()
        val keyguardLocked = runCatching { keyguard?.isKeyguardLocked }.getOrNull()
        val deviceLocked =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { keyguard?.isDeviceLocked }.getOrNull()
            } else {
                null
            }
        val userUnlocked =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching {
                    context.getSystemService(UserManager::class.java)?.isUserUnlocked
                }
                    .getOrNull()
            } else {
                null
            }
        info(
            "start sdk=${Build.VERSION.SDK_INT} pdf=$pdf " +
                "keyguardLocked=$keyguardLocked deviceLocked=$deviceLocked " +
                "userUnlocked=$userUnlocked",
        )
    }

    fun info(message: String) {
        Log.i(TAG, prefix() + message)
    }

    fun failure(operation: String, error: Throwable) {
        val causes =
            generateSequence(error) { it.cause }
                .take(8)
                .joinToString(" -> ") {
                    val message = it.message.orEmpty().lowercase(Locale.ROOT)
                    // Older KeyChain services and KeyStore use exception messages
                    // to distinguish failure reasons. Log only fixed hints for
                    // recognised messages, never the original text.
                    val hint =
                        when (message) {
                            "keystore is locked" -> ":keystore-locked"
                            "keystore is uninitialized",
                            "keystore not initialized" -> ":keystore-uninitialized"
                            "keystore had a problem" -> ":keystore-request-failed"
                            "user authentication required" ->
                                ":authentication-required"
                            "permission denied" -> ":permission-denied"
                            "key not found" -> ":key-not-found"
                            "key blob corrupted" -> ":key-corrupted"
                            "operation requires authorization" ->
                                ":authorization-required"
                            "system error" -> ":system-error"
                            else ->
                                if (
                                    "doesn't have permission to access the requested alias" in
                                        message
                                ) {
                                    ":missing-grant"
                                } else {
                                    ""
                                }
                        }
                    val origin =
                        it.stackTrace
                            .firstOrNull()
                            ?.let { frame ->
                                " at ${frame.className}.${frame.methodName}:${frame.lineNumber}"
                            }
                            .orEmpty()
                    it.javaClass.name + hint + origin
                }
        Log.w(TAG, prefix() + "$operation failed causes=$causes")
    }

    private fun prefix() =
        "request=$requestId elapsedRealtimeMs=${SystemClock.elapsedRealtime()} "

    companion object {
        private const val TAG = "MutualTls"
        private val nextRequestId = AtomicInteger()
    }
}

/** Keep credential lookup and failure handling identical for diagnostic builds. */
internal fun loadMutualTlsCredentials(
    diagnostics: MutualTlsDiagnostics,
    getPrivateKey: () -> PrivateKey?,
    getCertificateChain: () -> Array<X509Certificate>?,
): MutualTlsCredentials? {
    var operation = "getPrivateKey"
    return runCatching {
        diagnostics.info("$operation start")
        val privateKey = getPrivateKey()
        diagnostics.info("$operation present=${privateKey != null}")

        operation = "getCertificateChain"
        diagnostics.info("$operation start")
        val chain = getCertificateChain()
        diagnostics.info(
            "$operation count=${chain?.size} " +
                "credentialsAvailable=${privateKey != null && !chain.isNullOrEmpty()}",
        )
        if (privateKey == null || chain.isNullOrEmpty()) {
            null
        } else {
            privateKey to chain
        }
    }
        .onFailure { diagnostics.failure(operation, it) }
        .getOrNull()
}
