package uk.nktnet.webviewkiosk.utils.webview

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslCertificate
import android.net.http.SslError
import android.net.http.X509TrustManagerExtensions
import android.security.KeyChain
import android.util.Base64
import android.webkit.ClientCertRequest
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Job
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.option.SslErrorModeOption

internal abstract class PdfClientCertRequest : ClientCertRequest() {
    private val selectionJob = AtomicReference<Job?>()

    abstract val isPending: Boolean

    abstract fun proceed(selection: MutualTlsSelection)

    fun trackSelection(job: Job) {
        selectionJob.set(job)
        job.invokeOnCompletion { selectionJob.compareAndSet(job, null) }
        if (!isPending) {
            cancelSelection()
        }
    }

    protected fun cancelSelection() {
        selectionJob.getAndSet(null)?.cancel()
    }
}

/**
 * TLS decisions belong to one PDF viewer, and never change process-wide TLS
 * defaults.
 */
internal class PdfTlsState(previous: PdfTlsState? = null) {
    private data class SslApproval(
        val site: String,
        val certificates: String,
        val error: Int,
    )

    private data class ClientCertApproval(
        val rule: MutualTlsRule,
        val revision: Long,
        val alias: String,
    )

    private val approvals: ConcurrentHashMap<SslApproval, Boolean> =
        ConcurrentHashMap<SslApproval, Boolean>().apply {
            previous?.approvals?.let(::putAll)
        }
    private val clientCertApprovals: MutableMap<String, ClientCertApproval> =
        mutableMapOf<String, ClientCertApproval>().apply {
            previous?.let {
                synchronized(it.clientCertApprovals) {
                    putAll(it.clientCertApprovals)
                }
            }
        }
    private val sslRequests = ConcurrentHashMap<SslApproval, SslErrorRequest>()
    private val clientCertRequests = ConcurrentHashMap<String, ClientCertRequest>()
    @Volatile private var closed = false

    val hasPendingRequests: Boolean
        get() = sslRequests.isNotEmpty() || clientCertRequests.isNotEmpty()

    fun cancelPendingRequests() {
        synchronized(clientCertApprovals) {
            closed = true
            clientCertApprovals.clear()
        }
        sslRequests.values.toList().forEach { it.cancel() }
        clientCertRequests.values.toList().forEach { it.ignore() }
    }

    fun configureConnection(
        connection: HttpsURLConnection,
        context: Context,
        userSettings: UserSettings,
        isActive: () -> Boolean,
        onClientCertificateRequired: (ClientCertRequest) -> Unit,
        onSslError: (SslErrorRequest) -> Unit,
        onApproved: () -> Unit,
    ) {
        val url = connection.url
        val port = url.port.takeIf { it >= 0 } ?: 443
        val site = mutualTlsSiteKey(url.host, port)
        val active = { !closed && isActive() }
        if (!active()) {
            throw IOException("PDF viewer is no longer active")
        }

        val platformTrust =
            TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm(),
                )
                .apply {
                    init(null as KeyStore?)
                }
                .trustManagers
                .filterIsInstance<X509TrustManager>()
                .first()
        val extendedTrust = X509TrustManagerExtensions(platformTrust)

        val approved =
            ManagedRestrictions.get(context).captureConfigurationApproval()

