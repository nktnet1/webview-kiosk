package uk.nktnet.webviewkiosk.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(tableName = "legacy_imports")
internal data class LegacyImport(@PrimaryKey val name: String)

@Dao
internal interface LegacyImportDao {
    @Query("SELECT EXISTS(SELECT 1 FROM legacy_imports WHERE name = :name)")
    fun imported(name: String): Boolean

    @Insert fun markImported(marker: LegacyImport)
}
