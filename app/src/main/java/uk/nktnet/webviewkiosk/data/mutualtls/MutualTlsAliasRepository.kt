package uk.nktnet.webviewkiosk.data.mutualtls

import android.annotation.SuppressLint
import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.managers.ToastManager

/**
 * Ordered, site-specific reads and writes shared by WebView and the PDF TLS worker.
 */
internal class MutualTlsAliasRepository(
    context: Context,
    databaseFactory: () -> WebviewKioskDatabase,
    private val worker: Executor,
    private val reportError: () -> Unit,
) {
    private val prefs by lazy {
        context.getSharedPreferences("system_settings", Context.MODE_PRIVATE)
    }
    private val storage by lazy {
        MutualTlsAliasStorage(databaseFactory()).apply {
            initialise(prefs)
        }
    }

    @Volatile private var failed = false
    val isAvailable: Boolean
        get() = !failed

    // Clear and rule changes invalidate pending certificate selections immediately,
    // before their database operation reaches the worker.
    @Volatile
    var revision: Long = 0L
        private set

    fun isCurrent(expectedRevision: Long): Boolean = revision == expectedRevision

    private fun <T> execute(
        fallback: T,
        parent: Job? = null,
        operation: MutualTlsAliasStorage.() -> T,
    ): Deferred<T> =
        CompletableDeferred<T>(parent).also {
            enqueue(fallback, it, operation)
        }

    private fun <T> enqueue(
        fallback: T,
        result: CompletableDeferred<T>? = null,
        operation: MutualTlsAliasStorage.() -> T,
    ) {
        worker.execute {
            if (result?.isActive == false) {
                return@execute
            }
            if (failed) {
                result?.complete(fallback)
            } else {
                try {
                    val store = storage
                    if (result?.isActive != false) {
                        val value = store.operation()
                        result?.complete(value)
                    }
                } catch (error: Exception) {
                    failed = true
                    // Decoder errors may include certificate aliases and hostnames.
                    Log.e(
                        "MutualTlsAliasRepo",
                        "Certificate alias storage failed (${error.javaClass.simpleName})",
                    )
                    result?.complete(fallback)
                    reportError()
                }
            }
        }
    }

    @Synchronized
    fun lookup(siteKey: String, expectedRevision: Long): Deferred<String?> =
        execute(null) {
            if (isCurrent(expectedRevision)) {
                alias(siteKey)
            } else {
                null
            }
        }

    /** X509KeyManager is synchronous and runs on the PDF connection worker. */
    @WorkerThread
    fun lookupBlocking(siteKey: String, expectedRevision: Long): String? {
        check(Looper.myLooper() != Looper.getMainLooper())
        return runBlocking { lookup(siteKey, expectedRevision).await() }
            ?.takeIf { isAvailable && isCurrent(expectedRevision) }
    }

    @Synchronized
    fun remember(
        siteKey: String,
        alias: String,
        expectedRevision: Long,
        parent: Job? = null,
    ): Deferred<Boolean> =
        execute(false, parent) {
            if (!isCurrent(expectedRevision)) {
                false
            } else {
                remember(siteKey, alias)
                true
            }
        }

    @Synchronized
    fun forget(
        siteKey: String,
        alias: String,
        expectedRevision: Long,
    ): Deferred<Boolean> =
        execute(false) {
            if (!isCurrent(expectedRevision)) {
                false
            } else {
                forget(siteKey, alias)
                true
            }
        }

    @Synchronized
    fun clear(): Deferred<Boolean> {
        revision++
        return execute(false) {
            clear()
            clearLegacy(prefs)
        }
    }

    @Synchronized
    fun retain(activeSites: Set<String>): Deferred<Boolean> =
        CompletableDeferred<Boolean>().also { retain(activeSites, it) }

    @Synchronized
    fun enqueueRetain(activeSites: Set<String>, expectedRevision: Long? = null) =
        retain(activeSites, null, expectedRevision)

    // Interactive rule changes take effect immediately. Pruning must wait
    // until storage confirms that those rules will survive a restart.
    @Synchronized fun invalidateSelections(): Long = ++revision

    private fun retain(
        activeSites: Set<String>,
        result: CompletableDeferred<Boolean>?,
        expectedRevision: Long? = null,
    ) {
        if (expectedRevision == null) {
            revision++
        } else if (!isCurrent(expectedRevision)) {
            return
        }
        val sites = activeSites.toSet()
        enqueue(false, result) {
            retain(sites)
            true
        }
    }

    companion object {
        // Only the application context is retained for this process-scoped
        // repository.
        @SuppressLint("StaticFieldLeak")
        private var instance: MutualTlsAliasRepository? = null
        @SuppressLint("StaticFieldLeak") private var owner: Context? = null

        // A policy refresh can queue retention just before Robolectric shuts
        // down. Drain this application's serial worker before closing Room.
        @VisibleForTesting(otherwise = VisibleForTesting.NONE)
        suspend fun drainForTest(context: Context) {
            val worker =
                synchronized(this) {
                    instance?.takeIf { owner === context.applicationContext }?.worker
                } ?: return
            val drained = CompletableDeferred<Unit>()
            worker.execute { drained.complete(Unit) }
            drained.await()
        }

        @Synchronized
        fun get(context: Context): MutualTlsAliasRepository {
            val app = context.applicationContext
            if (owner !== app || instance == null) {
                instance =
                    MutualTlsAliasRepository(
                        app,
                        { WebviewKioskDatabase.get(app) },
                        Executors.newSingleThreadExecutor { task ->
                            Thread(task, "mutual-tls-alias-storage")
                        },
                        {
                            ToastManager.show(
                                app,
                                app.getString(
                                    R.string
                                        .ui_remembered_client_certificate_storage_unavailable,
                                ),
                            )
                        },
                    )
                owner = app
            }
            return checkNotNull(instance)
        }
    }
}
