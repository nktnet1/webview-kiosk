package uk.nktnet.webviewkiosk.data.history

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.util.Log
import java.io.InputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeToSequence
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase

internal class HistoryStorage(private val database: WebviewKioskDatabase) {
    private val dao = database.historyDao()
    private val legacyJson = Json { ignoreUnknownKeys = true }

    // KTX edit discards the commit result needed to detect failed legacy cleanup.
    @SuppressLint("UseKtx")
    @OptIn(ExperimentalSerializationApi::class)
    fun initialise(prefs: SharedPreferences): HistorySnapshot {
        val snapshot =
            database.runInTransaction(
                java.util.concurrent.Callable {
                    if (dao.metadata() == null) {
                        val raw = prefs.getString("history_stack", null)
                        val requestedIndex = runCatching {
                            prefs.getInt("history_index", -1)
                        }
                            .getOrDefault(-1)
                        if (raw == null) {
                            importEntries(emptySequence(), requestedIndex)
                        } else {
                            // SharedPreferences already holds the JSON string.
                            // Stream entries
                            // in batches instead of creating a second, fully decoded
                            // list.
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
                    readSnapshot()
                }
            )
        // A process death between commit and cleanup cannot cause re-import.
        if (prefs.contains("history_stack") || prefs.contains("history_index")) {
            if (
                !prefs
                    .edit()
                    .remove("history_stack")
                    .remove("history_index")
                    .commit()
            ) {
                Log.w("HistoryStorage", "Legacy history cleanup failed")
            }
        }
        return snapshot
    }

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
            current = metadata.currentPosition?.let(dao::atPosition),
            index = metadata.currentIndex,
            count = metadata.count,
            ready = true,
            firstWhenUnselected =
                if (metadata.currentPosition == null && metadata.count > 0) {
                    dao.page(0, 1).firstOrNull()
                } else {
                    null
                },
        )
    }

    fun page(offset: Int, limit: Int): List<HistoryRow> = dao.page(offset, limit)

    fun find(snapshot: HistorySnapshot, index: Int): HistoryRow? {
        val current = snapshot.current
        return when {
            current != null && index == snapshot.index - 1 ->
                dao.previous(current.position)
            current != null && index == snapshot.index + 1 ->
                dao.next(current.position)
            current != null && index == snapshot.index -> current
            else -> dao.page(index, 1).firstOrNull()
        }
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
