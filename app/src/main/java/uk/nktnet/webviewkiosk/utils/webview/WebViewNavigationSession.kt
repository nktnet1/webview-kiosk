package uk.nktnet.webviewkiosk.utils.webview

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** State owned by one WebView, including loads that have not committed yet. */
internal class WebViewNavigationSession(private val isOwnerActive: () -> Boolean) {
    private data class Load(
        var requestedUrl: String,
        var latestUrl: String,
        var historyEntryId: String?,
        var awaitingRedirectCommit: Boolean = false,
        var hasCommittedDifferentUrl: Boolean = false,
        var previousCertificateRequests: List<Job> = emptyList(),
    )

    private var load: Load? = null
    private var disposed = false
    private var committedHistoryIndex: Int? = null
    private var committedOriginalUrl: String? = null
    private var sameDocumentNavigation = false
    private var certificateRequests: CoroutineScope? = null

    fun isActive(): Boolean = !disposed && isOwnerActive()

    // A document can still request certificates for subresources after its
    // main frame finishes. PDF requests have their own source-token lifetime.
    fun documentCertificateScope(viewScope: CoroutineScope): CoroutineScope {
        val context = viewScope.coroutineContext
        return certificateRequests
            ?: CoroutineScope(context + SupervisorJob(context[Job])).also {
                certificateRequests = it
            }
    }

    fun cancelCertificateRequests() {
        load?.previousCertificateRequests = emptyList()
        val previous = certificateRequests
        certificateRequests = null
        previous?.cancel()
    }

    fun beginLoad(
        url: String,
        currentEntryId: String?,
        currentEntryUrl: String?,
        historyUrl: String = url,
    ): Boolean {
        if (!isActive()) {
            return false
        }
        replaceLoad(
            url,
            currentEntryId.takeIf { sameNavigationUrl(historyUrl, currentEntryUrl) },
        )
        cancelCertificateRequests()
        return true
    }

    private fun replaceLoad(url: String, historyEntryId: String?) {
        committedHistoryIndex = null
        committedOriginalUrl = null
        sameDocumentNavigation = false
        load =
            Load(
                requestedUrl = url,
                latestUrl = url,
                historyEntryId = historyEntryId,
            )
    }

    fun mainFrameNavigation(
        url: String,
        isRedirect: Boolean?,
        currentUrl: String? = null,
        hasFrameMetadata: Boolean = isRedirect != null,
    ): Boolean {
        if (!isActive()) {
            return false
        }
        val pending = load
        // Before API 24 the override callback cannot distinguish a redirect.
        // Keep the pending load until its history/completion callback resolves it.
        if (pending != null && isRedirect != false) {
            pending.latestUrl = url
            pending.awaitingRedirectCommit = true
        } else {
            replaceLoad(url, null)
        }

        // Fragment changes can stay in the same document, and a URL-only
        // override may be an iframe. Wait for onPageStarted in those cases.
        val startsDocument =
            hasFrameMetadata &&
                (currentUrl == null ||
                    url == currentUrl ||
                    url.substringBefore('#') != currentUrl.substringBefore('#'))
        if (startsDocument) {
            cancelCertificateRequests()
        } else {
            // A certificate challenge for the next document can arrive before
            // onPageStarted. Only retire requests already in flight here.
            load?.previousCertificateRequests =
                certificateRequests
                    ?.coroutineContext
                    ?.get(Job)
                    ?.children
                    ?.toList()
                    .orEmpty()
        }
        return startsDocument
    }

    fun acceptsPageStart(url: String?): Boolean {
        if (!isActive() || url.isNullOrEmpty()) {
            return false
        }
        val pending = load ?: return true
        return sameNavigationUrl(url, pending.latestUrl) ||
            (!pending.hasCommittedDifferentUrl &&
                sameNavigationUrl(url, pending.requestedUrl))
    }

    // POST loads can start without a shouldOverrideUrlLoading callback.
    fun pageStarted(url: String): Boolean {
        val pending = load ?: return beginLoad(url, null, null)
        // The accepted start may be for the original request when a later
        // URL-only override came from an iframe.
        val previous = pending.previousCertificateRequests
        pending.previousCertificateRequests = emptyList()
        previous.forEach { it.cancel() }
        return false
    }

