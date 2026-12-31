package uk.nktnet.webviewkiosk.data.history

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.managers.ToastManager

private class LegacyHistoryClearFailed(cause: Exception) :
    IllegalStateException(cause)

internal data class HistorySnapshot(
    val current: HistoryRow? = null,
    val index: Int = -1,
    val count: Int = 0,
    val revision: Long = 0,
    val ready: Boolean = false,
    val available: Boolean = true,
    val firstWhenUnselected: HistoryRow? = null,
) {
    val currentUrl
        get() = current?.url.orEmpty()

    val canGoBack
        get() = available && index in 1 until count

    val canGoForward
        get() = available && index in 0 until (count - 1)
}

/**
 * One process-wide navigation model. WebView callbacks must be able to read the
 * selected entry immediately, including reentrant callbacks during loadUrl. Publish
 * small logical state changes synchronously and serialize persistence on one worker.
 * Queries share that worker, so they cannot overtake pending writes. Each durable
 * change includes both the rows and cursor in one transaction.
 */
internal class HistoryRepository(
    context: Context,
    databaseFactory: () -> WebviewKioskDatabase,
    private val worker: Executor,
    private val main: Executor,
    private val reportError: (Exception) -> Unit,
) {
    private val mutableState = MutableStateFlow(HistorySnapshot())
    val state = mutableState.asStateFlow()
    private val mutableReady = MutableStateFlow(false)
    val ready = mutableReady.asStateFlow()
    private val initialised = CompletableDeferred<Unit>()
    private val prefs by lazy {
        context.getSharedPreferences("system_settings", Context.MODE_PRIVATE)
    }
    private lateinit var storage: HistoryStorage
    private var failure: Exception? = null

    private data class Selection(
        val index: (HistorySnapshot) -> Int,
        val expectedId: String?,
        val isActive: () -> Boolean,
        val load: (String) -> Unit,
        val completion: CompletableDeferred<Unit>?,
        val awaitApproval: (suspend () -> Boolean)?,
    )

    private val selectionScope by lazy {
        CoroutineScope(SupervisorJob() + main.asCoroutineDispatcher())
    }
    private val selections = ArrayDeque<Selection>()
    private var selecting = false
    private var selectionGeneration = 0L
    private var loadingSelection = false

    init {
        worker.execute {
            try {
                storage = HistoryStorage(databaseFactory())
                val snapshot = storage.initialise(prefs)
                synchronized(this) { mutableState.value = snapshot }
            } catch (error: Exception) {
                fail(error)
            } finally {
                mutableReady.value = true
                initialised.complete(Unit)
            }
        }
    }

    suspend fun awaitReady() = initialised.await()

    @Synchronized
    private fun fail(error: Exception) {
        if (failure != null) {
            return
        }
        failure = error
        val previous = state.value
        mutableState.value =
            previous.copy(
                index =
                    if (previous.current != null) {
                        0
                    } else {
                        -1
                    },
                count =
                    if (previous.current != null) {
                        1
                    } else {
                        0
                    },
                ready = true,
                available = false,
                firstWhenUnselected = null,
                revision = previous.revision + 1,
            )
        // Decoder exceptions may include visited URLs. Do not put them in logcat.
        Log.e(
            "HistoryRepository",
            "History storage is unavailable (${error.javaClass.simpleName})",
        )
        reportError(error)
    }

    // Called with the repository monitor held. Do not let a query overtake the
    // transaction corresponding to the published snapshot.
    private fun write(
        next: HistorySnapshot,
        clearLegacy: Boolean = false,
        mutation: HistoryDao.() -> Unit,
    ): Deferred<Unit> =
        CompletableDeferred<Unit>().also { result ->
            enqueueWrite(next, result, clearLegacy, mutation)
        }

    // Navigation publishes its logical state immediately and does not need a
    // completion handle. Storage failures are reported centrally by fail().
    private fun enqueueWrite(
        next: HistorySnapshot,
        result: CompletableDeferred<Unit>? = null,
        clearLegacy: Boolean = false,
        mutation: HistoryDao.() -> Unit,
    ) {
        val published = next.copy(revision = state.value.revision + 1)
        val unavailable = failure
        if (unavailable != null) {
            mutableState.value = published
            result?.completeExceptionally(unavailable)
            return
        }
        // Queue persistence before notifying StateFlow observers, which can
        // call back into the repository before this method returns.
        worker.execute {
            try {
                synchronized(this) { failure }?.let { throw it }
                storage.write(published, mutation)
            } catch (error: Exception) {
                fail(error)
                result?.completeExceptionally(error)
                return@execute
            }
            try {
                if (clearLegacy) {
                    check(storage.clearLegacy(prefs)) {
                        "Could not clear legacy history"
                    }
                }
                result?.complete(Unit)
            } catch (error: Exception) {
                Log.w("HistoryRepository", "Legacy history cleanup failed")
                val cleanupError = LegacyHistoryClearFailed(error)
                reportError(cleanupError)
                result?.completeExceptionally(cleanupError)
            }
        }
        if (failure == null) {
            mutableState.value = published
        }
    }

    @Synchronized
    fun appendOrReplace(url: String, replace: Boolean, matchesCurrent: Boolean) {
        val snapshot = state.value
        check(snapshot.ready)
        val current = snapshot.current
        if (replace && current != null) {
            if (current.url != url) {
                enqueueWrite(snapshot.copy(current = current.copy(url = url))) {
                    replaceUrl(current.position, url)
                }
            }
            return
        }
        if (matchesCurrent) {
            return
        }
        val entry = HistoryEntry(url = url)
        val row =
            HistoryRow(
                (current?.position ?: -1L) + 1L,
                entry.id,
                entry.url,
                entry.visitedAt,
            )
        val index =
            if (snapshot.available) {
                snapshot.index + 1
            } else {
                0
            }
        withInvalidatedSelections {
            enqueueWrite(
                snapshot.copy(
                    current = row,
                    index = index,
                    count = index + 1,
                    firstWhenUnselected = null,
                ),
            ) {
                if (current == null) {
                    deleteAll()
                } else {
                    truncateAfter(current.position)
                }
                insert(row)
            }
        }
    }

    @Synchronized
    fun clearAll(): Deferred<Unit> =
        CompletableDeferred<Unit>().also {
            clearAll(it)
        }

    @Synchronized fun enqueueClearAll() = clearAll(null)

    private fun clearAll(result: CompletableDeferred<Unit>?) {
        val snapshot = state.value
        check(snapshot.ready)
        withInvalidatedSelections {
            enqueueWrite(
                snapshot.copy(
                    current = null,
                    index = -1,
                    count = 0,
                    firstWhenUnselected = null,
                ),
                result,
                clearLegacy = true,
            ) {
                deleteAll()
            }
        }
    }

    @Synchronized
    fun clearKeepingCurrent(): Deferred<Unit> {
        val snapshot = state.value
        check(snapshot.ready)
        val current =
            snapshot.current ?: snapshot.firstWhenUnselected ?: return clearAll()
        return withInvalidatedSelections {
            write(
                snapshot.copy(
                    current = current,
                    index = 0,
                    count = 1,
                    firstWhenUnselected = null,
                ),
                clearLegacy = true,
            ) {
                keepOnly(current.position)
            }
        }
    }

    // A pending database lookup must not override a newer WebView load.
    @Synchronized
    fun onLoadStarted() {
        if (!loadingSelection) {
            withInvalidatedSelections {}
        }
    }

    private inline fun <T> withInvalidatedSelections(operation: () -> T): T {
        selectionGeneration++
        val pending = selections.toList()
        selections.clear()
        // A completion handler may synchronously start another history operation.
        // Publish the invalidating mutation before notifying those handlers so
        // they cannot observe or overwrite the pre-mutation cursor.
        try {
            return operation()
        } finally {
            pending.forEach { it.completion?.complete(Unit) }
        }
    }

    @Synchronized
    fun navigate(
        index: (HistorySnapshot) -> Int,
        expectedId: String? = null,
        isActive: () -> Boolean,
        awaitApproval: (suspend () -> Boolean)? = null,
        load: (String) -> Unit,
    ): Deferred<Unit> =
        CompletableDeferred<Unit>().also { completion ->
            enqueueSelection(
                index,
                expectedId,
                isActive,
                load,
                completion,
                awaitApproval,
            )
        }

    // UI callbacks enqueue navigation without waiting for disk or the loader.
    @Synchronized
    fun enqueueNavigate(
        index: (HistorySnapshot) -> Int,
        expectedId: String? = null,
        isActive: () -> Boolean,
        load: (String) -> Unit,
    ) = enqueueSelection(index, expectedId, isActive, load, null)

    private fun enqueueSelection(
        index: (HistorySnapshot) -> Int,
        expectedId: String?,
        isActive: () -> Boolean,
        load: (String) -> Unit,
        completion: CompletableDeferred<Unit>?,
        awaitApproval: (suspend () -> Boolean)? = null,
    ) {
        selections.addLast(
            Selection(index, expectedId, isActive, load, completion, awaitApproval),
        )
        pumpSelections()
    }

    private fun Selection.isPending(): Boolean =
        completion?.isActive != false && isActive()

    private fun Selection.canLoad(generation: Long): Boolean =
        state.value.available && generation == selectionGeneration && isPending()

    private fun Selection.afterLookup(apply: (Boolean) -> Unit) {
        val verify = awaitApproval
        if (verify == null) {
            main.execute { apply(true) }
            return
        }
        // Keep this selection's place in the queue while a remote command
        // waits for policy. No history lock or storage worker is held.
        selectionScope.launch {
            val ready =
                try {
                    verify()
                } catch (e: Exception) {
                    completion?.completeExceptionally(e)
                    false
                }
            apply(ready)
        }
    }

    private fun pumpSelections() {
        if (selecting) {
            return
        }
        while (selections.isNotEmpty()) {
            val selection = selections.removeFirst()
            val snapshot = state.value
            if (
                !snapshot.ready ||
                    !snapshot.available ||
                    selection.completion?.isActive == false ||
                    (selection.awaitApproval == null && !selection.isActive())
            ) {
                selection.completion?.complete(Unit)
                continue
            }
            val index = selection.index(snapshot)
            if (index !in 0 until snapshot.count) {
                selection.completion?.complete(Unit)
                continue
            }
            selecting = true
            val generation = selectionGeneration
            worker.execute {
                val row =
                    try {
                        storage.find(snapshot, index)
                    } catch (error: Exception) {
                        fail(error)
                        selection.completion?.completeExceptionally(error)
                        null
                    }
                selection.afterLookup { ready ->
                    synchronized(this) {
                        selecting = false
                        var retry = false
                        try {
                            if (!ready || !selection.canLoad(generation)) {
                                return@synchronized
                            }
                            val current = state.value
                            if (current.revision != snapshot.revision) {
                                // Redirects and deletions can change the revision
                                // while the selection is waiting for a row.
                                selections.addFirst(selection)
                                retry = true
                                return@synchronized
                            }
                            if (
                                row == null ||
                                    (selection.expectedId != null &&
                                        selection.expectedId != row.id)
                            ) {
                                return@synchronized
                            }
                            enqueueWrite(
                                snapshot.copy(
                                    current = row,
                                    index = index,
                                    firstWhenUnselected = null,
                                ),
                            ) {}
                            // Observers can cancel a selection or supersede it
                            // while its cursor is being published. Restore the
                            // cursor only if nothing newer has changed it.
                            if (!selection.canLoad(generation)) {
                                restoreSelection(snapshot)
                                return@synchronized
                            }
                            if (state.value.current != row) {
                                return@synchronized
                            }
                            val wasLoadingSelection = loadingSelection
                            loadingSelection = true
                            try {
                                selection.load(row.url)
                            } catch (error: Exception) {
                                restoreSelection(snapshot)
                                Log.w(
                                    "HistoryRepository",
                                    "History navigation failed (${error.javaClass.simpleName})",
                                )
                                selection.completion?.completeExceptionally(error)
                            } finally {
                                loadingSelection = wasLoadingSelection
                            }
                        } finally {
                            if (!retry) {
                                selection.completion?.complete(Unit)
                            }
                            pumpSelections()
                        }
                    }
                }
            }
            return
        }
    }

    private fun restoreSelection(snapshot: HistorySnapshot) {
        val current = state.value
        if (current.available && current.revision == snapshot.revision + 1) {
            enqueueWrite(snapshot) {}
        }
    }

    @Synchronized
    fun removeAt(index: Int, expectedId: String? = null): Deferred<Boolean> {
        val result = CompletableDeferred<Boolean>()
        val snapshot = state.value
        if (
            !snapshot.ready ||
                !snapshot.available ||
                index !in 0 until snapshot.count ||
                index == snapshot.index
        ) {
            result.complete(false)
            return result
        }
        remove(result) {
            page(index, 1).firstOrNull()?.takeIf {
                expectedId == null || it.id == expectedId
            }
        }
        return result
    }

    private fun remove(
        result: CompletableDeferred<Boolean>,
        findRow: HistoryStorage.() -> HistoryPreview?,
    ) {
        val snapshot = state.value
        worker.execute {
            val row: HistoryPreview?
            val first: HistoryRow?
            try {
                row = storage.findRow()
                first =
                    if (
                        row != null &&
                            snapshot.firstWhenUnselected?.position == row.position
                    ) {
                        storage.find(snapshot, 1)
                    } else {
                        snapshot.firstWhenUnselected
                    }
            } catch (error: Exception) {
                fail(error)
                result.completeExceptionally(error)
                return@execute
            }
            main.execute {
                synchronized(this) {
                    val latest = state.value
                    if (
                        row == null ||
                            !latest.available ||
                            row.position == latest.current?.position
                    ) {
                        result.complete(false)
                    } else if (latest.revision != snapshot.revision) {
                        // Other deletions can shift the index and a new branch can
                        // reuse the position.
                        remove(result) { matchingRow(row) }
                    } else {
                        val current = snapshot.current
                        val newIndex =
                            if (current != null && row.position < current.position) {
                                snapshot.index - 1
                            } else {
                                snapshot.index
                            }
                        val persisted =
                            write(
                                snapshot.copy(
                                    index = newIndex,
                                    count = snapshot.count - 1,
                                    firstWhenUnselected = first,
                                ),
                            ) {
                                delete(row.position)
                            }
                        persisted.invokeOnCompletion { error ->
                            if (error == null) {
                                result.complete(true)
                            } else {
                                result.completeExceptionally(error)
                            }
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    fun page(
        offset: Int,
        limit: Int,
        revision: Long,
    ): Deferred<List<HistoryPreview>> {
        require(offset >= 0 && limit > 0)
        return read(revision, emptyList()) { page(offset, limit) }
    }

    @Synchronized
    fun entry(preview: HistoryPreview, revision: Long): Deferred<HistoryEntry?> =
        read(revision, null) { readRow(preview).entry() }

    private fun <T> read(
        revision: Long,
        fallback: T,
        query: HistoryStorage.() -> T,
    ): Deferred<T> {
        val result = CompletableDeferred<T>()
        val snapshot = state.value
        if (
            !snapshot.ready || !snapshot.available || snapshot.revision != revision
        ) {
            result.complete(fallback)
            return result
        }
        worker.execute {
            try {
                if (result.isActive && state.value.revision == revision) {
                    val value = storage.query()
                    if (state.value.revision == revision) {
                        result.complete(value)
                    } else {
                        result.complete(fallback)
                    }
                } else {
                    result.complete(fallback)
                }
            } catch (error: Exception) {
                fail(error)
                result.complete(fallback)
            }
        }
        return result
    }

    @VisibleForTesting
    @Synchronized
    internal fun replaceForTest(entries: List<HistoryEntry>, index: Int) {
        // Test fixtures install a synchronous worker and an in-memory database.
        val previous = state.value
        mutableState.value =
            storage.replace(entries, index).copy(revision = previous.revision + 1)
    }

    companion object {
        // The singleton is process-scoped and retains only the application context.
        @SuppressLint("StaticFieldLeak")
        private var instance: HistoryRepository? = null
        @SuppressLint("StaticFieldLeak") private var owner: Context? = null
        @VisibleForTesting
        internal var testFactory: ((Context) -> HistoryRepository)? = null

        @Synchronized
        fun get(context: Context): HistoryRepository {
            val app = context.applicationContext
            if (owner !== app || instance == null) {
                owner = app
                instance =
                    testFactory?.invoke(app)
                        ?: HistoryRepository(
                            context = app,
                            databaseFactory = { WebviewKioskDatabase.get(app) },
                            worker =
                                Executors.newSingleThreadExecutor { task ->
                                    Thread(task, "history-storage")
                                },
                            main = { task -> Handler(app.mainLooper).post(task) },
                            reportError = { error ->
                                val message =
                                    if (error is LegacyHistoryClearFailed) {
                                        R.string.ui_legacy_history_clear_failed
                                    } else {
                                        R.string.ui_history_storage_unavailable
                                    }
                                ToastManager.show(app, app.getString(message))
                            },
                        )
            }
            return checkNotNull(instance)
        }
    }
}
