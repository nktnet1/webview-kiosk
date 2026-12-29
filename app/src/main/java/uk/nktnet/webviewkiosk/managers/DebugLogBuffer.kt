package uk.nktnet.webviewkiosk.managers

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import uk.nktnet.webviewkiosk.utils.boundedTextPreview

/**
 * One bounded history for both late subscribers and live debug screens. Conflating
 * snapshots avoids queuing an emission coroutine for every message.
 */
internal class DebugLogBuffer<T>(private val textLength: (T) -> Int) {
    private val _entries = MutableStateFlow<List<T>>(emptyList())
    val entries = _entries.asStateFlow()

    fun append(entry: T) {
        val length = textLength(entry)
        if (length > MAX_HISTORY_CHARS) {
            return
        }
        _entries.update { previous ->
            // Keep the newest contiguous suffix. Compute both limits from the
            // same snapshot so concurrent appends and clears cannot skew a counter.
            var remaining = MAX_HISTORY_CHARS - length
            var start = previous.size
            val earliest = (previous.size - CAPACITY + 1).coerceAtLeast(0)
            while (start > earliest) {
                val size = textLength(previous[start - 1])
                if (size > remaining) {
                    break
                }
                remaining -= size
                start--
            }
            buildList(previous.size - start + 1) {
                addAll(previous.subList(start, previous.size))
                add(entry)
            }
        }
    }

    fun clear() {
        _entries.value = emptyList()
    }

    companion object {
        private const val CAPACITY = 100
        // Count UTF-16 code units without encoding or copying the strings.
        // Each history holds at most 256 KiB of text plus object overhead.
        const val MAX_HISTORY_CHARS = 128 * 1024
        const val MAX_MESSAGE_CHARS = 16 * 1024

        fun boundedTag(tag: String) = boundedTextPreview(tag, 128)

        fun boundedMessage(message: String?) = message?.let {
            boundedTextPreview(it, MAX_MESSAGE_CHARS)
        }

        fun boundedMessageId(messageId: String?) = messageId?.let {
            boundedTextPreview(it, 512)
        }
    }
}
