package uk.nktnet.webviewkiosk.blocking

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.Writer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import uk.nktnet.webviewkiosk.adblock.appendExpandedFilterListIncludes

/**
 * Opt-in download shortcuts only. No rule lists or subscriptions are bundled or
 * fetched at startup. The source URLs are published by their respective list
 * maintainers.
 */
internal data class SuggestedFilterList(
    val name: String,
    val description: String,
    val url: String,
)

internal object SuggestedFilterLists {
    private const val HAGEZI_BASE_URL =
        "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/adblock"

    private fun ublock(name: String, description: String, file: String) =
        SuggestedFilterList(
            name = "uBlock $name",
            description = description,
            url = "https://ublockorigin.github.io/uAssets/filters/$file.txt",
        )

    private val ublock =
        listOf(
            ublock("Ads", "Ads", "filters"),
            ublock("Privacy", "Trackers", "privacy"),
            ublock("Badware", "Malicious sites", "badware"),
            ublock("Quick fixes", "Urgent filter fixes", "quick-fixes"),
            ublock("Unbreak", "Site compatibility fixes", "unbreak"),
        )

    private val others =
        listOf(
            SuggestedFilterList(
                name = "EasyList",
                description = "Ads",
                url = "https://easylist.to/easylist/easylist.txt",
            ),
            SuggestedFilterList(
                name = "EasyPrivacy",
                description = "Trackers",
                url = "https://easylist.to/easylist/easyprivacy.txt",
            ),
            SuggestedFilterList(
                name = "Online Malicious URL Blocklist",
                // Maintainer's network-filter format avoids unsupported $all/CSP.
                description = "Malicious site navigation",
                url =
                    "https://malware-filter.gitlab.io/urlhaus-filter/" +
                        "urlhaus-filter-vivaldi-online.txt",
            ),
            SuggestedFilterList(
                name = "Peter Lowe’s Ad and tracking server list",
                description = "Ads & trackers",
                url =
                    "https://pgl.yoyo.org/adservers/serverlist.php?" +
                        "hostformat=hosts&showintro=1&mimetype=plaintext",
            ),
            SuggestedFilterList(
                name = "AdGuard Base",
                description = "Ads",
                url = "https://filters.adtidy.org/extension/ublock/filters/2.txt",
            ),
            SuggestedFilterList(
                name = "HaGeZi Multi LIGHT",
                description = "Ads & trackers · basic protection",
                url = "$HAGEZI_BASE_URL/light.txt",
            ),
            SuggestedFilterList(
                name = "HaGeZi Multi NORMAL",
                description = "Ads, trackers & threats",
                url = "$HAGEZI_BASE_URL/multi.txt",
            ),
            SuggestedFilterList(
                name = "HaGeZi Multi PRO",
                description = "Ads, trackers & threats · extended protection",
                url = "$HAGEZI_BASE_URL/pro.txt",
            ),
            SuggestedFilterList(
                name = "HaGeZi Multi PRO++",
                description = "Ads, trackers & threats · aggressive protection",
                url = "$HAGEZI_BASE_URL/pro.plus.txt",
            ),
            SuggestedFilterList(
                name = "HaGeZi Multi ULTIMATE",
                description = "Ads, trackers & threats · maximum protection",
                url = "$HAGEZI_BASE_URL/ultimate.txt",
            ),
        )

    private val optionalUblock =
        listOf(
            ublock("Annoyances - Cookies", "Cookie notices", "annoyances-cookies"),
            ublock("Annoyances - Others", "Other annoyances", "annoyances-others"),
        )

    val trustedUrls = (ublock + optionalUblock).map { it.url }.toSet()

    val all = ublock + optionalUblock + others

    // The nine globally enabled subscriptions in upstream assets/assets.json.
    // Regional and optional annoyance lists depend on user preference.
    val defaults = ublock + others.take(4)

