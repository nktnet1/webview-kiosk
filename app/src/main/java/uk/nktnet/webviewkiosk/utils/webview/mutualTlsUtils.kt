package uk.nktnet.webviewkiosk.utils.webview

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.security.KeyChain
import android.webkit.ClientCertRequest
import java.net.URI
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasRepository

private const val DEFAULT_HTTPS_PORT = 443
private val KEYCHAIN_RETRY_OFFSETS =
    listOf(1.seconds, 3.seconds, 6.seconds, 10.seconds)

/**
 * A single exact site that is allowed to use a client certificate.
 *
 * [alias] is optional. When omitted, the device-local alias saved in the certificate
 * alias repository is used, or Android's KeyChain picker is shown on the first
 * certificate request.
 */
data class MutualTlsRule(
    val host: String,
    val port: Int,
    val alias: String?,
) {
    val siteKey: String = mutualTlsSiteKey(host, port)
}

fun mutualTlsSiteKey(host: String, port: Int): String {
    val normalizedHost =
        host
            .trim()
            .removePrefix("[")
            .removeSuffix("]")
            .trimEnd('.')
            .lowercase(Locale.ROOT)
    val displayHost =
        if (':' in normalizedHost) {
            "[$normalizedHost]"
        } else {
            normalizedHost
        }
    val normalizedPort =
        if (port == -1) {
            DEFAULT_HTTPS_PORT
        } else {
            port
        }
    return "$displayHost:$normalizedPort"
}

fun parseMutualTlsRules(value: String): List<MutualTlsRule>? {
    val rules = mutableListOf<MutualTlsRule>()
    val seenSites = mutableSetOf<String>()

    for (rawLine in value.lines()) {
        val line = rawLine.trim()
        if (line.isEmpty()) {
            continue
        }

        val [sitePart, aliasPart] =
            line.split('=', limit = 2).let {
                it.first().trim() to
                    it.getOrNull(1)?.trim()?.takeIf(String::isNotEmpty)
            }
        if (sitePart.isEmpty() || "://" in sitePart) {
            return null
        }

        val uri =
            try {
                URI("https://$sitePart")
            } catch (_: Exception) {
                return null
            }
        if (
            uri.host.isNullOrBlank() ||
                uri.rawUserInfo != null ||
                !uri.rawPath.isNullOrEmpty() ||
                uri.rawQuery != null ||
                uri.rawFragment != null
        ) {
            return null
        }

        val port =
            if (uri.port == -1) {
                DEFAULT_HTTPS_PORT
            } else {
                uri.port
            }
        if (port !in 1..65535) {
            return null
        }

        val rule =
            MutualTlsRule(
                host = uri.host,
                port = port,
                alias = aliasPart,
            )
        if (!seenSites.add(rule.siteKey)) {
            return null
        }
        rules.add(rule)
    }

    return rules
}

fun validateMutualTls(value: String): Boolean {
    return parseMutualTlsRules(value) != null
}

internal typealias MutualTlsCredentials = Pair<PrivateKey, Array<X509Certificate>>

internal data class MutualTlsSelection(
    val credentials: MutualTlsCredentials,
    val retryAlias: String? = null,
)

// KeyChain can still be starting after the first unlock, however long ago
// the device booted. Start the retry window at the first lookup instead.
// Count time spent in KeyChain towards the retry window and skip missed attempts.
private suspend fun loadKnownAlias(
    alias: String,
    isActive: suspend () -> Boolean,
    loadAlias: suspend (String) -> MutualTlsCredentials?,
): MutualTlsCredentials? {
    val startedAt = SystemClock.elapsedRealtime().milliseconds
    loadAlias(alias)?.let {
        return it
    }
    for (offset in KEYCHAIN_RETRY_OFFSETS) {
        if (!isActive()) {
            return null
        }
        val remaining =
            startedAt + offset - SystemClock.elapsedRealtime().milliseconds
        if (!remaining.isPositive()) {
            continue
        }
        delay(remaining)
        if (!isActive()) {
            return null
        }
        loadAlias(alias)?.let {
            return it
        }
    }
    return null
}

/**
 * Resolve a certificate without blocking the UI or responding after a rule change.
 */
