package uk.nktnet.webviewkiosk.managers

import android.os.Bundle
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import uk.nktnet.webviewkiosk.config.BlockingRestrictionsShadow
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.config.HistoryTestApplication
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundClearHistoryCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundGoBackCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.data.history.HistoryStorage
import uk.nktnet.webviewkiosk.handlers.RemoteInboundHandler
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager.RemoteMessage.Source

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class RemoteMessageDispatchTest {
    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun clearHistoryRunsOnceWhenAnUnchangedRefreshOverlapsHistoryStartup() {
        checkHistoryStartup(Bundle(), expectedWrites = 1L)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun clearHistoryCannotUseAnApprovalRevokedDuringHistoryStartup() {
        val disabled =
            Bundle().apply {
                putBoolean(UserSettingsKeys.UnifiedPush.ENABLED, false)
            }
        checkHistoryStartup(disabled, expectedWrites = 0L)
    }

    private fun checkHistoryStartup(configuration: Bundle, expectedWrites: Long) =
        runBlocking {
            val app = RuntimeEnvironment.getApplication() as HistoryTestApplication
            HistoryStorage(app.historyDatabase.value)
                .replace(
                    listOf(
                        HistoryEntry("first", "https://example.com/first", 100),
                        HistoryEntry("second", "https://example.com/second", 200),
                    ),
                    1,
                )
            val store = ManagedRestrictions.get(app)
            val approval =
                RemoteMessageManager.CommandApproval(
                    app,
                    store.captureConfigurationApproval(),
                )
            // Hold only the initial history read. The command passes its
            // preflight checks and suspends inside the native handler.
            val worker = app.historyWorker
            val pending = ArrayDeque<Runnable>()
            app.historyWorker = Executor(pending::addLast)
            val command =
                try {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        RemoteInboundHandler.handleInboundCommand(
                            app,
                            InboundClearHistoryCommand(interact = false),
                            approval,
                        )
                    }
                } finally {
                    app.historyWorker = worker
                }
            val release = CountDownLatch(1)
            try {
                BlockingRestrictionsShadow.onRead = {
                    check(release.await(10, TimeUnit.SECONDS))
                    configuration
                }
                store.requestRefresh()
                pending.single().run()
                // Give the command the next turn with history ready and
                // managed settings still pending.
                yield()
                val history = SystemSettings(app).history.state
                assertTrue(command.isActive)
                assertFalse(store.isCurrent)
                assertEquals(2, history.value.count)
                val revision = history.value.revision
                release.countDown()
                withTimeout(5.seconds) { command.join() }
                assertEquals(revision + expectedWrites, history.value.revision)
                assertEquals(2 - expectedWrites.toInt(), history.value.count)
                assertEquals("second", history.value.current?.id)
            } finally {
                release.countDown()
                command.cancel()
                BlockingRestrictionsShadow.onRead = null
            }
        }

    @Test
    fun commandsRunInSubmissionOrderAndFlowObservesCompletedUiWork() = runBlocking {
        val events = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val unregister =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = { true },
                handle = { command, _ ->
                    if (command.messageId == "first") {
                        firstStarted.complete(Unit)
                        finishFirst.await()
                    }
                    events.add("handled:${command.messageId}")
                },
            )
        val collector =
            launch(Dispatchers.Unconfined) {
                RemoteMessageManager.commandsFlow.take(3).collect { message ->
                    events.add("observed:${message.message.messageId}")
                }
            }

        try {
            for (id in listOf("first", "second", "third")) {
                RemoteMessageManager.emitCommand(
                    InboundGoBackCommand(messageId = id, interact = false),
                    Source.UNIFIEDPUSH,
                )
            }
            awaitDispatch(firstStarted)
            assertEquals(emptyList<String>(), events)
            finishFirst.complete(Unit)
            awaitDispatch(collector)

            assertEquals(
                listOf(
                    "handled:first",
                    "observed:first",
                    "handled:second",
                    "observed:second",
                    "handled:third",
                    "observed:third",
                ),
                events,
            )
        } finally {
            finishFirst.complete(Unit)
            unregister()
            collector.cancel()
        }
    }

    @Test
    fun handlerFailureReportsErrorWithoutDroppingSubsequentCommands() = runBlocking {
        val events = mutableListOf<String>()
        val unregister =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = { true },
                handle = { command, _ ->
                    if (command.messageId == "broken") {
                        throw IllegalStateException("simulated failure")
                    }
                    events.add("handled:${command.messageId}")
                },
            )
        val collector =
            launch(Dispatchers.Unconfined) {
                RemoteMessageManager.commandsFlow.take(2).collect { message ->
                    events.add("observed:${message.message.messageId}")
                }
            }

        try {
            RemoteMessageManager.emitCommand(
                InboundGoBackCommand(messageId = "broken", interact = false),
                Source.UNIFIEDPUSH,
                onFailure = { failure -> events.add("failed:${failure.message}") },
            )
            RemoteMessageManager.emitCommand(
                InboundGoBackCommand(messageId = "next", interact = false),
                Source.UNIFIEDPUSH,
            )
            awaitDispatch(collector)

            assertEquals(
                listOf(
                    "failed:simulated failure",
                    "observed:broken",
                    "handled:next",
                    "observed:next",
                ),
                events,
            )
        } finally {
            unregister()
            collector.cancel()
        }
    }

    @Test
    fun activeScreenIsResolvedForEveryCommandNotAtRegistrationTime() = runBlocking {
        val handledBy = mutableListOf<String>()
        var firstIsActive = true
        val unregisterFirst =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = { firstIsActive },
                handle = { command, _ ->
                    handledBy.add("first:${command.messageId}")
                    firstIsActive = false
                },
            )
        val unregisterSecond =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = { true },
                handle = { command, _ ->
                    handledBy.add("second:${command.messageId}")
                },
            )
        val collector =
            launch(Dispatchers.Unconfined) {
                RemoteMessageManager.commandsFlow.take(2).collect {}
            }

        try {
            RemoteMessageManager.emitCommand(
                InboundGoBackCommand(messageId = "one", interact = false),
                Source.UNIFIEDPUSH,
            )
            RemoteMessageManager.emitCommand(
                InboundGoBackCommand(messageId = "two", interact = false),
                Source.UNIFIEDPUSH,
            )
            awaitDispatch(collector)

            assertEquals(listOf("first:one", "second:two"), handledBy)
        } finally {
            unregisterFirst()
            unregisterSecond()
            collector.cancel()
        }
    }

    @Test
    fun failedScreenEligibilityDoesNotHideTheNextActiveScreen() = runBlocking {
        val events = mutableListOf<String>()
        val unregisterStale =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = {
                    throw IllegalStateException("old screen unavailable")
                },
                handle = { command, _ -> events.add("stale:${command.messageId}") },
            )
        val unregisterActive =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = { true },
                handle = { command, _ -> events.add("active:${command.messageId}") },
            )
        val collector =
            launch(Dispatchers.Unconfined) {
                RemoteMessageManager.commandsFlow.take(1).collect {
                    events.add("observed:${it.message.messageId}")
                }
            }
        try {
            RemoteMessageManager.emitCommand(
                InboundGoBackCommand(messageId = "fallback", interact = false),
                Source.UNIFIEDPUSH,
                onFailure = { events.add("failure:${it.message}") },
            )
            awaitDispatch(collector)

            assertEquals(
                listOf(
                    "failure:old screen unavailable",
                    "active:fallback",
                    "observed:fallback",
                ),
                events,
            )
        } finally {
            unregisterStale()
            unregisterActive()
            collector.cancel()
        }
    }

    @Test
    fun unregisteredScreenDuringEligibilityIsNotAllowedToHandleTheCommand() =
        runBlocking {
            val events = mutableListOf<String>()
            var unregisterOld: (() -> Unit)? = null
            unregisterOld =
                RemoteMessageManager.registerWebViewCommandHandler(
                    canHandle = {
                        unregisterOld?.invoke()
                        true
                    },
                    handle = { command, _ ->
                        events.add("retired:${command.messageId}")
                    },
                )
            val unregisterActive =
                RemoteMessageManager.registerWebViewCommandHandler(
                    canHandle = { true },
                    handle = { command, _ ->
                        events.add("active:${command.messageId}")
                    },
                )
            val collector =
                launch(Dispatchers.Unconfined) {
                    RemoteMessageManager.commandsFlow.take(1).collect {
                        events.add("observed:${it.message.messageId}")
                    }
                }
            try {
                RemoteMessageManager.emitCommand(
                    InboundGoBackCommand(messageId = "replaced", interact = false),
                    Source.UNIFIEDPUSH,
                )
                awaitDispatch(collector)

                assertEquals(listOf("active:replaced", "observed:replaced"), events)
            } finally {
                unregisterOld.invoke()
                unregisterActive()
                collector.cancel()
            }
        }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun mqttClaimSurvivesAnUnchangedRefreshAsItLeavesTheMainThread() {
        checkMqttClaimAfterRefresh(Bundle(), accepted = true)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun mqttClaimRejectsAChangedPolicyAsItLeavesTheMainThread() {
        val disabled =
            Bundle().apply { putBoolean(UserSettingsKeys.Mqtt.ENABLED, false) }
        checkMqttClaimAfterRefresh(disabled, accepted = false)
    }

    private fun checkMqttClaimAfterRefresh(
        configuration: Bundle,
        accepted: Boolean,
    ) = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = ManagedRestrictions.get(app)
        store.awaitCurrent()
        val message =
            RemoteMessageManager.RemoteMessage(
                InboundSettingsMessage(messageId = "pending"),
                Source.MQTT,
                canDispatch = store.captureConfigurationApproval(),
            )
        val release = CountDownLatch(1)
        val selected = AtomicBoolean()
        val unregister =
            RemoteMessageManager.registerMqttHost(app) {
                // Invalidate the snapshot at the end of host selection, before
                // the collector resumes and claims this delivery.
                if (selected.compareAndSet(false, true)) {
                    store.requestRefresh()
                }
                true
            }
        try {
            BlockingRestrictionsShadow.onRead = {
                check(release.await(10, TimeUnit.SECONDS))
                configuration
            }
            val claim =
                async(start = CoroutineStart.UNDISPATCHED) {
                    message.claimMqttHost(app)
                }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
            assertTrue(selected.get())
            assertFalse(store.isCurrent)
            assertFalse(claim.isCompleted)
            release.countDown()
            awaitDispatch(claim)
            assertEquals(accepted, claim.await() === app)
            assertFalse(message.tryClaim())
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
            unregister()
        }
    }

    @Test
    fun mqttHostEligibilityFailureDoesNotSuppressNativeDispatchOrCompletion() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val events = mutableListOf<String>()
            val unregisterStale =
                RemoteMessageManager.registerMqttHost(context) {
                    throw IllegalStateException("old service unavailable")
                }
            val unregisterActive =
                RemoteMessageManager.registerMqttHost(context) {
                    events.add("current-host")
                    true
                }
            val collector =
                launch(Dispatchers.Unconfined) {
                    RemoteMessageManager.commandsFlow.take(1).collect {
                        events.add("observed:${it.message.messageId}")
                    }
                }
            try {
                RemoteMessageManager.emitCommand(
                    InboundGoBackCommand(messageId = "mqtt", interact = false),
                    Source.MQTT,
                    canDispatch = { true },
                    onFailure = { events.add("failure:${it.message}") },
                )
                awaitDispatch(collector)

                assertEquals(
                    listOf(
                        "failure:old service unavailable",
                        "current-host",
                        "observed:mqtt",
                    ),
                    events,
                )
            } finally {
                unregisterStale()
                unregisterActive()
                collector.cancel()
            }
        }

    @Test
    fun unregisteredMqttHostDuringEligibilityDoesNotWinSelection() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val events = mutableListOf<String>()
        var unregisterOld: (() -> Unit)? = null
        unregisterOld =
            RemoteMessageManager.registerMqttHost(context) {
                unregisterOld?.invoke()
                true
            }
        val unregisterActive =
            RemoteMessageManager.registerMqttHost(context) {
                events.add("current-host")
                true
            }
        val collector =
            launch(Dispatchers.Unconfined) {
                RemoteMessageManager.commandsFlow.take(1).collect {
                    events.add("observed:${it.message.messageId}")
                }
            }
        try {
            RemoteMessageManager.emitCommand(
                InboundGoBackCommand(messageId = "handoff", interact = false),
                Source.MQTT,
                canDispatch = { true },
            )
            awaitDispatch(collector)

            assertEquals(listOf("current-host", "observed:handoff"), events)
        } finally {
            unregisterOld.invoke()
            unregisterActive()
            collector.cancel()
        }
    }

    @Test
    fun throwingFailureObserverCannotStopCompletionOrNextTransportCommand() =
        runBlocking {
            val events = mutableListOf<String>()
            var failuresReported = 0
            val unregister =
                RemoteMessageManager.registerWebViewCommandHandler(
                    canHandle = { true },
                    handle = { command, _ ->
                        if (command.messageId == "broken") {
                            throw IllegalStateException("screen crashed")
                        }
                        events.add("handled:${command.messageId}")
                    },
                )
            val collector =
                launch(Dispatchers.Unconfined) {
                    RemoteMessageManager.commandsFlow.take(2).collect {
                        events.add("observed:${it.message.messageId}")
                    }
                }
            try {
                RemoteMessageManager.emitCommand(
                    InboundGoBackCommand(messageId = "broken", interact = false),
                    Source.MQTT,
                    canDispatch = { true },
                    onFailure = {
                        failuresReported++
                        throw IllegalStateException("failure observer retired")
                    },
                )
                RemoteMessageManager.emitCommand(
                    InboundGoBackCommand(messageId = "healthy", interact = false),
                    Source.UNIFIEDPUSH,
                )
                awaitDispatch(collector)

                assertEquals(1, failuresReported)
                assertEquals(
                    listOf("observed:broken", "handled:healthy", "observed:healthy"),
                    events,
                )
            } finally {
                unregister()
                collector.cancel()
            }
        }

    @Test
    fun queuedMqttCommandRechecksPolicyBeforeDispatchingToTheWebView() =
        runBlocking {
            val handled = mutableListOf<String?>()
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var mqttAllowed = true
            val unregister =
                RemoteMessageManager.registerWebViewCommandHandler({ true }) {
                    command,
                    _ ->
                    if (command.messageId == "blocker") {
                        started.complete(Unit)
                        finish.await()
                    }
                    handled.add(command.messageId)
                }
            val observed = mutableListOf<String?>()
            val collector =
                launch(Dispatchers.Unconfined) {
                    RemoteMessageManager.commandsFlow.take(2).collect {
                        observed.add(it.message.messageId)
                    }
                }
            try {
                RemoteMessageManager.emitCommand(
                    InboundGoBackCommand(messageId = "blocker", interact = false),
                    Source.UNIFIEDPUSH,
                )
                awaitDispatch(started)
                RemoteMessageManager.emitCommand(
                    InboundGoBackCommand(messageId = "queued", interact = false),
                    Source.MQTT,
                    canDispatch = { mqttAllowed },
                )
                mqttAllowed = false
                RemoteMessageManager.emitCommand(
                    InboundGoBackCommand(messageId = "marker", interact = false),
                    Source.UNIFIEDPUSH,
                )
                finish.complete(Unit)
                awaitDispatch(collector)
                assertEquals(listOf("blocker", "marker"), handled)
                assertEquals(handled, observed)
            } finally {
                finish.complete(Unit)
                unregister()
                collector.cancel()
            }
        }

    @Test
    fun dispatchApprovalRechecksSourceAndHandlerAfterSuspension() = runBlocking {
        val sourceAllowed = AtomicBoolean(true)
        val started = CompletableDeferred<() -> Boolean>()
        val finish = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Boolean>()
        val unregister =
            RemoteMessageManager.registerWebViewCommandHandler({ true }) {
                _,
                canDispatch ->
                started.complete(canDispatch)
                finish.await()
                completed.complete(canDispatch())
            }
        try {
            RemoteMessageManager.emitCommand(
                InboundGoBackCommand(messageId = "suspending", interact = false),
                Source.MQTT,
                canDispatch = sourceAllowed::get,
            )
            awaitDispatch(started)
            val approval = started.await()
            sourceAllowed.set(false)
            assertFalse(approval())
            sourceAllowed.set(true)
            unregister()
            assertFalse(approval())
            finish.complete(Unit)
            awaitDispatch(completed)
            assertFalse(completed.await())
        } finally {
            finish.complete(Unit)
            unregister()
        }
    }

    private suspend fun awaitDispatch(collector: Job) {
        withTimeout(5.seconds) {
            // Each command may resume the next mutex waiter on a background
            // dispatcher.
            // Pump the main looper repeatedly so queued follow-up commands cannot
            // stall.
            while (!collector.isCompleted) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10.milliseconds)
            }
            collector.join()
        }
    }
}
