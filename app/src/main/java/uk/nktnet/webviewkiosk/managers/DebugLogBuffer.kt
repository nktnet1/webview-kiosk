package uk.nktnet.webviewkiosk.managers

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One bounded history for both late subscribers and live debug screens.
 * Conflating snapshots avoids queuing an emission coroutine for every message.
 */
internal class DebugLogBuffer<T> {
    private val _entries = MutableStateFlow<List<T>>(emptyList())
    val entries = _entries.asStateFlow()

    fun append(entry: T) {
        _entries.update { previous ->
            val start = (previous.size - CAPACITY + 1).coerceAtLeast(0)
            buildList(previous.size - start + 1) {
                addAll(previous.subList(start, previous.size))
                add(entry)
            }
        }
    }

    fun clear() {
        _entries.value = emptyList()
    }

    private companion object {
        const val CAPACITY = 100
    }
}
