package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.os.Build
import androidx.room.Room
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionListState
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class SitePermissionRepositoryTest {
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
    private lateinit var repository: SitePermissionRepository
    private lateinit var context: Context
    private val worker = QueuedExecutor()
    private val main = QueuedExecutor()
    private val errors = mutableListOf<Exception>()
    private val origin = "https://example.com"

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
            SitePermissionRepository(
                context,
                { database },
                worker,
                main,
                errors::add,
            )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun queuedGrantsAreAtomicAndVisibleToLaterLookups() = runBlocking {
        val first = repository.grant(origin, setOf("camera", "microphone"))
        val second = repository.grant(origin, setOf("location"))
        val results = mutableListOf<Set<String>>()
        repository.lookup(origin, results::add)
        assertFalse(first.isCompleted)
        assertTrue(results.isEmpty())
        worker.drain()
        assertTrue(first.await())
        assertTrue(second.await())
        assertTrue(results.isEmpty())
        main.drain()
        assertEquals(listOf(setOf("camera", "microphone", "location")), results)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun pendingLookupCannotReturnAGrantOvertakenByRevocation() = runBlocking {
        repository.grant(origin, setOf("camera", "microphone"))
        worker.drain()
        val results = mutableListOf<Set<String>>()
        repository.lookup(origin, results::add)
        worker.drain()
        val revocation = repository.revoke(origin, setOf("camera"))
        main.drain()
        assertTrue(results.isEmpty())
        worker.drain()
        main.drain()
        assertTrue(revocation.await())
        assertEquals(listOf(setOf("microphone")), results)
    }

    @Test
    fun staleEditCannotRestoreAnAlreadyRevokedResource() = runBlocking {
        repository.grant(origin, setOf("camera", "microphone", "location"))
        repository.revoke(origin, setOf("microphone"))
        val edit = repository.revoke(origin, setOf("camera"))
        worker.drain()
        assertTrue(edit.await())
        assertEquals(
            listOf("location"),
            database.sitePermissionDao().resources(origin),
        )
    }

    @Test
    fun observationRefreshesAfterCommittedMutations() = runBlocking {
        val observed = mutableListOf<SitePermissionListState>()
        val collector =
            launch(start = CoroutineStart.UNDISPATCHED) {
                repository.observe().collect { observed.add(it) }
            }
        try {
            worker.drain()
            yield()
            assertEquals(listOf(SitePermissionListState.Ready(emptyMap())), observed)
            repository.grant(origin, setOf("camera"))
            worker.drain()
            yield()
            worker.drain()
            yield()
            assertEquals(
                SitePermissionListState.Ready(mapOf(origin to setOf("camera"))),
                observed.last(),
            )
            repository.revokeAll(origin)
            worker.drain()
            yield()
            worker.drain()
            yield()
            assertEquals(SitePermissionListState.Ready(emptyMap()), observed.last())
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun failedStorageNeverReturnsRememberedGrantsAndDoesNotClaimSuccessfulWrites() =
        runBlocking {
            repository.grant(origin, setOf("camera"))
            worker.drain()
            val results = mutableListOf<Set<String>>()
            repository.lookup(origin, results::add)
            worker.drain()
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_revocation BEFORE DELETE ON site_permissions " +
                    "BEGIN SELECT RAISE(ABORT, 'test write failure'); END"
            )
            val revoke = repository.revokeAll(origin)
            worker.drain()
            main.drain()
            assertFalse(revoke.await())
            assertEquals(listOf(emptySet<String>()), results)
            assertFalse(repository.isAvailable)
            assertEquals(1, errors.size)
            val grant = repository.grant(origin, setOf("location"))
            worker.drain()
            assertFalse(grant.await())
        }
}
