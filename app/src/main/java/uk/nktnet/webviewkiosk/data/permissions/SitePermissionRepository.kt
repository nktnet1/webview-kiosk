package uk.nktnet.webviewkiosk.data.permissions

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.util.Log
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.managers.ToastManager

internal sealed interface SitePermissionListState {
    data object Loading : SitePermissionListState

    data object Unavailable : SitePermissionListState

    data class Ready(val grants: Map<String, Set<String>>) : SitePermissionListState
}

/**
 * Serialize lookups, imports and mutations on one worker. Only the settings screen
 * reads the complete catalogue. Normal permission requests query a single origin.
 */
internal class SitePermissionRepository(
    context: Context,
    databaseFactory: () -> WebviewKioskDatabase,
    private val worker: Executor,
    private val main: Executor,
    private val reportError: (Exception) -> Unit,
) {
    private val storage by lazy {
        SitePermissionStorage(databaseFactory()).apply {
            initialise(
                context.getSharedPreferences(
                    "system_settings",
                    Context.MODE_PRIVATE,
                ),
            )
        }
    }
    private val changes = MutableStateFlow(0L)
    @Volatile private var failed = false
    val isAvailable: Boolean
        get() = !failed

    // Guarded by this monitor. Advance when a write is queued, not when it finishes.
    private var mutationVersion = 0L

    private fun <T> execute(operation: SitePermissionStorage.() -> T): T? {
        if (failed) {
            return null
        }
        return try {
            storage.operation()
        } catch (error: Exception) {
            failed = true
            changes.value++
            Log.e(
                "SitePermissionRepo",
                "Site permission storage failed (${error.javaClass.simpleName})",
            )
            main.execute { reportError(error) }
            null
        }
    }

    @Synchronized
    fun lookup(origin: String, complete: (Set<String>) -> Unit) {
        val version = mutationVersion
        worker.execute {
            val grants = execute { resources(origin) }.orEmpty()
            main.execute {
                synchronized(this) {
                    // Never auto-grant from a read overtaken by a queued revocation.
                    if (version != mutationVersion && !failed) {
                        lookup(origin, complete)
                    } else {
                        complete(
                            if (failed) {
                                emptySet()
                            } else {
                                grants
                            },
                        )
                    }
                }
            }
        }
    }

    private fun readAll(): Deferred<SitePermissionListState> {
        val result = CompletableDeferred<SitePermissionListState>()
        worker.execute {
            val grants = execute { all() }
            result.complete(
                grants?.let { SitePermissionListState.Ready(it) }
                    ?: SitePermissionListState.Unavailable,
            )
        }
        return result
    }

    // No catalogue is retained by the repository when the screen is not observing
    // it.
    fun observe(): Flow<SitePermissionListState> = changes.map { readAll().await() }

    private fun mutate(
        operation: SitePermissionStorage.() -> Unit,
    ): Deferred<Boolean> =
        CompletableDeferred<Boolean>().also {
            enqueueMutation(it, operation)
        }

    @Synchronized
    private fun enqueueMutation(
        result: CompletableDeferred<Boolean>? = null,
        operation: SitePermissionStorage.() -> Unit,
    ) {
        mutationVersion++
        worker.execute {
            val success = execute(operation) != null
            if (success) {
                changes.value++
            }
            result?.complete(success)
        }
    }

    // Permission callbacks must not wait for disk access. execute() reports errors
    // and disables remembered grants on failure.
    fun enqueueGrant(origin: String, resources: Set<String>) = enqueueMutation {
        grant(origin, resources)
    }

    fun enqueueRevoke(origin: String, resources: Set<String>) = enqueueMutation {
        revoke(origin, resources)
    }

    fun grant(origin: String, resources: Set<String>) = mutate {
        grant(origin, resources)
    }

    fun revoke(origin: String, resources: Set<String>) = mutate {
        revoke(origin, resources)
    }

    fun revokeAll(origin: String) = mutate { revokeAll(origin) }

    companion object {
        // The singleton is process-scoped and retains only the application context.
        @SuppressLint("StaticFieldLeak")
        private var instance: SitePermissionRepository? = null
        @SuppressLint("StaticFieldLeak") private var owner: Context? = null

        @Synchronized
        fun get(context: Context): SitePermissionRepository {
            val app = context.applicationContext
            if (owner !== app || instance == null) {
                instance =
                    SitePermissionRepository(
                        app,
                        { WebviewKioskDatabase.get(app) },
                        Executors.newSingleThreadExecutor { task ->
                            Thread(task, "site-permission-storage")
                        },
                        { task -> Handler(app.mainLooper).post(task) },
                        {
                            ToastManager.show(
                                app,
                                app.getString(
                                    R.string.ui_site_permission_storage_unavailable,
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
