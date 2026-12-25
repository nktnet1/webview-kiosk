package uk.nktnet.webviewkiosk.data.mqtt

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase

/**
 * Serialize discovery persistence across broker sessions, without holding a lock
 * while waiting for MQTT acknowledgements. Recheck the owning session on the IO
 * worker so retired callbacks cannot overwrite a replacement session's records.
 */
internal class MqttDiscoveryRepository(
    context: Context,
    databaseFactory: () -> WebviewKioskDatabase,
) {
    private val mutex = Mutex()
    private var acceptingOperations = true
    private val storage by lazy {
        MqttDiscoveryStorage(databaseFactory()).apply {
            initialise(
                context.getSharedPreferences(
                    MqttDiscoveryStorage.LEGACY_PREFS,
                    Context.MODE_PRIVATE,
                ),
            )
        }
    }

    private suspend fun <T : Any> execute(
        isActive: () -> Boolean,
        operation: MqttDiscoveryStorage.() -> T,
    ): T? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!acceptingOperations || !isActive()) {
                    null
                } else {
                    val store = storage
                    if (isActive()) {
                        store.operation()
                    } else {
                        null
                    }
                }
            }
        }

    suspend fun topics(brokerKey: String, isActive: () -> Boolean): List<String>? =
        execute(isActive) { topics(brokerKey) }

    suspend fun prepare(
        brokerKey: String,
        topic: String,
        components: Map<String, String>,
        isActive: () -> Boolean,
    ): MqttDiscoveryPlan? =
        execute(isActive) { prepare(brokerKey, topic, components) }

    suspend fun acknowledge(
        brokerKey: String,
        topic: String,
        components: Map<String, String>,
        isActive: () -> Boolean,
    ): Boolean =
        execute(isActive) { acknowledge(brokerKey, topic, components) } == true

    suspend fun remove(brokerKey: String, topic: String, isActive: () -> Boolean) {
        execute(isActive) { remove(brokerKey, topic) }
    }

    // Wait for an in-flight transaction and reject late callbacks before the
    // Robolectric application closes its database.
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    suspend fun retireForTest() {
        mutex.withLock {
            acceptingOperations = false
        }
    }

    companion object {
        @SuppressLint("StaticFieldLeak")
        private var instance: MqttDiscoveryRepository? = null
        @SuppressLint("StaticFieldLeak") private var owner: Context? = null

        @Synchronized
        fun get(context: Context): MqttDiscoveryRepository {
            val app = context.applicationContext
            if (owner !== app || instance == null) {
                instance =
                    MqttDiscoveryRepository(app) { WebviewKioskDatabase.get(app) }
                owner = app
            }
            return checkNotNull(instance)
        }
    }
}
