package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.room.Room
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.history.HistoryStorage

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
class SystemSettingsHistoryTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var database: WebviewKioskDatabase
    private lateinit var storage: HistoryStorage
    private val entries =
        listOf(
            HistoryEntry("first-entry", "https://example.com/first", 100),
            HistoryEntry("second-entry", "https://example.com/second", 200),
        )

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("system_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        context.deleteDatabase("history-migration-test.db")
        openDatabase()
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase("history-migration-test.db")
    }

    private fun openDatabase() {
        database =
            Room.databaseBuilder(
                    context,
                    WebviewKioskDatabase::class.java,
                    "history-migration-test.db",
                )
                .allowMainThreadQueries()
                .build()
        storage = HistoryStorage(database)
    }

    private fun legacy(index: Int, history: List<HistoryEntry> = entries) {
        prefs
            .edit()
            .putString("history_stack", Json.encodeToString(history))
            .putInt("history_index", index)
            .putString("unrelated", "keep")
            .commit()
    }

    @Test
    fun missingHistoryHasNoSelectedEntry() {
        val state = storage.initialise(prefs)
        assertEquals(0, state.count)
        assertEquals(-1, state.index)
        assertEquals("", state.currentUrl)
    }

    @Test
    fun importPreservesOrderIdentityTimestampAndSelectedPositionAcrossReopen() {
        legacy(1)
        val state = storage.initialise(prefs)
        assertEquals(1, state.index)
        assertEquals(entries[1], state.current?.entry())
        assertEquals(entries, storage.page(0, 10).map { it.entry() })
        assertFalse(prefs.contains("history_stack"))
        assertFalse(prefs.contains("history_index"))
        assertEquals("keep", prefs.getString("unrelated", null))
        database.close()
        openDatabase()
        assertEquals(state, storage.initialise(prefs))
    }

    @Test
    fun staleLegacyKeysAfterCommittedImportCannotOverwriteDatabase() {
        legacy(1)
        storage.initialise(prefs)
        // Simulate interruption between the committed transaction and preference
        // cleanup.
        legacy(0, entries.reversed())
        database.close()
        openDatabase()
        assertEquals(1, storage.initialise(prefs).index)
        assertEquals(entries, storage.page(0, 10).map { it.entry() })
        assertFalse(prefs.contains("history_stack"))
    }

    @Test
    fun unselectedCursorRemainsUnselected() {
        legacy(-1)
        val state = storage.initialise(prefs)
        assertEquals(-1, state.index)
        assertEquals("", state.currentUrl)
        assertEquals(entries.first(), state.firstWhenUnselected?.entry())
    }

    @Test
    fun invalidPositiveCursorIsClampedToLastEntry() {
        legacy(Int.MAX_VALUE)
        val state = storage.initialise(prefs)
        assertEquals(1, state.index)
        assertEquals(entries.last(), state.current?.entry())
    }

    @Test
    fun invalidCursorTypeDoesNotPreventImport() {
        legacy(1)
        prefs.edit().putString("history_index", "invalid").commit()
        val state = storage.initialise(prefs)
        assertEquals(-1, state.index)
        assertEquals(2, state.count)
    }

    @Test
    fun invalidJsonRollsBackAndPreservesLegacyDataForRetry() {
        val valid =
            List(300) { index ->
                HistoryEntry(
                    "id-$index",
                    "https://example.com/$index",
                    index.toLong(),
                )
            }
        val malformed = Json.encodeToString(valid).dropLast(1) + ",invalid]"
        prefs
            .edit()
            .putString("history_stack", malformed)
            .putInt("history_index", 299)
            .commit()
        assertThrows(Exception::class.java) { storage.initialise(prefs) }
        assertEquals(malformed, prefs.getString("history_stack", null))
        assertTrue(storage.page(0, 10).isEmpty())
        legacy(299, valid)
        assertEquals(300, storage.initialise(prefs).count)
        assertEquals(valid[299], storage.page(299, 1).single().entry())
    }

    @Test
    fun streamedImportPreservesUnicodeAcrossBufferBoundaries() {
        val unicode =
            HistoryEntry(
                "unicode",
                "https://example.com/" + "\uD83D\uDE00".repeat(10_000),
                10,
            )
        legacy(0, listOf(unicode))
        assertEquals(unicode, storage.initialise(prefs).current?.entry())
    }

    @Test
    fun largeHistoryIsReadInBoundedPages() {
        val many =
            List(10_000) { index ->
                HistoryEntry(
                    "id-$index",
                    "https://example.com/$index",
                    index.toLong(),
                )
            }
        legacy(9_950, many)
        val state = storage.initialise(prefs)
        assertEquals(10_000, state.count)
        assertEquals(many[9_950], state.current?.entry())
        assertEquals(
            many.subList(9_900, 9_950),
            storage.page(9_900, 50).map { it.entry() },
        )
        assertEquals(many[9_949], storage.find(state, 9_949)?.entry())
        assertEquals(many[9_951], storage.find(state, 9_951)?.entry())
    }
}
