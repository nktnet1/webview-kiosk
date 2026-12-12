package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.room.Room
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.history.HistoryStorage
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasStorage
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionStorage

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
class MutualTlsAliasStorageTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var database: WebviewKioskDatabase
    private lateinit var storage: MutualTlsAliasStorage
    private val aliases =
        mapOf(
            "example.com:443" to "work",
            "example.com:8443" to "other",
            "[2001:db8::1]:443" to "device",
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
        storage = MutualTlsAliasStorage(database)
    }

    private fun writeLegacy() {
        prefs
            .edit()
            .putString("mutual_tls_aliases", Json.encodeToString(aliases))
            .putString("site_permissions", "unchanged")
            .putString("other", "keep")
            .commit()
    }

    @Test
    fun importPreservesExactHostPortAndIpv6KeysAcrossReopen() {
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        aliases.forEach { [site, alias] -> assertEquals(alias, storage.alias(site)) }
        assertNull(storage.alias("example.com:9443"))
        assertFalse(prefs.contains("mutual_tls_aliases"))
        assertEquals("unchanged", prefs.getString("site_permissions", null))
        assertEquals("keep", prefs.getString("other", null))
        database.close()
        openDatabase()
        storage.initialise(prefs)
        aliases.forEach { [site, alias] -> assertEquals(alias, storage.alias(site)) }
    }

    @Test
    fun freshDatabaseRecordsImportEvenWhenLegacyKeyDoesNotExist() {
        openDatabase()
        storage.initialise(prefs)
        assertTrue(database.legacyImportDao().imported("mutual_tls_aliases"))
        assertNull(storage.alias("example.com:443"))
        writeLegacy()
        storage.initialise(prefs)
        assertNull(storage.alias("example.com:443"))
        assertFalse(prefs.contains("mutual_tls_aliases"))
    }

    @Test
    fun stalePreferencesCannotRestoreClearedOrReplacedAliases() {
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        storage.clear()
        storage.remember("example.com:443", "replacement")
        writeLegacy()
        database.close()
        openDatabase()
        storage.initialise(prefs)
        assertEquals("replacement", storage.alias("example.com:443"))
        assertNull(storage.alias("example.com:8443"))
        assertNull(storage.alias("[2001:db8::1]:443"))
        assertFalse(prefs.contains("mutual_tls_aliases"))
    }

    @Test
    fun malformedLegacyDataIsRetainedAndNewAliasesStillWork() {
        val raw = "{\"example.com:443\":\"work\",\"broken\":null}"
        prefs.edit().putString("mutual_tls_aliases", raw).commit()
        openDatabase()
        storage.initialise(prefs)
        assertTrue(database.mutualTlsAliasDao().siteKeys().isEmpty())
        assertEquals(raw, prefs.getString("mutual_tls_aliases", null))
        storage.remember("example.com:443", "replacement")
        database.close()
        openDatabase()
        storage.initialise(prefs)
        assertEquals("replacement", storage.alias("example.com:443"))
        assertEquals(raw, prefs.getString("mutual_tls_aliases", null))
        storage.clear()
        assertTrue(storage.clearLegacy(prefs))
        assertNull(storage.alias("example.com:443"))
        assertFalse(prefs.contains("mutual_tls_aliases"))
    }

    @Test
    fun targetedReplacementDeletionAndRetentionPreserveOtherSites() {
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        storage.remember("example.com:443", "new")
        storage.forget("example.com:443", "work")
        assertEquals("new", storage.alias("example.com:443"))
        storage.forget("example.com:443", "new")
        assertNull(storage.alias("example.com:443"))
        // Large configured rule sets must not exceed the SQL bind-variable limit.
        storage.retain(
            (0..1200).map { "site$it.example:443" }.toSet() + "[2001:db8::1]:443",
        )
        assertNull(storage.alias("example.com:8443"))
        assertEquals("device", storage.alias("[2001:db8::1]:443"))
        storage.retain(emptySet())
        assertTrue(database.mutualTlsAliasDao().siteKeys().isEmpty())
    }

    @Test
    fun realVersionTwoSchemaPreservesHistoryPermissionsAndImportMarkers() {
        // Exact schema and Room identity hash from the site-permission release.
        context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null).use { old
            ->
            old.execSQL(
                "CREATE TABLE `history_entries` (`position` INTEGER NOT NULL, `id` TEXT NOT NULL, `url` TEXT NOT NULL, `visitedAt` INTEGER NOT NULL, PRIMARY KEY(`position`))",
            )
            old.execSQL(
                "CREATE TABLE `history_state` (`singleton` INTEGER NOT NULL, `currentPosition` INTEGER, `currentIndex` INTEGER NOT NULL, `count` INTEGER NOT NULL, PRIMARY KEY(`singleton`))",
            )
            old.execSQL(
                "CREATE TABLE `site_permissions` (`origin` TEXT NOT NULL, `resource` TEXT NOT NULL, PRIMARY KEY(`origin`, `resource`))",
            )
            old.execSQL(
                "CREATE TABLE `legacy_imports` (`name` TEXT NOT NULL, PRIMARY KEY(`name`))",
            )
            old.execSQL(
                "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            )
            old.execSQL(
                "INSERT INTO room_master_table VALUES(42, 'b90ca8b4839d11b8b2bc020a277c662f')",
            )
            old.execSQL(
                "INSERT INTO history_entries VALUES(8, 'saved', 'https://example.com', 102)",
            )
            old.execSQL("INSERT INTO history_state VALUES(0, 8, 0, 1)")
            old.execSQL(
                "INSERT INTO site_permissions VALUES('https://example.com', 'camera')",
            )
            old.execSQL("INSERT INTO legacy_imports VALUES('site_permissions')")
            old.version = 2
        }
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        assertEquals("work", storage.alias("example.com:443"))
        val history = HistoryStorage(database).initialise(prefs)
        assertEquals(0, history.index)
        assertEquals(1, history.count)
        assertEquals(
            HistoryEntry("saved", "https://example.com", 102),
            history.current?.entry(),
        )
        val permissions = SitePermissionStorage(database)
        permissions.initialise(prefs)
        assertEquals(setOf("camera"), permissions.resources("https://example.com"))
        assertTrue(database.legacyImportDao().imported("site_permissions"))
        assertTrue(database.legacyImportDao().imported("mutual_tls_aliases"))
        storage.clear()
        assertEquals(setOf("camera"), permissions.resources("https://example.com"))
        assertEquals(history, HistoryStorage(database).readSnapshot())
    }

    private companion object {
        const val DB_NAME = "mutual-tls-alias-migration.db"
    }
}
