package uk.nktnet.webviewkiosk.data.history

import android.content.SharedPreferences
import java.io.InputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeToSequence
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.decodeLegacyPreference
import uk.nktnet.webviewkiosk.data.importLegacyPreference
import uk.nktnet.webviewkiosk.data.isLegacyPreferenceUnreadable
import uk.nktnet.webviewkiosk.data.removeLegacyPreference

internal class HistoryStorage(private val database: WebviewKioskDatabase) {
    private val dao = database.historyDao()
    private val legacyJson = Json { ignoreUnknownKeys = true }

    @OptIn(ExperimentalSerializationApi::class)
    fun initialise(prefs: SharedPreferences): HistorySnapshot {
        database.importLegacyPreference(
            prefs,
            HISTORY_STACK,
            HISTORY_INDEX,
            initialiseEmpty = { importEntries(emptySequence(), -1) },
        ) {
            if (dao.metadata() == null) {
                val requestedIndex =
                    try {
                        prefs.getInt(HISTORY_INDEX, -1)
                    } catch (_: ClassCastException) {
                        -1
                    }
                decodeLegacyPreference {
                    val raw = prefs.getString(HISTORY_STACK, null)
                    if (raw == null) {
                        importEntries(emptySequence(), requestedIndex)
                    } else {
                        // Stream entries in batches from the preference string.
                        LegacyHistoryInputStream(raw).use { stream ->
                            val entries =
                                legacyJson.decodeToSequence<HistoryEntry>(
                                    stream,
                                    DecodeSequenceMode.ARRAY_WRAPPED,
                                )
                            importEntries(entries, requestedIndex)
                        }
                    }
                }
            }
        }
        return readSnapshot()
    }

    fun clearLegacy(prefs: SharedPreferences): Boolean =
        (!prefs.contains(HISTORY_STACK) &&
            !prefs.contains(HISTORY_INDEX) &&
            !database.isLegacyPreferenceUnreadable(HISTORY_STACK)) ||
            removeLegacyPreference(prefs, HISTORY_STACK, HISTORY_INDEX)

    private fun importEntries(entries: Sequence<HistoryEntry>, requestedIndex: Int) {
        var count = 0
        entries.chunked(256).forEach { batch ->
            dao.insertBatch(
                batch.map { entry ->
                    HistoryRow(
                        (count++).toLong(),
                        entry.id,
                        entry.url,
                        entry.visitedAt,
                    )
                }
            )
        }
        val index = requestedIndex.coerceIn(-1, count - 1)
        dao.putMetadata(
            HistoryMetadata(
                currentPosition = index.takeIf { it >= 0 }?.toLong(),
                currentIndex = index,
                count = count,
            )
        )
    }

    fun readSnapshot(): HistorySnapshot {
        val metadata = checkNotNull(dao.metadata())
        return HistorySnapshot(
            current = metadata.currentPosition?.let(dao::atPosition)?.let(::readRow),
            index = metadata.currentIndex,
            count = metadata.count,
            ready = true,
            firstWhenUnselected =
                if (metadata.currentPosition == null && metadata.count > 0) {
                    dao.page(0, 1).firstOrNull()?.let(::readRow)
                } else {
                    null
                },
        )
    }

    fun page(offset: Int, limit: Int): List<HistoryPreview> = dao.page(offset, limit)

    fun matchingRow(preview: HistoryPreview): HistoryPreview? =
        dao.atPosition(preview.position)?.takeIf { it.id == preview.id }

    fun readRow(preview: HistoryPreview): HistoryRow {
        // A supported data URL can exceed Android's CursorWindow. Fetch a full
        // URL through a scalar statement only when it is needed.
        val url =
            database.openHelper.readableDatabase
                .compileStatement(
                    "SELECT url FROM history_entries WHERE position = ?"
                )
                .use {
                    it.bindLong(1, preview.position)
                    checkNotNull(it.simpleQueryForString())
                }
        return HistoryRow(preview.position, preview.id, url, preview.visitedAt)
    }

    fun find(snapshot: HistorySnapshot, index: Int): HistoryRow? {
        val current = snapshot.current
        if (current != null && index == snapshot.index) {
            return current
        }
        val preview =
            when {
                current != null && index == snapshot.index - 1 ->
                    dao.previous(current.position)
                current != null && index == snapshot.index + 1 ->
                    dao.next(current.position)
                else -> dao.page(index, 1).firstOrNull()
            }
        return preview?.let(::readRow)
    }

    fun write(snapshot: HistorySnapshot, mutation: HistoryDao.() -> Unit) {
        database.runInTransaction {
            dao.mutation()
            dao.putMetadata(
                HistoryMetadata(
                    currentPosition = snapshot.current?.position,
                    currentIndex = snapshot.index,
                    count = snapshot.count,
                )
            )
        }
    }

    // Used by the legacy import tests and navigation fixtures to seed a whole stack.
    internal fun replace(entries: List<HistoryEntry>, index: Int): HistorySnapshot {
        database.runInTransaction {
            dao.deleteAll()
            importEntries(entries.asSequence(), index)
        }
        return readSnapshot()
    }

    private companion object {
        const val HISTORY_STACK = "history_stack"
        const val HISTORY_INDEX = "history_index"
    }
}

/**
 * Encode the legacy preference incrementally rather than copying the entire JSON
 * string to UTF-8.
 */
private class LegacyHistoryInputStream(private val text: String) : InputStream() {
    private var charOffset = 0
    private var bytes = ByteArray(0)
    private var byteOffset = 0

    private fun refill(): Boolean {
        if (byteOffset < bytes.size) {
            return true
        }
        if (charOffset == text.length) {
            return false
        }
        var end = minOf(charOffset + 8192, text.length)
        if (
            end < text.length &&
                Character.isHighSurrogate(text[end - 1]) &&
                Character.isLowSurrogate(text[end])
        ) {
            end++
        }
        bytes = text.substring(charOffset, end).toByteArray(Charsets.UTF_8)
        charOffset = end
        byteOffset = 0
        return true
    }

    override fun read(): Int =
        if (refill()) {
            bytes[byteOffset++].toInt() and 0xff
        } else {
            -1
        }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || offset > buffer.size - length) {
            throw IndexOutOfBoundsException()
        }
        if (length == 0) {
            return 0
        }
        if (!refill()) {
            return -1
        }
        val count = minOf(length, bytes.size - byteOffset)
        bytes.copyInto(buffer, offset, byteOffset, byteOffset + count)
        byteOffset += count
        return count
    }
}
