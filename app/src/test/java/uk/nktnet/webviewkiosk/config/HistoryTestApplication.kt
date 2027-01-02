package uk.nktnet.webviewkiosk.config

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import java.util.concurrent.Executor
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.history.HistoryRepository
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryRepository
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasRepository
import uk.nktnet.webviewkiosk.states.LockStateSingleton

class HistoryTestApplication : Application() {
    private val direct = Executor { it.run() }
    internal var historyWorker = direct
    internal val historyDatabase = lazy {
        Room.inMemoryDatabaseBuilder(
                applicationContext,
                WebviewKioskDatabase::class.java,
            )
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        // Ordinary fixtures start with a loaded managed configuration. Cold
        // startup tests explicitly retire the cache and control its first read.
        runBlocking {
            withTimeout(15.seconds) {
                ManagedRestrictions.get(this@HistoryTestApplication).awaitReady()
            }
        }
        HistoryRepository.testFactory = { context ->
            HistoryRepository(
                context = context,
                databaseFactory = { historyDatabase.value },
                worker = { historyWorker.execute(it) },
                main = direct,
                reportError = { throw AssertionError("History storage failed", it) },
            )
        }
    }

    override fun onTerminate() {
        // Robolectric invokes this hook when tearing down each test application.
        try {
            if (historyDatabase.isInitialized()) {
                historyDatabase.value.close()
            }
        } finally {
            try {
                val discovery = MqttDiscoveryRepository.get(this)
                runBlocking {
                    LockStateSingleton.stopMonitoringForTest()
                    discovery.retireForTest()
                    MutualTlsAliasRepository.drainForTest(
                        this@HistoryTestApplication,
                    )
                }
                WebviewKioskDatabase.closeForTest(this)
            } finally {
                HistoryRepository.testFactory = null
                ManagedRestrictions.closeForTest(this)
                runBlocking {
                    SettingsStores.closeForTest(this@HistoryTestApplication)
                }
                super.onTerminate()
            }
        }
    }
}

// Preserve the existing navigation fixtures without exposing whole-stack reads
// or bulk replacement through the production SystemSettings API.
internal var SystemSettings.historyStack: List<HistoryEntry>
    get() = runBlocking {
        val snapshot = history.state.value
        if (snapshot.count == 0) {
            emptyList()
        } else {
            history.page(0, snapshot.count, snapshot.revision).await().mapNotNull {
                history.entry(it, snapshot.revision).await()
            }
        }
    }
    set(value) {
        history.replaceForTest(value, history.state.value.index)
    }

internal var SystemSettings.historyIndex: Int
    get() = history.state.value.index
    set(value) {
        history.replaceForTest(historyStack, value)
    }

internal suspend fun Context.savedUserSettings(): Preferences {
    val stores = SettingsStores.get(this)
    stores.user.awaitWrites()
    return stores.preferences(UserSettingsKeys.PREFS_NAME).data.first()
}

// Simulate an upgrade from a build that had no DataStore files. The normal
// test application has already saved a fresh ID during its first startup.
internal suspend fun Context.prepareLegacyUpgrade() {
    ManagedRestrictions.closeForTest(this)
    SettingsStores.closeForTest(this)
    check(preferencesDataStoreFile(SystemSettings.PREFS_NAME).delete())
}
