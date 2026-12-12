package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.room.Room
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.history.HistoryStorage
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionStorage

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
class SitePermissionStorageTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var database: WebviewKioskDatabase
    private lateinit var storage: SitePermissionStorage
    private val grants =
        mapOf(
            "https://example.com" to setOf("camera", "microphone"),
            "https://example.com:8443" to setOf("location"),
            "https://other.example" to setOf("unrecognised-resource"),
        )

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("system_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        context.deleteDatabase(DB_NAME)
    }

    @After
    fun tearDown() {
        if (::database.isInitialized) {
            database.close()
        }
        context.deleteDatabase(DB_NAME)
    }

    private fun openDatabase() {
        database =
            Room.databaseBuilder(context, WebviewKioskDatabase::class.java, DB_NAME)
                .addMigrations(
                    WebviewKioskDatabase.MIGRATION_1_2,
                    WebviewKioskDatabase.MIGRATION_2_3,
                    WebviewKioskDatabase.MIGRATION_3_4,
                )
                .allowMainThreadQueries()
                .build()
        storage = SitePermissionStorage(database)
    }

    private fun writeLegacy(value: Map<String, Set<String>> = grants) {
        prefs
            .edit()
            .putString("site_permissions", Json.encodeToString(value))
            .putString("mutual_tls_aliases", "unchanged")
            .putString("unrelated", "keep")
            .commit()
    }

    @Test
    fun freshDatabaseStartsEmpty() {
        openDatabase()
        storage.initialise(prefs)
        assertTrue(storage.all().isEmpty())
        assertTrue(database.legacyImportDao().imported("site_permissions"))
    }

    @Test
    fun migrationPreservesOriginsResourcesAndUnrelatedPreferencesAcrossReopen() {
        writeLegacy(grants + ("empty" to emptySet()))
        openDatabase()
        storage.initialise(prefs)
        assertEquals(grants, storage.all())
        assertEquals(
            setOf("camera", "microphone"),
            storage.resources("https://example.com"),
        )
        assertEquals(
            setOf("location"),
            storage.resources("https://example.com:8443"),
        )
        assertTrue(storage.resources("http://example.com").isEmpty())
        assertFalse(prefs.contains("site_permissions"))
        assertEquals("unchanged", prefs.getString("mutual_tls_aliases", null))
        assertEquals("keep", prefs.getString("unrelated", null))
        database.close()
        openDatabase()
        storage.initialise(prefs)
        assertEquals(grants, storage.all())
    }

    @Test
    fun committedImportCannotResurrectRevokedGrantsFromStalePreferences() {
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        storage.revokeAll("https://example.com")
        // Simulate death after a committed import but before preference cleanup.
        writeLegacy()
        database.close()
        openDatabase()
        storage.initialise(prefs)
        assertEquals(grants - "https://example.com", storage.all())
        assertFalse(prefs.contains("site_permissions"))
    }

    @Test
    fun malformedLegacyDataIsRetainedAndNewGrantsStillWork() {
        val malformed = "{\"https://example.com\":[\"camera\"],\"broken\":null}"
        prefs.edit().putString("site_permissions", malformed).commit()
        openDatabase()
        storage.initialise(prefs)
        assertTrue(storage.all().isEmpty())
        assertEquals(malformed, prefs.getString("site_permissions", null))
        storage.grant("https://example.com", setOf("microphone"))
        database.close()
        openDatabase()
        storage.initialise(prefs)
        assertEquals(
            mapOf("https://example.com" to setOf("microphone")),
            storage.all(),
        )
        assertEquals(malformed, prefs.getString("site_permissions", null))
    }

    @Test
    fun duplicateGrantsAndTargetedRevocationsPreserveOtherResourcesAndOrigins() {
        openDatabase()
        storage.initialise(prefs)
        val origin = "https://example.com"
        storage.grant(origin, setOf("camera", "microphone"))
        storage.grant(origin, setOf("microphone", "location"))
        storage.grant("https://other.example", setOf("camera"))
        storage.revoke(origin, setOf("camera", "missing"))
        assertEquals(setOf("microphone", "location"), storage.resources(origin))
        storage.revokeAll(origin)
        assertEquals(
            mapOf("https://other.example" to setOf("camera")),
            storage.all(),
        )
    }

    @Test
    fun realVersionOneSchemaUpgradesWithoutChangingHistoryOrCursor() {
        // Schema and Room identity hash generated by the history-only release.
        context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null).use { old
            ->
            old.execSQL(
                "CREATE TABLE `history_entries` (`position` INTEGER NOT NULL, `id` TEXT NOT NULL, `url` TEXT NOT NULL, `visitedAt` INTEGER NOT NULL, PRIMARY KEY(`position`))",
            )
            old.execSQL(
                "CREATE TABLE `history_state` (`singleton` INTEGER NOT NULL, `currentPosition` INTEGER, `currentIndex` INTEGER NOT NULL, `count` INTEGER NOT NULL, PRIMARY KEY(`singleton`))",
            )
            old.execSQL(
                "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            )
            old.execSQL(
                "INSERT INTO room_master_table VALUES(42, '7f6087b68ed44548b2c4399e60695d45')",
            )
            old.execSQL(
                "INSERT INTO history_entries VALUES(3, 'first', 'https://example.com/first', 101)",
            )
            old.execSQL(
                "INSERT INTO history_entries VALUES(8, 'second', 'https://example.com/second', 102)",
            )
            old.execSQL("INSERT INTO history_state VALUES(0, 8, 1, 2)")
            old.version = 1
        }
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        val history = HistoryStorage(database)
        val snapshot = history.initialise(prefs)
        assertEquals(1, snapshot.index)
        assertEquals(2, snapshot.count)
        assertEquals(
            HistoryEntry("second", "https://example.com/second", 102),
            snapshot.current?.entry(),
        )
        assertEquals(listOf("first", "second"), history.page(0, 10).map { it.id })
        assertEquals(grants, storage.all())
        storage.revokeAll("https://example.com")
        assertEquals(snapshot, history.readSnapshot())
    }

    private companion object {
        const val DB_NAME = "site-permission-migration-test.db"
    }
}