internal suspend fun selectMutualTlsCredentials(
    rule: MutualTlsRule,
    aliases: MutualTlsAliasRepository,
    revision: Long,
    isActive: suspend () -> Boolean,
    chooseAlias: suspend (String?) -> String?,
    loadAlias: suspend (String) -> MutualTlsCredentials?,
): MutualTlsSelection? {
    // Once a retry loses its approval, a later refresh must not turn that
    // interruption into a failed lookup that deletes the saved certificate.
    var valid = true
    suspend fun active(): Boolean {
        valid = valid && isActive() && aliases.isCurrent(revision)
        return valid
    }
    if (!active()) {
        return null
    }
    val remembered =
        if (rule.alias == null) {
            aliases.lookup(rule.siteKey, revision).await()
        } else {
            null
        }
    if (!active()) {
        return null
    }
    val preselected = rule.alias ?: remembered
    val existing = preselected?.let { loadKnownAlias(it, ::active, loadAlias) }
    if (!active()) {
        return null
    }
    if (existing != null && (rule.alias != null || aliases.isAvailable)) {
        return MutualTlsSelection(existing)
    }
    if (existing == null) {
        // A stale KeyChain alias must not remove a newer selection.
        remembered?.let { aliases.forget(rule.siteKey, it, revision).await() }
    }
    if (!active()) {
        return null
    }
    val alias =
        chooseAlias(preselected.takeIf { rule.alias != null || aliases.isAvailable })
    if (
        alias.isNullOrBlank() ||
            alias == KeyChain.KEY_ALIAS_SELECTION_DENIED ||
            (rule.alias != null && alias != rule.alias) ||
            !active()
    ) {
        return null
    }
    val credentials = loadAlias(alias) ?: return null
    if (!active()) {
        return null
    }
    // Finish the write before a PDF retries. If storage fails, the current viewer
    // can still use the alias the user just approved.
    val saved =
        rule.alias != null ||
            aliases
                .remember(
                    rule.siteKey,
                    alias,
                    revision,
                    currentCoroutineContext()[Job],
                )
                .await()
    return MutualTlsSelection(credentials, alias.takeUnless { saved }).takeIf {
        active()
    }
}

fun handleMutualTlsRequest(
    activity: Activity?,
    context: Context,
    request: ClientCertRequest,
    siteRules: () -> List<MutualTlsRule>,
    systemSettings: SystemSettings,
    scope: CoroutineScope,
    isActive: () -> Boolean,
) {
    val restrictions = ManagedRestrictions.get(context)
    if (activity == null || !isActive() || !restrictions.isReady) {
        // Do not cache a negative response so a later settings change can take
        // effect.
        request.ignore()
        return
    }
    val approved = restrictions.captureConfigurationApproval()
    val siteKey = mutualTlsSiteKey(request.host, request.port)
    val rule = siteRules().firstOrNull { it.siteKey == siteKey }
    if (rule == null) {
        request.ignore()
        return
    }
    val aliases = systemSettings.mutualTlsAliases
    val revision = aliases.revision
    val pdfRequest = request as? PdfClientCertRequest
    // Returning from the KeyChain picker can trigger a resume refresh. Let
    // an identical refresh settle without trusting a superseded selection.
    suspend fun active() =
        (restrictions.isCurrent || restrictions.awaitCurrentForPolicy()) &&
            isActive() &&
            pdfRequest?.isPending != false &&
            aliases.isCurrent(revision) &&
            siteRules().any { it == rule } &&
            approved()

    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        pdfRequest?.trackSelection(currentCoroutineContext().job)
        var proceeded = false
        try {
            currentCoroutineContext().ensureActive()
            val selection =
                selectMutualTlsCredentials(
                    rule = rule,
                    aliases = aliases,
                    revision = revision,
                    isActive = ::active,
                    chooseAlias = { preselected ->
                        suspendCancellableCoroutine { continuation ->
                            val delivered = AtomicBoolean(false)
                            fun complete(alias: String?) {
                                if (delivered.compareAndSet(false, true)) {
                                    continuation.resume(alias)
                                }
                            }
                            try {
                                KeyChain.choosePrivateKeyAlias(
                                    activity,
                                    ::complete,
                                    request.keyTypes,
                                    request.principals,
                                    request.host,
                                    request.port,
                                    preselected,
                                )
                            } catch (_: Exception) {
                                complete(null)
                            }
                        }
                    },
                    loadAlias = { alias ->
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val app = context.applicationContext
                                val privateKey =
                                    KeyChain.getPrivateKey(app, alias)
                                        ?: return@runCatching null
                                val certificateChain =
                                    KeyChain.getCertificateChain(app, alias)
                                if (certificateChain.isNullOrEmpty()) {
                                    null
                                } else {
                                    privateKey to certificateChain
                                }
                            }
                                .getOrNull()
                        }
                    },
                )
            if (selection != null && active()) {
                proceeded = true
                if (pdfRequest != null) {
                    pdfRequest.proceed(selection)
                } else {
                    request.proceed(
                        selection.credentials.first,
                        selection.credentials.second,
                    )
                }
            }
        } finally {
            if (!proceeded) {
                request.ignore()
            }
        }
    }
}
