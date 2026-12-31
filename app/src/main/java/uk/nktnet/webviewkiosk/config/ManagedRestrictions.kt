package uk.nktnet.webviewkiosk.config

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionsManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android managed configuration is a Binder/storage read, not a local preference.
 * Share one snapshot across activities, services and settings delegates. The initial
 * read must finish before consumers use local settings as a fallback.
 */
internal class ManagedRestrictions private constructor(private val app: Context) {
    private data class Snapshot(
        val revision: Long,
        val configurationRevision: Long,
        val bundle: Bundle,
        val values: Map<String, Any?>,
    )

    private class ChangeListener(val onChanged: () -> Unit)

    private val current = MutableStateFlow<Snapshot?>(null)
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<ChangeListener>()
    // This lock only protects revision publication. Never hold it across Binder
    // calls or while invoking a consumer.
    private val revisionLock = Any()
    private var requested = 0L
    private var required = 0L

    val isCurrent: Boolean
        get() =
            synchronized(revisionLock) {
                val snapshot = current.value
                snapshot != null && snapshot.revision >= required
            }

    val isReady: Boolean
        get() = current.value != null

    // Internal immutable-by-convention bundle. No Android service access, locks,
    // or waiting on the thread reading a setting.
    internal fun snapshot(): Bundle =
        checkNotNull(current.value) { "Managed settings have not finished loading" }
            .bundle

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (
                    intent.action == Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED
                ) {
                    requestRefresh()
                }
            }
        }

    @Volatile private var registered = false

    init {
        requestRefresh()
        scope.launch {
            while (true) {
                requests.receive()
                val revision = synchronized(revisionLock) { requested }
                if ((current.value?.revision ?: 0L) >= revision) {
                    continue
                }
                try {
                    if (!registered) {
                        // Register before the initial read so a change during
                        // startup cannot be missed.
                        ContextCompat.registerReceiver(
                            app,
                            receiver,
                            IntentFilter(
                                Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED,
                            ),
                            ContextCompat.RECEIVER_EXPORTED,
                        )
                        registered = true
                    }
                    if (!isReady) {
                        // Also let SharedPreferences complete its initial load
                        // off the lifecycle thread.
                        for (name in
                            listOf(
                                UserSettingsKeys.PREFS_NAME,
                                SystemSettings.PREFS_NAME,
                            )) {
                            val _ =
                                app.getSharedPreferences(name, Context.MODE_PRIVATE)
                                    .all
                        }
                    }
                    val manager =
                        checkNotNull(
                            app.getSystemService(Context.RESTRICTIONS_SERVICE)
                                as? RestrictionsManager,
                        )
                    val bundle = Bundle(manager.applicationRestrictions ?: Bundle())
                    // Materialise lazy parcel data on the worker too.
                    val values = restrictionValues(bundle)
                    if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1 &&
                            bundle.getBoolean(
                                UserManager.KEY_RESTRICTIONS_PENDING,
                            )
                    ) {
                        // Do not mistake a pending EMM configuration for an
                        // unrestricted app.
                        retryUnavailableRead()
                        continue
                    }
                    val previous = current.value
                    val changed = previous != null && previous.values != values
                    val notify =
                        synchronized(revisionLock) {
                            // A broadcast invalidates the in-flight read. A new
                            // delivery needs a later check but must not starve
                            // messages already waiting for this one.
                            if (revision < required) {
                                emptyList()
                            } else {
                                // Capture subscribers before publishing the
                                // snapshot.
                                // awaitCurrent can wake a caller that subscribes
                                // after
                                // this revision has already been committed.
                                val subscribers =
                                    if (changed) {
                                        listeners.toList()
                                    } else {
                                        emptyList()
                                    }
                                current.value =
                                    Snapshot(
                                        revision,
                                        if (changed || previous == null) {
                                            revision
                                        } else {
                                            previous.configurationRevision
                                        },
                                        bundle,
                                        values,
                                    )
                                subscribers
                            }
                        }
                    if (notify.isNotEmpty()) {
                        main.post {
                            notify.forEach {
                                if (listeners.contains(it)) {
                                    it.onChanged()
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Keep the last successful snapshot on refresh failure. On
                    // cold start the app stays gated instead of silently dropping
                    // managed restrictions.
                    Log.w(javaClass.simpleName, "Unable to read managed settings", e)
                    retryUnavailableRead()
                }
            }
        }
    }

    private suspend fun retryUnavailableRead() {
        // Even a precautionary check can discover a pending or unavailable policy.
        synchronized(revisionLock) { required = requested }
        delay(1.seconds)
        requests.trySend(Unit)
    }

    /** Queue a refresh without blocking the caller or enqueuing duplicate reads. */
    fun requestRefresh(): Long = enqueueRead(invalidate = true)

    // A broker delivery can beat the restrictions broadcast. Verify it using the
    // shared worker without invalidating unrelated approvals on every packet.
    // Broadcasts and lifecycle refreshes still invalidate approvals immediately.
    fun requestDeliveryCheck(): Long = enqueueRead(invalidate = false)

    private fun enqueueRead(invalidate: Boolean): Long {
        val revision =
            synchronized(revisionLock) {
                requested++
                if (invalidate) {
                    required = requested
                }
                requested
            }
        requests.trySend(Unit)
        return revision
    }

    suspend fun awaitReady() {
        current.first { it != null }
    }

    /** Suspend until a read at least as recent as this refresh has succeeded. */
    suspend fun refresh() {
        requestRefresh()
        awaitCurrent()
    }

    suspend fun awaitCurrent() {
        awaitRevision(synchronized(revisionLock) { required })
    }

    suspend fun awaitRevision(revision: Long) {
        // A later lifecycle or policy refresh can supersede this read before
        // the waiter resumes. Keep the original timeout across those refreshes.
        current.first { it != null && it.revision >= revision && isCurrent }
    }

    /**
     * Do not leave an active command queue or a confirmation dialog waiting
     * indefinitely when a refresh fails. The initial startup gate is separate.
     */
    suspend fun awaitCurrentForPolicy(
        revision: Long = synchronized(revisionLock) { required },
    ): Boolean {
        val loaded =
            withTimeoutOrNull(5.seconds) {
                awaitRevision(revision)
                true
            } ?: false
        if (!loaded) {
            Log.w(
                javaClass.simpleName,
                "Managed settings unavailable for policy action",
            )
        }
        return loaded
    }

    /**
     * Preserve the original approval across an identical refresh. A worker must
     * return immediately on a failed check, before committing its action. Only an
     * interrupted check can repeat preparation. Never wait inside the policy mutex
     * or repeat a completed action or a rejected Android write.
     */
    suspend fun <T> withPolicyApproval(
        approved: () -> Boolean,
        prepare: suspend (canDispatch: () -> Boolean) -> T,
    ): T? {
        val caller = currentCoroutineContext()
        repeat(MAX_POLICY_ATTEMPTS) {
            if (!isCurrent && !awaitCurrentForPolicy()) {
                return null
            }
            var interrupted = false
            val canDispatch = {
                // A read may finish before the worker returns. Record the
                // interruption at the check itself, outside any Binder call.
                val revision = current.value?.revision ?: 0L
                val allowed =
                    !interrupted && caller.isActive && isCurrent && approved()
                if (synchronized(revisionLock) { revision < required }) {
                    interrupted = true
                }
                allowed && !interrupted
            }
            val result =
                if (canDispatch()) {
                    prepare(canDispatch)
                } else {
                    null
                }
            if (!interrupted) {
                return result
            }
        }
        return null
    }

    suspend fun awaitApproval(approved: () -> Boolean): Boolean =
        withPolicyApproval(approved) { true } == true

    /**
     * Approve work against the loaded configuration, not a later one. A refresh with
     * identical values preserves the approval. While an invalidating refresh is
     * pending, policy mutations must wait or decline rather than use the stale
     * snapshot. Multi-step setup can require an uninterrupted approval so a skipped
     * step is retried even after the same values have returned.
     */
    fun captureConfigurationApproval(
        requireUninterrupted: Boolean = false,
    ): () -> Boolean {
        val initial = checkNotNull(current.value)
        val approved = initial.configurationRevision
        val revision = initial.revision
        return {
            synchronized(revisionLock) {
                val snapshot = current.value
                snapshot != null &&
                    snapshot.revision >= required &&
                    snapshot.configurationRevision == approved &&
                    (!requireUninterrupted || revision >= required)
            }
        }
    }

    fun observeChanges(listener: () -> Unit): AutoCloseable {
        val subscription = ChangeListener(listener)
        synchronized(revisionLock) {
            listeners.add(subscription)
        }
        return AutoCloseable { listeners.remove(subscription) }
    }

    @Suppress("DEPRECATION")
    private fun restrictionValues(bundle: Bundle): Map<String, Any?> =
        bundle.keySet().associateWith { key ->
            restrictionValue(bundle[key])
        }

    private fun restrictionValue(value: Any?): Any? =
        when (value) {
            is Array<*> -> value.map(::restrictionValue)
            is Bundle -> restrictionValues(value)
            else -> value
        }

    private fun close() {
        scope.cancel()
        if (registered) {
            app.unregisterReceiver(receiver)
        }
        listeners.clear()
    }

    companion object {
        private const val MAX_POLICY_ATTEMPTS = 3

        @SuppressLint("StaticFieldLeak")
        private var instance: ManagedRestrictions? = null

        @Synchronized
        fun get(context: Context): ManagedRestrictions {
            val app = context.applicationContext
            val previous = instance
            if (previous != null && previous.app === app) {
                return previous
            }
            return ManagedRestrictions(app).also { instance = it }
        }

        @Synchronized
        internal fun closeForTest(context: Context) {
            if (instance?.app === context.applicationContext) {
                instance?.close()
                instance = null
            }
        }
    }
}
