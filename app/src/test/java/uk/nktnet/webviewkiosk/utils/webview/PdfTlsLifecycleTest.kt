package uk.nktnet.webviewkiosk.utils.webview

import android.net.http.SslCertificate
import android.net.http.SslError
import android.net.http.X509TrustManagerExtensions
import android.os.Bundle
import android.webkit.ClientCertRequest
import androidx.activity.ComponentActivity
import java.net.URL
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.BlockingRestrictionsShadow
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.awaitMainThreadCondition
import uk.nktnet.webviewkiosk.config.option.SslErrorModeOption
import uk.nktnet.webviewkiosk.utils.webview.handlers.cancelPdfSourceRequests
import uk.nktnet.webviewkiosk.utils.webview.handlers.handleSslErrorPromptRequest
import uk.nktnet.webviewkiosk.utils.webview.handlers.registerPdfSource

/**
 * Covers TLS request ownership across PDF viewer replacement without global SSL
 * state.
 */
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(
    sdk = [28],
    shadows =
        [
            BlockingRestrictionsShadow::class,
            PdfTrustExtensionsShadow::class,
            PdfCertificateShadow::class,
        ],
)
class PdfTlsLifecycleTest {
    private val createdTokens = mutableListOf<String>()

    @After
    fun tearDown() {
        val sources = sources()
        createdTokens.forEach { token ->
            cancelPdfSourceRequests(token)
            sources.remove(token)
        }
    }

    @Test
    fun cancellingViewerClosesAllSslAndClientCertificateRequestsExactlyOnce() {
        val state = PdfTlsState()
        val ssl = addPendingSsl(state, "first.example:443")
        val clientCert = addPendingClientCert(state, "second.example:443")
        assertTrue(state.hasPendingRequests)

        state.cancelPendingRequests()
        state.cancelPendingRequests()
        ssl.request.proceed()
        clientCert.proceed(null, null)

        assertEquals(1, ssl.cancelled.get())
        assertEquals(0, ssl.approved.get())
        assertEquals(1, clientCert.ignored.get())
        assertEquals(0, clientCert.proceeded.get())
        assertFalse(state.hasPendingRequests)
    }

    @Test
    fun pendingRequestsAreNotInheritedByANewViewerButApprovalsAreCopied() {
        val original = PdfTlsState()
        val permittedSite =
            approvalKey("trusted.example:443", "cert-sha256", SslError.SSL_UNTRUSTED)
        approvals(original)[permittedSite] = true
        val pending = addPendingSsl(original, "untrusted.example:443")
        val originalClientCert = addPendingClientCert(original, "client.example:443")

        val replacement = PdfTlsState(original)

        assertFalse(replacement.hasPendingRequests)
        assertEquals(mapOf(permittedSite to true), approvals(replacement).toMap())
        assertNotSame(approvals(original), approvals(replacement))
        assertTrue(original.hasPendingRequests)

        original.cancelPendingRequests()
        assertEquals(1, pending.cancelled.get())
        assertEquals(1, originalClientCert.ignored.get())
        assertFalse(replacement.hasPendingRequests)
        assertTrue(approvals(replacement).containsKey(permittedSite))
    }

    @Test
    fun laterApprovalsInOneViewerDoNotLeakBackToTheEarlierViewer() {
        val previous = PdfTlsState()
        val approved =
            approvalKey("first.example:443", "fingerprint-a", SslError.SSL_UNTRUSTED)
        val later =
            approvalKey(
                "second.example:8443",
                "fingerprint-b",
                SslError.SSL_IDMISMATCH,
            )
        approvals(previous)[approved] = true

        val current = PdfTlsState(previous)
        approvals(current)[later] = true
        approvals(current).remove(approved)

        assertEquals(setOf(approved), approvals(previous).keys)
        assertEquals(setOf(later), approvals(current).keys)
    }

    @Test
    fun replacingTheSamePdfSourceCancelsPendingRequestsAndKeepsPriorApprovals() {
        val originalToken = register("https://reports.example/private.pdf")
        val originalState = stateFor(originalToken)
        val approved =
            approvalKey(
                "reports.example:443",
                "approved-cert",
                SslError.SSL_UNTRUSTED,
            )
        approvals(originalState)[approved] = true
        val ssl = addPendingSsl(originalState, "reports.example:443")
        val clientCert = addPendingClientCert(originalState, "reports.example:443")

        val nextToken =
            register("https://reports.example/private.pdf", originalToken)
        val nextState = stateFor(nextToken)

        assertNotSame(originalState, nextState)
        assertEquals(1, ssl.cancelled.get())
        assertEquals(1, clientCert.ignored.get())
        assertFalse(originalState.hasPendingRequests)
        assertFalse(nextState.hasPendingRequests)
        assertEquals(mapOf(approved to true), approvals(nextState).toMap())
        ssl.request.proceed()
        assertEquals(0, ssl.approved.get())
    }

