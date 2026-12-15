package uk.nktnet.webviewkiosk.managers

import android.os.Looper
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundGoBackCommand
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager.RemoteMessage.Source

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class RemoteMessageDispatchTest {
    @Test
    fun commandsRunInSubmissionOrderAndFlowObservesCompletedUiWork() = runBlocking {
        val events = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val unregister =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = { true },
                handle = { command ->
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
                handle = { command ->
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
                handle = {
                    handledBy.add("first:${it.messageId}")
                    firstIsActive = false
                },
            )
        val unregisterSecond =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = { true },
                handle = { handledBy.add("second:${it.messageId}") },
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
                handle = { events.add("stale:${it.messageId}") },
            )
        val unregisterActive =
            RemoteMessageManager.registerWebViewCommandHandler(
                canHandle = { true },
                handle = { events.add("active:${it.messageId}") },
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
                    handle = { events.add("retired:${it.messageId}") },
                )
            val unregisterActive =
                RemoteMessageManager.registerWebViewCommandHandler(
                    canHandle = { true },
                    handle = { events.add("active:${it.messageId}") },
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
    fun mqttHostEligibilityFailureDoesNotSuppressNativeDispatchOrCompletion() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val events = mutableListOf<String>()
            val unregisterStale =
                RemoteMessageManager.registerMqttCommandHost(context) {
                    throw IllegalStateException("old service unavailable")
                }
            val unregisterActive =
                RemoteMessageManager.registerMqttCommandHost(context) {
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
            RemoteMessageManager.registerMqttCommandHost(context) {
                unregisterOld?.invoke()
                true
            }
        val unregisterActive =
            RemoteMessageManager.registerMqttCommandHost(context) {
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
                    handle = { command ->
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
                    if (it.messageId == "blocker") {
                        started.complete(Unit)
                        finish.await()
                    }
                    handled.add(it.messageId)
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
