package uk.nktnet.webviewkiosk.managers

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugLogBufferTest {
    @Test
    fun retainsOnlyLatestHundredWithoutChangingPriorSnapshots() {
        val buffer = DebugLogBuffer<Int>()
        repeat(100) { buffer.append(it) }
        val firstSnapshot = buffer.entries.value

        repeat(250) { buffer.append(100 + it) }

        assertEquals((0 until 100).toList(), firstSnapshot)
        assertEquals((250 until 350).toList(), buffer.entries.value)
    }

    @Test
    fun clearIsImmediatelyVisibleAndLeavesNewMessagesIntact() {
        val buffer = DebugLogBuffer<String>()
        buffer.append("old")
        buffer.clear()
        assertTrue(buffer.entries.value.isEmpty())

        val longMessage = "full message".repeat(1_000)
        buffer.append(longMessage)
        assertEquals(listOf(longMessage), buffer.entries.value)
    }

    @Test
    fun slowCollectorNeverReplaysOldEventsAfterClear() = runBlocking {
        val buffer = DebugLogBuffer<Int>()
        buffer.append(-1)
        val releaseCollector = CompletableDeferred<Unit>()
        val nextSnapshot = CompletableDeferred<List<Int>>()
        var first = true
        val collector =
            launch(start = CoroutineStart.UNDISPATCHED) {
                buffer.entries.collect { entries ->
                    if (first) {
                        first = false
                        releaseCollector.await()
                    } else {
                        nextSnapshot.complete(entries)
                    }
                }
            }

        try {
            repeat(1_000) { buffer.append(it) }
            assertEquals((900 until 1_000).toList(), buffer.entries.value)
            buffer.clear()
            buffer.append(1_000)
            releaseCollector.complete(Unit)

            assertEquals(
                listOf(1_000),
                withTimeout(5.seconds) { nextSnapshot.await() },
            )
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun concurrentWritersDoNotLoseEntriesBelowCapacity() = runBlocking {
        val buffer = DebugLogBuffer<Int>()
        coroutineScope {
            repeat(4) { writer ->
                launch(Dispatchers.Default) {
                    repeat(20) { buffer.append(writer * 20 + it) }
                }
            }
        }

        assertEquals(80, buffer.entries.value.size)
        assertEquals((0 until 80).toSet(), buffer.entries.value.toSet())
    }
}
