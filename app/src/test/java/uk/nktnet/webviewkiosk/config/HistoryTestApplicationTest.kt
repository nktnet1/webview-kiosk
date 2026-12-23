package uk.nktnet.webviewkiosk.config

import android.os.Build
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.data.history.HistoryRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
class HistoryTestApplicationTest {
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
    fun terminationDoesNotCreateAnUnusedHistoryDatabase() {
        val app = RuntimeEnvironment.getApplication() as HistoryTestApplication
        assertFalse(app.historyDatabase.isInitialized())

        app.onTerminate()

        assertFalse(app.historyDatabase.isInitialized())
        assertNull(HistoryRepository.testFactory)
    }
}
