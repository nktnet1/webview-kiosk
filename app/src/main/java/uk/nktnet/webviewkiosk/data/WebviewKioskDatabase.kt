package uk.nktnet.webviewkiosk.data

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import uk.nktnet.webviewkiosk.data.history.HistoryDao
import uk.nktnet.webviewkiosk.data.history.HistoryMetadata
import uk.nktnet.webviewkiosk.data.history.HistoryRow
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryComponent
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryDao
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryRegistration
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasDao
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasRow
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionDao
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionRow

@Database(
    entities =
        [
            HistoryRow::class,
            HistoryMetadata::class,
            SitePermissionRow::class,
            LegacyImport::class,
            MutualTlsAliasRow::class,
            MqttDiscoveryRegistration::class,
            MqttDiscoveryComponent::class,
        ],
    version = 4,
    exportSchema = false,
)
internal abstract class WebviewKioskDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao

    abstract fun sitePermissionDao(): SitePermissionDao

    abstract fun mutualTlsAliasDao(): MutualTlsAliasDao

    abstract fun mqttDiscoveryDao(): MqttDiscoveryDao

    abstract fun legacyImportDao(): LegacyImportDao

    companion object {
        internal val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `site_permissions` (`origin` TEXT NOT NULL, `resource` TEXT NOT NULL, PRIMARY KEY(`origin`, `resource`))",
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `legacy_imports` (`name` TEXT NOT NULL, PRIMARY KEY(`name`))",
                    )
                }
            }

        internal val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `mutual_tls_aliases` (`siteKey` TEXT NOT NULL, `alias` TEXT NOT NULL, PRIMARY KEY(`siteKey`))",
                    )
                }
            }

        internal val MIGRATION_3_4 =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `mqtt_discovery_registrations` (`brokerKey` TEXT NOT NULL, `topic` TEXT NOT NULL, `catalogKnown` INTEGER NOT NULL, PRIMARY KEY(`brokerKey`, `topic`))",
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `mqtt_discovery_components` (`brokerKey` TEXT NOT NULL, `topic` TEXT NOT NULL, `componentId` TEXT NOT NULL, `platform` TEXT NOT NULL, PRIMARY KEY(`brokerKey`, `topic`, `componentId`), FOREIGN KEY(`brokerKey`, `topic`) REFERENCES `mqtt_discovery_registrations`(`brokerKey`, `topic`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                    )
                }
            }

        // Room is built with the application context, never an activity or service.
        @SuppressLint("StaticFieldLeak")
        private var instance: WebviewKioskDatabase? = null
        @SuppressLint("StaticFieldLeak") private var owner: Context? = null

        @Synchronized
        fun get(context: Context): WebviewKioskDatabase {
            val app = context.applicationContext
            if (owner !== app || instance == null) {
                instance =
                    Room.databaseBuilder(
                            app,
                            WebviewKioskDatabase::class.java,
                            "webview_kiosk.db",
                        )
                        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                        .build()
                owner = app
            }
            return checkNotNull(instance)
        }

        // The production database remains open for the process lifetime.
        @VisibleForTesting(otherwise = VisibleForTesting.NONE)
        @Synchronized
        internal fun closeForTest(context: Context) {
            if (owner !== context.applicationContext) {
                return
            }
            val database = instance
            instance = null
            owner = null
            database?.close()
        }
    }
}