    /** Presets already installed stay out of the picker until they are removed. */
    fun availablePresets(
        lists: List<ImportedFilterList>,
    ): List<SuggestedFilterList> {
        val installed =
            lists
                .filter { it.type == FilterListType.PRESET }
                .mapNotNull { it.sourceUrl }
                .toSet()
        return all.filterNot { it.url in installed }
    }

    fun missingDefaults(lists: List<ImportedFilterList>): List<SuggestedFilterList> {
        val existing = lists.mapNotNull { it.sourceUrl }.toSet()
        return defaults.filterNot { it.url in existing }
    }
}

internal fun String.toFilterListUrlOrNull(): HttpUrl? =
    trim().toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty()
    }

/** Stages distinguish network transfer from validation and persistence. */
internal enum class FilterListDownloadStage {
    CONNECTING,
    DOWNLOADING,
    SAVING,
    FINISHED,
}

/** Bytes refer to the current HTTP response, which may be an included file. */
internal data class FilterListDownloadProgress(
    val stage: FilterListDownloadStage,
    val bytesRead: Long = 0L,
    val totalBytes: Long? = null,
)

/** A batch advances after every attempted list, including failed downloads. */
internal data class FilterListBatchProgress(
    val name: String,
    val current: Int,
    val total: Int,
    val completed: Int,
    val download: FilterListDownloadProgress,
)

internal data class FilterRefreshFailure(val name: String, val message: String)

internal data class FilterRefreshResult(
    val updated: Int,
    val total: Int,
    val failures: List<FilterRefreshFailure>,
)

/** Cancels the active HTTP call and prevents further downloads or saves. */
internal class FilterListDownloadCancellation {
    private val lock = Any()
    private var cancelled = false
    private var activeCall: Call? = null

    val isCancelled: Boolean
        get() = synchronized(lock) { cancelled }

    fun cancel() {
        synchronized(lock) {
            cancelled = true
            activeCall?.cancel()
        }
    }

    fun throwIfCancelled() {
        if (isCancelled) {
            throw CancellationException("Filter-list download cancelled")
        }
    }

    fun register(call: Call) {
        synchronized(lock) {
            if (cancelled) {
                throw CancellationException("Filter-list download cancelled")
            }
            activeCall = call
        }
    }

    fun unregister(call: Call) {
        synchronized(lock) {
            if (activeCall === call) {
                activeCall = null
            }
        }
    }
}

