package uk.nktnet.webviewkiosk.managers

import android.content.Context
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundRequestMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.handlers.RemoteInboundHandler

object RemoteMessageManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commandsMutex = Mutex()
    private val settingsMutex = Mutex()
    private val settingsAppliedMutex = Mutex()
    private val requestsMutex = Mutex()

    private data class MqttCommandHost(
        val context: Context,
        val canHandle: () -> Boolean,
    )

    private data class WebViewCommandHandler(
        val canHandle: () -> Boolean,
        val handle: suspend (InboundCommandMessage, () -> Boolean) -> Unit,
    )

    private val mqttCommandHosts = CopyOnWriteArrayList<MqttCommandHost>()
    private val webViewCommandHandlers =
        CopyOnWriteArrayList<WebViewCommandHandler>()

    data class RemoteMessage<T>(
        val message: T,
        val source: Source,
        internal val mqttRequestSession: MqttManager.RequestSession? = null,
        private val canDispatch: () -> Boolean = { true },
    ) {
        enum class Source {
            MQTT,
            UNIFIEDPUSH,
        }

        private val claimed = AtomicBoolean(false)

        // Activity/service collectors share this claim for settings and requests.
        fun tryClaim(): Boolean = canDispatch() && claimed.compareAndSet(false, true)

        // A resume can invalidate the snapshot between broker acceptance and
        // collection. Keep the FIFO slot, then recheck the host and the original
        // session before either collector takes ownership.
        internal suspend fun tryClaimMqtt(
            context: Context,
            canHandle: () -> Boolean,
        ): Boolean {
            if (source != Source.MQTT || claimed.get()) {
                return false
            }
            val restrictions = ManagedRestrictions.get(context)
            if (!restrictions.isCurrent && !restrictions.awaitCurrentForPolicy()) {
                return false
            }
            return canHandle() && tryClaim()
        }
    }

    val commandsFlow: SharedFlow<RemoteMessage<InboundCommandMessage>>
        field =
            MutableSharedFlow<RemoteMessage<InboundCommandMessage>>(
                extraBufferCapacity = 100,
            )

    val settingsFlow: SharedFlow<RemoteMessage<InboundSettingsMessage>>
        field =
            MutableSharedFlow<RemoteMessage<InboundSettingsMessage>>(
                extraBufferCapacity = 100,
            )

    val settingsAppliedFlow: SharedFlow<RemoteMessage<InboundSettingsMessage>>
        field =
            MutableSharedFlow<RemoteMessage<InboundSettingsMessage>>(
                extraBufferCapacity = 100,
            )

    val requestsFlow: SharedFlow<RemoteMessage<InboundRequestMessage>>
        field =
            MutableSharedFlow<RemoteMessage<InboundRequestMessage>>(
                extraBufferCapacity = 100,
            )

    fun registerMqttCommandHost(
        context: Context,
        canHandle: () -> Boolean,
    ): () -> Unit {
        val host = MqttCommandHost(context.applicationContext, canHandle)
        mqttCommandHosts.add(host)
        return { mqttCommandHosts.remove(host) }
    }

    fun registerWebViewCommandHandler(
        canHandle: () -> Boolean,
        handle: suspend (InboundCommandMessage, () -> Boolean) -> Unit,
    ): () -> Unit {
        val handler = WebViewCommandHandler(canHandle, handle)
        webViewCommandHandlers.add(handler)
        return { webViewCommandHandlers.remove(handler) }
    }

    // A resume can invalidate the snapshot while an accepted push waits for
    // its turn, a worker, or history. Keep its FIFO slot and check the original
    // approval before continuing. A timeout or rejection ends this command.
    internal class CommandApproval(
        context: Context?,
        val canDispatch: () -> Boolean,
    ) {
        private val restrictions = context?.let { ManagedRestrictions.get(it) }
        private var rejected = false

        suspend fun awaitCurrent(): Boolean {
            if (!rejected) {
                val ready =
                    restrictions == null ||
                        restrictions.isCurrent ||
                        restrictions.awaitCurrentForPolicy()
                rejected = !ready || !canDispatch()
            }
            return !rejected
        }
    }

    fun emitCommand(
        command: InboundCommandMessage,
        source: RemoteMessage.Source,
        context: Context? = null,
        canDispatch: () -> Boolean = { source != RemoteMessage.Source.MQTT },
        onFailure: ((Exception) -> Unit)? = null,
    ) {
        val appContext = context?.applicationContext
        val approval = CommandApproval(appContext, canDispatch)

        // Queue before dispatching, and hold the FIFO slot through native and UI
        // execution.
        // The process scope keeps pending commands alive if a connector callback
        // ends.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            commandsMutex.withLock {
                withContext(Dispatchers.Main) {
                    if (!approval.awaitCurrent()) {
                        return@withContext
                    }
                    // MQTT supplies its application context for policy checks.
                    // Only a live activity or service can host its native work.
                    var nativeContext = appContext.takeUnless {
                        source == RemoteMessage.Source.MQTT
                    }

                    fun reportFailure(e: Exception) {
                        Log.e(
                            javaClass.simpleName,
                            "Failed to handle $source command",
                            e,
                        )
                        // A retired observer must not turn a handled command error
                        // into a
                        // dropped completion event or prevent the next queued
                        // command.
                        try {
                            if (onFailure != null) {
                                onFailure(e)
                            } else {
                                nativeContext?.let {
                                    ToastManager.show(
                                        it,
                                        "$source: failed to handle command.",
                                    )
                                }
                            }
                        } catch (reportError: Exception) {
                            Log.e(
                                javaClass.simpleName,
                                "Failed to report $source command error",
                                reportError,
                            )
                        }
                    }

                    if (
                        nativeContext == null && source == RemoteMessage.Source.MQTT
                    ) {
                        for (host in mqttCommandHosts) {
                            val eligible =
                                try {
                                    host.canHandle()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    reportFailure(e)
                                    false
                                }
                            // canHandle may synchronously unregister its
                            // activity/service.
                            if (eligible && mqttCommandHosts.contains(host)) {
                                nativeContext = host.context
                                break
                            }
                        }
                    }

                    try {
                        val selectedNativeContext = nativeContext
                        if (selectedNativeContext != null) {
                            withContext(Dispatchers.IO) {
                                RemoteInboundHandler.handleInboundCommand(
                                    selectedNativeContext,
                                    command,
                                    approval,
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        reportFailure(e)
                    }
                    if (!approval.awaitCurrent()) {
                        return@withContext
                    }
                    try {
                        // Resolve the active screen after native work, since it may
                        // have changed
                        // while device-owner initialization was suspended.
                        for (handler in webViewCommandHandlers) {
                            val eligible =
                                try {
                                    handler.canHandle()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    reportFailure(e)
                                    false
                                }
                            if (
                                eligible &&
                                    webViewCommandHandlers.contains(handler) &&
                                    canDispatch()
                            ) {
                                // The source may disconnect or the handler may
                                // be disposed while its policy worker runs.
                                handler.handle(command) {
                                    canDispatch() &&
                                        webViewCommandHandlers.contains(handler)
                                }
                                break
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        reportFailure(e)
                    }
                    // This flow is an observation of completed dispatch, not an
                    // execution queue.
                    commandsFlow.emit(RemoteMessage(command, source))
                }
            }
        }
    }

    fun emitSettings(
        settings: InboundSettingsMessage,
        source: RemoteMessage.Source,
        canDispatch: () -> Boolean = { true },
    ) {
        emitOrdered(
            settingsFlow,
            settingsMutex,
            RemoteMessage(settings, source, canDispatch = canDispatch),
        )
    }

    fun emitSettingsApplied(
        settings: InboundSettingsMessage,
        source: RemoteMessage.Source,
    ) {
        emitOrdered(
            settingsAppliedFlow,
            settingsAppliedMutex,
            RemoteMessage(settings, source),
        )
    }

    fun emitRequest(
        request: InboundRequestMessage,
        source: RemoteMessage.Source,
        mqttRequestSession: MqttManager.RequestSession? = null,
    ) {
        emitOrdered(
            requestsFlow,
            requestsMutex,
            RemoteMessage(request, source, mqttRequestSession) {
                MqttManager.isRequestSessionCurrent(mqttRequestSession)
            },
        )
    }

    private fun <T> emitOrdered(
        flow: MutableSharedFlow<T>,
        mutex: Mutex,
        message: T,
    ) {
        // Join this stream's FIFO queue before dispatching; other streams remain
        // independent.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            mutex.withLock {
                // Emit in a dispatched child so a busy subscriber cannot block the
                // callback.
                launch { flow.emit(message) }.join()
            }
        }
    }
}
