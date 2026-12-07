package uk.nktnet.webviewkiosk.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import uk.nktnet.webviewkiosk.data.history.HistoryDao
import uk.nktnet.webviewkiosk.data.history.HistoryMetadata
import uk.nktnet.webviewkiosk.data.history.HistoryRow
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
        ],
    version = 3,
    exportSchema = false,
)
internal abstract class WebviewKioskDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao

    abstract fun sitePermissionDao(): SitePermissionDao

    abstract fun mutualTlsAliasDao(): MutualTlsAliasDao

    abstract fun legacyImportDao(): LegacyImportDao

    companion object {
        internal val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `site_permissions` (`origin` TEXT NOT NULL, `resource` TEXT NOT NULL, PRIMARY KEY(`origin`, `resource`))"
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `legacy_imports` (`name` TEXT NOT NULL, PRIMARY KEY(`name`))"
                    )
                }
            }

        internal val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `mutual_tls_aliases` (`siteKey` TEXT NOT NULL, `alias` TEXT NOT NULL, PRIMARY KEY(`siteKey`))"
                    )
                }
            }

        private var instance: WebviewKioskDatabase? = null
        private var owner: Context? = null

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
                        .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                        .build()
                owner = app
            }
            return checkNotNull(instance)
        }
    }
}
