package uk.nktnet.webviewkiosk.data

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.util.Log
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.serialization.SerializationException

@Entity(tableName = "legacy_imports")
internal data class LegacyImport(@PrimaryKey val name: String)

@Dao
internal interface LegacyImportDao {
    @Query("SELECT EXISTS(SELECT 1 FROM legacy_imports WHERE name = :name)")
    fun imported(name: String): Boolean

    @Insert fun markImported(marker: LegacyImport)
}

internal class UnreadableLegacyPreference : IllegalStateException()

internal inline fun <T> decodeLegacyPreference(read: () -> T): T =
    try {
        read()
    } catch (_: SerializationException) {
        throw UnreadableLegacyPreference()
    } catch (_: ClassCastException) {
        throw UnreadableLegacyPreference()
    }

private fun WebviewKioskDatabase.isLegacyPreferenceUnreadable(key: String): Boolean =
    legacyImportDao().imported("unreadable:$key")

internal fun WebviewKioskDatabase.importLegacyPreference(
    prefs: SharedPreferences,
    key: String,
    relatedKey: String? = null,
    initialiseEmpty: () -> Unit = {},
    load: () -> Unit,
) {
    val imports = legacyImportDao()
    try {
        runInTransaction {
            if (!imports.imported(key)) {
                load()
                imports.markImported(LegacyImport(key))
            }
        }
    } catch (_: UnreadableLegacyPreference) {
        // The failed transaction rolled back any batches. Preserve the legacy
        // value and let this installation start recording fresh data.
        runInTransaction {
            if (!imports.imported(key)) {
                initialiseEmpty()
                imports.markImported(LegacyImport("unreadable:$key"))
                imports.markImported(LegacyImport(key))
            }
        }
        Log.w("LegacyPreferenceImport", "Unreadable legacy preference: $key")
    }
    if (
        !isLegacyPreferenceUnreadable(key) &&
            (prefs.contains(key) ||
                (relatedKey != null && prefs.contains(relatedKey))) &&
            !removeLegacyPreference(prefs, key, relatedKey)
    ) {
        Log.w("LegacyPreferenceImport", "Legacy preference cleanup failed: $key")
    }
}

// A failed commit can remove keys from memory while leaving them on disk.
// Explicit clears must commit even when those keys are absent in memory.
@SuppressLint("UseKtx")
internal fun removeLegacyPreference(
    prefs: SharedPreferences,
    key: String,
    relatedKey: String? = null,
): Boolean {
    val editor = prefs.edit().remove(key)
    relatedKey?.let(editor::remove)
    return editor.commit()
}