    @Test
    fun changingTheSourceDoesNotInheritCertificateDecisionsOrCancelUnrelatedRequests() {
        val firstToken = register("https://reports.example/first.pdf")
        val firstState = stateFor(firstToken)
        val oldApproval =
            approvalKey(
                "reports.example:443",
                "old-fingerprint",
                SslError.SSL_UNTRUSTED,
            )
        approvals(firstState)[oldApproval] = true
        val pending = addPendingSsl(firstState, "reports.example:443")

        val secondToken = register("https://reports.example/second.pdf", firstToken)
        val secondState = stateFor(secondToken)

        assertTrue(approvals(secondState).isEmpty())
        assertFalse(secondState.hasPendingRequests)
        assertTrue(firstState.hasPendingRequests)
        assertEquals(0, pending.cancelled.get())
    }

    @Test
    fun cancellingOnePdfTokenDoesNotCancelAnotherPdfViewer() {
        val first = register("https://one.example/report.pdf")
        val second = register("https://two.example/report.pdf")
        val firstPending = addPendingSsl(stateFor(first), "one.example:443")
        val secondPending = addPendingSsl(stateFor(second), "two.example:443")

        cancelPdfSourceRequests(first)
        cancelPdfSourceRequests(first)
        cancelPdfSourceRequests("missing-source-token")
        cancelPdfSourceRequests(null)

        assertEquals(1, firstPending.cancelled.get())
        assertFalse(stateFor(first).hasPendingRequests)
        assertEquals(0, secondPending.cancelled.get())
        assertTrue(stateFor(second).hasPendingRequests)
    }

    @Test
    fun firstPdfCertificateErrorShowsOneCancellableWarning() {
        checkFirstWarning(Refresh.NONE)
    }

    @Test
    fun firstPdfCertificateErrorWaitsForAnUnchangedRefresh() {
        checkFirstWarning(Refresh.UNCHANGED)
    }

    @Test
    fun policyChangeBeforeUiDeliveryDiscardsTheOriginalPdfWarning() {
        checkFirstWarning(Refresh.CHANGED)
    }

    @Test
    fun replacingPdfWhileItsFirstWarningWaitsDiscardsTheRequest() {
        checkFirstWarning(Refresh.REPLACED)
    }