/** Performs user-initiated downloads and refreshes. */
internal class SuggestedFilterListDownloader(
    client: OkHttpClient = sharedClient,
) {
    private val client =
        client
            .newBuilder()
            .followRedirects(false)
            .apply { interceptors().add(0, Interceptor(::followListRedirects)) }
            .build()

    companion object {
        private const val MAX_INCLUDE_REQUESTS = 32
        private const val MAX_INCLUDE_DEPTH = 3
        private const val MAX_REDIRECTS = 20
        private const val INCLUDE_MARKER = "!#include "
        private const val EXPANDED_SIZE_ERROR =
            "Expanded filter list exceeds ${FilterListStore.MAX_LIST_MIB} MiB"
        private val INCLUDE_PATH = Regex("[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*\\.txt")

        private val sharedClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .callTimeout(45, TimeUnit.SECONDS)
                .build()
        }
    }

    /** Call on Dispatchers.IO. No automatic refreshing or silent list activation. */
    suspend fun download(
        suggestion: SuggestedFilterList,
        store: FilterListStore,
        cancellation: FilterListDownloadCancellation? = null,
        onProgress: ((FilterListDownloadProgress) -> Unit)? = null,
    ): ImportedFilterList {
        require(suggestion in SuggestedFilterLists.all) {
            "Unknown suggested filter list"
        }
        require(!store.containsPreset(suggestion.url)) {
            "This preset has already been added"
        }
        return fetch(suggestion.url, store, cancellation, onProgress) { stream ->
            store.importFrom(
                name = "${suggestion.name}.txt",
                input = stream,
                sourceUrl = suggestion.url,
                type = FilterListType.PRESET,
                trusted = suggestion.url in SuggestedFilterLists.trustedUrls,
            )
        }
    }

    /**
     * Add missing defaults, preserving existing order, edits, and enabled states.
     */
    suspend fun downloadDefaults(
        store: FilterListStore,
        requested: List<SuggestedFilterList> = SuggestedFilterLists.defaults,
        cancellation: FilterListDownloadCancellation? = null,
        onProgress: ((FilterListBatchProgress) -> Unit)? = null,
    ): FilterRefreshResult {
        require(
            requested.distinct().size == requested.size &&
                requested.all { it in SuggestedFilterLists.defaults },
        ) {
            "Only default presets may be added by this action"
        }
        val missing = requested.filterNot { store.containsSource(it.url) }
        return processBatch(
            missing,
            { it.name },
            "Download failed",
            cancellation,
            onProgress,
        ) { suggestion, progress ->
            download(suggestion, store, cancellation, progress)
        }
    }

    /** Download a manually entered URL using the same limits as presets. */
    suspend fun downloadUrl(
        url: String,
        name: String,
        store: FilterListStore,
        cancellation: FilterListDownloadCancellation? = null,
        onProgress: ((FilterListDownloadProgress) -> Unit)? = null,
    ): ImportedFilterList {
        val validated = requireListUrl(url)
        require(!store.containsUrl(validated)) {
            "A URL list with this address already exists"
        }
        return fetch(validated, store, cancellation, onProgress) { stream ->
            store.importFrom(name, stream, validated, FilterListType.URL)
        }
    }

    /**
     * Refetches any downloaded list, including presets and older non-preset URLs.
     */
    suspend fun refresh(
        item: ImportedFilterList,
        store: FilterListStore,
        cancellation: FilterListDownloadCancellation? = null,
        onProgress: ((FilterListDownloadProgress) -> Unit)? = null,
    ): ImportedFilterList {
        val current =
            store.list().firstOrNull { it.id == item.id }
                ?: throw IllegalArgumentException("Unknown filter list")
        val url =
            current.sourceUrl
                ?: throw IllegalArgumentException("Local lists cannot be refreshed")
        return fetch(url, store, cancellation, onProgress) { stream ->
            store.replaceFromSource(
                current.id,
                url,
                stream,
                trusted =
                    current.type == FilterListType.PRESET &&
                        url in SuggestedFilterLists.trustedUrls,
            )
        }
    }

    /**
     * Change the URL and rules together; name-only edits never trigger a download.
     */
    suspend fun editUrl(
        item: ImportedFilterList,
        name: String,
        url: String,
        store: FilterListStore,
        cancellation: FilterListDownloadCancellation? = null,
        onProgress: ((FilterListDownloadProgress) -> Unit)? = null,
    ): ImportedFilterList {
        val current =
            store.list().firstOrNull { it.id == item.id }
                ?: throw IllegalArgumentException("Unknown filter list")
        require(current.type == FilterListType.URL) {
            "Only URL lists have editable download addresses"
        }
        val validated = requireListUrl(url)
        val original =
            current.sourceUrl ?: throw IllegalArgumentException("Missing list URL")
        if (validated == original) {
            store.rename(current.id, name)
            return store.list().first { it.id == current.id }
        }
        require(!store.containsUrl(validated)) {
            "A URL list with this address already exists"
        }
        return fetch(validated, store, cancellation, onProgress) { stream ->
            store.updateUrl(current.id, original, validated, name, stream)
        }
    }

    /**
     * Continue past individual failures. Callers queue one engine reload after the
     * batch.
     */
    suspend fun refreshAll(
        store: FilterListStore,
        cancellation: FilterListDownloadCancellation? = null,
        onProgress: ((FilterListBatchProgress) -> Unit)? = null,
    ): FilterRefreshResult =
        refreshSelected(
            store,
            store.list().map { it.id }.toSet(),
            cancellation,
            onProgress,
        )

    /** Refresh only the selected subscriptions; local lists have no download URL. */
    suspend fun refreshSelected(
        store: FilterListStore,
        ids: Set<String>,
        cancellation: FilterListDownloadCancellation? = null,
        onProgress: ((FilterListBatchProgress) -> Unit)? = null,
    ): FilterRefreshResult {
        val candidates = store.list().filter { it.id in ids && it.sourceUrl != null }
        return processBatch(
            candidates,
            { it.name },
            "Update failed",
            cancellation,
            onProgress,
        ) { item, progress ->
            refresh(item, store, cancellation, progress)
        }
    }

    private suspend fun <T> processBatch(
        candidates: List<T>,
        name: (T) -> String,
        fallbackError: String,
        cancellation: FilterListDownloadCancellation?,
        onProgress: ((FilterListBatchProgress) -> Unit)?,
        action: suspend (T, ((FilterListDownloadProgress) -> Unit)?) -> Unit,
    ): FilterRefreshResult {
        val failures = mutableListOf<FilterRefreshFailure>()
        var updated = 0
        candidates.forEachIndexed { index, item ->
            cancellation?.throwIfCancelled()
            val listName = name(item)
            val progress: ((FilterListDownloadProgress) -> Unit)? =
                onProgress?.let { callback ->
                    { download ->
                        callback(
                            FilterListBatchProgress(
                                listName,
                                index + 1,
                                candidates.size,
                                index,
                                download,
                            ),
                        )
                    }
                }
            progress?.invoke(
                FilterListDownloadProgress(FilterListDownloadStage.CONNECTING),
            )
            try {
                action(item, progress)
                updated++
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                cancellation?.throwIfCancelled()
                failures +=
                    FilterRefreshFailure(listName, error.message ?: fallbackError)
            }
            // A cancelled attempt is not a completed attempt. Preserve the
            // last reported count rather than publishing a false FINISHED stage.
            cancellation?.throwIfCancelled()
            onProgress?.invoke(
                FilterListBatchProgress(
                    listName,
                    index + 1,
                    candidates.size,
                    index + 1,
                    FilterListDownloadProgress(FilterListDownloadStage.FINISHED),
                ),
            )
        }
        return FilterRefreshResult(updated, candidates.size, failures)
    }

    private fun requireListUrl(url: String): String =
        requireNotNull(url.toFilterListUrlOrNull()) {
                "Enter a valid HTTP or HTTPS filter-list URL"
            }
            .toString()

    /**
     * Resolve only same-origin relative text files, sharing the per-list byte limit.
     */
    private suspend fun <T> fetch(
        url: String,
        store: FilterListStore,
        cancellation: FilterListDownloadCancellation?,
        onProgress: ((FilterListDownloadProgress) -> Unit)?,
        save: suspend (InputStream) -> T,
    ): T {
        val source = requireNotNull(requireListUrl(url).toHttpUrlOrNull())
        val budget = IncludeBudget()
        val seen = mutableSetOf(source.toString())

        fun download(
            address: HttpUrl,
            file: File,
            directory: String? = null,
        ): HttpUrl {
            val actual =
                fetchToFile(
                    address,
                    file,
                    budget,
                    cancellation,
                    onProgress,
                    directory,
                )
            require(actual == address || seen.add(actual.toString())) {
                "A filter-list redirect repeats an already downloaded list"
            }
            return actual
        }

        fun expand(file: File, address: HttpUrl, depth: Int, output: Writer) {
            file.openFilterListReader().use { reader ->
                appendExpandedFilterListIncludes(reader, output) { path ->
                    require(depth < MAX_INCLUDE_DEPTH) {
                        "Filter-list includes exceed the nesting limit"
                    }
                    val child = includedUrl(address, path)
                    require(seen.add(child.toString())) {
                        "A filter-list include is repeated or circular: $path"
                    }
                    store.withDownloadFile { included ->
                        val actual =
                            download(child, included, sourceDirectory(address))
                        if (hasIncludes(included, cancellation)) {
                            expand(included, actual, depth + 1, output)
                        } else {
                            included.openFilterListReader().use { it.copyTo(output) }
                        }
                    }
                }
            }
        }

        suspend fun saveFile(file: File): T {
            cancellation?.throwIfCancelled()
            onProgress?.invoke(
                FilterListDownloadProgress(FilterListDownloadStage.SAVING),
            )
            cancellation?.throwIfCancelled()
            val saved = file.inputStream().use { save(it) }
            // Cancellation during validation can arrive after the atomic save.
            cancellation?.throwIfCancelled()
            return saved
        }

        return store.withDownloadFile { original ->
            val actual = download(source, original)
            if (hasIncludes(original, cancellation)) {
                store.withDownloadFile { expanded ->
                    try {
                        expanded.outputStream().use { fileOutput ->
                            ExpandedListOutput(fileOutput, cancellation)
                                .writer()
                                .buffered()
                                .use { expand(original, actual, 0, it) }
                        }
                    } catch (error: OutOfMemoryError) {
                        throw IOException(
                            "Not enough memory to expand this filter list",
                            error,
                        )
                    }
                    saveFile(expanded)
                }
            } else {
                saveFile(original)
            }
        }
    }

    private fun hasIncludes(
        file: File,
        cancellation: FilterListDownloadCancellation?,
    ): Boolean {
        // Keep scanning after the marker so malformed UTF-8 cannot trigger includes.
        var found = false
        var matched = 0
        try {
            file.openFilterListReader().use { reader ->
                val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    cancellation?.throwIfCancelled()
                    val count = reader.read(buffer)
                    if (count < 0) {
                        return found
                    }
                    if (found) {
                        continue
                    }
                    for (index in 0 until count) {
                        val character = buffer[index]
                        matched =
                            when (character) {
                                INCLUDE_MARKER[matched] -> matched + 1
                                INCLUDE_MARKER[0] -> 1
                                else -> 0
                            }
                        if (matched == INCLUDE_MARKER.length) {
                            found = true
                            break
                        }
                    }
                }
            }
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Filter list must be UTF-8 text")
        }
    }

    private class ExpandedListOutput(
        private val output: OutputStream,
        private val cancellation: FilterListDownloadCancellation?,
    ) : OutputStream() {
        private var written = 0L

        private fun reserve(count: Int) {
            cancellation?.throwIfCancelled()
            written += count
            require(written <= FilterListStore.MAX_LIST_BYTES) {
                EXPANDED_SIZE_ERROR
            }
        }

        override fun write(value: Int) {
            reserve(1)
            output.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            reserve(length)
            output.write(bytes, offset, length)
        }
    }

    private class IncludeBudget {
        var requests = 0
        var bytes = 0L
    }

    private data class IncludeDirectory(val path: String)

    private fun sourceDirectory(url: HttpUrl): String =
        url.encodedPath.substringBeforeLast('/') + "/"

    private fun includedUrl(source: HttpUrl, path: String): HttpUrl {
        // Do not let an untrusted subscription fetch absolute URLs, parent paths,
        // internal services, or even a different directory on the same server.
        require(path.length in 1..160 && INCLUDE_PATH.matches(path)) {
            "Unsafe filter-list include path"
        }
        val resolved = requireNotNull(source.resolve(path))
        requireAllowedDestination(source, resolved, sourceDirectory(source))
        return resolved
    }

    private fun requireAllowedDestination(
        source: HttpUrl,
        target: HttpUrl,
        directory: String?,
    ) {
        require(
            target.scheme == source.scheme &&
                target.host == source.host &&
                target.port == source.port,
        ) {
            "Filter-list redirect crosses the source origin"
        }
        require(target.username.isEmpty() && target.password.isEmpty()) {
            "Filter-list URL contains credentials"
        }
        require(directory == null || target.encodedPath.startsWith(directory)) {
            "Filter-list includes must remain in the source directory"
        }
    }

    private fun followListRedirects(chain: Interceptor.Chain): Response {
        val initial = chain.request()
        val directory = initial.tag(IncludeDirectory::class.java)?.path
        var request = initial
        var redirects = 0
        // Application interceptors keep the entire redirect chain inside one
        // cancellable call and enforce the policy before contacting each target.
        while (true) {
            val response = chain.proceed(request)
            val location = response.header("Location")
            if (!response.isRedirect || location == null) {
                return response
            }
            response.close()
            if (++redirects > MAX_REDIRECTS) {
                throw IOException("Too many filter-list redirects")
            }
            val target =
                request.url.resolve(location)
                    ?: throw IOException("Invalid filter-list redirect")
            requireAllowedDestination(initial.url, target, directory)
            request = request.newBuilder().url(target).build()
        }
    }

    private fun fetchToFile(
        url: HttpUrl,
        destination: File,
        budget: IncludeBudget,
        cancellation: FilterListDownloadCancellation?,
        onProgress: ((FilterListDownloadProgress) -> Unit)?,
        directory: String?,
    ): HttpUrl {
        cancellation?.throwIfCancelled()
        require(++budget.requests <= MAX_INCLUDE_REQUESTS) {
            "Too many filter-list includes"
        }
        val request =
            Request.Builder()
                .url(url)
                .header("Accept", "text/plain")
                .tag(
                    IncludeDirectory::class.java,
                    directory?.let(::IncludeDirectory),
                )
                .build()
        onProgress?.invoke(
            FilterListDownloadProgress(FilterListDownloadStage.CONNECTING),
        )
        val call = client.newCall(request)
        cancellation?.register(call)
        try {
            return call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException(
                        "Filter-list download failed (HTTP ${response.code})",
                    )
                }
                val actual = response.request.url
                requireAllowedDestination(url, actual, directory)
                if (
                    response.body.contentLength() >
                        FilterListStore.MAX_LIST_BYTES - budget.bytes
                ) {
                    throw IOException(EXPANDED_SIZE_ERROR)
                }
                if (
                    response.body.contentType()?.let {
                        it.type == "text" && it.subtype == "html"
                    } == true
                ) {
                    throw IOException(
                        "The server returned an HTML page instead of a filter list",
                    )
                }
                // Content length is per response, not the combined expanded list.
                // Servers using compression or chunked transfer may omit it.
                val totalBytes = response.body.contentLength().takeIf { it > 0 }
                var bytesRead = 0L
                var lastReportedBytes = 0L
                onProgress?.invoke(
                    FilterListDownloadProgress(
                        FilterListDownloadStage.DOWNLOADING,
                        0,
                        totalBytes,
                    ),
                )
                destination.outputStream().buffered().use { output ->
                    response.body.byteStream().use { stream ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            cancellation?.throwIfCancelled()
                            val read = stream.read(buffer)
                            if (read < 0) {
                                break
                            }
                            budget.bytes += read
                            if (budget.bytes > FilterListStore.MAX_LIST_BYTES) {
                                throw IOException(EXPANDED_SIZE_ERROR)
                            }
                            output.write(buffer, 0, read)
                            bytesRead += read
                            if (bytesRead - lastReportedBytes >= 64 * 1024) {
                                onProgress?.invoke(
                                    FilterListDownloadProgress(
                                        FilterListDownloadStage.DOWNLOADING,
                                        bytesRead,
                                        totalBytes,
                                    ),
                                )
                                lastReportedBytes = bytesRead
                            }
                        }
                    }
                }
                onProgress?.invoke(
                    FilterListDownloadProgress(
                        FilterListDownloadStage.DOWNLOADING,
                        bytesRead,
                        totalBytes,
                    ),
                )
                cancellation?.throwIfCancelled()
                actual
            }
        } catch (error: Exception) {
            cancellation?.throwIfCancelled()
            throw error
        } finally {
            cancellation?.unregister(call)
        }
    }
}
