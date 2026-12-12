package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.os.Build
import androidx.room.Room
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import uk.nktnet.webviewkiosk.data.history.HistoryRepository
import uk.nktnet.webviewkiosk.data.history.HistoryStorage

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class HistoryRepositoryTest {
    private class QueuedExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun drain() {
            while (tasks.isNotEmpty()) {
                tasks.removeFirst().run()
            }
        }
    }

    private lateinit var database: WebviewKioskDatabase
    private lateinit var history: HistoryRepository
    private val worker = QueuedExecutor()
    private val main = QueuedExecutor()
    private val loads = mutableListOf<String>()
    private val urls =
        listOf(
            "https://example.com/first",
            "https://example.com/second",
            "https://example.com/third",
        )

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences("system_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        database =
            Room.inMemoryDatabaseBuilder(context, WebviewKioskDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        history =
            HistoryRepository(
                context,
                { database },
                worker,
                main,
                { throw AssertionError("Unexpected storage failure", it) },
            )
        assertFalse(history.ready.value)
        worker.drain()
        assertTrue(history.ready.value)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun seed() {
        urls.forEach {
            history.appendOrReplace(it, replace = false, matchesCurrent = false)
        }
    }

    private fun back(active: () -> Boolean = { true }) =
        history.navigate(index = { it.index - 1 }, isActive = active) { url ->
            assertEquals(url, history.state.value.currentUrl)
            loads.add(url)
        }

    private fun drain() {
        // Traversal queries post a result to the UI, which queues the cursor write.
        repeat(5) {
            worker.drain()
            main.drain()
        }
    }

    @Test
    fun enqueuedClearUpdatesStateImmediatelyAndPrecedesTheNextAppend() {
        seed()
        drain()
        history.enqueueClearAll()
        assertEquals(0, history.state.value.count)
        assertEquals(-1, history.state.value.index)
        assertEquals(3, database.historyDao().metadata()?.count)
        history.appendOrReplace(
            urls.first(),
            replace = false,
            matchesCurrent = false,
        )
        drain()
        assertEquals(1, database.historyDao().metadata()?.count)
        assertEquals(urls.first(), history.state.value.currentUrl)
    }

    @Test
    fun appendFromClearObserverIsPersistedAfterTheClear() = runBlocking {
        seed()
        drain()
        val home = "https://example.com/home"
        val observer =
            launch(Dispatchers.Unconfined) {
                history.state.first { it.count == 0 }
                history.appendOrReplace(
                    home,
                    replace = false,
                    matchesCurrent = false,
                )
            }

        history.enqueueClearAll()
        assertTrue(observer.isCompleted)
        assertEquals(home, history.state.value.currentUrl)
        drain()

        val storage = HistoryStorage(database)
        assertEquals(home, storage.readSnapshot().currentUrl)
        assertEquals(listOf(home), storage.page(0, 10).map { it.urlPrefix })
    }

    @Test
    fun appendFromInvalidatedSelectionCompletionUsesTheClearedHistory() {
        seed()
        drain()
        val first = back()
        val queued = back()
        val home = "https://example.com/home"
        queued.invokeOnCompletion {
            assertEquals(0, history.state.value.count)
            history.appendOrReplace(home, replace = false, matchesCurrent = false)
        }

        history.enqueueClearAll()
        drain()

        assertTrue(first.isCompleted)
        assertTrue(queued.isCompleted)
        assertTrue(loads.isEmpty())
        val storage = HistoryStorage(database)
        assertEquals(home, history.state.value.currentUrl)
        assertEquals(home, storage.readSnapshot().currentUrl)
        assertEquals(1, storage.readSnapshot().count)
        assertEquals(listOf(home), storage.page(0, 10).map { it.urlPrefix })
    }

    @Test
    fun clearFromInvalidatedSelectionCompletionCannotBeOverwrittenByOlderAppend() {
        seed()
        drain()
        val first = back()
        val queued = back()
        queued.invokeOnCompletion { history.enqueueClearAll() }

        history.appendOrReplace(
            "https://example.com/new",
            replace = false,
            matchesCurrent = false,
        )
        drain()

        assertTrue(first.isCompleted)
        assertTrue(queued.isCompleted)
        assertTrue(loads.isEmpty())
        val storage = HistoryStorage(database)
        assertEquals(0, history.state.value.count)
        assertEquals(0, storage.readSnapshot().count)
        assertEquals(-1, storage.readSnapshot().index)
        assertTrue(storage.page(0, 10).isEmpty())
    }

    @Test
    fun clearFromSelectionObserverPreventsTheSelectedPageFromLoading() =
        runBlocking {
            seed()
            drain()
            val observer =
                launch(Dispatchers.Unconfined) {
                    history.state.first { it.currentUrl == urls[1] }
                    history.enqueueClearAll()
                }

            val selection =
                history.navigate(index = { it.index - 1 }, isActive = { true }) {
                    loads.add(it)
                }
            drain()

            assertTrue(observer.isCompleted)
            assertTrue(selection.isCompleted)
            assertTrue(loads.isEmpty())
            assertEquals(0, history.state.value.count)
            assertEquals(0, HistoryStorage(database).readSnapshot().count)
        }

    @Test
    fun pendingWritesAreVisibleToLaterTraversalAndRapidTraversalsRemainOrdered() {
        seed()
        assertEquals(urls.last(), history.state.value.currentUrl)
        assertEquals(null, database.historyDao().metadata()?.currentPosition)
        val first = back()
        val second = back()
        assertTrue(loads.isEmpty())
        worker.drain()
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        drain()
        runBlocking {
            first.await()
            second.await()
        }
        assertEquals(listOf(urls[1], urls[0]), loads)
        assertEquals(0, history.state.value.index)
        assertEquals(0, database.historyDao().metadata()?.currentIndex)
        assertEquals(3, database.historyDao().metadata()?.count)
    }

    @Test
    fun queuedUiAndAwaitedTraversalsUseTheSameOrder() {
        seed()
        history.enqueueNavigate(index = { it.index - 1 }, isActive = { true }) {
            loads.add(it)
        }
        val selection = back()
        drain()
        runBlocking { selection.await() }

        assertEquals(listOf(urls[1], urls[0]), loads)
        assertEquals(0, HistoryStorage(database).readSnapshot().index)
    }

    @Test
    fun cancelledQueuedTraversalDoesNotLoadOrConsumeTheNextSelection() {
        seed()
        val first = back()
        val cancelled = back()
        cancelled.cancel()
        val last = back()
        drain()
        runBlocking {
            first.await()
            last.await()
        }

        assertTrue(cancelled.isCancelled)
        assertEquals(listOf(urls[1], urls[0]), loads)
        assertEquals(0, HistoryStorage(database).readSnapshot().index)
    }

    @Test
    fun cancellingFromSelectionObserverRestoresTheUnloadedCursor() = runBlocking {
        seed()
        drain()
        val selection = back()
        val observer =
            launch(Dispatchers.Unconfined) {
                history.state.first { it.currentUrl == urls[1] }
                selection.cancel()
            }

        drain()

        assertTrue(observer.isCompleted)
        assertTrue(selection.isCancelled)
        assertTrue(loads.isEmpty())
        assertEquals(urls.last(), history.state.value.currentUrl)
        assertEquals(2, HistoryStorage(database).readSnapshot().index)
    }

    @Test
    fun enqueuedTraversalIsInvalidatedByANewerLoad() {
        seed()
        history.enqueueNavigate(index = { it.index - 1 }, isActive = { true }) {
            loads.add(it)
        }
        worker.drain()
        history.onLoadStarted()
        drain()

        assertTrue(loads.isEmpty())
        assertEquals(urls.last(), HistoryStorage(database).readSnapshot().currentUrl)
    }

    @Test
    fun aNewExplicitLoadInvalidatesPendingTraversal() {
        seed()
        val selection = back()
        worker.drain()
        history.onLoadStarted()
        history.appendOrReplace(
            "https://example.com/new",
            replace = false,
            matchesCurrent = false,
        )
        drain()
        assertTrue(selection.isCompleted)
        assertTrue(loads.isEmpty())
        assertEquals("https://example.com/new", history.state.value.currentUrl)
        assertEquals(4, database.historyDao().metadata()?.count)
    }

    @Test
    fun redirectReplacingTheCurrentUrlDoesNotConsumeAPendingBackAction() {
        seed()
        val selection = back()
        worker.drain()
        val redirected = "https://example.com/redirected"
        history.appendOrReplace(redirected, replace = true, matchesCurrent = false)

        drain()

        assertTrue(selection.isCompleted)
        assertEquals(listOf(urls[1]), loads)
        assertEquals(urls[1], history.state.value.currentUrl)
        assertEquals(redirected, database.historyDao().page(2, 1).single().urlPrefix)
    }

    @Test
    fun inactiveWebViewCannotApplyAnAsynchronousSelection() {
        seed()
        var active = true
        val selection = back { active }
        worker.drain()
        active = false
        drain()
        assertTrue(selection.isCompleted)
        assertTrue(loads.isEmpty())
        assertEquals(urls.last(), history.state.value.currentUrl)
    }

    @Test
    fun clearWaitsForDurabilityAndDoesNotResurrectForwardHistory() {
        seed()
        val selection = back()
        drain()
        runBlocking { selection.await() }
        val clear = history.clearKeepingCurrent()
        assertFalse(clear.isCompleted)
        assertEquals(1, history.state.value.count)
        worker.drain()
        runBlocking { clear.await() }
        assertEquals(
            listOf(urls[1]),
            database.historyDao().page(0, 10).map { it.urlPrefix },
        )
        assertEquals(0, database.historyDao().metadata()?.currentIndex)
        assertEquals(1, database.historyDao().metadata()?.count)
    }

    @Test
    fun overlappingDeletesRemoveBothOriginalEntriesAfterTheirIndicesShift() {
        seed()
        val first = history.removeAt(0)
        val second = history.removeAt(1)
        drain()

        assertTrue(runBlocking { first.await() })
        assertTrue(runBlocking { second.await() })
        val storage = HistoryStorage(database)
        assertEquals(listOf(urls.last()), storage.page(0, 10).map { it.urlPrefix })
        assertEquals(0, storage.readSnapshot().index)
        assertEquals(1, storage.readSnapshot().count)
    }

    @Test
    fun staleDeletionCannotRemoveAReplacementAtTheSamePosition() {
        seed()
        val deletion = history.removeAt(0)
        worker.drain()
        history.enqueueClearAll()
        history.appendOrReplace(
            urls.first(),
            replace = false,
            matchesCurrent = false,
        )
        history.appendOrReplace(urls.last(), replace = false, matchesCurrent = false)
        drain()

        assertFalse(runBlocking { deletion.await() })
        assertEquals(
            listOf(urls.first(), urls.last()),
            HistoryStorage(database).page(0, 10).map { it.urlPrefix },
        )
    }

    @Test
    fun deletingBeforeCursorKeepsTheSelectedStableEntry() {
        seed()
        val selected = history.state.value.current
        val deletion = history.removeAt(0)
        drain()
        assertTrue(runBlocking { deletion.await() })
        assertEquals(selected, history.state.value.current)
        assertEquals(1, history.state.value.index)
        assertEquals(2, database.historyDao().metadata()?.count)
        assertEquals(
            urls.drop(1),
            database.historyDao().page(0, 10).map { it.urlPrefix },
        )
    }
}
