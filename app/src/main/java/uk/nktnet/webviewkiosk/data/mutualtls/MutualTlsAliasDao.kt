package uk.nktnet.webviewkiosk.data.mutualtls

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(tableName = "mutual_tls_aliases")
internal data class MutualTlsAliasRow(
    @PrimaryKey val siteKey: String,
    val alias: String,
)

@Dao
internal interface MutualTlsAliasDao {
    @Query("SELECT alias FROM mutual_tls_aliases WHERE siteKey = :siteKey")
    fun alias(siteKey: String): String?

    @Query("SELECT siteKey FROM mutual_tls_aliases") fun siteKeys(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(row: MutualTlsAliasRow)

    @Query(
        "DELETE FROM mutual_tls_aliases WHERE siteKey = :siteKey AND alias = :alias",
    )
    fun deleteIfMatching(siteKey: String, alias: String)

    @Query("DELETE FROM mutual_tls_aliases WHERE siteKey = :siteKey")
    fun delete(siteKey: String)

    @Query("DELETE FROM mutual_tls_aliases") fun clear()
}
