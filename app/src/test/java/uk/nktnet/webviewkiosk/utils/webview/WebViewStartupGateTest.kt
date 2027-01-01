package uk.nktnet.webviewkiosk.utils.webview

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewStartupGateTest {
    @Test
    fun warmupIncludesUiThreadTasksBeforeTheWebViewIsCreated() {
        val executor = Executor { it.run() }
        val config = webViewStartupConfig(executor)

        assertSame(executor, config.backgroundExecutor)
        assertTrue(config.shouldRunUiThreadStartUpTasks())
    }

    @Test
    fun startupBeginsOnlyOnceAndWaitsForTheCompletionCallback() = runBlocking {
        var completions = 0
        var callback: (() -> Unit)? = null
        val gate =
            WebViewStartupGate(
                beginStartup = {
                    completions++
                    callback = it
                },
            )

        repeat(4) { gate.start() }
        assertEquals(1, completions)
        assertFalse(gate.ready.value)
        val waiting = async { gate.awaitReady() }
        assertFalse(waiting.isCompleted)

        val finish = requireNotNull(callback)
        finish()
        waiting.await()
        assertTrue(gate.ready.value)
        finish() // Duplicate native completion is harmless.
        gate.start()
        assertEquals(1, completions)
    }

    @Test
    fun startupFailureFallsBackRatherThanStrandingTheUi() = runBlocking {
        val failures = mutableListOf<Exception>()
        val gate =
            WebViewStartupGate(
                beginStartup = {
                    throw IllegalStateException("No WebView provider")
                },
                onFailure = failures::add,
            )

        gate.start()
        gate.awaitReady()
        assertEquals(1, failures.size)
        assertTrue(gate.ready.value)
    }

    @Test
    fun missingProviderClassDoesNotCrashWarmup() {
        val gate =
            WebViewStartupGate(
                beginStartup = {
                    throw NoClassDefFoundError("Missing WebView implementation")
                },
            )
        gate.start()
        assertTrue(gate.ready.value)
    }

    @Test
    fun timeoutWaitsForQueuedProviderWorkAndNestedTasks() {
        val queue = ArrayDeque<Runnable>()
        val gate = WebViewStartupGate(beginStartup = {})
        val executor = gate.backgroundExecutor { queue.addLast(it) }
        gate.start()
        executor.execute {
            assertFalse(gate.ready.value)
            executor.execute { assertFalse(gate.ready.value) }
        }

        gate.complete()
        assertFalse(gate.ready.value)
        queue.removeFirst().run()
        assertFalse(gate.ready.value)
        queue.removeFirst().run()
        assertTrue(gate.ready.value)
    }

    @Test
    fun timeoutDoesNotBlockOrStartWebViewOverAnActiveWorker() {
        val pool = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = WebViewStartupGate(beginStartup = {})
        gate.start()
        try {
            gate.backgroundExecutor(pool).execute {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            gate.complete()
            assertFalse(gate.ready.value)
            release.countDown()
            pool.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(gate.ready.value)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun backgroundLinkageFailureUsesNormalCreationFallback() {
        val failures = mutableListOf<Exception>()
        val gate = WebViewStartupGate(beginStartup = {}, onFailure = failures::add)
        gate.start()
        val missing = NoClassDefFoundError("Missing provider component")
        gate.backgroundExecutor { it.run() }.execute { throw missing }
        assertSame(missing, failures.single().cause)
        assertTrue(gate.ready.value)
    }

    @Test
    fun providerLinkageFailureDuringSubmissionCannotStrandStartup() {
        lateinit var gate: WebViewStartupGate
        gate =
            WebViewStartupGate(
                beginStartup = {
                    gate
                        .backgroundExecutor {
                            throw NoClassDefFoundError("Missing dependency")
                        }
                        .execute {}
                },
            )
        gate.start()
        assertTrue(gate.ready.value)
    }

    @Test
    fun rejectedStartupSubmissionDoesNotLeavePhantomWork() {
        lateinit var gate: WebViewStartupGate
        gate =
            WebViewStartupGate(
                beginStartup = {
                    gate
                        .backgroundExecutor { throw RejectedExecutionException() }
                        .execute {}
                },
            )
        gate.start()
        assertTrue(gate.ready.value)
    }

    @Test
    fun concurrentCallersStillStartOnlyOneWarmup() {
        val starts = AtomicInteger()
        val gate = WebViewStartupGate(beginStartup = { starts.incrementAndGet() })
        val pool = Executors.newFixedThreadPool(6)
        val begin = CountDownLatch(1)
        val futures =
            (1..24).map {
                pool.submit {
                    begin.await()
                    gate.start()
                }
            }
        try {
            begin.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, starts.get())
            assertFalse(gate.ready.value)
            gate.complete()
            assertTrue(gate.ready.value)
        } finally {
            pool.shutdownNow()
        }
    }
}
