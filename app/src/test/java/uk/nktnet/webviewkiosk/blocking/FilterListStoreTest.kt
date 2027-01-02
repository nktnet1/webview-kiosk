package uk.nktnet.webviewkiosk.blocking

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import uk.nktnet.webviewkiosk.config.valueOrNull

@RunWith(RobolectricTestRunner::class)
class FilterListStoreTest {
    private lateinit var store: FilterListStore

    /** Exercise the byte limit without allocating an entire 64 MiB test array. */
    private fun oversizedInput(): InputStream =
        object : InputStream() {
            private var remaining = FilterListStore.MAX_LIST_BYTES + 1

            override fun read(): Int {
                if (remaining <= 0) {
                    return -1
                }
                remaining--
                return '!'.code
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) {
                    return 0
                }
                if (remaining <= 0) {
                    return -1
                }
                val count = minOf(remaining, length.toLong()).toInt()
                buffer.fill('!'.code.toByte(), offset, offset + count)
                remaining -= count
                return count
            }
        }

    @Before
    fun setup() {
        val context = RuntimeEnvironment.getApplication()
        java.io.File(context.filesDir, "content-blocking-lists").deleteRecursively()
        store = FilterListStore(context, validator = {})
    }

    @Test
    fun initialStateContainsNoLists() = runBlocking {
        assertTrue(store.list().isEmpty())
        assertTrue(store.enabledTexts().isEmpty())
    }

    @Test
    fun contextWrappersShareTheirApplicationStore() {
        val app = RuntimeEnvironment.getApplication()
        assertSame(
            FilterListStore.get(app),
            FilterListStore.get(ContextWrapper(app)),
        )
    }

    private suspend fun savedIndex(): String? =
        FilterListStore.indexStore(RuntimeEnvironment.getApplication())
            .data
            .first()
            .valueOrNull(stringPreferencesKey("imports"))

    @Test
    fun failedDataStoreWriteKeepsTheSavedIndexAndRestoresTheRules() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val source = "https://example.org/original.txt"
        val original =
            store.importFrom("Original", "||old.example^".byteInputStream(), source)
        val originalIndex = savedIndex()
        val failing =
            object : DataStore<Preferences> by FilterListStore.indexStore(context) {
                override suspend fun updateData(
                    transform: suspend (t: Preferences) -> Preferences,
                ): Preferences = throw IOException("Failed to write index")
            }
        val updating =
            FilterListStore(context, validator = {}, preferences = failing)

        assertFilterFailure<IOException> {
            updating.updateUrl(
                original.id,
                source,
                "https://example.org/replacement.txt",
                "Replacement",
                "||new.example^".byteInputStream(),
            )
        }

        assertEquals(originalIndex, savedIndex())
        assertEquals(listOf(original), updating.list())
        assertEquals(listOf("||old.example^"), updating.enabledTexts())
    }

    @Test
    fun cancellationAfterCommitKeepsRulesAndIndexTogether() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val original = store.importFrom("Old", "||old.example^".byteInputStream())
        val index = FilterListStore.indexStore(context)
        val committed = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val paused =
            object : DataStore<Preferences> by index {
                override suspend fun updateData(
                    transform: suspend (t: Preferences) -> Preferences,
                ): Preferences {
                    val saved = index.updateData(transform)
                    committed.complete(Unit)
                    withTimeout(5.seconds) { resume.await() }
                    return saved
                }
            }
        val updating = FilterListStore(context, validator = {}, preferences = paused)
        val update = launch {
            updating.updateFile(
                original.id,
                "New",
                "||new.example^".byteInputStream(),
            )
        }
        withTimeout(5.seconds) { committed.await() }
        val rules =
            async(start = CoroutineStart.UNDISPATCHED) { updating.enabledTexts() }
        try {
            assertFalse(rules.isCompleted)
            update.cancel()
        } finally {
            resume.complete(Unit)
        }
        update.join()
        assertTrue(update.isCancelled)
        assertEquals(listOf("||new.example^"), rules.await())
        assertEquals(listOf(original.copy(name = "New")), store.list())
        assertEquals(listOf("||new.example^"), store.enabledTexts())
    }

    @Test
    fun downloadTimesPersistAndArePreservedByMetadataChanges() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        var time = 1_000L
        val timed = FilterListStore(context, {}, now = { time })
        val remote =
            timed.importFrom(
                "Remote",
                "||ads.example^".byteInputStream(),
                "https://example.org/list.txt",
            )
        assertEquals(1_000L, remote.lastRefreshedAt)
        assertEquals(remote, FilterListStore(context).list().single())
        time = 2_000L
        timed.rename(remote.id, "Renamed")
        timed.setEnabled(remote.id, false)
        timed.setAllEnabled(true)
        assertFilterFailure<IllegalArgumentException> {
            timed.cloneList(remote.id)
        }
        assertEquals(1_000L, timed.info(remote.id).item.lastRefreshedAt)
        val file = timed.importFrom("Local", "||local.example^".byteInputStream())
        assertNull(file.lastRefreshedAt)
        assertNull(
            timed
                .updateFile(file.id, "Edited", "||edited.example^".byteInputStream())
                .lastRefreshedAt,
        )
        assertNull(timed.cloneList(file.id).lastRefreshedAt)
    }

    @Test
    fun successfulRefreshesAndSourceChangesAdvanceTheirSavedTime() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        var time = 1_000L
        val timed = FilterListStore(context, {}, now = { time })
        val preset =
            timed.importFrom(
                "Preset",
                "||ads.example^".byteInputStream(),
                SuggestedFilterLists.all.first().url,
                FilterListType.PRESET,
            )
        assertEquals(1_000L, preset.lastRefreshedAt)
        time = 2_000L
        // Identical downloaded contents still count as a successful refresh.
        val refreshed =
            timed.replaceFromSource(
                preset.id,
                preset.sourceUrl!!,
                "||ads.example^".byteInputStream(),
            )
        assertEquals(preset.copy(lastRefreshedAt = 2_000L), refreshed)
        assertEquals(refreshed, FilterListStore(context).list().single())
        val remote =
            timed.importFrom(
                "Remote",
                "||ads.example^".byteInputStream(),
                "https://example.org/original.txt",
            )
        time = 3_000L
        val changed =
            timed.updateUrl(
                remote.id,
                remote.sourceUrl!!,
                "https://example.org/new.txt",
                "Changed",
                "||new.example^".byteInputStream(),
            )
        assertEquals(3_000L, changed.lastRefreshedAt)
        assertEquals(
            3_000L,
            FilterListStore(context).info(remote.id).item.lastRefreshedAt,
        )
        assertEquals(2_000L, timed.info(preset.id).item.lastRefreshedAt)
    }

    @Test
    fun failedRefreshOrSourceChangeRetainsThePreviousTimeAndRules() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        var time = 1_000L
        val timed = FilterListStore(context, {}, now = { time })
        val item =
            timed.importFrom(
                "Remote",
                "||old.example^".byteInputStream(),
                "https://example.org/list.txt",
            )
        time = 2_000L
        assertFilterFailure<IllegalArgumentException> {
            timed.replaceFromSource(
                item.id,
                item.sourceUrl!!,
                byteArrayOf().inputStream(),
            )
        }
        assertFilterFailure<IllegalArgumentException> {
            timed.updateUrl(
                item.id,
                item.sourceUrl!!,
                "https://example.org/new.txt",
                "Changed",
                byteArrayOf(0).inputStream(),
            )
        }
        assertEquals(item, FilterListStore(context).list().single())
        assertEquals(listOf("||old.example^"), timed.enabledTexts())
    }

    private fun addLegacyList(
        name: String,
        text: String,
        sourceUrl: String? = null,
    ): String {
        val context = RuntimeEnvironment.getApplication()
        val id = UUID.randomUUID().toString()
        val directory = java.io.File(context.filesDir, "content-blocking-lists")
        directory.mkdirs()
        java.io.File(directory, "$id.txt").writeText(text)
        val preferences = context.getSharedPreferences("content_blocking_lists", 0)
        val index = JSONArray(preferences.getString("imports", "[]"))
        index.put(
            JSONObject().put("id", id).put("name", name).put("sourceUrl", sourceUrl),
        )
        assertTrue(
            preferences.edit().putString("imports", index.toString()).commit(),
        )
        return id
    }

    @Test
    fun damagedLegacyIndexDoesNotActivateRulesOrPreventAValidImport() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("content_blocking_lists", 0)
        assertTrue(preferences.edit().putInt("imports", 42).commit())
        assertTrue(store.list().isEmpty())
        val item = store.importFrom("New", "||ads.example^".byteInputStream())
        assertEquals(listOf(item), FilterListStore(context).list())
    }

    @Test
    fun legacyListsKeepAnUnknownTimeUntilRefreshed() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val url = SuggestedFilterLists.all.first().url
        val id = addLegacyList("Preset", "||old.example^", url)
        var time = 1_000L
        val timed = FilterListStore(context, {}, now = { time })
        val item = timed.list().single()
        assertEquals(id, item.id)
        assertNull(item.lastRefreshedAt)
        time = 2_000L
        timed.setEnabled(item.id, false)
        assertNull(timed.info(item.id).item.lastRefreshedAt)
        val refreshed =
            timed.replaceFromSource(
                item.id,
                item.sourceUrl!!,
                "||new.example^".byteInputStream(),
            )
        assertEquals(2_000L, refreshed.lastRefreshedAt)
    }

    @Test
    fun infoCountsOnlyTheRequestedSavedListWithoutChangingItsState() = runBlocking {
        val text =
            "\uFEFF! header\r\n0.0.0.0 ads.example alias.example\n||tracker.example^\n" +
                $$"@@||allowed.example^\nsite.example##.広告\n##.ad\n||popup.example^$popup\n" +
                "site.example#?#div:has-text(Sponsored)\n||"
        val item = store.importFrom("Mixed", text.byteInputStream())
        store.setEnabled(item.id, false)
        store.importFrom("Other", "||unrelated.example^".byteInputStream())
        val saved = store.list()
        val enabled = store.enabledTexts()
        val info = store.info(item.id)
        assertEquals(item.copy(enabled = false), info.item)
        assertEquals(text.toByteArray(Charsets.UTF_8).size.toLong(), info.sizeBytes)
        assertEquals(info.sizeBytes, store.fileSizeBytes(item.id))
        assertEquals(4, info.networkRules)
        assertEquals(3, info.cosmeticRules)
        assertEquals(1, info.unsupportedRules)
        assertEquals(1, info.invalidRules)
        assertEquals(
            mapOf(
                uk.nktnet.webviewkiosk.adblock.FilterSkipReason.POPUP to 1,
                uk.nktnet.webviewkiosk.adblock.FilterSkipReason.INVALID to 1,
            ),
            info.skipReasons,
        )
        assertEquals(2, info.skippedRules)
        assertEquals(9, info.totalRules)
        assertEquals(saved, store.list())
        assertEquals(enabled, store.enabledTexts())
    }

    @Test
    fun infoReflectsFileReplacementAndDisabledClones() = runBlocking {
        val item = store.importFrom("Original", "||ads.example^".byteInputStream())
        assertEquals(1, store.info(item.id).networkRules)
        val text = $$"##.ad\n||popup.example^$popup"
        store.updateFile(item.id, "Changed", text.byteInputStream())
        val updated = store.info(item.id)
        assertEquals(0, updated.networkRules)
        assertEquals(1, updated.cosmeticRules)
        assertEquals(1, updated.skippedRules)
        assertEquals(text.toByteArray().size.toLong(), updated.sizeBytes)
        val clone = store.cloneList(item.id)
        val copy = store.info(clone.id)
        assertEquals(clone, copy.item)
        assertFalse(copy.item.enabled)
        assertEquals(updated.totalRules, copy.totalRules)
        assertEquals(updated.skippedRules, copy.skippedRules)
    }

    @Test
    fun infoRejectsUnknownMissingAndOversizedFiles() =
        runBlocking<Unit> {
            assertFilterFailure<IllegalArgumentException> {
                store.info("../outside")
            }
            val item =
                store.importFrom("Original", "||ads.example^".byteInputStream())
            val directory =
                java.io.File(
                    RuntimeEnvironment.getApplication().filesDir,
                    "content-blocking-lists",
                )
            val file = java.io.File(directory, "${item.id}.txt")
            assertTrue(file.delete())
            assertFilterFailure<IOException> { store.info(item.id) }
            assertFilterFailure<IOException> {
                store.fileSizeBytes(item.id)
            }
            java.io.RandomAccessFile(file, "rw").use {
                it.setLength(FilterListStore.MAX_LIST_BYTES + 1)
            }
            assertFilterFailure<IOException> { store.info(item.id) }
            assertFilterFailure<IOException> {
                store.fileSizeBytes(item.id)
            }
        }

    @Test
    fun reorderingPersistsAndChangesTheEngineInputOrder() = runBlocking {
        val first = store.importFrom("First", "||first.example^".byteInputStream())
        val second =
            store.importFrom("Second", "||second.example^".byteInputStream())
        val third = store.importFrom("Third", "||third.example^".byteInputStream())
        store.setEnabled(second.id, false)
        val saved = store.list().associateBy { it.id }

        val order = listOf(third.id, second.id, first.id)
        store.reorder(order)
        assertEquals(order.map { saved.getValue(it) }, store.list())
        assertEquals(
            listOf("||third.example^", "||first.example^"),
            store.enabledTexts(),
        )
        assertEquals(
            order,
            FilterListStore(RuntimeEnvironment.getApplication()).list().map {
                it.id
            },
        )
        store.reorder(order)
        assertEquals(order, store.list().map { it.id })
    }

    @Test
    fun invalidIdsLeaveReorderedListsUnchanged() = runBlocking {
        val first = store.importFrom("First", "||first.example^".byteInputStream())
        val second =
            store.importFrom("Second", "||second.example^".byteInputStream())
        val saved = store.list()

        listOf(
                listOf(first.id),
                listOf(first.id, first.id),
                listOf(first.id, "unknown"),
            )
            .forEach { invalid ->
                assertFilterFailure<IllegalArgumentException> {
                    store.reorder(invalid)
                }
                assertEquals(saved, store.list())
            }
        assertEquals(listOf(first.id, second.id), saved.map { it.id })
    }

    @Test
    fun bulkTogglesPreserveListMetadataAndAllSavedRuleFiles() = runBlocking {
        val text = "||ads.example^"
        val first = store.importFrom("File", text.byteInputStream())
        store.importFrom(
            "Remote",
            "##.ad".byteInputStream(),
            "https://lists.example/ads.txt",
        )
        store.cloneList(first.id)
        val saved = store.list()
        store.setAllEnabled(true)
        assertEquals(saved.map { it.copy(enabled = true) }, store.list())
        assertEquals(listOf(text, "##.ad", text), store.enabledTexts())
        store.setAllEnabled(false)
        assertEquals(saved.map { it.copy(enabled = false) }, store.list())
        assertTrue(store.enabledTexts().isEmpty())
        store.setAllEnabled(true)
        assertEquals(listOf(text, "##.ad", text), store.enabledTexts())
    }

    @Test
    fun bulkTogglesOnAnEmptyStoreDoNotCreateSavedEntries() = runBlocking {
        store.setAllEnabled(true)
        store.setAllEnabled(false)
        assertTrue(store.list().isEmpty())
        assertNull(savedIndex())
    }

    @Test
    fun selectedTogglesFollowIdsAndPreserveOtherLists() = runBlocking {
        val first = store.importFrom("First", "||first.example^".byteInputStream())
        val other =
            store.importFrom(
                "Other",
                "||other.example^".byteInputStream(),
                "https://lists.example/other.txt",
            )
        val last = store.importFrom("Last", "||last.example^".byteInputStream())
        store.reorder(listOf(last.id, other.id, first.id))
        val saved = store.list()
        val selected = setOf(first.id, last.id)

        store.setEnabled(selected, false)
        val expected = saved.map {
            if (it.id in selected) {
                it.copy(enabled = false)
            } else {
                it
            }
        }
        assertEquals(expected, store.list())
        assertEquals(
            expected,
            FilterListStore(RuntimeEnvironment.getApplication()).list(),
        )
        assertEquals(listOf("||other.example^"), store.enabledTexts())
        store.setEnabled(selected, true)
        assertEquals(saved, store.list())
        assertEquals(
            listOf("||last.example^", "||other.example^", "||first.example^"),
            store.enabledTexts(),
        )
    }

    @Test
    fun selectedRemovalKeepsOtherRulesInOrder() = runBlocking {
        val first = store.importFrom("First", "||first.example^".byteInputStream())
        val other = store.importFrom("Other", "||other.example^".byteInputStream())
        val last = store.importFrom("Last", "||last.example^".byteInputStream())
        store.setEnabled(last.id, false)

        store.remove(setOf(first.id, last.id))

        val reloaded = FilterListStore(RuntimeEnvironment.getApplication())
        assertEquals(listOf(other), reloaded.list())
        assertEquals(listOf("||other.example^"), reloaded.enabledTexts())
        val directory =
            java.io.File(
                RuntimeEnvironment.getApplication().filesDir,
                "content-blocking-lists",
            )
        assertEquals(listOf("${other.id}.txt"), directory.list()!!.toList())
    }

    @Test
    fun staleSelectionsCannotPartiallyToggleOrRemoveLists() = runBlocking {
        val first = store.importFrom("First", "||first.example^".byteInputStream())
        val other = store.importFrom("Other", "||other.example^".byteInputStream())
        val saved = store.list()
        val invalid = setOf(first.id, "unknown")

        assertFilterFailure<IllegalArgumentException> {
            store.setEnabled(invalid, false)
        }
        assertFilterFailure<IllegalArgumentException> {
            store.remove(invalid)
        }
        assertEquals(saved, store.list())
        assertEquals(listOf(first.id, other.id), store.list().map { it.id })
        assertEquals(
            listOf("||first.example^", "||other.example^"),
            store.enabledTexts(),
        )
    }

    @Test
    fun emptySelectionsDoNotCreateSavedEntries() = runBlocking {
        store.setEnabled(emptySet(), true)
        store.remove(emptySet())
        assertTrue(store.list().isEmpty())
        assertNull(savedIndex())
    }

    @Test
    fun importedListsPersistAndCanBeDisabledAndRemoved() = runBlocking {
        val entry = store.importFrom("ads.txt", "||ads.example^\n".byteInputStream())
        assertEquals("ads.txt", entry.name)
        assertEquals(listOf("||ads.example^\n"), store.enabledTexts())
        assertEquals(
            entry,
            FilterListStore(RuntimeEnvironment.getApplication()).list().single(),
        )

        store.setEnabled(entry.id, false)
        assertTrue(store.enabledTexts().isEmpty())
        assertFalse(store.list().single().enabled)

        store.setEnabled(entry.id, true)
        assertEquals(1, store.enabledTexts().size)
        store.remove(entry.id)
        assertTrue(store.list().isEmpty())
        assertTrue(store.enabledTexts().isEmpty())
    }

    @Test
    fun invalidUtf8AndOversizeListAreRejectedWithoutPersisting() = runBlocking {
        val malformed = runCatching {
            store.importFrom(
                "bad",
                ByteArrayInputStream(byteArrayOf(0xc3.toByte(), 0x28)),
            )
        }
        assertTrue(malformed.isFailure)
        val oversized = runCatching {
            store.importFrom(
                "oversized",
                oversizedInput(),
            )
        }
        assertTrue(oversized.isFailure)
        assertEquals(
            "Filter list exceeds 64 MiB",
            oversized.exceptionOrNull()?.message,
        )
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun largeListsAndCombinedStorageBeyondFormerLimitsAreAccepted() = runBlocking {
        // A Vivaldi URLhaus-sized document must fit, and copies must not run
        // into the former 32 MiB aggregate limit.
        val text = $$"||malicious.example^$document\n".repeat(550_000)
        val byteCount = text.toByteArray().size.toLong()
        assertTrue(byteCount > 12L * 1024 * 1024)
        val original = store.importFrom("urlhaus.txt", text.byteInputStream())
        val firstCopy = store.cloneList(original.id)
        val secondCopy = store.cloneList(original.id)
        assertEquals(byteCount, store.fileSizeBytes(original.id))
        assertEquals(byteCount, store.fileSizeBytes(firstCopy.id))
        assertEquals(byteCount, store.fileSizeBytes(secondCopy.id))
        assertTrue(byteCount * 3 > 32L * 1024 * 1024)
        assertEquals(
            3,
            FilterListStore(RuntimeEnvironment.getApplication()).list().size,
        )
    }

    @Test
    fun listNamesCannotEscapePrivateDirectory() = runBlocking {
        val item =
            store.importFrom(
                "../../untrusted.txt",
                "||ads.example^".byteInputStream(),
            )
        // User-entered names are display text; storage paths only use generated IDs.
        assertEquals("../../untrusted.txt", item.name)
        val directory =
            java.io.File(
                RuntimeEnvironment.getApplication().filesDir,
                "content-blocking-lists",
            )
        assertEquals(
            listOf("${item.id}.txt"),
            directory.listFiles().orEmpty().map { it.name },
        )
        assertEquals(1, store.enabledTexts().size)
    }

    @Test
    fun renameIsPersistentAndDoesNotChangeRulesStateOrSource() = runBlocking {
        val item =
            store.importFrom(
                "Original.txt",
                "||old.example^".byteInputStream(),
                sourceUrl = "https://example.org/list.txt",
            )
        store.setEnabled(item.id, false)
        store.rename(item.id, "  Custom display name  ")

        val renamed =
            FilterListStore(RuntimeEnvironment.getApplication()).list().single()
        assertEquals(item.id, renamed.id)
        assertEquals("Custom display name", renamed.name)
        assertEquals(item.sourceUrl, renamed.sourceUrl)
        assertFalse(renamed.enabled)
        store.setEnabled(item.id, true)
        assertEquals(listOf("||old.example^"), store.enabledTexts())
    }

    @Test
    fun invalidRenamesLeaveExistingNameUntouched() = runBlocking {
        val item =
            store.importFrom("Original.txt", "||old.example^".byteInputStream())
        listOf(" ", "x".repeat(101), "Bad\nName", "Bad\u0000Name").forEach { name ->
            assertFilterFailure<IllegalArgumentException> {
                store.rename(item.id, name)
            }
        }
        assertFilterFailure<IllegalArgumentException> {
            store.rename("unknown", "Valid")
        }
        assertEquals("Original.txt", store.list().single().name)
    }

    @Test
    fun refreshReplacesRulesButKeepsIdentityNameAndEnablement() = runBlocking {
        val item =
            store.importFrom(
                "Original.txt",
                "||old.example^".byteInputStream(),
                sourceUrl = "https://example.org/list.txt",
            )
        store.rename(item.id, "Renamed")
        val refreshed =
            store.replaceFromSource(
                item.id,
                item.sourceUrl!!,
                "||new.example^".byteInputStream(),
            )
        assertEquals("Renamed", store.list().single().name)
        assertEquals("Renamed", refreshed.name)
        assertEquals(item.id, refreshed.id)
        assertEquals(item.sourceUrl, refreshed.sourceUrl)
        assertEquals(listOf("||new.example^"), store.enabledTexts())
        assertEquals(1, store.list().size)

        store.setEnabled(item.id, false)
        store.replaceFromSource(
            item.id,
            item.sourceUrl,
            "||second.example^".byteInputStream(),
        )
        assertFalse(store.list().single().enabled)
        store.setEnabled(item.id, true)
        assertEquals(listOf("||second.example^"), store.enabledTexts())
    }

    @Test
    fun badRefreshCannotDeleteOrDamageOriginalRules() = runBlocking {
        val item =
            store.importFrom(
                "Original.txt",
                "||old.example^".byteInputStream(),
                sourceUrl = "https://example.org/list.txt",
            )
        val invalidBodies =
            listOf(
                ByteArrayInputStream(byteArrayOf()),
                ByteArrayInputStream(byteArrayOf(0)),
                ByteArrayInputStream(byteArrayOf(0xc3.toByte(), 0x28)),
                oversizedInput(),
            )
        invalidBodies.forEach { body ->
            assertTrue(
                runCatching {
                    store.replaceFromSource(
                        item.id,
                        item.sourceUrl!!,
                        body,
                    )
                }
                    .isFailure,
            )
            assertEquals(listOf("||old.example^"), store.enabledTexts())
        }
        assertFilterFailure<IllegalArgumentException> {
            store.replaceFromSource(
                item.id,
                "https://wrong.example/list",
                "new".byteInputStream(),
            )
        }
        assertEquals(item, store.list().single())
        val directory =
            java.io.File(
                RuntimeEnvironment.getApplication().filesDir,
                "content-blocking-lists",
            )
        assertEquals(1, directory.listFiles()?.size)
    }

    @Test
    fun localImportsCannotBeRefreshedFromUnrelatedUrls() = runBlocking {
        val item = store.importFrom("local.txt", "||old.example^".byteInputStream())
        assertFilterFailure<IllegalArgumentException> {
            store.replaceFromSource(
                item.id,
                "https://example.org/list.txt",
                "new".byteInputStream(),
            )
        }
        assertEquals(listOf("||old.example^"), store.enabledTexts())
    }

    @Test
    fun legacyIndexInfersPresetAndUrlTypesWithoutRuleChanges() =
        runBlocking<Unit> {
            val preset =
                addLegacyList(
                    "EasyList.txt",
                    "||preset.example^",
                    SuggestedFilterLists.all.first().url,
                )
            val custom =
                addLegacyList(
                    "My source",
                    "||custom.example^",
                    "https://example.org/custom.txt",
                )
            val local = addLegacyList("my-file.txt", "||local.example^")
            val context = RuntimeEnvironment.getApplication()
            val preferences =
                context.getSharedPreferences("content_blocking_lists", 0)
            val oldIndex = preferences.getString("imports", null)

            val restored = FilterListStore(context).list()
            assertEquals(oldIndex, savedIndex())
            assertFalse(preferences.contains("imports"))
            assertEquals(listOf(preset, custom, local), restored.map { it.id })
            assertEquals(
                listOf(
                    FilterListType.PRESET,
                    FilterListType.URL,
                    FilterListType.FILE,
                ),
                restored.map { it.type },
            )
            assertEquals(
                listOf("||preset.example^", "||custom.example^", "||local.example^"),
                store.enabledTexts(),
            )
            assertFilterFailure<IllegalArgumentException> {
                store.rename(preset, "Nope")
            }
        }

    @Test
    fun presetCannotBeClonedEvenWithoutAMatchingUrlList() = runBlocking {
        val preset =
            store.importFrom(
                "EasyList.txt",
                "||ads.example^".byteInputStream(),
                sourceUrl = SuggestedFilterLists.all.first().url,
                type = FilterListType.PRESET,
            )
        val failure =
            assertFilterFailure<IllegalArgumentException> {
                store.cloneList(preset.id)
            }
        assertEquals("Preset lists cannot be cloned", failure.message)
        assertEquals(listOf(preset), store.list())
        assertEquals(listOf("||ads.example^"), store.enabledTexts())
    }

    @Test
    fun localFileClonesAreIndependentAndInlineEditsKeepOtherRules() = runBlocking {
        val original =
            store.importFrom("local.txt", "||original.example^".byteInputStream())
        assertEquals("||original.example^", store.editableFileText(original.id))
        val copy = store.cloneList(original.id, "Local copy")
        assertEquals(FilterListType.FILE, copy.type)
        assertNull(copy.sourceUrl)
        assertFalse(copy.enabled)
        val updated =
            store.updateFile(
                copy.id,
                "Edited",
                "||edited.example^".byteInputStream(),
            )
        assertEquals("Edited", updated.name)
        assertEquals("||edited.example^", store.editableFileText(copy.id))
        assertEquals("||original.example^", store.editableFileText(original.id))
        store.updateFile(original.id, "Renamed")
        assertEquals(listOf("||original.example^"), store.enabledTexts())
        assertEquals("Renamed", store.list().first().name)
    }

    @Test
    fun failedFileOrUrlEditsLeaveContentAndMetadataUntouched() = runBlocking {
        val file =
            store.importFrom("local.txt", "||original.example^".byteInputStream())
        val url =
            store.importFrom(
                "URL",
                "||remote.example^".byteInputStream(),
                sourceUrl = "https://example.org/remote.txt",
            )
        assertFilterFailure<IllegalArgumentException> {
            store.updateFile(file.id, "Renamed", byteArrayOf(0).inputStream())
        }
        assertFilterFailure<IllegalArgumentException> {
            store.updateUrl(
                url.id,
                url.sourceUrl!!,
                "https://example.org/new.txt",
                "Changed",
                byteArrayOf(0xc3.toByte(), 0x28).inputStream(),
            )
        }
        assertEquals(listOf(file, url), store.list())
        assertEquals(
            listOf("||original.example^", "||remote.example^"),
            store.enabledTexts(),
        )
        val directory =
            java.io.File(
                RuntimeEnvironment.getApplication().filesDir,
                "content-blocking-lists",
            )
        assertEquals(2, directory.listFiles()?.size)
    }

    @Test
    fun urlEditsRejectOtherUrlSourcesAndCanKeepTheirOwnSource() = runBlocking {
        val first =
            store.importFrom(
                "First",
                "first".byteInputStream(),
                "https://example.org/one.txt",
            )
        val second =
            store.importFrom(
                "Second",
                "second".byteInputStream(),
                "https://example.org/two.txt",
            )
        assertFilterFailure<IllegalArgumentException> {
            store.updateUrl(
                first.id,
                first.sourceUrl!!,
                second.sourceUrl!!,
                "Invalid",
                "new".byteInputStream(),
            )
        }
        assertEquals(listOf(first, second), store.list())
        assertFilterFailure<IllegalArgumentException> {
            store.cloneList(first.id)
        }
        store.updateUrl(
            first.id,
            first.sourceUrl!!,
            first.sourceUrl,
            "Same source",
            "new".byteInputStream(),
        )
        assertEquals("Same source", store.list().first().name)
        assertEquals(2, store.list().size)
    }

    @Test
    fun overlappingPresetAndUrlStayUniqueInEitherOrder() = runBlocking {
        val source = SuggestedFilterLists.all.first().url
        for (types in
            listOf(
                listOf(FilterListType.URL, FilterListType.PRESET),
                listOf(FilterListType.PRESET, FilterListType.URL),
            )) {
            val added = types.map { type ->
                store.importFrom(
                    type.name,
                    "||ads.example^".byteInputStream(),
                    source,
                    type,
                )
            }
            assertTrue(store.containsUrl(source))
            assertTrue(store.containsPreset(source))
            for (type in types) {
                assertFilterFailure<IllegalArgumentException> {
                    store.importFrom(
                        "Duplicate",
                        "||other.example^".byteInputStream(),
                        source,
                        type,
                    )
                }
            }
            val preset = added.first { it.type == FilterListType.PRESET }
            assertFilterFailure<IllegalArgumentException> {
                store.cloneList(preset.id)
            }
            assertEquals(added, store.list())
            added.forEach { store.remove(it.id) }
        }
    }

    @Test
    fun urlEditsMayAdoptAPresetAddressWithoutChangingThePreset() = runBlocking {
        val source = SuggestedFilterLists.all.first().url
        val preset =
            store.importFrom(
                "Preset",
                "||preset.example^".byteInputStream(),
                source,
                FilterListType.PRESET,
            )
        val url =
            store.importFrom(
                "URL",
                "||old.example^".byteInputStream(),
                "https://example.org/old.txt",
            )
        val edited =
            store.updateUrl(
                url.id,
                url.sourceUrl!!,
                source,
                "Matching preset",
                "||new.example^".byteInputStream(),
            )
        assertEquals(source, edited.sourceUrl)
        assertEquals(FilterListType.URL, edited.type)
        assertEquals(preset, store.list().first())
        assertEquals(
            listOf("||preset.example^", "||new.example^"),
            store.enabledTexts(),
        )
    }

    @Test
    fun identicalLocalFilesCanBeAddedWithIndependentIds() = runBlocking {
        val first = store.importFrom("Same name", "||ads.example^".byteInputStream())
        val second =
            store.importFrom("Same name", "||ads.example^".byteInputStream())
        assertNotEquals(first.id, second.id)
        assertEquals(2, store.list().size)
        store.setEnabled(first.id, false)
        assertTrue(store.list().last().enabled)
    }

    @Test
    fun largeFileRequiresReplacementAndCanStillBeUpdated() = runBlocking {
        val originalText = "||ads.example^\n".repeat(12_000)
        val file = store.importFrom("large.txt", originalText.byteInputStream())
        assertNull(store.editableFileText(file.id))
        store.updateFile(
            file.id,
            "Still large",
            "||replacement.example^".byteInputStream(),
        )
        assertEquals("||replacement.example^", store.editableFileText(file.id))
        assertEquals(listOf("||replacement.example^"), store.enabledTexts())
        assertEquals("Still large", store.list().single().name)
    }
}

// JUnit's Java assertThrows callback cannot suspend. Keep the call inline so
// a test can await the operation directly in its own coroutine.
internal inline fun <reified E : Throwable> assertFilterFailure(
    block: () -> Unit,
): E {
    val failure = runCatching(block).exceptionOrNull()
    if (failure !is E) {
        throw AssertionError("Expected ${E::class.java.name}", failure)
    }
    return failure
}
