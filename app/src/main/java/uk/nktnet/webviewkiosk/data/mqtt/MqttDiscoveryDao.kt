package uk.nktnet.webviewkiosk.data.mqtt

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Entity(
    tableName = "mqtt_discovery_registrations",
    primaryKeys = ["brokerKey", "topic"],
)
internal data class MqttDiscoveryRegistration(
    val brokerKey: String,
    val topic: String,
    val catalogKnown: Boolean,
)

@Entity(
    tableName = "mqtt_discovery_components",
    primaryKeys = ["brokerKey", "topic", "componentId"],
    foreignKeys =
        [
            ForeignKey(
                entity = MqttDiscoveryRegistration::class,
                parentColumns = ["brokerKey", "topic"],
                childColumns = ["brokerKey", "topic"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
internal data class MqttDiscoveryComponent(
    val brokerKey: String,
    val topic: String,
    val componentId: String,
    val platform: String,
)

@Dao
internal interface MqttDiscoveryDao {
    @Query(
        "SELECT topic FROM mqtt_discovery_registrations WHERE brokerKey = :brokerKey ORDER BY topic",
    )
    fun topics(brokerKey: String): List<String>

    @Query(
        "SELECT * FROM mqtt_discovery_registrations WHERE brokerKey = :brokerKey AND topic = :topic",
    )
    fun registration(brokerKey: String, topic: String): MqttDiscoveryRegistration?

    @Query(
        "SELECT * FROM mqtt_discovery_components WHERE brokerKey = :brokerKey AND topic = :topic ORDER BY componentId",
    )
    fun components(brokerKey: String, topic: String): List<MqttDiscoveryComponent>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun register(row: MqttDiscoveryRegistration)

    @Query(
        "UPDATE mqtt_discovery_registrations SET catalogKnown = :known WHERE brokerKey = :brokerKey AND topic = :topic",
    )
    fun setCatalogKnown(brokerKey: String, topic: String, known: Boolean)

    @Insert fun insertComponents(rows: List<MqttDiscoveryComponent>)

    @Query(
        "DELETE FROM mqtt_discovery_components WHERE brokerKey = :brokerKey AND topic = :topic",
    )
    fun deleteComponents(brokerKey: String, topic: String)

    @Query(
        "DELETE FROM mqtt_discovery_registrations WHERE brokerKey = :brokerKey AND topic = :topic",
    )
    fun deleteRegistration(brokerKey: String, topic: String)
}
