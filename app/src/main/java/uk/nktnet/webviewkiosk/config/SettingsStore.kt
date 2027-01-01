package uk.nktnet.webviewkiosk.config

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.managers.ToastManager

/** One DataStore per file, shared by all activities, services and receivers. */
internal class SettingsStores private constructor(private val app: Context) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private val stores = mutableMapOf<String, DataStore<Preferences>>()

    @Synchronized
    fun preferences(
        name: String,
        keys: Set<String>? = null,
    ): DataStore<Preferences> =
        stores.getOrPut(name) {
            val migration =
                if (keys == null) {
                    SharedPreferencesMigration(app, name)
                } else {
                    SharedPreferencesMigration(app, name, keys)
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

    val user =
        SettingsStore(
            preferences(UserSettingsKeys.PREFS_NAME),
            scope,
            ::reportSaveFailure,
        )
    val system =
        SettingsStore(
            preferences(SystemSettings.PREFS_NAME, SystemSettings.legacyKeys),
            scope,
            ::reportSaveFailure,
        )

    val loadFailed = MutableStateFlow(false)

    suspend fun load() {
        try {
            user.load()
            system.load(SystemSettings::ensureInstanceId)
            loadFailed.value = false
        } catch (error: IOException) {
            loadFailed.value = true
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

// A malformed legacy entry can have the right name but the wrong storage type.
internal inline fun <reified T> Preferences.valueOrNull(
    key: Preferences.Key<T>,
): T? {
    val value: Any? = this[key]
    return value as? T
}

/**
 * Synchronous WebView callbacks and policy checks need the latest value immediately.
 * The startup gate loads the first snapshot on IO. All subsequent changes go through
 * edit, which publishes the complete edit before returning to the caller.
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

    val snapshot: Preferences
        get() = checkNotNull(current) { "Settings have not finished loading" }

    suspend fun load(initialize: ((MutablePreferences) -> Unit)? = null) {
        if (current == null) {
            val loaded =
                if (initialize == null) {
                    dataStore.data.first()
                } else {
                    dataStore.edit { initialize(it) }
                }
            synchronized(this) {
                if (current == null) {
                    current = loaded
                }
            }
        }
    }

    fun edit(update: (MutablePreferences) -> Unit) {
        val before: Preferences
        val after: Preferences
        synchronized(this) {
            before = snapshot
            val draft = before.toMutablePreferences()
            update(draft)
            if (draft == before) {
                return
            }
            after = draft.toPreferences()
            current = after
            if (writer == null) {
                writer = scope.launch { save(before) }
            }
        }
        notifyChanges(before, after)
    }

    // Only one writer can run. While a write is in flight newer snapshots already
    // include all intervening edits, so even a long drag needs no unbounded queue.
    private suspend fun save(initial: Preferences) {
        var saved = initial
        var pending: Preferences
        while (true) {
            pending = snapshot
            try {
                saved = dataStore.updateData { pending }
            } catch (error: IOException) {
                Log.e("SettingsStore", "Unable to save settings", error)
            }
            synchronized(this) {
                if (current === pending) {
                    writer = null
                    current = saved
                    break
                }
            }
        }
        if (pending != saved) {
            notifyChanges(pending, saved)
            onSaveFailure()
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
