package uk.nktnet.webviewkiosk.data.history

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import uk.nktnet.webviewkiosk.config.HistoryEntry

@Entity(tableName = "history_entries")
internal data class HistoryRow(
    @PrimaryKey val position: Long,
    val id: String,
    val url: String,
    val visitedAt: Long,
) {
    fun entry() = HistoryEntry(id, url, visitedAt)
}

// The presence of this singleton also records completion of legacy import.
@Entity(tableName = "history_state")
internal data class HistoryMetadata(
    @PrimaryKey val singleton: Int = 0,
    val currentPosition: Long?,
    val currentIndex: Int,
    val count: Int,
)

@Dao
internal interface HistoryDao {
    @Query("SELECT * FROM history_state WHERE singleton = 0")
    fun metadata(): HistoryMetadata?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putMetadata(metadata: HistoryMetadata)

    @Query("SELECT * FROM history_entries WHERE position = :position")
    fun atPosition(position: Long): HistoryRow?

    @Query(
        "SELECT * FROM history_entries ORDER BY position LIMIT :limit OFFSET :offset"
    )
    fun page(offset: Int, limit: Int): List<HistoryRow>

    @Query(
        "SELECT * FROM history_entries WHERE position < :position ORDER BY position DESC LIMIT 1"
    )
    fun previous(position: Long): HistoryRow?

    @Query(
        "SELECT * FROM history_entries WHERE position > :position ORDER BY position LIMIT 1"
    )
    fun next(position: Long): HistoryRow?

    @Insert fun insert(row: HistoryRow)

    @Insert fun insertBatch(rows: List<HistoryRow>)

    @Query("UPDATE history_entries SET url = :url WHERE position = :position")
    fun replaceUrl(position: Long, url: String)

    @Query("DELETE FROM history_entries WHERE position > :position")
    fun truncateAfter(position: Long)

    @Query("DELETE FROM history_entries WHERE position = :position")
    fun delete(position: Long)

    @Query("DELETE FROM history_entries WHERE position != :position")
    fun keepOnly(position: Long)

    @Query("DELETE FROM history_entries") fun deleteAll()
}

@Database(
    entities = [HistoryRow::class, HistoryMetadata::class],
    version = 1,
    exportSchema = false,
)
internal abstract class HistoryDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao

    companion object {
        fun open(context: Context): HistoryDatabase =
            Room.databaseBuilder(
                    context,
                    HistoryDatabase::class.java,
                    "webview_kiosk.db",
                )
                .build()
    }
}