    @Test
    fun pendingRefreshCannotUseACachedPdfApprovalOrProceedMode() {
        val app = RuntimeEnvironment.getApplication()
        val settings =
            UserSettings(app).apply { sslErrorMode = SslErrorModeOption.PROMPT }
        val store = ManagedRestrictions.get(app)
        runBlocking { store.refresh() }
        val state = PdfTlsState()
        val connection = OfflinePdfConnection()
        val session = mismatchedSession()
        val requests = mutableListOf<SslErrorRequest>()
        state.configureConnection(
            connection,
            app,
            settings,
            isActive = { true },
            onClientCertificateRequired = {
                error("Unexpected client certificate request")
            },
            onSslError = { requests.add(it) },
            onApproved = {},
        )
        fun verify() =
            connection.hostnameVerifier.verify(connection.url.host, session)
        assertFalse(verify())
        requests.single().proceed()
        assertTrue(verify())

        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            check(release.await(10, TimeUnit.SECONDS))
            Bundle().apply {
                putString(
                    UserSettingsKeys.WebEngine.SSL_ERROR_MODE,
                    SslErrorModeOption.BLOCK.name,
                )
            }
        }
        try {
            store.requestRefresh()
            assertFalse(verify())
            settings.sslErrorMode = SslErrorModeOption.PROCEED
            assertFalse(verify())
        } finally {
            release.countDown()
            runBlocking { store.awaitCurrent() }
            BlockingRestrictionsShadow.onRead = null
        }
        assertFalse(verify())
        assertEquals(1, requests.size)
        assertFalse(state.hasPendingRequests)
    }

    private enum class Refresh {
        NONE,
        UNCHANGED,
        CHANGED,
        REPLACED,
    }

    private fun checkFirstWarning(refresh: Refresh) {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = host.get()
        activity.setTheme(R.style.Theme_WebviewKiosk)
        val dialogs = WebViewDialogController(activity)
        val warnings = Job()
        val store = ManagedRestrictions.get(activity)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            runBlocking { store.refresh() }
            val settings =
                UserSettings(activity).apply {
                    sslErrorMode = SslErrorModeOption.PROMPT
                }
            val connection = OfflinePdfConnection()
            val url = connection.url.toString()
            val token = register(url)
            val state = stateFor(token)
            val requests = mutableListOf<SslErrorRequest>()
            val session = mismatchedSession()
            if (refresh != Refresh.NONE) {
                BlockingRestrictionsShadow.onRead = {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    Bundle().apply {
                        if (refresh == Refresh.CHANGED) {
                            // Keep PROMPT in effect under a different policy.
                            putString(
                                UserSettingsKeys.WebEngine.SSL_ERROR_MODE,
                                SslErrorModeOption.PROMPT.name,
                            )
                        }
                    }
                }
                store.requestRefresh()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            }

            state.configureConnection(
                connection,
                activity,
                settings,
                isActive = { true },
                onClientCertificateRequired = {
                    error("Unexpected client certificate request")
                },
                onSslError = { requests.add(it) },
                onApproved = { error("Unexpected PDF retry") },
            )
            repeat(2) {
                assertFalse(
                    connection.hostnameVerifier.verify(connection.url.host, session),
                )
            }
            assertTrue(state.hasPendingRequests)
            val request = requests.single()
            assertEquals(SslError.SSL_IDMISMATCH, request.error?.primaryError)
            val before = ShadowDialog.getLatestDialog()
            if (refresh == Refresh.CHANGED) {
                release.countDown()
                runBlocking { store.awaitCurrent() }
            }

            handleSslErrorPromptRequest(
                activity,
                settings,
                request,
                dialogs,
                CoroutineScope(warnings + Dispatchers.Main.immediate),
            )
            if (!store.isCurrent) {
                assertSame(before, ShadowDialog.getLatestDialog())
                assertTrue(state.hasPendingRequests)
            }
            if (refresh == Refresh.REPLACED) {
                register(url, token)
            }
            release.countDown()
            runBlocking { store.awaitCurrent() }
            if (refresh == Refresh.REPLACED || refresh == Refresh.CHANGED) {
                awaitMainThreadCondition { warnings.children.none() }
                assertSame(before, ShadowDialog.getLatestDialog())
            } else {
                awaitMainThreadCondition {
                    ShadowDialog.getLatestDialog() !== before
                }
                val warning = requireNotNull(ShadowDialog.getLatestDialog())
                assertTrue(warning.isShowing)
                warning.cancel()
                awaitMainThreadCondition {
                    !warning.isShowing && !state.hasPendingRequests
                }
            }
            assertFalse(state.hasPendingRequests)
            request.proceed()
            assertTrue(approvals(state).isEmpty())
        } finally {
            release.countDown()
            runBlocking { store.awaitCurrent() }
            BlockingRestrictionsShadow.onRead = null
            warnings.cancel()
            dialogs.dispose()
            host.pause().stop().destroy()
        }
    }

    private class OfflinePdfConnection :
        HttpsURLConnection(URL("https://reports.invalid/private.pdf")) {
        override fun connect() = error("Network access is unexpected")

        override fun disconnect() = Unit

        override fun usingProxy() = false

        override fun getCipherSuite() = error("No connection")

        override fun getLocalCertificates() = null

        override fun getServerCertificates() = error("No connection")
    }

    private fun mismatchedSession(): SSLSession {
        // A local trust anchor provides real certificate bytes without a server.
        val certificate =
            TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm(),
                )
                .apply { init(null as KeyStore?) }
                .trustManagers
                .filterIsInstance<X509TrustManager>()
                .first()
                .acceptedIssuers
                .first()
        return object :
            SSLSession by SSLContext.getDefault().createSSLEngine().session {
            override fun getPeerCertificates() = arrayOf(certificate)
        }
    }

    private fun register(url: String, previousToken: String? = null): String =
        registerPdfSource(url, previousToken).also(createdTokens::add)

    private fun stateFor(token: String): PdfTlsState {
        val registered = requireNotNull(sources()[token])
        return registered.javaClass
            .getDeclaredField("tls")
            .apply { isAccessible = true }
            .get(registered) as PdfTlsState
    }

    @Suppress("UNCHECKED_CAST")
    private fun sources(): MutableMap<String, Any> =
        Class.forName(
                "uk.nktnet.webviewkiosk.utils.webview.handlers.HandlePdfSourceRequestKt",
            )
            .getDeclaredField("registeredPdfSources")
            .apply { isAccessible = true }
            .get(null) as MutableMap<String, Any>

    @Suppress("UNCHECKED_CAST")
    private fun approvals(state: PdfTlsState): MutableMap<Any, Boolean> =
        state.javaClass
            .getDeclaredField("approvals")
            .apply { isAccessible = true }
            .get(state) as MutableMap<Any, Boolean>

    @Suppress("UNCHECKED_CAST")
    private fun sslRequests(state: PdfTlsState): MutableMap<Any, SslErrorRequest> =
        state.javaClass
            .getDeclaredField("sslRequests")
            .apply { isAccessible = true }
            .get(state) as MutableMap<Any, SslErrorRequest>

    @Suppress("UNCHECKED_CAST")
    private fun clientCertRequests(
        state: PdfTlsState,
    ): MutableMap<String, ClientCertRequest> =
        state.javaClass
            .getDeclaredField("clientCertRequests")
            .apply { isAccessible = true }
            .get(state) as MutableMap<String, ClientCertRequest>

    private fun approvalKey(site: String, fingerprint: String, error: Int): Any =
        PdfTlsState::class
            .java
            .declaredClasses
            .single { it.simpleName == "SslApproval" }
            .getDeclaredConstructor(
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType!!,
            )
            .apply { isAccessible = true }
            .newInstance(site, fingerprint, error)

    private data class SslProbe(
        val request: SslErrorRequest,
        val approved: AtomicInteger,
        val cancelled: AtomicInteger,
    )

    private fun addPendingSsl(state: PdfTlsState, site: String): SslProbe {
        val key = approvalKey(site, "unapproved-cert", SslError.SSL_UNTRUSTED)
        val requests = sslRequests(state)
        val approved = AtomicInteger()
        val cancelled = AtomicInteger()
        lateinit var request: SslErrorRequest
        request =
            SslErrorRequest(
                null,
                onProceed = {
                    requests.remove(key, request)
                    approved.incrementAndGet()
                },
                onCancel = {
                    requests.remove(key, request)
                    cancelled.incrementAndGet()
                },
            )
        requests[key] = request
        return SslProbe(request, approved, cancelled)
    }

    private fun addPendingClientCert(
        state: PdfTlsState,
        site: String,
    ): RecordingClientCertRequest {
        val requests = clientCertRequests(state)
        lateinit var request: RecordingClientCertRequest
        request = RecordingClientCertRequest { requests.remove(site, request) }
        requests[site] = request
        return request
    }

    private class RecordingClientCertRequest(private val onComplete: () -> Unit) :
        ClientCertRequest() {
        private val completed = AtomicBoolean(false)
        val ignored = AtomicInteger()
        val proceeded = AtomicInteger()

        override fun getHost(): String = "reports.example"

        override fun getPort(): Int = 443

        override fun getKeyTypes(): Array<String>? = null

        override fun getPrincipals(): Array<Principal>? = null

        override fun proceed(key: PrivateKey?, chain: Array<X509Certificate>?) {
            if (completed.compareAndSet(false, true)) {
                proceeded.incrementAndGet()
                onComplete()
            }
        }

        override fun ignore() {
            if (completed.compareAndSet(false, true)) {
                ignored.incrementAndGet()
                onComplete()
            }
        }

        override fun cancel() = ignore()
    }
}

// JVM trust managers lack the Android host-aware extension. This fixture
// exercises only the hostname verifier installed on the PDF connection.
@Implements(X509TrustManagerExtensions::class)
class PdfTrustExtensionsShadow {
    // Robolectric looks up constructor hooks by their JVM name and signature.
    @Suppress("unused")
    @JvmName("__constructor__")
    @Implementation
    fun initializeTrustManager(manager: X509TrustManager) = Unit
}

// Robolectric cannot parse the certificate display name using Android's
// bundled provider. Keep the actual error, URL and certificate fingerprint.
@Implements(SslCertificate::class)
class PdfCertificateShadow {
    @Suppress("unused")
    @JvmName("__constructor__")
    @Implementation
    fun initializeCertificate(
        issuedTo: String,
        issuedBy: String,
        validNotBefore: Date,
        validNotAfter: Date,
        certificate: X509Certificate,
    ) = Unit
}
