package uk.nktnet.webviewkiosk.config

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.history.HistoryRepository
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryRepository
import uk.nktnet.webviewkiosk.states.LockStateSingleton

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
class HistoryTestApplicationTest {
    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun terminationCannotLeaveTheNextBrowserLocked() {
        val app = RuntimeEnvironment.getApplication() as HistoryTestApplication
        val manager =
            app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(manager).setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_LOCKED)
        LockStateSingleton.startMonitoring(app)
        LockStateSingleton.refreshFromActivityManager(manager)
        assertTrue(LockStateSingleton.isLocked.value)

        app.onTerminate()

        assertFalse(LockStateSingleton.isLocked.value)
    }

    @Test
    fun terminationDrainsQueuedAliasWritesBeforeClosingRoom() {
        val app = RuntimeEnvironment.getApplication() as HistoryTestApplication
        val aliases = SystemSettings(app).mutualTlsAliases
        val write =
            aliases.remember("example.invalid:443", "saved", aliases.revision)

        app.onTerminate()

        assertTrue(write.isCompleted)
        assertTrue(runBlocking { write.await() })
    }

    @Test
    fun terminationClosesTheOpenedHistoryDatabase() {
        val app = RuntimeEnvironment.getApplication() as HistoryTestApplication
        runBlocking { SystemSettings(app).clearHistory().await() }
        assertTrue(app.historyDatabase.isInitialized())
        val database = app.historyDatabase.value
        assertTrue(database.isOpen)

        app.onTerminate()

        assertFalse(database.isOpen)
        assertNull(HistoryRepository.testFactory)
    }

    @Test
    fun terminationClosesAndReleasesTheSharedDatabase() {
        val app = RuntimeEnvironment.getApplication() as HistoryTestApplication
        val repository = MqttDiscoveryRepository.get(app)
        runBlocking { repository.topics("broker") { true } }
        val database = WebviewKioskDatabase.get(app)
        assertTrue(database.isOpen)

        app.onTerminate()

        assertFalse(database.isOpen)
        assertNull(runBlocking { repository.topics("broker") { true } })
        try {
            assertNotSame(database, WebviewKioskDatabase.get(app))
        } finally {
            WebviewKioskDatabase.closeForTest(app)
        }
    }

    @Test
    fun terminationDoesNotCreateAnUnusedHistoryDatabase() {
        val app = RuntimeEnvironment.getApplication() as HistoryTestApplication
        assertFalse(app.historyDatabase.isInitialized())

        app.onTerminate()

        assertFalse(app.historyDatabase.isInitialized())
        assertNull(HistoryRepository.testFactory)
    }
}