        fun allowCertificate(chain: Array<X509Certificate>, error: Int): Boolean {
            if (!active() || chain.isEmpty()) {
                return false
            }
            val digest = MessageDigest.getInstance("SHA-256")
            chain.forEach { digest.update(it.encoded) }
            val approval =
                SslApproval(
                    site,
                    Base64.encodeToString(digest.digest(), Base64.NO_WRAP),
                    error,
                )
            // A pending refresh must never allow the handshake, even with a
            // cached exception. A warning can still wait for the same policy
            // on the UI coroutine without blocking this connection worker.
            return when (userSettings.sslErrorMode) {
                SslErrorModeOption.BLOCK -> false
                SslErrorModeOption.PROCEED -> approved()
                SslErrorModeOption.PROMPT -> {
                    if (approvals.containsKey(approval)) {
                        approved()
                    } else {
                        lateinit var request: SslErrorRequest
                        request =
                            SslErrorRequest(
                                SslError(
                                    error,
                                    SslCertificate(chain.first()),
                                    url.toString(),
                                ),
                                onProceed = {
                                    sslRequests.remove(approval, request)
                                    if (
                                        active() &&
                                            userSettings.currentSslErrorMode ==
                                                SslErrorModeOption.PROMPT &&
                                            approved()
                                    ) {
                                        approvals[approval] = true
                                        onApproved()
                                    }
                                },
                                onCancel = { sslRequests.remove(approval, request) },
                                policyApproval = approved,
                            )
                        if (sslRequests.putIfAbsent(approval, request) == null) {
                            if (active()) {
                                onSslError(request)
                            } else {
                                request.cancel()
                            }
                        }
                        false
                    }
                }
            }
        }

        val trust =
            @SuppressLint("CustomX509TrustManager")
            object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> =
                    platformTrust.acceptedIssuers

                override fun checkClientTrusted(
                    chain: Array<X509Certificate>,
                    authType: String,
                ) = platformTrust.checkClientTrusted(chain, authType)

