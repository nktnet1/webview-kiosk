package uk.nktnet.webviewkiosk.data.mqtt

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import uk.nktnet.webviewkiosk.config.mqtt.MqttConfig
import uk.nktnet.webviewkiosk.data.LegacyImport
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase

internal fun mqttDiscoveryBrokerKey(config: MqttConfig): String =
    JsonArray(
            listOf(
                    config.serverHost,
                    config.serverPort.toString(),
                    config.useTls.toString(),
                    config.useWebSocket.toString(),
                    config.webSocketServerPath,
                    config.appInstanceId,
                )
                .map(::JsonPrimitive),
        )
        .toString()

internal data class MqttDiscoveryPlan(
    val previouslyRegistered: Boolean,
    val previousComponents: Map<String, String>?,
)

internal class MqttDiscoveryStorage(private val database: WebviewKioskDatabase) {
    private val dao = database.mqttDiscoveryDao()
    private val imports = database.legacyImportDao()

    @SuppressLint("UseKtx")
    fun initialise(prefs: SharedPreferences) {
        val legacy = prefs.all
        val registry = legacy.filterKeys { !it.startsWith("components:") }
        val unreadable =
            registry
                .filterValues { value ->
                    value !is Set<*> || value.any { it !is String }
                }
                .keys
        database.runInTransaction {
            if (!imports.imported(LEGACY_PREFS)) {
                registry.forEach { [brokerKey, topics] ->
                    if (brokerKey !in unreadable) {
                        (topics as Set<*>).filterIsInstance<String>().forEach { topic
                            ->
                            // Construct the old composite key because broker
                            // keys and topics can both contain colons.
                            val catalog =
                                (legacy["components:$brokerKey:$topic"] as? String)
                                    ?.let { raw ->
                                        runCatching {
                                            Json.decodeFromString<
                                                Map<String, String>,
                                            >(
                                                raw,
                                            )
                                        }
                                            .getOrNull()
                                    }
                            dao.register(
                                MqttDiscoveryRegistration(brokerKey, topic, false),
                            )
                            if (catalog != null) {
                                replaceCatalog(brokerKey, topic, catalog)
                            }
                        }
                    }
                }
                imports.markImported(LegacyImport(LEGACY_PREFS))
            }
        }
        // Keep unreadable broker registries and their catalogues for recovery.
        // Orphaned catalogues for readable registries can be removed.
        val retainedPrefixes = unreadable.map { "components:$it:" }
        val cleanup =
            legacy.keys.filter { key ->
                key !in unreadable && retainedPrefixes.none { key.startsWith(it) }
            }
        if (cleanup.isNotEmpty()) {
            val editor = prefs.edit()
            cleanup.forEach(editor::remove)
            if (!editor.commit()) {
                Log.w("MqttDiscoveryStorage", "Legacy discovery cleanup failed")
            }
        }
        if (unreadable.isNotEmpty()) {
            Log.w("MqttDiscoveryStorage", "Unreadable legacy discovery registry")
        }
    }

    fun topics(brokerKey: String): List<String> = dao.topics(brokerKey)

    fun catalog(brokerKey: String, topic: String): Map<String, String>? =
        dao.registration(brokerKey, topic)
            ?.takeIf { it.catalogKnown }
            ?.let {
                dao.components(brokerKey, topic).associate {
                    it.componentId to it.platform
                }
            }

    fun prepare(
        brokerKey: String,
        topic: String,
        components: Map<String, String>,
    ): MqttDiscoveryPlan =
        database.runInTransaction<MqttDiscoveryPlan> {
            val registered = dao.registration(brokerKey, topic) != null
            val previous = catalog(brokerKey, topic)
            if (!registered) {
                dao.register(MqttDiscoveryRegistration(brokerKey, topic, false))
            }
            if (previous != null && previous != components) {
                // A changed retained configuration may reach the broker without its
                // PUBACK reaching us. Until acknowledgement, its catalogue is
                // unknown.
                dao.deleteComponents(brokerKey, topic)
                dao.setCatalogKnown(brokerKey, topic, false)
            }
            MqttDiscoveryPlan(registered, previous)
        }

    fun acknowledge(
        brokerKey: String,
        topic: String,
        components: Map<String, String>,
    ): Boolean =
        database.runInTransaction<Boolean> {
            if (dao.registration(brokerKey, topic) == null) {
                false
            } else {
                if (catalog(brokerKey, topic) != components) {
                    replaceCatalog(brokerKey, topic, components)
                }
                true
            }
        }

    fun remove(brokerKey: String, topic: String) =
        dao.deleteRegistration(brokerKey, topic)

    private fun replaceCatalog(
        brokerKey: String,
        topic: String,
        components: Map<String, String>,
    ) {
        dao.deleteComponents(brokerKey, topic)
        dao.insertComponents(
            components.map { [id, platform] ->
                MqttDiscoveryComponent(brokerKey, topic, id, platform)
            },
        )
        dao.setCatalogKnown(brokerKey, topic, true)
    }

    companion object {
        const val LEGACY_PREFS = "mqtt_home_assistant"
    }
}
