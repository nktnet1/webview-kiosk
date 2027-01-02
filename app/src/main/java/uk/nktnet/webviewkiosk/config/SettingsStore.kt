package uk.nktnet.webviewkiosk.config

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.managers.ToastManager

private class SystemSettingsMigration(app: Context) : DataMigration<Preferences> {
    private val legacy =
        SharedPreferencesMigration(
            app,
            SystemSettings.PREFS_NAME,
            SystemSettings.legacyKeys,
        )

    // Check for leftover XML even when every target key is already present.
    // An interrupted cleanup must still remove the migrated keys, leaving
    // pending Room imports alone.
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        legacy.shouldMigrate(emptyPreferences())

    override suspend fun migrate(currentData: Preferences): Preferences {
        // The app persists its identity before first use of DataStore. Once
        // initialized, a missing endpoint can mean the user unregistered.
        if (SystemSettings.hasPersistedIdentity(currentData)) {
            return currentData
        }
        return legacy.migrate(currentData)
    }

    override suspend fun cleanUp() {
        legacy.cleanUp()
    }
}

/** One DataStore per file, shared by all activities, services and receivers. */
internal class SettingsStores private constructor(private val app: Context) {
    private val job = SupervisorJob()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(job + Dispatchers.IO.limitedParallelism(4))
    private val stores = mutableMapOf<String, DataStore<Preferences>>()

    @Synchronized
    fun preferences(
        name: String,
        keys: Set<String>? = null,
    ): DataStore<Preferences> =
        stores.getOrPut(name) {
            val migration =
                when {
                    name == SystemSettings.PREFS_NAME -> SystemSettingsMigration(app)
                    keys == null -> SharedPreferencesMigration(app, name)
                    else -> SharedPreferencesMigration(app, name, keys)
                }
            PreferenceDataStoreFactory.create(
                migrations = listOf(migration),
                scope = scope,
            ) {
                app.preferencesDataStoreFile(name)
            }
        }

    private fun reportSaveFailure() {
        ToastManager.show(app, app.getString(R.string.ui_settings_save_failed))
    }

    // The browser activity may be recreated while clearing the legacy URL.
    // Keep the cleared link available for the next live browser host.
    val browserLinkPreparation = Mutex()
    val clearedBrowserLink = AtomicReference<String?>(null)

    val user =
        SettingsStore(
            preferences(UserSettingsKeys.PREFS_NAME),
            scope,
            ::reportSaveFailure,
        )
    val system =
        SettingsStore(
            preferences(SystemSettings.PREFS_NAME),
            scope,
            ::reportSaveFailure,
        )

    enum class LoadFailure {
        IO,
        CORRUPT,
    }

    val loadFailure = MutableStateFlow<LoadFailure?>(null)

    suspend fun load() {
        try {
            // The files have independent migrations. Keep both behind the
            // startup gate without making one read wait for the other.
            coroutineScope {
                val local = async { user.load() }
                system.load(SystemSettings::ensureInstanceId)
                local.await()
            }
            loadFailure.value = null
        } catch (error: IOException) {
            loadFailure.value =
                if (error is CorruptionException) {
                    LoadFailure.CORRUPT
                } else {
                    LoadFailure.IO
                }
            throw error
        }
    }

    companion object {
        @SuppressLint("StaticFieldLeak") private var instance: SettingsStores? = null

        @Synchronized
        fun get(context: Context): SettingsStores {
            val app = context.applicationContext
            return instance?.takeIf { it.app === app }
                ?: SettingsStores(app).also { instance = it }
        }

        suspend fun closeForTest(context: Context) {
            val stores =
                synchronized(this) {
                    instance?.takeIf { it.app === context.applicationContext }
                        ?: return
                }
            stores.user.awaitWrites()
            stores.system.awaitWrites()
            stores.job.cancelAndJoin()
            synchronized(this) {
                if (instance === stores) {
                    instance = null
                }
            }
        }
    }
}

internal fun Context.preferencesStore(name: String, keys: Set<String>) =
    SettingsStores.get(this).preferences(name, keys)

internal suspend fun readPreferences(store: DataStore<Preferences>): Preferences {
    val snapshots: Flow<Preferences> = store.data
    return snapshots.first()
}

internal fun Preferences.rawValue(key: Preferences.Key<*>): Any? = this[key]

// A malformed legacy entry can have the right name but the wrong storage type.
internal inline fun <reified T> Preferences.valueOrNull(
    key: Preferences.Key<T>,
): T? {
    return rawValue(key) as? T
}

/**
 * Synchronous WebView callbacks and policy checks need the latest value immediately.
 * The startup gate loads the first snapshot on IO. All subsequent changes go through
 * edit for immediate feedback or commit for changes that require durability before
 * publication. Neither path holds the snapshot monitor across disk IO.
 */
