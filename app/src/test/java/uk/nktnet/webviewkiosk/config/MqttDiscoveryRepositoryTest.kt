package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.os.Build
import androidx.room.Room
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryRepository
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryStorage

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class MqttDiscoveryRepositoryTest {
    private lateinit var context: Context
    private lateinit var database: WebviewKioskDatabase
    private lateinit var repository: MqttDiscoveryRepository
    private val old = mapOf("old" to "sensor")
    private val current = mapOf("new" to "switch")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences(
                MqttDiscoveryStorage.LEGACY_PREFS,
                Context.MODE_PRIVATE,
            )
            .edit()
            .clear()
            .commit()
        database =
            Room.inMemoryDatabaseBuilder(context, WebviewKioskDatabase::class.java)
                .build()
        repository = MqttDiscoveryRepository(context) { database }
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun retiredSessionCannotAcknowledgeOrRemoveReplacementSessionsCatalogue() =
        runBlocking {
            val active = AtomicBoolean(true)
            repository.prepare("broker", "topic", old, active::get)
            active.set(false)
            repository.prepare("broker", "topic", current) { true }
            assertTrue(repository.acknowledge("broker", "topic", current) { true })
            assertFalse(repository.acknowledge("broker", "topic", old, active::get))
            repository.remove("broker", "topic", active::get)
            assertEquals(listOf("topic"), repository.topics("broker") { true })
            assertEquals(
                current,
                repository
                    .prepare("broker", "topic", current) { true }
                    ?.previousComponents,
            )
        }

    @Test
    fun retirementDuringInitialisationPreventsPendingWrite() = runBlocking {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val active = AtomicBoolean(true)
        val delayed =
            MqttDiscoveryRepository(context) {
                opening.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                database
            }
        val request =
            async(Dispatchers.Default) {
                delayed.prepare("broker", "topic", old, active::get)
            }
        try {
            assertTrue(opening.await(5, TimeUnit.SECONDS))
            active.set(false)
        } finally {
            release.countDown()
        }
        assertNull(request.await())
        assertEquals(emptyList<String>(), delayed.topics("broker") { true })
    }

    @Test
    fun testRetirementWaitsForStorageWorkAndRejectsLateOperations() = runBlocking {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delayed =
            MqttDiscoveryRepository(context) {
                opening.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                database
            }
        val request =
            async(Dispatchers.Default) {
                delayed.prepare("broker", "topic", old) { true }
            }
        val retirement =
            try {
                assertTrue(opening.await(5, TimeUnit.SECONDS))
                async(start = CoroutineStart.UNDISPATCHED) {
                        delayed.retireForTest()
                        database.close()
                    }
                    .also { assertFalse(it.isCompleted) }
            } finally {
                release.countDown()
            }
        assertNotNull(request.await())
        retirement.await()
        assertFalse(database.isOpen)
        assertNull(delayed.topics("broker") { true })
        assertFalse(delayed.acknowledge("broker", "topic", current) { true })
        assertFalse(database.isOpen)
    }

    @Test
    fun failedWriteCanBeRetriedAndDoesNotRegisterUntrackedDiscovery() = runBlocking {
        assertEquals(emptyList<String>(), repository.topics("broker") { true })
        withContext(Dispatchers.IO) {
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_registration BEFORE INSERT ON mqtt_discovery_registrations BEGIN SELECT RAISE(ABORT, 'test write failure'); END",
            )
        }
        val failed = runCatching {
            repository.prepare("broker", "topic", current) { true }
        }
        assertTrue(failed.isFailure)
        assertEquals(emptyList<String>(), repository.topics("broker") { true })
        withContext(Dispatchers.IO) {
            database.openHelper.writableDatabase.execSQL(
                "DROP TRIGGER reject_registration",
            )
        }
        repository.prepare("broker", "topic", current) { true }
        assertTrue(repository.acknowledge("broker", "topic", current) { true })
    }
}
