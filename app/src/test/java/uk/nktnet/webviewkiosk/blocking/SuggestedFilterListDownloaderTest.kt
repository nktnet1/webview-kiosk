package uk.nktnet.webviewkiosk.blocking

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SuggestedFilterListDownloaderTest {
    private lateinit var store: FilterListStore
    private val preset = SuggestedFilterLists.all.first()
    private var currentTime = 1_000L

    @Before
    fun setup() {
        val context = RuntimeEnvironment.getApplication()
        java.io.File(context.filesDir, "content-blocking-lists").deleteRecursively()
        store =
            FilterListStore(
                context,
                validator = {},
                now = { currentTime },
            )
    }

    private fun downloader(
        content: String = "[Adblock Plus 2.0]\n||ads.example^\n",
        mime: String = "text/plain",
        status: Int = 200,
        requests: AtomicInteger = AtomicInteger(),
        suggestion: SuggestedFilterList = preset,
    ): SuggestedFilterListDownloader =
        SuggestedFilterListDownloader(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    requests.incrementAndGet()
                    assertEquals(suggestion.url, chain.request().url.toString())
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(status)
                        .message("test response")
                        .body(content.toResponseBody(mime.toMediaType()))
                        .build()
                }
                .build(),
        )

    private fun scriptedDownloader(
        requested: MutableList<String>,
        redirects: Map<String, String>,
        lists: Map<String, String> = emptyMap(),
    ) =
        SuggestedFilterListDownloader(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    requested += url
                    val response =
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                    val location = redirects[url]
                    if (location != null) {
                        response
                            .code(302)
                            .message("Found")
                            .header("Location", location)
                            .body("".toResponseBody())
                    } else {
                        response
                            .code(200)
                            .message("OK")
                            .body(
                                lists
                                    .getValue(url)
                                    .toResponseBody("text/plain".toMediaType()),
                            )
                    }
                    response.build()
                }
                .build(),
        )

    @Test
    fun redirectsCannotMakeRequestsOutsideTheSourceOrigin() = runBlocking {
        val source = "https://lists.example/root.txt"
        val requested = mutableListOf<String>()
        val downloader =
            scriptedDownloader(
                requested,
                redirects = mapOf(source to "https://other.example/root.txt"),
            )

        val error =
            assertFilterFailure<IllegalArgumentException> {
                downloader.downloadUrl(source, "List", store)
            }

        assertEquals("Filter-list redirect crosses the source origin", error.message)
        assertEquals(listOf(source), requested)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun relativeIncludesUseTheUrlThatServedTheList() = runBlocking {
        val source = "https://lists.example/previous/root.txt"
        val actual = "https://lists.example/current/root.txt"
        val include = "https://lists.example/current/extra.txt"
        val requested = mutableListOf<String>()
        val downloader =
            scriptedDownloader(
                requested,
                redirects = mapOf(source to "/current/root.txt"),
                lists =
                    mapOf(
                        actual to "!#include extra.txt\n",
                        include to "||ads.example^",
                    ),
            )

        val item = downloader.downloadUrl(source, "List", store)

        assertEquals(source, item.sourceUrl)
        assertEquals(listOf(source, actual, include), requested)
        assertTrue("||ads.example^" in store.enabledTexts().single())
    }

    @Test
    fun escapingIncludeRedirectCannotChangeTheSavedList() = runBlocking {
        val source = "https://lists.example/filters/root.txt"
        val include = "https://lists.example/filters/extra.txt"
        val original =
            store.importFrom("Original", "||old.example^".byteInputStream(), source)
        val requested = mutableListOf<String>()
        val downloader =
            scriptedDownloader(
                requested,
                redirects = mapOf(include to "/other/extra.txt"),
                lists = mapOf(source to "!#include extra.txt\n"),
            )

        val error =
            assertFilterFailure<IllegalArgumentException> {
                downloader.refresh(original, store)
            }

        assertEquals(
            "Filter-list includes must remain in the source directory",
            error.message,
        )
        assertEquals(listOf(source, include), requested)
        assertEquals(listOf(original), store.list())
        assertEquals(listOf("||old.example^"), store.enabledTexts())
    }

    @Test
    fun individualDownloadReportsKnownBytesThenValidationAndSave() = runBlocking {
        val content = buildString {
            repeat(5_000) { line -> append("||ads$line.example^\n") }
        }
        val progress = mutableListOf<FilterListDownloadProgress>()
        val imported =
            downloader(content = content).download(preset, store) {
                progress += it
            }
        assertEquals(preset.url, imported.sourceUrl)
        assertEquals(FilterListDownloadStage.CONNECTING, progress.first().stage)
        val downloading = progress.filter {
            it.stage == FilterListDownloadStage.DOWNLOADING
        }
        assertEquals(0L, downloading.first().bytesRead)
        assertEquals(
            content.toByteArray().size.toLong(),
            downloading.first().totalBytes,
        )
        assertTrue(
            downloading.any {
                it.bytesRead in 1 until content.toByteArray().size.toLong()
            },
        )
        assertEquals(
            content.toByteArray().size.toLong(),
            downloading.last().bytesRead,
        )
        assertEquals(FilterListDownloadStage.SAVING, progress.last().stage)
    }

    @Test
    fun cancellingActiveCallAlsoPreventsAnotherDownload() = runBlocking {
        val cancellation = FilterListDownloadCancellation()
        val call =
            OkHttpClient()
                .newCall(
                    Request.Builder().url("https://example.org/list.txt").build(),
                )
        cancellation.register(call)
        cancellation.cancel()

        assertTrue(call.isCanceled())
        assertTrue(cancellation.isCancelled)
        val requests = AtomicInteger()
        assertFilterFailure<CancellationException> {
            downloader(requests = requests)
                .download(
                    preset,
                    store,
                    cancellation,
                )
        }
        assertEquals(0, requests.get())
        assertTrue(store.list().isEmpty())
        cancellation.unregister(call)
    }

    @Test
    fun cancellationDuringTransferDoesNotImportPartialList() = runBlocking {
        val cancellation = FilterListDownloadCancellation()
        assertFilterFailure<CancellationException> {
            downloader().download(preset, store, cancellation) { progress ->
                if (progress.stage == FilterListDownloadStage.DOWNLOADING) {
                    cancellation.cancel()
                }
            }
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun cancellationBeforeSavingPreservesExistingRulesAndMetadata() = runBlocking {
        val existing =
            store.importFrom(
                "Existing",
                "||old.example^".byteInputStream(),
                preset.url,
            )
        val cancellation = FilterListDownloadCancellation()
        currentTime += 1000
        assertFilterFailure<CancellationException> {
            downloader().refresh(existing, store, cancellation) { progress ->
                if (progress.stage == FilterListDownloadStage.SAVING) {
                    cancellation.cancel()
                }
            }
        }
        assertEquals(listOf(existing), store.list())
        assertEquals(listOf("||old.example^"), store.enabledTexts())
    }

    @Test
    fun cancellingBatchStopsNextRequestButKeepsCompletedLists() = runBlocking {
        val requested = SuggestedFilterLists.defaults.take(3)
        val requests = AtomicInteger()
        val cancellation = FilterListDownloadCancellation()
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        requests.incrementAndGet()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("||ads.example^".toResponseBody())
                            .build()
                    }
                    .build(),
            )
        assertFilterFailure<CancellationException> {
            client.downloadDefaults(store, requested, cancellation) { progress ->
                if (progress.completed == 1) {
                    cancellation.cancel()
                }
            }
        }
        assertEquals(1, requests.get())
        assertEquals(
            listOf(requested.first().url),
            store.list().map { it.sourceUrl },
        )
    }

    @Test
    fun cancellationDuringCurrentBatchItemDoesNotCountItAsFinished() = runBlocking {
        val requested = SuggestedFilterLists.defaults.take(2)
        val cancellation = FilterListDownloadCancellation()
        val progress = mutableListOf<FilterListBatchProgress>()
        val requests = AtomicInteger()
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        requests.incrementAndGet()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("||ads.example^".toResponseBody())
                            .build()
                    }
                    .build(),
            )

        assertFilterFailure<CancellationException> {
            client.downloadDefaults(store, requested, cancellation) { update ->
                progress += update
                if (
                    update.current == 2 &&
                        update.download.stage == FilterListDownloadStage.DOWNLOADING
                ) {
                    cancellation.cancel()
                }
            }
        }

        assertEquals(2, requests.get())
        assertEquals(
            listOf(requested.first().url),
            store.list().map { it.sourceUrl },
        )
        assertEquals(
            listOf(requested.first().name),
            progress
                .filter { it.download.stage == FilterListDownloadStage.FINISHED }
                .map { it.name },
        )
        assertEquals(1, progress.last().completed)
    }

    @Test
    fun unknownHttpLengthReportsBytesWithoutInventingATotal() = runBlocking {
        val content = "||ads.example^\n"
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val body =
                            object : ResponseBody() {
                                override fun contentType() =
                                    "text/plain".toMediaType()

                                override fun contentLength() = -1L

                                override fun source(): BufferedSource =
                                    Buffer().writeUtf8(content)
                            }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body)
                            .build()
                    }
                    .build(),
            )
        val progress = mutableListOf<FilterListDownloadProgress>()
        client.downloadUrl("https://example.org/list.txt", "Custom", store) {
            progress += it
        }
        val transfer = progress.filter {
            it.stage == FilterListDownloadStage.DOWNLOADING
        }
        assertTrue(transfer.isNotEmpty())
        assertTrue(transfer.all { it.totalBytes == null })
        assertEquals(content.toByteArray().size.toLong(), transfer.last().bytesRead)
        assertEquals(FilterListDownloadStage.SAVING, progress.last().stage)
    }

    @Test
    fun defaultProgressNamesCurrentListAndCountsFailures() = runBlocking {
        val requested = SuggestedFilterLists.defaults.take(3)
        val alreadyAdded = requested.first()
        store.importFrom(
            "Existing",
            "||existing.example^".byteInputStream(),
            alreadyAdded.url,
            FilterListType.URL,
        )
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val fail = chain.request().url.toString() == requested[1].url
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(
                                if (fail) {
                                    503
                                } else {
                                    200
                                },
                            )
                            .message(
                                if (fail) {
                                    "Unavailable"
                                } else {
                                    "OK"
                                },
                            )
                            .body(
                                "||ads.example^"
                                    .toResponseBody("text/plain".toMediaType()),
                            )
                            .build()
                    }
                    .build(),
            )
        val progress = mutableListOf<FilterListBatchProgress>()
        val result = client.downloadDefaults(store, requested) { progress += it }
        assertEquals(1, result.updated)
        assertEquals(2, result.total)
        assertEquals(listOf(requested[1].name), result.failures.map { it.name })
        assertEquals(
            requested.drop(1).map { it.name },
            progress
                .filter { it.download.stage == FilterListDownloadStage.FINISHED }
                .map { it.name },
        )
        assertEquals(
            listOf(1, 2),
            progress
                .filter { it.download.stage == FilterListDownloadStage.FINISHED }
                .map { it.completed },
        )
        assertTrue(progress.all { it.total == 2 })
        assertEquals(1, progress.first().current)
        assertEquals(0, progress.first().completed)
        assertEquals(2, progress.last().current)
        assertEquals(2, progress.last().completed)
    }

    @Test
    fun refreshSelectedReportsOnlyDownloadableListsInOrder() = runBlocking {
        val first =
            store.importFrom(
                "One",
                "||old.example^".byteInputStream(),
                "https://example.org/one.txt",
            )
        val local = store.importFrom("Local", "||local.example^".byteInputStream())
        val second =
            store.importFrom(
                "Two",
                "||old.example^".byteInputStream(),
                "https://example.org/two.txt",
            )
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                "||new.example^"
                                    .toResponseBody("text/plain".toMediaType()),
                            )
                            .build()
                    }
                    .build(),
            )
        val progress = mutableListOf<FilterListBatchProgress>()
        val result =
            client.refreshSelected(store, setOf(first.id, local.id, second.id)) {
                progress += it
            }
        assertEquals(2, result.updated)
        assertEquals(2, result.total)
        assertEquals(
            listOf("One", "Two"),
            progress
                .filter { it.download.stage == FilterListDownloadStage.FINISHED }
                .map { it.name },
        )
        assertEquals(
            listOf(1, 2),
            progress
                .filter { it.download.stage == FilterListDownloadStage.FINISHED }
                .map { it.completed },
        )
    }

    @Test
    fun confirmationBatchAddsOnlyTheRequestedMissingDefaults() = runBlocking {
        val requested = SuggestedFilterLists.defaults.take(2)
        val first =
            store.importFrom(
                "Already added",
                "||ads.example^".byteInputStream(),
                requested.first().url,
                FilterListType.URL,
            )
        assertEquals(
            SuggestedFilterLists.defaults.drop(1),
            SuggestedFilterLists.missingDefaults(store.list()),
        )
        val requests = AtomicInteger()
        val result =
            downloader(
                    requests = requests,
                    suggestion = requested[1],
                )
                .downloadDefaults(store, requested)
        assertEquals(1, requests.get())
        assertEquals(1, result.updated)
        assertEquals(1, result.total)
        assertEquals(
            listOf(first.sourceUrl, requested[1].url),
            store.list().map { it.sourceUrl },
        )
    }

    @Test
    fun nonDefaultAnnoyancePresetsAreTrustedOnlyAfterDownload() = runBlocking {
        val suggestion =
            SuggestedFilterLists.all.first {
                it.name == "uBlock Annoyances - Cookies"
            }
        assertEquals(9, SuggestedFilterLists.defaults.size)
        assertFalse(suggestion in SuggestedFilterLists.defaults)
        val text = "site.example##+js(trusted-click-element, #reject)"
        val imported =
            downloader(content = text, suggestion = suggestion)
                .download(
                    suggestion,
                    FilterListStore(RuntimeEnvironment.getApplication()),
                )
        assertTrue(imported.trusted)
    }

    @Test
    fun onlyFreshApprovedDownloadsAreTrusted() =
        runBlocking<Unit> {
            val text =
                "||ads.example^\n" +
                    "site.example##+js(trusted-prevent-xhr, ads, literal response)"
            val ublock = SuggestedFilterLists.all.first { it.name == "uBlock Ads" }
            // Metadata alone does not attest that stored bytes passed the loader.
            val legacy =
                store.importFrom(
                    "Legacy",
                    text.byteInputStream(),
                    ublock.url,
                    FilterListType.PRESET,
                )
            assertFalse(legacy.trusted)
            assertFalse(store.enabledSources().single().trusted)
            val refreshed =
                downloader(content = text, suggestion = ublock)
                    .refresh(legacy, store)
            assertTrue(refreshed.trusted)
            assertTrue(store.list().single().trusted)
            assertTrue(store.enabledSources().single().trusted)
            val easy = SuggestedFilterLists.all.first { it.name == "EasyList" }
            val ordinary =
                downloader(content = text, suggestion = easy).download(easy, store)
            assertFalse(ordinary.trusted)
            val custom =
                store.importFrom("Custom", text.byteInputStream(), ublock.url)
            assertFalse(custom.trusted)
            assertFalse(store.enabledSources().last().trusted)
            assertFilterFailure<IllegalArgumentException> {
                store.importFrom(
                    "Spoofed",
                    text.byteInputStream(),
                    ublock.url,
                    trusted = true,
                )
            }
        }

    @Test
    fun trustedOnlyPresetValidatesAndRuns() =
        runBlocking<Unit> {
            val validatedStore = FilterListStore(RuntimeEnvironment.getApplication())
            val text =
                "site.example##+js(trusted-prevent-xhr, ads, literal response)"
            val imported =
                downloader(content = text).download(preset, validatedStore)
            assertTrue(imported.trusted)
            assertEquals(1, validatedStore.info(imported.id).scriptletRules)
            assertEquals(0, validatedStore.info(imported.id).unsupportedRules)
            assertFilterFailure<IllegalArgumentException> {
                validatedStore.importFrom("Custom", text.byteInputStream())
            }
        }

    @Test
    fun uBlockIncludesStaySameOriginAndSkipInactiveBranches() = runBlocking {
        val ublock = SuggestedFilterLists.all.first { it.name == "uBlock Ads" }
        val requested = mutableListOf<String>()
        val contents =
            mapOf(
                "/uAssets/filters/filters.txt" to
                    "||root.example^\n!#include filters-2026.txt\n" +
                        "!#if env_mobile\n!#include filters-mobile.txt\n!#endif\n" +
                        "!#if env_safari\n!#include safari.txt\n!#endif\n",
                "/uAssets/filters/filters-2026.txt" to
                    "||year.example^\n!#include nested/ads.txt\n",
                "/uAssets/filters/nested/ads.txt" to "nested.example##.advert\n",
                "/uAssets/filters/filters-mobile.txt" to "||mobile.example^\n",
            )
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val address = chain.request().url
                        requested += address.toString()
                        val body =
                            contents[address.encodedPath]
                                ?: error("Unexpected request")
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body.toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    .build(),
            )
        val progress = mutableListOf<FilterListDownloadProgress>()
        client.download(ublock, store) { progress += it }
        assertEquals(
            4,
            progress.count {
                it.stage == FilterListDownloadStage.DOWNLOADING && it.bytesRead == 0L
            },
        )
        assertEquals(FilterListDownloadStage.SAVING, progress.last().stage)
        assertEquals(4, requested.size)
        assertTrue(
            requested.all { it.startsWith("https://ublockorigin.github.io/") },
        )
        assertFalse(requested.any { it.endsWith("safari.txt") })
        val saved = store.enabledTexts().single()
        assertTrue("||root.example^" in saved)
        assertTrue("||year.example^" in saved)
        assertTrue("nested.example##.advert" in saved)
        assertTrue("||mobile.example^" in saved)
    }

    @Test
    fun unsafeRepeatedAndMissingIncludesNeverReplaceSavedRules() = runBlocking {
        val source = "https://example.org/filters/list.txt"
        val saved =
            store.importFrom("List", "||old.example^".byteInputStream(), source)
        val originals = store.enabledTexts()
        val malformed =
            listOf(
                "!#include ../private.txt",
                "!#include https://other.example/filters.txt",
                "!#include repeated.txt\n!#include repeated.txt",
                "!#include missing.txt",
            )
        malformed.forEach { text ->
            val client =
                SuggestedFilterListDownloader(
                    OkHttpClient.Builder()
                        .addInterceptor { chain ->
                            val path = chain.request().url.encodedPath
                            val status =
                                if (path.endsWith("missing.txt")) {
                                    404
                                } else {
                                    200
                                }
                            val body =
                                if (path.endsWith("list.txt")) {
                                    text
                                } else {
                                    "||new.example^"
                                }
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(status)
                                .message("test")
                                .body(
                                    body.toResponseBody("text/plain".toMediaType()),
                                )
                                .build()
                        }
                        .build(),
                )
            assertFilterFailure<Exception> { client.refresh(saved, store) }
            assertEquals(originals, store.enabledTexts())
        }
    }

    @Test
    fun suggestionsAreLinksNotBundledLists() = runBlocking {
        assertEquals(
            listOf(
                "uBlock Ads",
                "uBlock Privacy",
                "uBlock Badware",
                "uBlock Quick fixes",
                "uBlock Unbreak",
                "uBlock Annoyances - Cookies",
                "uBlock Annoyances - Others",
                "EasyList",
                "EasyPrivacy",
                "Online Malicious URL Blocklist",
                "Peter Lowe’s Ad and tracking server list",
                "AdGuard Base",
                "HaGeZi Multi LIGHT",
                "HaGeZi Multi NORMAL",
                "HaGeZi Multi PRO",
                "HaGeZi Multi PRO++",
                "HaGeZi Multi ULTIMATE",
            ),
            SuggestedFilterLists.all.map { it.name },
        )
        assertEquals(
            listOf(
                "light.txt",
                "multi.txt",
                "pro.txt",
                "pro.plus.txt",
                "ultimate.txt",
            ),
            SuggestedFilterLists.all.takeLast(5).map {
                it.url.substringAfterLast('/')
            },
        )
        assertEquals(
            "https://filters.adtidy.org/extension/ublock/filters/2.txt",
            SuggestedFilterLists.all.first { it.name == "AdGuard Base" }.url,
        )
        assertEquals(
            "https://ublockorigin.github.io/uAssets/filters/filters.txt",
            SuggestedFilterLists.all.first { it.name == "uBlock Ads" }.url,
        )
        assertTrue(SuggestedFilterLists.all.all { it.url.startsWith("https://") })
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun defaultsSkipExtendedScopesAndRejectMalformedRefreshes() = runBlocking {
        val validatedStore = FilterListStore(RuntimeEnvironment.getApplication())
        val inputs =
            listOf(
                "uBlock Quick fixes" to
                    "||ads.example^\nf51rm.com>>##+js(nowoif, /^ [-\\d]/)\n" +
                        "igorslab.de/community/#@#img:remove-attr(/data-.+/)",
                "uBlock Unbreak" to
                    "@@||needed.example^\nnijie.info/ad_log.php#@#._banner_view",
                "Online Malicious URL Blocklist" to
                    $$"||shared.example/uploads/malware.exe^$document",
            )
        inputs.forEach { [name, text] ->
            val suggestion = SuggestedFilterLists.defaults.first { it.name == name }
            val imported =
                downloader(content = text, suggestion = suggestion)
                    .download(suggestion, validatedStore)
            assertEquals(suggestion.url, imported.sourceUrl)
        }
        assertEquals(3, validatedStore.list().size)
        assertEquals(inputs.map { it.second }, validatedStore.enabledTexts())

        val original = validatedStore.list().first()
        val suggestion =
            SuggestedFilterLists.defaults.first { it.url == original.sourceUrl }
        val malformed =
            downloader(content = "site example##.advert", suggestion = suggestion)
        assertFilterFailure<IllegalArgumentException> {
            malformed.refresh(original, validatedStore)
        }
        assertEquals(original, validatedStore.list().first())
        assertEquals(inputs.map { it.second }, validatedStore.enabledTexts())
    }

    @Test
    fun defaultsMatchUpstreamAndPreserveExistingStateAndOrder() = runBlocking {
        assertEquals(
            SuggestedFilterLists.all
                .filterNot {
                    it.name.startsWith("uBlock Annoyances")
                }
                .take(9),
            SuggestedFilterLists.defaults,
        )
        val existing =
            store.importFrom(
                "My EasyList",
                "||kept.example^".byteInputStream(),
                SuggestedFilterLists.defaults[5].url,
            )
        store.setEnabled(existing.id, false)
        val requested = mutableListOf<String>()
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        requested += chain.request().url.toString()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                "||ads.example^"
                                    .toResponseBody("text/plain".toMediaType()),
                            )
                            .build()
                    }
                    .build(),
            )
        val result = client.downloadDefaults(store)
        assertEquals(8, result.updated)
        assertEquals(8, result.total)
        assertTrue(result.failures.isEmpty())
        assertEquals(8, requested.distinct().size)
        assertFalse(existing.sourceUrl in requested)
        assertEquals(existing.copy(enabled = false), store.list().first())
        assertEquals(9, store.list().size)
        val second = client.downloadDefaults(store)
        assertEquals(0, second.total)
        assertEquals(8, requested.size)
        assertEquals(9, store.list().size)
    }

    @Test
    fun defaultDownloadsKeepSuccessfulListsAndRetryOnlyFailures() = runBlocking {
        val failedUrl = SuggestedFilterLists.defaults[2].url
        val fail = AtomicBoolean(true)
        val requested = mutableListOf<String>()
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        requested += chain.request().url.toString()
                        if (
                            fail.get() && chain.request().url.toString() == failedUrl
                        ) {
                            throw IOException("Offline")
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                "||ads.example^"
                                    .toResponseBody("text/plain".toMediaType()),
                            )
                            .build()
                    }
                    .build(),
            )
        val first = client.downloadDefaults(store)
        assertEquals(8, first.updated)
        assertEquals(listOf("uBlock Badware"), first.failures.map { it.name })
        fail.set(false)
        requested.clear()
        val second = client.downloadDefaults(store)
        assertEquals(1, second.updated)
        assertEquals(listOf(failedUrl), requested)
        assertEquals(9, store.list().size)
    }

    @Test
    fun everyPresetCanBeDownloadedOnDemand() = runBlocking {
        SuggestedFilterLists.all.forEach { suggestion ->
            val imported =
                downloader(suggestion = suggestion).download(suggestion, store)
            assertEquals("${suggestion.name}.txt", imported.name)
            assertEquals(suggestion.url, imported.sourceUrl)
            assertEquals(FilterListType.PRESET, imported.type)
            assertTrue(imported.enabled)
            assertTrue(store.containsPreset(suggestion.url))
            store.remove(imported.id)
        }
    }

    @Test
    fun adGuardUrlIsPreservedWhenItBecomesAPreset() = runBlocking {
        val old =
            store.importFrom(
                "AdGuard Base.txt",
                "||ads.example^\n".byteInputStream(),
                sourceUrl =
                    "https://filters.adtidy.org/extension/ublock/filters/2.txt",
            )
        assertEquals(FilterListType.URL, old.type)
        assertTrue(SuggestedFilterLists.all.any { it.url == old.sourceUrl })
        assertEquals(
            old,
            FilterListStore(RuntimeEnvironment.getApplication()).list().single(),
        )
    }

    @Test
    fun manuallyAddedUBlockUrlRemainsEditableAfterAddingThePreset() = runBlocking {
        val source = SuggestedFilterLists.all.first { it.name == "uBlock Ads" }.url
        val existing =
            store.importFrom(
                "Custom uBlock",
                "||ads.example^\n".byteInputStream(),
                sourceUrl = source,
            )
        assertEquals(FilterListType.URL, existing.type)
        assertEquals(existing, store.list().single())
        assertEquals(
            FilterListType.URL,
            FilterListStore(RuntimeEnvironment.getApplication())
                .list()
                .single()
                .type,
        )

        downloader(suggestion = preset).download(preset, store)
        assertEquals(
            listOf(FilterListType.URL, FilterListType.PRESET),
            store.list().map { it.type },
        )
    }

    @Test
    fun downloadStoresListAndSourceWithoutNativeCode() = runBlocking {
        val imported = downloader().download(preset, store)
        assertEquals("${preset.name}.txt", imported.name)
        assertEquals(preset.url, imported.sourceUrl)
        assertTrue(imported.enabled)
        assertEquals(
            listOf("[Adblock Plus 2.0]\n||ads.example^\n"),
            store.enabledTexts(),
        )
        assertEquals(
            imported,
            FilterListStore(RuntimeEnvironment.getApplication()).list().single(),
        )
        assertTrue(store.containsSource(preset.url))

        store.setEnabled(imported.id, false)
        assertTrue(store.containsSource(preset.url))
        assertTrue(store.enabledTexts().isEmpty())
        store.remove(imported.id)
        assertFalse(store.containsSource(preset.url))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun repeatedDownloadIsRejectedWithoutAnotherNetworkRequest() = runBlocking {
        val calls = AtomicInteger()
        val client = downloader(requests = calls)
        client.download(preset, store)
        assertTrue(runCatching { client.download(preset, store) }.isFailure)
        assertEquals(1, calls.get())
        assertEquals(1, store.list().size)
    }

    @Test
    fun pickerHidesInstalledPresetsAndRestoresRemovedOnes() = runBlocking {
        val available = SuggestedFilterLists.all
        assertEquals(available, SuggestedFilterLists.availablePresets(store.list()))

        val urlList =
            store.importFrom(
                "Custom URL",
                "||ads.example^".byteInputStream(),
                preset.url,
                FilterListType.URL,
            )
        assertEquals(available, SuggestedFilterLists.availablePresets(store.list()))

        val installed = downloader().download(preset, store)
        assertEquals(
            available.drop(1),
            SuggestedFilterLists.availablePresets(store.list()),
        )
        val allInstalled = available.map { suggestion ->
            installed.copy(sourceUrl = suggestion.url)
        }
        assertTrue(SuggestedFilterLists.availablePresets(allInstalled).isEmpty())

        store.remove(installed.id)
        assertEquals(available, SuggestedFilterLists.availablePresets(store.list()))
        assertEquals(urlList, store.list().single())
    }

    @Test
    fun sharedPresetAndUrlRejectDuplicateTypesBeforeFetch() = runBlocking {
        for (presetFirst in listOf(true, false)) {
            val calls = AtomicInteger()
            val client = downloader(requests = calls)
            if (presetFirst) {
                client.download(preset, store)
                client.downloadUrl(preset.url, "Custom URL", store)
            } else {
                client.downloadUrl(preset.url, "Custom URL", store)
                client.download(preset, store)
            }
            assertEquals(2, calls.get())
            assertEquals(
                setOf(FilterListType.PRESET, FilterListType.URL),
                store.list().map { it.type }.toSet(),
            )
            assertFilterFailure<IllegalArgumentException> {
                client.download(preset, store)
            }
            assertFilterFailure<IllegalArgumentException> {
                client.downloadUrl(preset.url, "Duplicate", store)
            }
            assertEquals(2, calls.get())
            store.list().forEach { store.remove(it.id) }
        }
    }

    @Test
    fun duplicateUrlEditsFailBeforeFetchingOrSaving() = runBlocking {
        val first =
            store.importFrom(
                "First",
                "||first.example^".byteInputStream(),
                "https://example.org/one.txt",
            )
        val second =
            store.importFrom(
                "Second",
                "||second.example^".byteInputStream(),
                preset.url,
            )
        val calls = AtomicInteger()
        assertFilterFailure<IllegalArgumentException> {
            downloader(requests = calls)
                .editUrl(first, "Duplicate", second.sourceUrl!!, store)
        }
        assertEquals(0, calls.get())
        assertEquals(listOf(first, second), store.list())
    }

    @Test
    fun aUrlEditMayMatchAnExistingPreset() = runBlocking {
        val installed = downloader().download(preset, store)
        val url =
            store.importFrom(
                "Custom",
                "||old.example^".byteInputStream(),
                "https://example.org/old.txt",
            )
        val calls = AtomicInteger()
        val updated =
            downloader(requests = calls)
                .editUrl(url, "Matching preset", preset.url, store)
        assertEquals(1, calls.get())
        assertEquals(preset.url, updated.sourceUrl)
        assertEquals(FilterListType.URL, updated.type)
        assertEquals(installed, store.list().first())
    }

    @Test
    fun errorsAndHtmlDoNotImportOrActivateLists() = runBlocking {
        assertTrue(
            runCatching { downloader(status = 503).download(preset, store) }
                .exceptionOrNull() is IOException,
        )
        assertTrue(
            runCatching {
                downloader(content = "<html>error</html>", mime = "text/html")
                    .download(preset, store)
            }
                .exceptionOrNull() is IOException,
        )
        assertTrue(store.list().isEmpty())
        assertTrue(store.enabledTexts().isEmpty())
    }

    @Test
    fun downloadedBodyUsesSameSizeValidationAsLocalImports() = runBlocking {
        val large = "||ads.example^\n".repeat(900_000)
        assertTrue(large.toByteArray().size > 12 * 1024 * 1024)
        val imported = downloader(content = large).download(preset, store)
        assertEquals(
            large.toByteArray().size.toLong(),
            store.fileSizeBytes(imported.id),
        )
    }

    @Test
    fun downloadsStillRejectBodiesAboveTheNewLimit() = runBlocking {
        val oversizedBody =
            object : ResponseBody() {
                override fun contentType() = "text/plain".toMediaType()

                override fun contentLength() = FilterListStore.MAX_LIST_BYTES + 1

                override fun source(): BufferedSource =
                    Buffer().writeUtf8("||ads.example^\n")
            }
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(oversizedBody)
                            .build()
                    }
                    .build(),
            )
        val error =
            assertFilterFailure<IOException> { client.download(preset, store) }
        assertEquals("Expanded filter list exceeds 64 MiB", error.message)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun importedFilesHaveNoSourceAndRemainCompatible() = runBlocking {
        val imported =
            store.importFrom("custom.txt", "||ads.example^".byteInputStream())
        assertEquals(null, imported.sourceUrl)
        assertEquals(
            imported,
            FilterListStore(RuntimeEnvironment.getApplication()).list().single(),
        )
    }

    @Test
    fun refreshDownloadsInPlaceAndPreservesRenamedDisabledLists() = runBlocking {
        val original =
            store.importFrom(
                "EasyList.txt",
                "||old.example^".byteInputStream(),
                sourceUrl = preset.url,
            )
        store.rename(original.id, "My filters")
        store.setEnabled(original.id, false)
        val calls = AtomicInteger()
        currentTime = 2_000L
        val refreshed =
            downloader(content = "||new.example^", requests = calls)
                .refresh(original, store)

        assertEquals(1, calls.get())
        assertEquals(original.id, refreshed.id)
        assertEquals("My filters", refreshed.name)
        assertFalse(refreshed.enabled)
        assertEquals(preset.url, refreshed.sourceUrl)
        assertEquals(2_000L, refreshed.lastRefreshedAt)
        assertEquals(listOf(refreshed), store.list())
        assertTrue(store.enabledTexts().isEmpty())
        store.setEnabled(original.id, true)
        assertEquals(listOf("||new.example^"), store.enabledTexts())
    }

    @Test
    fun refreshSupportsOlderCustomSourceUrls() = runBlocking {
        val legacyUrl = "https://filters.adtidy.org/extension/ublock/filters/2.txt"
        val legacy = SuggestedFilterList("Previously downloaded", "", legacyUrl)
        val old =
            store.importFrom(
                "AdGuard Base.txt",
                "||old.example^".byteInputStream(),
                sourceUrl = legacyUrl,
            )
        currentTime = 2_000L
        downloader(content = "||updated.example^", suggestion = legacy)
            .refresh(old, store)
        assertEquals(listOf("||updated.example^"), store.enabledTexts())
        assertEquals(old.copy(lastRefreshedAt = 2_000L), store.list().single())
    }

    @Test
    fun failedRefreshKeepsOriginalRulesAndMetadata() = runBlocking {
        val original =
            store.importFrom(
                "Original.txt",
                "||old.example^".byteInputStream(),
                sourceUrl = preset.url,
            )
        val invalid =
            listOf(
                downloader(status = 503),
                downloader(content = "<html>oops</html>", mime = "text/html"),
                downloader(content = ""),
                downloader(content = "||ads.example^\u0000"),
            )
        invalid.forEach { client ->
            assertTrue(runCatching { client.refresh(original, store) }.isFailure)
            assertEquals(original, store.list().single())
            assertEquals(listOf("||old.example^"), store.enabledTexts())
        }
    }

    @Test
    fun refreshNeverFetchesLocalOrMissingLists() = runBlocking {
        val local = store.importFrom("Local.txt", "||old.example^".byteInputStream())
        val calls = AtomicInteger()
        val client = downloader(requests = calls)
        assertFilterFailure<IllegalArgumentException> {
            client.refresh(local, store)
        }
        assertFilterFailure<IllegalArgumentException> {
            client.refresh(local.copy(id = "missing"), store)
        }
        assertEquals(0, calls.get())
        assertEquals(listOf("||old.example^"), store.enabledTexts())
    }

    @Test
    fun refreshAcceptsHttpSourceUrlsAndPreservesTheSavedList() = runBlocking {
        val old =
            store.importFrom(
                "HTTP list",
                "||old.example^".byteInputStream(),
                sourceUrl = "http://example.org/list.txt",
            )
        val calls = AtomicInteger()
        val client =
            downloader(
                content = "||new.example^",
                requests = calls,
                suggestion = preset.copy(url = old.sourceUrl!!),
            )
        currentTime = 2_000L
        val updated = client.refresh(old, store)
        assertEquals(1, calls.get())
        assertEquals(old.copy(lastRefreshedAt = 2_000L), updated)
        assertEquals(listOf(updated), store.list())
        assertEquals(listOf("||new.example^"), store.enabledTexts())
    }

    @Test
    fun manuallyEnteredHttpAndHttpsUrlsCreateEditableUrlLists() = runBlocking {
        listOf("http", "https").forEach { scheme ->
            val source = preset.copy(url = "$scheme://example.org/list.txt")
            val imported =
                downloader(suggestion = source)
                    .downloadUrl(
                        "  ${source.url}  ",
                        "My manual list",
                        store,
                    )
            assertEquals(FilterListType.URL, imported.type)
            assertEquals("My manual list", imported.name)
            assertEquals(source.url, imported.sourceUrl)
            assertTrue(store.list().contains(imported))
        }
    }

    @Test
    fun duplicateHttpUrlsAreNormalizedAndRejectedBeforeFetching() = runBlocking {
        val calls = AtomicInteger()
        val source = preset.copy(url = "http://example.org/list.txt")
        val client = downloader(suggestion = source, requests = calls)
        client.downloadUrl(" HTTP://EXAMPLE.ORG:80/list.txt ", "First", store)
        assertFilterFailure<IllegalArgumentException> {
            client.downloadUrl(source.url, "Duplicate", store)
        }
        assertEquals(1, calls.get())
        assertEquals(1, store.list().size)
    }

    @Test
    fun manualDownloadRejectsUnsafeUrlsBeforeFetching() = runBlocking {
        val calls = AtomicInteger()
        val client = downloader(requests = calls)
        listOf(
                "ftp://example.org/list.txt",
                "file:///list.txt",
                "javascript:alert(1)",
                "not a URL",
                "http://user:pass@example.org/list",
                "https://user:pass@example.org/list",
            )
            .forEach { unsafe ->
                assertFilterFailure<IllegalArgumentException> {
                    client.downloadUrl(unsafe, "Invalid", store)
                }
            }
        assertEquals(0, calls.get())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun editingUrlFetchesNewSourceWhileNameOnlyEditStaysOffline() = runBlocking {
        val original =
            store.importFrom(
                "Initial",
                "||old.example^".byteInputStream(),
                "https://example.org/initial.txt",
            )
        val calls = AtomicInteger()
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        calls.incrementAndGet()
                        assertEquals(
                            "http://example.org/new.txt",
                            chain.request().url.toString(),
                        )
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("ok")
                            .body(
                                "||new.example^"
                                    .toResponseBody("text/plain".toMediaType()),
                            )
                            .build()
                    }
                    .build(),
            )
        client.editUrl(original, "Rename only", original.sourceUrl!!, store)
        assertEquals(0, calls.get())
        val changed =
            client.editUrl(
                original,
                "New source",
                "http://example.org/new.txt",
                store,
            )
        assertEquals(1, calls.get())
        assertEquals(original.id, changed.id)
        assertEquals("New source", changed.name)
        assertEquals("http://example.org/new.txt", changed.sourceUrl)
        assertEquals(listOf("||new.example^"), store.enabledTexts())
    }

    @Test
    fun failedUrlChangeDoesNotChangeNameSourceOrRules() = runBlocking {
        val original =
            store.importFrom(
                "Initial",
                "||old.example^".byteInputStream(),
                "https://example.org/initial.txt",
            )
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(503)
                            .message("unavailable")
                            .body("error".toResponseBody())
                            .build()
                    }
                    .build(),
            )
        assertFilterFailure<IOException> {
            client.editUrl(original, "Other", "https://example.org/new.txt", store)
        }
        assertEquals(original, store.list().single())
        assertEquals(listOf("||old.example^"), store.enabledTexts())
    }

    @Test
    fun updateAllSkipsFilesAndContinuesAfterIndividualFailures() = runBlocking {
        val good =
            store.importFrom(
                "Good",
                "old good".byteInputStream(),
                "https://example.org/good.txt",
            )
        val bad =
            store.importFrom(
                "Bad",
                "old bad".byteInputStream(),
                "https://example.org/bad.txt",
            )
        val local = store.importFrom("Local", "local".byteInputStream())
        store.setEnabled(bad.id, false)
        val calls = AtomicInteger()
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        calls.incrementAndGet()
                        val isGood = chain.request().url.toString() == good.sourceUrl
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(
                                if (isGood) {
                                    200
                                } else {
                                    500
                                },
                            )
                            .message("test")
                            .body(
                                (if (isGood) {
                                        "new good"
                                    } else {
                                        "error"
                                    })
                                    .toResponseBody(),
                            )
                            .build()
                    }
                    .build(),
            )
        currentTime = 2_000L
        val result = client.refreshAll(store)
        assertEquals(2, result.total)
        assertEquals(1, result.updated)
        assertEquals(listOf("Bad"), result.failures.map { it.name })
        assertEquals(2, calls.get())
        assertEquals(listOf("new good", "local"), store.enabledTexts())
        assertEquals(
            listOf(
                good.copy(lastRefreshedAt = 2_000L),
                bad.copy(enabled = false),
                local,
            ),
            store.list(),
        )
    }

    @Test
    fun updateSelectionSkipsUnselectedListsAndLocalFiles() = runBlocking {
        val selectedPreset =
            store.importFrom(
                "Preset",
                "||old.example^".byteInputStream(),
                preset.url,
                FilterListType.PRESET,
            )
        val selectedUrl =
            store.importFrom(
                "URL",
                "||old.example^".byteInputStream(),
                "https://example.org/selected.txt",
            )
        val unselected =
            store.importFrom(
                "Unselected",
                "||unchanged.example^".byteInputStream(),
                "https://example.org/unselected.txt",
            )
        val local = store.importFrom("Local", "||local.example^".byteInputStream())
        store.setEnabled(selectedUrl.id, false)
        val requests = mutableListOf<String>()
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        requests += chain.request().url.toString()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("test")
                            .body("||updated.example^".toResponseBody())
                            .build()
                    }
                    .build(),
            )
        currentTime = 2_000L

        val result =
            client.refreshSelected(
                store,
                setOf(selectedPreset.id, selectedUrl.id, local.id),
            )

        assertEquals(FilterRefreshResult(2, 2, emptyList()), result)
        assertEquals(listOf(preset.url, selectedUrl.sourceUrl), requests)
        assertEquals(
            listOf(
                selectedPreset.copy(lastRefreshedAt = 2_000L, trusted = true),
                selectedUrl.copy(lastRefreshedAt = 2_000L, enabled = false),
                unselected,
                local,
            ),
            store.list(),
        )
        assertEquals(
            listOf("||updated.example^", "||unchanged.example^", "||local.example^"),
            store.enabledTexts(),
        )
        assertEquals(
            FilterRefreshResult(0, 0, emptyList()),
            client.refreshSelected(store, emptySet()),
        )
        assertEquals(2, requests.size)
    }

    @Test
    fun failedSelectedDownloadKeepsItsRulesAndContinues() = runBlocking {
        val bad =
            store.importFrom(
                "Bad",
                "||old.example^".byteInputStream(),
                "https://example.org/bad.txt",
            )
        val good =
            store.importFrom(
                "Good",
                "||old.example^".byteInputStream(),
                preset.url,
                FilterListType.PRESET,
            )
        val requests = mutableListOf<String>()
        val client =
            SuggestedFilterListDownloader(
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val url = chain.request().url.toString()
                        requests += url
                        if (url == bad.sourceUrl) {
                            throw IOException("Unavailable")
                        }
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("test")
                            .body("||updated.example^".toResponseBody())
                            .build()
                    }
                    .build(),
            )
        currentTime = 2_000L

        val result = client.refreshSelected(store, setOf(bad.id, good.id))

        assertEquals(2, result.total)
        assertEquals(1, result.updated)
        assertEquals(listOf("Bad"), result.failures.map { it.name })
        assertEquals(listOf(bad.sourceUrl, good.sourceUrl), requests)
        assertEquals(bad, store.list().first())
        assertEquals(2_000L, store.list().last().lastRefreshedAt)
        assertEquals(
            listOf("||old.example^", "||updated.example^"),
            store.enabledTexts(),
        )
    }
}