internal class SettingsStore(
    private val dataStore: DataStore<Preferences>,
    private val scope: CoroutineScope,
    private val onSaveFailure: () -> Unit = {},
) {
    private class Subscription(val key: Preferences.Key<*>?, val changed: () -> Unit)

    private val listeners = CopyOnWriteArrayList<Subscription>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: Preferences? = null
    private var writer: Job? = null
    private val writes = Mutex()
    private lateinit var saved: Preferences
    private var staged: Preferences? = null
    val rollbacks: StateFlow<Long>
        field = MutableStateFlow(0L)

    val snapshot: Preferences
        get() = checkNotNull(current) { "Settings have not finished loading" }

    suspend fun load(initialize: ((MutablePreferences) -> Unit)? = null) {
        if (current == null) {
            val loaded =
                if (initialize == null) {
                    readPreferences(dataStore)
                } else {
                    dataStore.edit { initialize(it) }
                }
            synchronized(this) {
                if (current == null) {
                    saved = loaded
                    current = loaded
                }
            }
        }
    }

    private fun Preferences.updated(
        update: (MutablePreferences) -> Unit,
    ): Preferences {
        val draft = toMutablePreferences()
        update(draft)
        return if (draft == this) {
            this
        } else {
            draft.toPreferences()
        }
    }

    // Use only pure assignments here. If an import is in flight, the same
    // assignment must win whether that import succeeds or fails.
    fun edit(update: (MutablePreferences) -> Unit) {
        val before: Preferences
        val after: Preferences
        synchronized(this) {
            before = snapshot
            after = before.updated(update)
            val previousStage = staged
            staged = previousStage?.updated(update)
            if (after === before && staged === previousStage) {
                return
            }
            current = after
            if (writer == null) {
                writer = scope.launch { save() }
            }
        }
        if (after !== before) {
            notifyChanges(before, after)
        }
    }

    // Keep uncommitted imports and endpoint credentials private. A later
    // interactive edit is visible immediately and survives either outcome.
    suspend fun commit(
        approved: () -> Boolean = { true },
        preflight: suspend () -> Boolean = { true },
        update: (MutablePreferences) -> Unit,
    ): Boolean = writes.withLock {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        // Check external state after queued commits finish. The snapshot monitor
        // stays available to readers and interactive edits during this check.
        if (!preflight()) {
            return false
        }
        val pending =
            synchronized(this) {
                val next = snapshot.updated(update)
                if (!approved()) {
                    return false
                }
                caller.ensureActive()
                staged = next
                next
            }
        withContext(NonCancellable) {
            val before: Preferences
            val after: Preferences
            try {
                persist(pending)
            } catch (error: Throwable) {
                synchronized(this@SettingsStore) { staged = null }
                throw error
            }
            synchronized(this@SettingsStore) {
                before = snapshot
                after = checkNotNull(staged)
                staged = null
                current = after
            }
            if (before != after) {
                notifyChanges(before, after)
            }
        }
        true
    }

    private suspend fun persist(pending: Preferences) {
        if (pending == saved) {
            return
        }
        try {
            saved = dataStore.updateData { pending }
        } catch (error: CancellationException) {
            // A cancelled storage operation can leave its caller active.
            // Report that as a failed write so subsequent edits can still save.
            currentCoroutineContext().ensureActive()
            throw IOException("Settings write cancelled by storage", error)
        } catch (error: Exception) {
            throw IOException("Unable to save settings", error)
        }
    }

    // A newer snapshot already includes all intervening edits. Keep at most
    // one ordinary write in flight and recheck after each disk operation.
    private suspend fun save() {
        while (true) {
            val finished = writes.withLock {
                val pending = snapshot
                try {
                    persist(pending)
                } catch (error: IOException) {
                    Log.e("SettingsStore", "Unable to save settings", error)
                }
                synchronized(this) {
                    if (current !== pending) {
                        return@withLock false
                    }
                    current = saved
                    writer = null
                    // Publish the outcome before another thread can observe an
                    // idle writer and confirm a save that actually rolled back.
                    if (pending != saved) {
                        rollbacks.value++
                    }
                }
                if (pending != saved) {
                    notifyChanges(pending, saved)
                    onSaveFailure()
                }
                true
            }
            if (finished) {
                return
            }
        }
    }

    // Editors can keep their immediate feedback while waiting to acknowledge a
    // save. The application owns the writer even if the editor goes away.
    suspend fun saveEdit(edit: () -> Unit): Boolean {
        val revision = rollbacks.value
        edit()
        awaitWrites()
        return revision == rollbacks.value
    }

    fun afterWrites(action: () -> Unit) {
        val active = synchronized(this) { writer }
        if (active == null) {
            action()
        } else {
            active.invokeOnCompletion { cause ->
                if (cause == null) {
                    main.post { action() }
                }
            }
        }
    }

    suspend fun awaitWrites() {
        synchronized(this) { writer }?.join()
    }

    fun observe(key: Preferences.Key<*>?, changed: () -> Unit): AutoCloseable {
        val subscription = Subscription(key, changed)
        listeners.add(subscription)
        return AutoCloseable { listeners.remove(subscription) }
    }

    private fun notifyChanges(before: Preferences, after: Preferences) {
        val affected = listeners.filter {
            it.key == null || before[it.key] != after[it.key]
        }
        if (affected.isEmpty()) {
            return
        }
        val deliver = Runnable {
            affected.forEach {
                if (listeners.contains(it)) {
                    it.changed()
                }
            }
        }
        if (Looper.myLooper() == main.looper) {
            deliver.run()
        } else {
            main.post(deliver)
        }
    }
}