                override fun checkServerTrusted(
                    chain: Array<X509Certificate>,
                    authType: String,
                ) {
                    if (!active()) {
                        throw CertificateException("PDF viewer is no longer active")
                    }
                    try {
                        // Keep Android's host-specific trust configuration and
                        // certificate pinning.
                        extendedTrust.checkServerTrusted(chain, authType, url.host)
                    } catch (e: CertificateException) {
                        val error =
                            when {
                                generateSequence<Throwable>(e) { it.cause }
                                    .any { it is CertificateExpiredException } ->
                                    SslError.SSL_EXPIRED
                                generateSequence<Throwable>(e) { it.cause }
                                    .any { it is CertificateNotYetValidException } ->
                                    SslError.SSL_NOTYETVALID
                                else -> SslError.SSL_UNTRUSTED
                            }
                        if (!allowCertificate(chain, error)) {
                            throw e
                        }
                    }
                }
            }

        val rule =
            parseMutualTlsRules(userSettings.mutualTls)?.firstOrNull {
                it.siteKey == site
            }
        var privateKey: PrivateKey? = null
        var certificateChain: Array<X509Certificate>? = null
        val keys =
            object : X509KeyManager {
                override fun chooseClientAlias(
                    keyTypes: Array<String>?,
                    issuers: Array<Principal>?,
                    socket: Socket?,
                ): String? {
                    if (!active() || rule == null || !approved()) {
                        return null
                    }
                    // Re-read KeyChain access and the current rule for every
                    // connection, including redirects.
                    if (
                        parseMutualTlsRules(userSettings.mutualTls)?.none {
                            it == rule
                        } != false
                    ) {
                        return null
                    }
                    val aliases = SystemSettings(context).mutualTlsAliases
                    val revision = aliases.revision
                    fun selectionActive() =
                        active() &&
                            approved() &&
                            aliases.isCurrent(revision) &&
                            parseMutualTlsRules(userSettings.mutualTls)?.any {
                                it == rule
                            } == true
                    val viewerApproval =
                        synchronized(clientCertApprovals) {
                            clientCertApprovals[site]?.takeIf {
                                it.rule == rule && it.revision == revision
                            }
                        }
                    // JSSE requires a synchronous result on this connection worker.
                    // Order persistent reads behind queued writes and clears.
                    val alias =
                        rule.alias
                            ?: viewerApproval?.alias
                            ?: aliases.lookupBlocking(site, revision)
                    if (!selectionActive()) {
                        return null
                    }
                    val credentials = alias?.let {
                        runCatching {
                            val key = KeyChain.getPrivateKey(context, it)
                            val chain = KeyChain.getCertificateChain(context, it)
                            if (key != null && !chain.isNullOrEmpty()) {
                                key to chain
                            } else {
                                null
                            }
                        }
                            .getOrNull()
                    }
                    if (!selectionActive()) {
                        return null
                    }
                    if (
                        credentials != null &&
                            (rule.alias != null ||
                                viewerApproval != null ||
                                aliases.isAvailable)
                    ) {
                        privateKey = credentials.first
                        certificateChain = credentials.second
                        return "pdf-client"
                    }

                    val completed = AtomicBoolean(false)
                    val request =
                        object : PdfClientCertRequest() {
                            override val isPending: Boolean
                                get() = !completed.get() && selectionActive()

                            override fun getHost() = url.host

                            override fun getPort() = port

                            override fun getKeyTypes() = keyTypes?.clone()

                            override fun getPrincipals() = issuers?.clone()

                            override fun proceed(
                                key: PrivateKey?,
                                chain: Array<X509Certificate>?,
                            ) {
                                if (key == null || chain.isNullOrEmpty()) {
                                    ignore()
                                    return
                                }
                                proceed(MutualTlsSelection(key to chain))
                            }

                            override fun proceed(selection: MutualTlsSelection) {
                                if (!completed.compareAndSet(false, true)) {
                                    return
                                }
                                clientCertRequests.remove(site, this)
                                synchronized(clientCertApprovals) {
                                    if (!selectionActive()) {
                                        return
                                    }
                                    val retryAlias = selection.retryAlias
                                    if (retryAlias == null) {
                                        clientCertApprovals.remove(site)
                                    } else {
                                        clientCertApprovals[site] =
                                            ClientCertApproval(
                                                rule,
                                                revision,
                                                retryAlias,
                                            )
                                    }
                                }
                                onApproved()
                            }

                            override fun ignore() {
                                if (completed.compareAndSet(false, true)) {
                                    clientCertRequests.remove(site, this)
                                    cancelSelection()
                                }
                            }

                            override fun cancel() = ignore()
                        }
                    val previous = clientCertRequests[site] as? PdfClientCertRequest
                    if (previous?.isPending == false) {
                        previous.ignore()
                    }
                    if (clientCertRequests.putIfAbsent(site, request) == null) {
                        if (request.isPending) {
                            onClientCertificateRequired(request)
                        } else {
                            request.ignore()
                        }
                    }
                    // Retry the PDF after the existing KeyChain picker has saved the
                    // chosen alias.
                    return null
                }

                override fun getPrivateKey(alias: String?) = privateKey.takeIf {
                    alias == "pdf-client" && approved()
                }

                override fun getCertificateChain(alias: String?) =
                    certificateChain.takeIf {
                        alias == "pdf-client" && approved()
                    }

                override fun getClientAliases(
                    keyType: String?,
                    issuers: Array<Principal>?,
                ) = null

                override fun getServerAliases(
                    keyType: String?,
                    issuers: Array<Principal>?,
                ) = null

                override fun chooseServerAlias(
                    keyType: String?,
                    issuers: Array<Principal>?,
                    socket: Socket?,
                ) = null
            }

        connection.sslSocketFactory =
            SSLContext.getInstance("TLS")
                .apply {
                    init(arrayOf(keys), arrayOf(trust), null)
                }
                .socketFactory
        val platformHostnameVerifier =
            HttpsURLConnection.getDefaultHostnameVerifier()
        connection.hostnameVerifier =
            javax.net.ssl.HostnameVerifier { host, session ->
                active() &&
                    (platformHostnameVerifier.verify(host, session) ||
                        allowCertificate(
                            session.peerCertificates
                                .filterIsInstance<X509Certificate>()
                                .toTypedArray(),
                            SslError.SSL_IDMISMATCH,
                        ))
            }
    }
}
