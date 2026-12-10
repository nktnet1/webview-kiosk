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
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryPlan
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryStorage
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasStorage
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionStorage

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
class MqttDiscoveryStorageTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var database: WebviewKioskDatabase
    private lateinit var storage: MqttDiscoveryStorage
    private val broker =
        """["2001:db8::1","1883","false","true","/ws:1","instance"]"""
    private val otherBroker = """["other","1883","false","false","","instance"]"""
    private val topic = "prefix:one/device/instance/config"
    private val emptyTopic = "empty/device/instance/config"
    private val unknownTopic = "unknown/device/instance/config"
    private val invalidTopic = "invalid/device/instance/config"
    private val components = mapOf("camera" to "switch", "url" to "text")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs =
            context.getSharedPreferences(
                MqttDiscoveryStorage.LEGACY_PREFS,
                Context.MODE_PRIVATE,
            )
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
        storage = MqttDiscoveryStorage(database)
    }

    private fun writeLegacy() {
        prefs
            .edit()
            .putStringSet(
                broker,
                setOf(topic, emptyTopic, unknownTopic, invalidTopic),
            )
            .putStringSet(otherBroker, setOf(topic))
            .putString("components:$broker:$topic", Json.encodeToString(components))
            .putString("components:$broker:$emptyTopic", "{}")
            .putString("components:$broker:$invalidTopic", "not json")
            .putString("components:$broker:orphan", Json.encodeToString(components))
            .putString("components:$otherBroker:$topic", """{"old":"sensor"}""")
            .commit()
    }

    @Test
    fun migrationPreservesBrokerAndTopicIdentityIncludingUnknownAndEmptyCatalogues() {
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        assertEquals(
            setOf(topic, emptyTopic, unknownTopic, invalidTopic),
            storage.topics(broker).toSet(),
        )
        assertEquals(components, storage.catalog(broker, topic))
        assertEquals(emptyMap<String, String>(), storage.catalog(broker, emptyTopic))
        assertNull(storage.catalog(broker, unknownTopic))
        assertNull(storage.catalog(broker, invalidTopic))
        assertNull(storage.catalog(broker, "orphan"))
        assertEquals(mapOf("old" to "sensor"), storage.catalog(otherBroker, topic))
        assertTrue(prefs.all.isEmpty())
        assertTrue(
            database.legacyImportDao().imported(MqttDiscoveryStorage.LEGACY_PREFS),
        )
        database.close()
        openDatabase()
        storage.initialise(prefs)
        assertEquals(components, storage.catalog(broker, topic))
        assertEquals(emptyMap<String, String>(), storage.catalog(broker, emptyTopic))
    }

    @Test
    fun interruptedPreferenceCleanupCannotRestoreRemovedRegistrationsOrStaleCatalogues() {
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        storage.remove(broker, topic)
        storage.prepare(otherBroker, topic, components)
        assertTrue(storage.acknowledge(otherBroker, topic, components))
        writeLegacy()
        database.close()
        openDatabase()
        storage.initialise(prefs)
        assertFalse(topic in storage.topics(broker))
        assertNull(storage.catalog(broker, topic))
        assertEquals(components, storage.catalog(otherBroker, topic))
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun malformedBrokerDoesNotPreventOtherRegistriesFromImporting() {
        writeLegacy()
        val broken = """["broken","1883","false","false","","instance"]"""
        val brokenCatalog = "components:$broken:$topic"
        prefs
            .edit()
            .putString(broken, "not a set")
            .putString(brokenCatalog, "{}")
            .commit()
        openDatabase()
        storage.initialise(prefs)
        assertEquals(components, storage.catalog(broker, topic))
        assertEquals(mapOf("old" to "sensor"), storage.catalog(otherBroker, topic))
        assertTrue(storage.topics(broken).isEmpty())
        assertEquals(mapOf(broken to "not a set", brokenCatalog to "{}"), prefs.all)
    }

    @Test
    fun changedCatalogueIsUnknownUntilAcknowledgementButIdenticalCatalogueIsRetained() {
        openDatabase()
        storage.initialise(prefs)
        assertEquals(
            MqttDiscoveryPlan(false, null),
            storage.prepare(broker, topic, components),
        )
        assertEquals(listOf(topic), storage.topics(broker))
        assertNull(storage.catalog(broker, topic))
        assertTrue(storage.acknowledge(broker, topic, components))
        assertEquals(
            MqttDiscoveryPlan(true, components),
            storage.prepare(broker, topic, components),
        )
        assertEquals(components, storage.catalog(broker, topic))
        val changed = mapOf("camera" to "button", "new" to "sensor")
        assertEquals(
            MqttDiscoveryPlan(true, components),
            storage.prepare(broker, topic, changed),
        )
        assertNull(storage.catalog(broker, topic))
        assertTrue(database.mqttDiscoveryDao().components(broker, topic).isEmpty())
        database.close()
        openDatabase()
        assertEquals(
            MqttDiscoveryPlan(true, null),
            storage.prepare(broker, topic, changed),
        )
        assertTrue(storage.acknowledge(broker, topic, changed))
        assertEquals(changed, storage.catalog(broker, topic))
    }

    @Test
    fun removalCascadesOnlyForTheExactBrokerAndTopicAndCannotBeResurrectedByAck() {
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        storage.remove(broker, topic)
        assertFalse(storage.acknowledge(broker, topic, components))
        assertNull(storage.catalog(broker, topic))
        assertTrue(database.mqttDiscoveryDao().components(broker, topic).isEmpty())
        assertEquals(mapOf("old" to "sensor"), storage.catalog(otherBroker, topic))
        assertEquals(emptyMap<String, String>(), storage.catalog(broker, emptyTopic))
    }

    @Test
    fun catalogueWriteFailureCannotLeaveAPartiallyReplacedCatalogue() {
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_component BEFORE INSERT ON mqtt_discovery_components WHEN NEW.componentId = 'reject' BEGIN SELECT RAISE(ABORT, 'test write failure'); END",
        )
        assertThrows(Exception::class.java) {
            storage.acknowledge(
                broker,
                topic,
                mapOf("accepted" to "text", "reject" to "sensor"),
            )
        }
        assertEquals(components, storage.catalog(broker, topic))
    }

    @Test
    fun realVersionThreeSchemaPreservesEveryExistingDomain() {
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
                "CREATE TABLE `mutual_tls_aliases` (`siteKey` TEXT NOT NULL, `alias` TEXT NOT NULL, PRIMARY KEY(`siteKey`))",
            )
            old.execSQL(
                "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            )
            old.execSQL(
                "INSERT INTO room_master_table VALUES(42, 'de325b4f2f46cfc93e39d544d5a6cc0e')",
            )
            old.execSQL(
                "INSERT INTO history_entries VALUES(8, 'saved', 'https://example.com', 102)",
            )
            old.execSQL("INSERT INTO history_state VALUES(0, 8, 0, 1)")
            old.execSQL(
                "INSERT INTO site_permissions VALUES('https://example.com', 'camera')",
            )
            old.execSQL(
                "INSERT INTO mutual_tls_aliases VALUES('example.com:443', 'work')",
            )
            old.execSQL("INSERT INTO legacy_imports VALUES('site_permissions')")
            old.execSQL("INSERT INTO legacy_imports VALUES('mutual_tls_aliases')")
            old.version = 3
        }
        writeLegacy()
        openDatabase()
        storage.initialise(prefs)
        val history = HistoryStorage(database).readSnapshot()
        assertEquals(0, history.index)
        assertEquals(1, history.count)
        assertEquals(
            HistoryEntry("saved", "https://example.com", 102),
            history.current?.entry(),
        )
        assertEquals(
            setOf("camera"),
            SitePermissionStorage(database).resources("https://example.com"),
        )
        assertEquals(
            "work",
            MutualTlsAliasStorage(database).alias("example.com:443"),
        )
        assertTrue(database.legacyImportDao().imported("site_permissions"))
        assertTrue(database.legacyImportDao().imported("mutual_tls_aliases"))
        assertEquals(components, storage.catalog(broker, topic))
        storage.remove(broker, topic)
        assertEquals(history, HistoryStorage(database).readSnapshot())
    }

    private companion object {
        const val DB_NAME = "mqtt-discovery-migration.db"
    }
}