    fun acceptsHistory(
        url: String?,
        originalUrl: String?,
        currentUrl: String?,
    ): Boolean {
        if (!isActive() || url.isNullOrEmpty()) {
            return false
        }
        val pending = load ?: return sameNavigationUrl(url, currentUrl)
        return sameNavigationUrl(url, pending.latestUrl) ||
            (!pending.awaitingRedirectCommit
            // After a redirect commits, a delayed callback for the original
            // request must not rewind the active navigation to that document.
            &&
                !(pending.hasCommittedDifferentUrl &&
                    sameNavigationUrl(url, pending.requestedUrl)) &&
                sameNavigationUrl(originalUrl, pending.requestedUrl) &&
                sameNavigationUrl(url, currentUrl))
    }

    fun historyCommitted(
        url: String,
        originalUrl: String?,
        nativeHistoryIndex: Int? = null,
    ) {
        if (
            nativeHistoryIndex != null &&
                committedHistoryIndex != null &&
                nativeHistoryIndex != committedHistoryIndex &&
                sameNavigationUrl(originalUrl, committedOriginalUrl)
        ) {
            // pushState/fragment navigation creates a native history entry in the
            // same document; it must not borrow a still-loading traversal's entry.
            sameDocumentNavigation = true
            load?.historyEntryId = null
        }
        if (nativeHistoryIndex != null) {
            committedHistoryIndex = nativeHistoryIndex
            committedOriginalUrl = originalUrl
        }
        val pending = load ?: return
        if (
            !originalUrl.isNullOrEmpty() &&
                !sameNavigationUrl(originalUrl, pending.requestedUrl) &&
                !sameNavigationUrl(url, pending.requestedUrl)
        ) {
            // A legacy override can be a new user navigation rather than a redirect.
            pending.historyEntryId = null
            pending.requestedUrl = originalUrl
            sameDocumentNavigation = false
        }
        pending.latestUrl = url
        pending.hasCommittedDifferentUrl =
            !sameNavigationUrl(url, pending.requestedUrl)
        pending.awaitingRedirectCommit = false
    }

    fun traversalEntryId(): String? = load?.historyEntryId

    fun isSameDocumentNavigation(): Boolean = sameDocumentNavigation

    /** A completion token belongs to the exact load active at callback entry. */
    fun acceptedCompletionToken(url: String?, currentUrl: String?): Any? {
        // An older onPageFinished can be reentrant with UI callbacks that load
        // another page (including a reload of the exact same URL). Comparing
        // URLs alone after those callbacks cannot identify the owning load.
        val pending = load ?: return null
        if (!isActive() || url.isNullOrEmpty()) {
            return null
        }
        val matches =
            (sameNavigationUrl(url, currentUrl) &&
                sameNavigationUrl(url, pending.latestUrl)) ||
                (sameDocumentNavigation &&
                    sameNavigationUrl(url, pending.requestedUrl) &&
                    sameNavigationUrl(currentUrl, pending.latestUrl))
        return pending.takeIf { matches }
    }

    fun acceptsCompletion(url: String?, currentUrl: String?): Boolean =
        acceptedCompletionToken(url, currentUrl) != null

    fun acceptsError(
        url: String?,
        currentUrl: String?,
        isMainFrame: Boolean,
    ): Boolean =
        isMainFrame &&
            isActive() &&
            !url.isNullOrEmpty() &&
            sameNavigationUrl(url, load?.latestUrl ?: currentUrl)

    /** Finish only the load accepted before any potentially reentrant callbacks. */
    fun finishLoad(expectedLoad: Any): Boolean {
        if (!isActive() || load !== expectedLoad) {
            return false
        }
        load = null
        return true
    }

    // Used by the non-reentrant state-machine fixtures.
    fun finishLoad() {
        load = null
    }

    /**
     * Invalidate callbacks before running cleanup, which can itself invoke
     * callbacks.
     */
    fun dispose(): Boolean {
        if (disposed) {
            return false
        }
        disposed = true
        load = null
        cancelCertificateRequests()
        return true
    }
}
