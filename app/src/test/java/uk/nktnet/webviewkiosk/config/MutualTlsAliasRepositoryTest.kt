package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.os.Build
import androidx.room.Room
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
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
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class MutualTlsAliasRepositoryTest {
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

    private lateinit var context: Context
    private lateinit var database: WebviewKioskDatabase
    private lateinit var repository: MutualTlsAliasRepository
    private val worker = QueuedExecutor()
    private var errors = 0
    private val site = "example.com:443"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences("system_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        database =
            Room.inMemoryDatabaseBuilder(context, WebviewKioskDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        repository =
            MutualTlsAliasRepository(context, { database }, worker) { errors++ }
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun enqueuedRetainInvalidatesSelectionsAndPrecedesLookups() = runBlocking {
        val initial = repository.remember(site, "first", repository.revision)
        worker.drain()
        assertTrue(initial.await())
        val revision = repository.revision
        repository.enqueueRetain(emptySet())
        assertFalse(repository.isCurrent(revision))
        assertEquals("first", database.mutualTlsAliasDao().alias(site))
        val stale = repository.remember(site, "stale", revision)
        val lookup = repository.lookup(site, repository.revision)
        worker.drain()
        assertFalse(stale.await())
        assertNull(lookup.await())
        assertEquals(0, errors)
    }

    @Test
    fun delayedPruningCannotRemoveAliasesAfterAnotherRuleChange() = runBlocking {
        val original = repository.revision
        val write = repository.remember(site, "first", original)
        worker.drain()
        assertTrue(write.await())
        val pending = repository.invalidateSelections()
        assertFalse(repository.isCurrent(original))
        val next = repository.invalidateSelections()
        repository.enqueueRetain(emptySet(), pending)
        worker.drain()
        assertEquals("first", database.mutualTlsAliasDao().alias(site))
        repository.enqueueRetain(emptySet(), next)
        worker.drain()
        assertNull(database.mutualTlsAliasDao().alias(site))
        assertTrue(repository.isCurrent(next))
    }

    @Test
    fun writesAreOrderedBeforeLookupsWithoutBlockingCaller() = runBlocking {
        val revision = repository.revision
        val write = repository.remember(site, "first", revision)
        val second = repository.remember(site, "second", revision)
        val lookup = repository.lookup(site, revision)
        assertFalse(write.isCompleted)
        assertFalse(lookup.isCompleted)
        worker.drain()
        assertTrue(write.await())
        assertTrue(second.await())
        assertEquals("second", lookup.await())
    }

    @Test
    fun clearingInvalidatesPendingSelectionsAndDoesNotResurrectAliases() =
        runBlocking {
            val revision = repository.revision
            val pending = repository.remember(site, "first", revision)
            val staleLookup = repository.lookup(site, revision)
            val clear = repository.clear()
            val lateWrite = repository.remember(site, "stale", revision)
            assertFalse(repository.isCurrent(revision))
            worker.drain()
            assertFalse(pending.await())
            assertNull(staleLookup.await())
            assertTrue(clear.await())
            assertFalse(lateWrite.await())
            assertNull(database.mutualTlsAliasDao().alias(site))
            val current = repository.remember(site, "new", repository.revision)
            worker.drain()
            assertTrue(current.await())
            assertEquals("new", database.mutualTlsAliasDao().alias(site))
        }

    @Test
    fun ruleChangesPruneOldSitesAndInvalidateOldSelections() = runBlocking {
        val revision = repository.revision
        val first = repository.remember(site, "first", revision)
        val other = repository.remember("other:443", "other", revision)
        worker.drain()
        assertTrue(first.await())
        assertTrue(other.await())
        val retained = repository.retain(setOf("other:443"))
        val stale = repository.remember(site, "stale", revision)
        worker.drain()
        assertTrue(retained.await())
        assertFalse(stale.await())
        assertNull(database.mutualTlsAliasDao().alias(site))
        assertEquals("other", database.mutualTlsAliasDao().alias("other:443"))
    }

    @Test
    fun storageFailureDisablesRememberedAliasesAndReportsFailure() = runBlocking {
        val revision = repository.revision
        val initial = repository.remember(site, "first", revision)
        worker.drain()
        assertTrue(initial.await())
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_clear BEFORE DELETE ON mutual_tls_aliases BEGIN SELECT RAISE(ABORT, 'test write failure'); END",
        )
        val clear = repository.clear()
        val lookup = repository.lookup(site, repository.revision)
        worker.drain()
        assertFalse(clear.await())
        assertNull(lookup.await())
        assertFalse(repository.isAvailable)
        assertEquals(1, errors)
        val write = repository.remember(site, "second", repository.revision)
        worker.drain()
        assertFalse(write.await())
        assertEquals(1, errors)
    }

    @Test
    fun blockingPdfLookupIsForbiddenOnMainThread() {
        assertThrows(IllegalStateException::class.java) {
            repository.lookupBlocking(site, repository.revision)
        }
    }

    @Test
    fun pdfHandshakeWorkerSeesEarlierWritesAndClearsWithoutMainThreadDispatch() {
        val storageWorker = Executors.newSingleThreadExecutor()
        val pdfWorker = Executors.newSingleThreadExecutor()
        try {
            val repo =
                MutualTlsAliasRepository(context, { database }, storageWorker) {
                    errors++
                }
            val revision = repo.revision
            val write = repo.remember(site, "first", revision)
            val first =
                pdfWorker.submit<String?> { repo.lookupBlocking(site, revision) }
            assertEquals("first", first.get(10, TimeUnit.SECONDS))
            val clear = repo.clear()
            val second =
                pdfWorker.submit<String?> {
                    repo.lookupBlocking(site, repo.revision)
                }
            assertNull(second.get(10, TimeUnit.SECONDS))
            runBlocking {
                assertTrue(write.await())
                assertTrue(clear.await())
            }
            assertEquals(0, errors)
        } finally {
            storageWorker.shutdownNow()
            pdfWorker.shutdownNow()
        }
    }
}
