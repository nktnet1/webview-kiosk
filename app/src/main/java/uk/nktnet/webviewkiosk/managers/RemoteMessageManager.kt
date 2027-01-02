package uk.nktnet.webviewkiosk.managers

import android.app.Service
import android.content.Context
import android.util.Log
import androidx.annotation.MainThread
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundRequestMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundDisconnectingEvent.DisconnectCause
import uk.nktnet.webviewkiosk.handlers.RemoteInboundHandler
import uk.nktnet.webviewkiosk.services.MqttForegroundService

object RemoteMessageManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commandsMutex = Mutex()
    private val settingsMutex = Mutex()
    private val settingsAppliedMutex = Mutex()
    private val requestsMutex = Mutex()

    private class MqttHost(
        val context: Context,
        val canHandle: () -> Boolean,
    )

    private data class WebViewCommandHandler(
        val canHandle: () -> Boolean,
        val handle: suspend (InboundCommandMessage, () -> Boolean) -> Unit,
    )

    private val mqttHosts = CopyOnWriteArrayList<MqttHost>()
    private var mqttCollectors: CoroutineScope? = null
    @Volatile private var activityReplacement: Job? = null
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

        internal fun isApproved() = canDispatch()

        // Each envelope can be handled only once, even with overlapping observers.
        fun tryClaim(): Boolean = canDispatch() && claimed.compareAndSet(false, true)

        // Keep the FIFO slot through a policy refresh. An activity may have
        // handed off to a service while its main looper was busy.
        internal suspend fun claimMqttHost(context: Context): Context? {
            if (source != Source.MQTT || claimed.get()) {
                return null
            }
            val restrictions = ManagedRestrictions.get(context)
            while (true) {
                if (
                    !restrictions.isCurrent && !restrictions.awaitCurrentForPolicy()
                ) {
                    return null
                }
                // Only the service can be checked off the UI thread. A
                // service may also take over before the main looper runs.
                val host =
                    activeMqttHost(servicesOnly = true)
                        ?: withContext(Dispatchers.Main.immediate) {
                            awaitMqttHost()
                        }
                        ?: return null
                currentCoroutineContext().ensureActive()
                // A resume or teardown can race the return to this worker.
                // Keep the FIFO slot and recheck the original session here.
                if (!restrictions.isCurrent || !mqttHosts.contains(host)) {
                    continue
                }
                if (!restrictions.awaitApproval(canDispatch)) {
                    return null
                }
                if (mqttHosts.contains(host)) {
                    return host.context.takeIf { claimed.compareAndSet(false, true) }
                }
            }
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

    // A SharedFlow has no replay. Keep the same collectors until the last
    // host leaves so a handoff cannot lose queued deliveries or reorder them.
    @MainThread
    fun registerMqttHost(
        context: Context,
        canHandle: () -> Boolean,
    ): () -> Unit {
        val host = MqttHost(context, canHandle)
        mqttHosts.add(host)
        if (mqttCollectors == null) {
            val collectors = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            mqttCollectors = collectors
            startMqttCollectors(collectors, context.applicationContext)
        }
        return {
            if (mqttHosts.remove(host)) {
                stopIdleCollectors()
            }
        }
    }

    // Rotation keeps the socket open. Keep just the application collectors
    // until a started host can take over, without retaining the old activity.
    @MainThread
    internal fun beginActivityReplacement() {
        if (activityReplacement != null) {
            return
        }
        activityReplacement =
            scope.launch(Dispatchers.Main.immediate) {
                delay(5.seconds)
                activityReplacement = null
                stopIdleCollectors()
                if (
                    !MainActivity.hasStartedHost() &&
                        !MqttForegroundService.isHandlingMessages()
                ) {
                    MqttManager.disconnect(DisconnectCause.SYSTEM_ACTIVITY_STOPPED)
                }
            }
    }

    @MainThread
    internal fun mqttHostReady() {
        val timeout = activityReplacement ?: return
        activityReplacement = null
        timeout.cancel()
    }

    private fun stopIdleCollectors() {
        if (mqttHosts.isEmpty() && activityReplacement == null) {
            mqttCollectors?.cancel()
            mqttCollectors = null
        }
    }

    internal suspend fun awaitHandoff() {
        activityReplacement?.join()
    }

    @MainThread
    private suspend fun awaitMqttHost(
        onFailure: (Exception) -> Unit = { Log.e("MQTT", "Host check failed", it) },
    ): MqttHost? {
        while (true) {
            activeMqttHost(onFailure = onFailure)?.let {
                return it
            }
            val replacement = activityReplacement ?: return null
            replacement.join()
        }
    }

    private fun activeMqttHost(
        servicesOnly: Boolean = false,
        onFailure: (Exception) -> Unit = { Log.e("MQTT", "Host check failed", it) },
    ): MqttHost? = mqttHosts.firstOrNull { host ->
        if (servicesOnly && host.context !is Service) {
            return@firstOrNull false
        }
        try {
            // An eligibility check can unregister its own host.
            host.canHandle() && mqttHosts.contains(host)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailure(e)
            false
        }
    }

    private fun startMqttCollectors(collectors: CoroutineScope, context: Context) {
        collectors.launch(start = CoroutineStart.UNDISPATCHED) {
            settingsFlow.collect { settings ->
                if (settings.claimMqttHost(context) != null) {
                    val approved =
                        ManagedRestrictions.get(context)
                            .captureConfigurationApproval()
                    RemoteInboundHandler.handleInboundSettings(
                        context,
                        settings.message,
                        settings.source,
                    ) {
                        approved() && settings.isApproved()
                    }
                }
            }
        }
        collectors.launch(start = CoroutineStart.UNDISPATCHED) {
            requestsFlow.collect { request ->
                val host = request.claimMqttHost(context) ?: return@collect
                RemoteInboundHandler.handleInboundMqttRequest(host, request)
            }
        }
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
                rejected =
                    !(restrictions?.awaitApproval(canDispatch) ?: canDispatch())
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
                        nativeContext =
                            awaitMqttHost(onFailure = ::reportFailure)
                                ?.context
                                ?.applicationContext
                        if (!approval.awaitCurrent()) {
                            return@withContext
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
