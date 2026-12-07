package uk.nktnet.webviewkiosk.data.permissions

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(tableName = "site_permissions", primaryKeys = ["origin", "resource"])
internal data class SitePermissionRow(val origin: String, val resource: String)

@Entity(tableName = "legacy_imports")
internal data class LegacyImport(@PrimaryKey val name: String)

@Dao
internal interface SitePermissionDao {
    @Query(
        "SELECT resource FROM site_permissions WHERE origin = :origin ORDER BY resource"
    )
    fun resources(origin: String): List<String>

    @Query("SELECT * FROM site_permissions ORDER BY origin, resource")
    fun all(): List<SitePermissionRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(rows: List<SitePermissionRow>)

    @Query(
        "DELETE FROM site_permissions WHERE origin = :origin AND resource = :resource"
    )
    fun delete(origin: String, resource: String)

    @Query("DELETE FROM site_permissions WHERE origin = :origin")
    fun deleteOrigin(origin: String)

    @Query("SELECT EXISTS(SELECT 1 FROM legacy_imports WHERE name = :name)")
    fun imported(name: String): Boolean

    @Insert fun markImported(marker: LegacyImport)
}
