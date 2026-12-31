package uk.nktnet.webviewkiosk.managers

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.MqttClientState
import com.hivemq.client.mqtt.MqttWebSocketConfig
import com.hivemq.client.mqtt.lifecycle.MqttDisconnectSource
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient
import com.hivemq.client.mqtt.mqtt5.message.disconnect.Mqtt5DisconnectReasonCode
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PayloadFormatIndicator
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult
import com.hivemq.client.mqtt.mqtt5.message.subscribe.suback.Mqtt5SubAck
import java.util.Date
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.jvm.optionals.getOrNull
import kotlin.text.Charsets.UTF_8
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.data.SystemInfo
import uk.nktnet.webviewkiosk.config.mqtt.HomeAssistantDiscovery
import uk.nktnet.webviewkiosk.config.mqtt.MqttConfig
import uk.nktnet.webviewkiosk.config.mqtt.MqttQosOption
import uk.nktnet.webviewkiosk.config.mqtt.MqttRetainHandlingOption
import uk.nktnet.webviewkiosk.config.mqtt.MqttVariableName
import uk.nktnet.webviewkiosk.config.option.LockStateType
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandJsonParser
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundErrorCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundErrorRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundLaunchablePackagesRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundLockTaskPackagesRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundRequestJsonParser
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundRequestMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundStatusRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSystemInfoRequest
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundAppBackgroundEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundAppForegroundEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundApplicationRestrictionsChangedEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundConnectedEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundDisconnectingEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundDisconnectingEvent.DisconnectCause
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundErrorResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundEventJsonParser
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundEventMessage
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundLaunchablePackagesResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundLockEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundLockTaskPackagesResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundPowerPluggedEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundPowerUnpluggedEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundResponseJsonParser
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundResponseMessage
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundScreenOffEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundScreenOnEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundSettingsResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundStatusResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundSystemInfoResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundUnlockEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundUrlChangedEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundUserPresentEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundVolumeChangedEvent
import uk.nktnet.webviewkiosk.utils.BaseJson
import uk.nktnet.webviewkiosk.utils.GlobalVariableResolver
import uk.nktnet.webviewkiosk.utils.WebviewKioskStatus
import uk.nktnet.webviewkiosk.utils.boundedTextPreview
import uk.nktnet.webviewkiosk.utils.getStatus
import uk.nktnet.webviewkiosk.utils.isValidMqttPublishTopic
import uk.nktnet.webviewkiosk.utils.isValidMqttSubscribeTopic
import uk.nktnet.webviewkiosk.utils.resolveMqttVariables
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup

data class MqttLogEntry(
    val timestamp: Date,
    val tag: String,
    val message: String?,
    val messageId: String?,
)

internal fun mqttLogTopic(topic: String) =
    "topic: ${boundedTextPreview(topic, 1_024)}"

object MqttManager {
    private const val DISCONNECT_EVENT_TIMEOUT_MS = 5_000L

    @Volatile private var client: Mqtt5AsyncClient? = null
    private var configurationError: String? = null
    @Volatile private lateinit var config: MqttConfig
    @Volatile private var clientVariables: Map<String, String> = emptyMap()
    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var effectiveSettings: UserSettings? = null

    private val enabledListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == UserSettingsKeys.Mqtt.ENABLED) {
                disconnectIfDisabled()
            }
        }

    private var restrictionBinding: AutoCloseable? = null

    private val scope = CoroutineScope(Dispatchers.Default)

    private val logHistory =
        DebugLogBuffer<MqttLogEntry> {
            it.tag.length +
                it.message.orEmpty().length +
                it.messageId.orEmpty().length
        }
    val debugLogs = logHistory.entries
    private val pendingCancelConnect: AtomicBoolean = AtomicBoolean(false)
    // A reconnect can reuse the same HiveMQ client while replacing its broker
    // session.
    // Late callbacks from the earlier session must not be treated as current.
    private val subscriptionEpoch = AtomicLong()
    private val deliveryOrder = Mutex()

    // HiveMQ retains the packet until the callback can run. Bound the backlog
    // by payload size as well as count, allowing one larger packet on its own.
    private object PendingDeliveries {
        private const val MAX_BYTES = 4 * 1024 * 1024
        private var count = 0
        private var bytes = 0L

        @Synchronized fun isEmpty() = count == 0

        @Synchronized
        fun reserve(size: Int): Boolean {
            if (count >= 100 || (count != 0 && bytes + size > MAX_BYTES)) {
                return false
            }
            count++
            bytes += size
            return true
        }

        @Synchronized
        fun release(size: Int) {
            count--
            bytes -= size
        }
    }

    internal val hasPendingDeliveries: Boolean
        get() = !PendingDeliveries.isEmpty()

    @Volatile private var homeAssistantSession: HomeAssistantMqttSession? = null

    class RequestSession
    internal constructor(
        internal val client: Mqtt5AsyncClient,
        internal val epoch: Long,
        internal val approved: () -> Boolean,
    )

    @SuppressLint("NewApi")
    private class DisconnectOperation(val client: Mqtt5AsyncClient) {
        val completion = CompletableFuture<Void>()
        val started = AtomicBoolean(false)
        @Volatile var allowServiceHandoff = true
    }

    @Volatile private var pendingDisconnect: DisconnectOperation? = null
    private var disconnectRequestId = 0L

    @Volatile
    internal var serviceStartGeneration = 0L
        private set

    @Volatile private var handoffGeneration = -1L
    private var serviceStartQueued = false
    private var startingService: (() -> Boolean)? = null

    // A new host can adopt the outstanding restart while its disconnect
    // finishes. Keep the original completion callbacks and a single CONNECT.
    private class RestartRequest(var requestId: Long) {
        var canStart: (() -> Boolean)? = null
        @Volatile
        var afterServiceStart: (() -> Unit)? = null
            private set

        private var startTimeout: Job? = null

        fun waitForService(awaitingDelivery: Boolean, resume: () -> Unit) {
            afterServiceStart = resume
            if (awaitingDelivery) {
                // An accepted intent might never be delivered. After delivery
                // the service owns the wait for managed settings.
                startTimeout = scope.launch {
                    delay(5.seconds)
                    synchronized(MqttManager) {
                        if (
                            pendingRestart === this@RestartRequest &&
                                startingService == null
                        ) {
                            resumeIfWaiting()
                        }
                    }
                }
            }
        }

        fun resumeIfWaiting() {
            val resume = afterServiceStart ?: return
            afterServiceStart = null
            startTimeout?.cancel()
            startTimeout = null
            resume()
        }
    }

    @Volatile private var pendingRestart: RestartRequest? = null

    private class ConnectionCheck(val job: Job, val forHost: Boolean)

    @Volatile private var connectionCheck: ConnectionCheck? = null

    private val hasPendingConnect: Boolean
        get() = connectionCheck != null || pendingRestart?.afterServiceStart != null

    @SuppressLint("NewApi")
    private var reconnectCancellation = CompletableFuture<Void>()

    private fun addDebugLog(
        tag: String,
        message: String? = null,
        messageId: String? = null,
    ) {
        logHistory.append(
            MqttLogEntry(
                Date(),
                DebugLogBuffer.boundedTag(tag),
                DebugLogBuffer.boundedMessage(message),
                DebugLogBuffer.boundedMessageId(messageId),
            ),
        )
    }

    val debugLogHistory: List<MqttLogEntry>
        get() = debugLogs.value

    // Keep enforcing managed and local changes when no activity is alive.
    // Called under the manager lock by updateConfig and connect.
    private fun observeEnablement(context: Context): UserSettings {
        val appContext = context.applicationContext
        effectiveSettings
            ?.takeIf { it.context === appContext }
            ?.let {
                return it
            }
        val settings = UserSettings(appContext)
        restrictionBinding?.close()
        restrictionBinding =
            ManagedRestrictions.get(appContext).observeChanges {
                disconnectIfDisabled()
            }
        appContext
            .getSharedPreferences(UserSettingsKeys.PREFS_NAME, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(enabledListener)
        effectiveSettings = settings
        return settings
    }

    @Synchronized
    private fun disconnectIfDisabled() {
        if (
            (client != null || connectionCheck != null) &&
                effectiveSettings?.mqttEnabled == false
        ) {
            disconnect(DisconnectCause.USER_INITIATED_SETTINGS_DISABLED)
        }
    }

    @Synchronized
    fun updateConfig(
        context: Context,
        rebuildClient: Boolean = true,
    ) {
        val userSettings = observeEnablement(context)
        if (!userSettings.mqttEnabled) {
            disconnectIfDisabled()
        }
        val existingClient = client
        if (
            rebuildClient &&
                (pendingDisconnect != null ||
                    (existingClient != null &&
                        existingClient.state != MqttClientState.DISCONNECTED))
        ) {
            // Keep the live client's configuration until an explicit
            // disconnect/restart.
            return
        }
        // Activity creation only needs the saved templates. Building the
        // transport here could synchronously initialise the WebView provider.
        clientVariables = emptyMap()
        config = readConfig(context, userSettings)
        if (rebuildClient) {
            client = null
            configurationError = null
        }
    }

    private fun readConfig(
        context: Context,
        userSettings: UserSettings,
    ): MqttConfig {
        val systemSettings = SystemSettings(context)
        val templates = userSettings.raw()
        return MqttConfig(
            appInstanceId = systemSettings.appInstanceId,
            enabled = userSettings.mqttEnabled,
            clientId = templates.mqttClientId,
            serverHost = userSettings.mqttServerHost,
            serverPort = userSettings.mqttServerPort,
            username = userSettings.mqttUsername,
            password = userSettings.mqttPassword,
            useTls = userSettings.mqttUseTls,
            cleanStart = userSettings.mqttCleanStart,
            keepAlive = userSettings.mqttKeepAlive,
            mqttConnectTimeout = userSettings.mqttConnectTimeout,
            socketConnectTimeout = userSettings.mqttSocketConnectTimeout,
            automaticReconnect = userSettings.mqttAutomaticReconnect,
            sessionExpiryInterval = userSettings.mqttSessionExpiryInterval,
            useWebSocket = userSettings.mqttUseWebSocket,
            webSocketServerPath = userSettings.mqttWebSocketServerPath,
            publishEventTopic = templates.mqttPublishEventTopic,
            publishEventQos = userSettings.mqttPublishEventQos,
            publishEventRetain = userSettings.mqttPublishEventRetain,
            publishResponseTopic = templates.mqttPublishResponseTopic,
            publishResponseQos = userSettings.mqttPublishResponseQos,
            publishResponseRetain = userSettings.mqttPublishResponseRetain,
            subscribeCommandTopic = templates.mqttSubscribeCommandTopic,
            subscribeCommandQos = userSettings.mqttSubscribeCommandQos,
            subscribeCommandRetainHandling =
                userSettings.mqttSubscribeCommandRetainHandling,
            subscribeCommandRetainAsPublished =
                userSettings.mqttSubscribeCommandRetainAsPublished,
            subscribeSettingsTopic = templates.mqttSubscribeSettingsTopic,
            subscribeSettingsQos = userSettings.mqttSubscribeSettingsQos,
            subscribeSettingsRetainHandling =
                userSettings.mqttSubscribeSettingsRetainHandling,
            subscribeSettingsRetainAsPublished =
                userSettings.mqttSubscribeSettingsRetainAsPublished,
            subscribeRequestTopic = templates.mqttSubscribeRequestTopic,
            subscribeRequestQos = userSettings.mqttSubscribeRequestQos,
            subscribeRequestRetainHandling =
                userSettings.mqttSubscribeRequestRetainHandling,
            subscribeRequestRetainAsPublished =
                userSettings.mqttSubscribeRequestRetainAsPublished,
            willTopic = templates.mqttWillTopic,
            willPayload = templates.mqttWillPayload,
            willQos = userSettings.mqttWillQos,
            willRetain = userSettings.mqttWillRetain,
            willMessageExpiryInterval = userSettings.mqttWillMessageExpiryInterval,
            willDelayInterval = userSettings.mqttWillDelayInterval,
            restrictionsReceiveMaximum = userSettings.mqttRestrictionsReceiveMaximum,
            restrictionsSendMaximum = userSettings.mqttRestrictionsSendMaximum,
            restrictionsMaximumPacketSize =
                userSettings.mqttRestrictionsMaximumPacketSize,
            restrictionsSendMaximumPacketSize =
                userSettings.mqttRestrictionsSendMaximumPacketSize,
            restrictionsTopicAliasMaximum =
                userSettings.mqttRestrictionsTopicAliasMaximum,
            restrictionsSendTopicAliasMaximum =
                userSettings.mqttRestrictionsSendTopicAliasMaximum,
            restrictionsRequestProblemInformation =
                userSettings.mqttRestrictionsRequestProblemInformation,
            restrictionsRequestResponseInformation =
                userSettings.mqttRestrictionsRequestResponseInformation,
            homeAssistantEnabled = userSettings.mqttHomeAssistantEnabled,
            homeAssistantDiscoveryPrefix =
                userSettings.mqttHomeAssistantDiscoveryPrefix,
            homeAssistantDeviceName = userSettings.mqttHomeAssistantDeviceName,
            homeAssistantStatusTopic = userSettings.mqttHomeAssistantStatusTopic,
        )
    }

    private fun MqttConfig.needsWebViewProvider(): Boolean {
        val placeholder = GlobalVariableResolver.userAgentToken
        return clientId.contains(placeholder) ||
            publishEventTopic.contains(placeholder) ||
            publishResponseTopic.contains(placeholder) ||
            subscribeCommandTopic.contains(placeholder) ||
            subscribeSettingsTopic.contains(placeholder) ||
            subscribeRequestTopic.contains(placeholder) ||
            (!homeAssistantEnabled &&
                (willTopic.contains(placeholder) ||
                    willPayload.contains(placeholder)))
    }

    @SuppressLint("NewApi")
    private fun buildClient(
        context: Context,
        config: MqttConfig,
        providerVariables: Map<String, String>,
        stopReconnect: CompletableFuture<Void>,
    ): Mqtt5AsyncClient {
        fun resolve(value: String) =
            resolveMqttVariables(
                context,
                value,
                config.username,
                config.appInstanceId,
                providerVariables,
            )

        require(
            !config.homeAssistantEnabled ||
                HomeAssistantDiscovery.isValidPrefix(
                    config.homeAssistantDiscoveryPrefix,
                ),
        ) {
            "Invalid Home Assistant discovery prefix."
        }
        lateinit var builtClient: Mqtt5AsyncClient
        var builder =
            MqttClient.builder()
                .useMqttVersion5()
                .serverHost(config.serverHost)
                .serverPort(config.serverPort)

        if (config.useWebSocket) {
            builder =
                builder.webSocketConfig(
                    MqttWebSocketConfig.builder()
                        .subprotocol("mqtt")
                        .serverPath(
                            config.webSocketServerPath.trim().let { path ->
                                if (path.startsWith("/")) {
                                    path
                                } else {
                                    "/$path"
                                }
                            },
                        )
                        .build(),
                )
        }

        if (config.useTls) {
            builder = builder.sslWithDefaultConfig()
        }

        if (config.clientId.isNotEmpty()) {
            builder = builder.identifier(resolve(config.clientId))
        }

        builder =
            if (config.username.isNotEmpty() && config.password.isNotEmpty()) {
                builder
                    .simpleAuth()
                    .username(config.username)
                    .password(UTF_8.encode(config.password))
                    .applySimpleAuth()
            } else if (config.username.isNotEmpty()) {
                builder.simpleAuth().username(config.username).applySimpleAuth()
            } else if (config.password.isNotEmpty()) {
                builder
                    .simpleAuth()
                    .password(UTF_8.encode(config.password))
                    .applySimpleAuth()
            } else {
                builder
            }

        val ha =
            if (config.homeAssistantEnabled) {
                HomeAssistantDiscovery(
                    config.appInstanceId,
                    config.homeAssistantDiscoveryPrefix,
                    config.homeAssistantStatusTopic,
                )
            } else {
                null
            }
        val willTopic = ha?.availabilityTopic ?: resolve(config.willTopic)
        require(isValidMqttPublishTopic(willTopic)) {
            "Invalid MQTT will topic after variable replacement."
        }
        var will =
            builder
                .willPublish()
                .topic(willTopic)
                .qos(
                    if (ha == null) {
                        config.willQos.toMqttQos()
                    } else {
                        MqttQosOption.AT_LEAST_ONCE.toMqttQos()
                    },
                )
                .retain(ha != null || config.willRetain)
                .delayInterval(
                    if (ha == null) {
                        config.willDelayInterval.toLong()
                    } else {
                        0L
                    },
                )
                .payloadFormatIndicator(Mqtt5PayloadFormatIndicator.UTF_8)
                .contentType("text/plain")
                .payload(
                    (if (ha == null) {
                            resolve(config.willPayload)
                        } else {
                            "offline"
                        })
                        .toByteArray(UTF_8),
                )
                .userProperties()
                .add("username", config.username)
                .add("appInstanceId", config.appInstanceId)
                .applyUserProperties()
        if (ha == null) {
            will =
                will.messageExpiryInterval(config.willMessageExpiryInterval.toLong())
        }
        builder = will.applyWillPublish()

        return builder
            .addConnectedListener { connectedContext ->
                val c = builtClient
                if (
                    c !== client ||
                        pendingCancelConnect.get() ||
                        !config.enabled ||
                        !UserSettings(context).mqttEnabled
                ) {
                    val operation = pendingDisconnect
                    if (operation != null && operation.client === c) {
                        disconnectClient(operation)
                    } else {
                        cancelConnectedClient(c)
                    }
                    return@addConnectedListener
                }
                // HiveMQ automatically restores registered subscriptions on
                // reconnect.
                // Advance only the acknowledgement generation; original message
                // callbacks remain valid for that restored broker session.
                val epoch = subscriptionEpoch.incrementAndGet()
                homeAssistantSession?.stop()
                homeAssistantSession =
                    HomeAssistantMqttSession(
                            context.applicationContext,
                            c,
                            config,
                            scope,
                            isActive = {
                                getReadyClient() === c &&
                                    subscriptionEpoch.get() == epoch
                            },
                            log = { tag, message -> addDebugLog(tag, message) },
                        )
                        .also { it.start() }
                addDebugLog(
                    "connect success",
                    "Client ID: ${connectedContext.clientConfig.clientIdentifier.getOrNull()}",
                )
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val status =
                        try {
                            getStatus(context)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            addDebugLog(
                                "Connected event status failed",
                                error.toString(),
                            )
                            return@launch
                        }
                    if (subscriptionEpoch.get() == epoch && getReadyClient() === c) {
                        publishEventMessage(
                            c,
                            OutboundConnectedEvent(
                                messageId = UUID.randomUUID().toString(),
                                username = config.username,
                                appInstanceId = config.appInstanceId,
                                data = status,
                            ),
                        )
                    }
                }
            }
            .addDisconnectedListener { disconnectedContext ->
                homeAssistantSession
                    ?.takeIf { it.client === builtClient }
                    ?.let {
                        it.stop()
                        homeAssistantSession = null
                    }
                if (builtClient !== client) {
                    disconnectedContext.reconnector.reconnect(false)
                    return@addDisconnectedListener
                }
                if (pendingCancelConnect.get()) {
                    disconnectedContext.reconnector.reconnect(false)
                    return@addDisconnectedListener
                }
                if (
                    config.enabled &&
                        UserSettings(context).mqttEnabled &&
                        config.automaticReconnect &&
                        disconnectedContext.source != MqttDisconnectSource.USER
                ) {
                    val reconnectDelay = CompletableFuture<Boolean>()
                    val delayJob = scope.launch {
                        delay(
                            (Constants.MQTT_AUTO_RECONNECT_INTERVAL_SECONDS * 1_000L)
                                .milliseconds,
                        )
                        val allowed =
                            try {
                                verifyReconnect(context, builtClient)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                addDebugLog("reconnect failed", e.message)
                                false
                            }
                        reconnectDelay.complete(allowed)
                    }
                    val reconnectReady =
                        CompletableFuture.anyOf(reconnectDelay, stopReconnect)
                    reconnectReady.whenComplete { _, _ -> delayJob.cancel() }
                    disconnectedContext.reconnector.reconnectWhen(reconnectReady) {
                        allowed,
                        _ ->
                        // HiveMQ runs this callback on its event loop, where the
                        // reconnector may be updated before starting another
                        // attempt.
                        if (
                            allowed != true ||
                                builtClient !== client ||
                                pendingCancelConnect.get() ||
                                !ManagedRestrictions.get(context).isCurrent ||
                                effectiveSettings?.mqttEnabled != true
                        ) {
                            disconnectedContext.reconnector.reconnect(false)
                        }
                    }
                }

                val causeText = disconnectedContext.cause.message.orEmpty()
                val hint =
                    if (
                        causeText.contains(
                            "fixed header flags must be 0 but were 8",
                            ignoreCase = true,
                        )
                    ) {
                        "Hint: you may need to set 'MQTT -> Connection -> Use WebSocket' to true."
                    } else {
                        ""
                    }

                addDebugLog(
                    "disconnected",
                    """
                    source: ${disconnectedContext.source}
                    reconnect: ${disconnectedContext.reconnector.isReconnect}
                    cause: ${disconnectedContext.cause}

                    $hint
                    """
                        .trimIndent()
                        .trimEnd(),
                )
            }
            .transportConfig()
            .mqttConnectTimeout(config.mqttConnectTimeout.toLong(), TimeUnit.SECONDS)
            .socketConnectTimeout(
                config.socketConnectTimeout.toLong(),
                TimeUnit.SECONDS,
            )
            .applyTransportConfig()
            .buildAsync()
            .also { builtClient = it }
    }

    // A reconnect reuses HiveMQ subscriptions only when the client still
    // matches the effective settings. A stop cancels this wait via stopReconnect.
    private suspend fun verifyReconnect(
        context: Context,
        previous: Mqtt5AsyncClient,
    ): Boolean {
        val restrictions = ManagedRestrictions.get(context)
        val revision = restrictions.requestDeliveryCheck()
        while (true) {
            restrictions.awaitRevision(revision)
            val approved = restrictions.captureConfigurationApproval()
            val current = readConfig(context, UserSettings(context))
            synchronized(this) {
                if (
                    client !== previous ||
                        pendingCancelConnect.get() ||
                        !current.enabled ||
                        !current.automaticReconnect
                ) {
                    return false
                }
                if (approved()) {
                    if (config == current) {
                        return true
                    }
                    // Retire the old transport before creating its replacement.
                    restart(context, DisconnectCause.USER_INITIATED_RESTART)
                    return false
                }
            }
        }
    }

    @Synchronized
    @SuppressLint("NewApi")
    fun connect(
        context: Context,
        onConnected: (() -> Unit)? = null,
        onError: ((String?) -> Unit)? = null,
        canStart: () -> Boolean = { true },
        verifiedRevision: Long? = null,
        waitForSettings: Boolean = false,
    ) {
        val app = context.applicationContext
        val restrictions = ManagedRestrictions.get(app)
        // A connect queued behind shutdown may resume after its last host left.
        if (waitForSettings && !canStart()) {
            return
        }
        val settings = observeEnablement(app)
        if ((!waitForSettings || restrictions.isCurrent) && !settings.mqttEnabled) {
            disconnectIfDisabled()
            if (!waitForSettings) {
                onError?.invoke("MQTT is not enabled in app settings.")
                addDebugLog("connect failed", "MQTT is not enabled in settings")
            }
            return
        }
        if (waitForSettings) {
            pendingRestart?.let {
                it.requestId = disconnectRequestId
                it.canStart = canStart
                it.resumeIfWaiting()
                return
            }
        }
        val operation = pendingDisconnect
        if (operation != null) {
            val requestId = disconnectRequestId
            operation.completion.whenComplete { _, throwable ->
                synchronized(this) {
                    if (requestId != disconnectRequestId) {
                        onError?.invoke("MQTT connection cancelled.")
                    } else if (throwable != null) {
                        onError?.invoke(throwable.message)
                    } else {
                        connect(
                            app,
                            onConnected,
                            onError,
                            canStart,
                            waitForSettings = waitForSettings,
                        )
                    }
                }
            }
            return
        }
        if (hasPendingConnect) {
            onError?.invoke(
                "An MQTT connection or cancellation is already in progress.",
            )
            return
        }
        val existingClient = client
        if (
            existingClient != null &&
                existingClient.state != MqttClientState.DISCONNECTED
        ) {
            if (existingClient.state.isConnected && !pendingCancelConnect.get()) {
                onConnected?.invoke()
            } else {
                onError?.invoke(
                    "An MQTT connection or cancellation is already in progress.",
                )
            }
            return
        }
        // A foreground host stays interested until stop or cancellation. A
        // one-off request still has a bounded wait for managed settings.
        val requestId = disconnectRequestId
        var handedOff = false
        val check =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val revision =
                        verifiedRevision ?: restrictions.requestDeliveryCheck()
                    while (true) {
                        if (waitForSettings) {
                            restrictions.awaitRevision(revision)
                        } else if (!restrictions.awaitCurrentForPolicy(revision)) {
                            return@launch
                        }
                        val approved = restrictions.captureConfigurationApproval()
                        if (!approved()) {
                            continue
                        }
                        if (!settings.mqttEnabled || !canStart()) {
                            return@launch
                        }
                        // Never hold the manager lock over provider work. Stop and
                        // cancellation must stay responsive even if warm-up stalls.
                        val candidate = readConfig(app, settings)
                        val providerVariables =
                            if (candidate.needsWebViewProvider()) {
                                WebViewStartup.awaitProviderReady(app)
                                if (!approved()) {
                                    continue
                                }
                                GlobalVariableResolver(app).webViewVariables()
                            } else {
                                emptyMap()
                            }
                        val stopReconnect = CompletableFuture<Void>()
                        var error: Exception? = null
                        val prepared =
                            try {
                                buildClient(
                                    app,
                                    candidate,
                                    providerVariables,
                                    stopReconnect,
                                )
                            } catch (e: Exception) {
                                error = e
                                null
                            }
                        if (candidate != readConfig(app, settings)) {
                            continue
                        }
                        synchronized(this@MqttManager) {
                            if (requestId != disconnectRequestId || !canStart()) {
                                return@launch
                            }
                            if (!approved()) {
                                return@synchronized
                            }
                            clientVariables = providerVariables
                            config = candidate
                            reconnectCancellation = stopReconnect
                            pendingCancelConnect.set(false)
                            client = prepared
                            configurationError = error?.let {
                                val message =
                                    it.message ?: "Invalid MQTT configuration."
                                addDebugLog("configuration invalid", message)
                                Log.e(
                                    javaClass.simpleName,
                                    "Failed to build MQTT client",
                                    it,
                                )
                                message
                            }
                            connectionCheck = null
                            handedOff = true
                            startConnection(app, onConnected, onError)
                            return@launch
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    addDebugLog("connect failed", e.message)
                }
            }
        // A new connection request supersedes an earlier manual stop. The
        // last activity can leave during policy verification or before CONNACK.
        // A later Stop still invalidates this generation.
        handoffGeneration = serviceStartGeneration
        connectionCheck = ConnectionCheck(check, forHost = waitForSettings)
        check.invokeOnCompletion {
            if (!handedOff) {
                synchronized(this) {
                    if (connectionCheck?.job === check) {
                        connectionCheck = null
                    }
                }
                onError?.invoke("MQTT connection cancelled.")
            }
        }
        check.start()
    }

    private fun startConnection(
        context: Context,
        onConnected: (() -> Unit)?,
        onError: ((String?) -> Unit)?,
    ) {
        if (effectiveSettings?.mqttEnabled != true || !config.enabled) {
            onError?.invoke("MQTT is not enabled in app settings.")
            addDebugLog("connect failed", "MQTT is not enabled in settings")
            return
        }
        val c = client
        if (c == null) {
            val message = configurationError ?: "MQTT client is not initialised."
            onError?.invoke(message)
            addDebugLog("connect failed", message)
            return
        }

        val websocketInfo =
            if (config.useWebSocket) {
                "yes (path: ${config.webSocketServerPath})"
            } else {
                "no"
            }
        addDebugLog(
            "connect pending...",
            """
                host: ${config.serverHost}
                port: ${config.serverPort}
                tls: ${
                    if (config.useTls) {
                        "yes"
                    } else {
                        "no"
                    }
                }
                websocket: $websocketInfo
                username: ${config.username}
            """
                .trimIndent(),
        )

        try {
            connectClient(c, context.applicationContext, onConnected, onError)
        } catch (e: Exception) {
            addDebugLog("connect failed", e.message)
            Log.e(javaClass.simpleName, "Failed to build MQTT connection", e)
            onError?.invoke(e.message)
        }
    }

    @Synchronized
    fun restart(
        context: Context,
        cause: DisconnectCause,
        onConnected: (() -> Unit)? = null,
        onError: ((String?) -> Unit)? = null,
    ) {
        val restart = RestartRequest(disconnectRequestId + 1)
        val previous = pendingRestart
        pendingRestart = restart
        previous?.resumeIfWaiting()
        val appContext = context.applicationContext

        // Both completion orders use this same decision under the manager lock.
        fun reconnect() {
            val host = restart.canStart
            if (pendingRestart !== restart) {
                onError?.invoke("MQTT restart cancelled.")
                return
            }
            pendingRestart = null
            if (
                restart.requestId != disconnectRequestId || host?.invoke() == false
            ) {
                onError?.invoke("MQTT restart cancelled.")
            } else if (host != null) {
                connect(
                    appContext,
                    onConnected,
                    onError,
                    host,
                    waitForSettings = true,
                )
            } else {
                connect(appContext, onConnected, onError)
            }
        }

        disconnect(
            cause = cause,
            onDisconnected = {
                synchronized(this) {
                    // A fast PUBACK can precede even onStartCommand. Only
                    // defer to a queued start if the activity has already left.
                    val awaitingDelivery =
                        serviceStartQueued &&
                            restart.requestId != disconnectRequestId &&
                            effectiveSettings?.mqttUseForegroundService == true
                    if (
                        pendingRestart === restart &&
                            restart.canStart == null &&
                            (startingService?.invoke() == true || awaitingDelivery)
                    ) {
                        restart.waitForService(awaitingDelivery, ::reconnect)
                    } else {
                        reconnect()
                    }
                }
            },
            onError = { error ->
                synchronized(this) {
                    if (pendingRestart === restart) {
                        pendingRestart = null
                    }
                }
                onError?.invoke(error)
            },
        )
    }

    private fun connectClient(
        c: Mqtt5AsyncClient,
        context: Context,
        onConnected: (() -> Unit)?,
        onError: ((String?) -> Unit)?,
    ) {
        var connection =
            c.connectWith()
                .cleanStart(config.cleanStart)
                .keepAlive(config.keepAlive)
                .sessionExpiryInterval(config.sessionExpiryInterval.toLong())
                .userProperties()
                .add("username", config.username)
                .add("appInstanceId", config.appInstanceId)
                .applyUserProperties()

        var rb =
            connection
                .restrictions()
                .requestProblemInformation(
                    config.restrictionsRequestProblemInformation,
                )
                .requestResponseInformation(
                    config.restrictionsRequestResponseInformation,
                )

        if (config.restrictionsReceiveMaximum > 0) {
            rb = rb.receiveMaximum(config.restrictionsReceiveMaximum)
        }
        if (config.restrictionsSendMaximum > 0) {
            rb = rb.sendMaximum(config.restrictionsSendMaximum)
        }
        if (config.restrictionsMaximumPacketSize > 0) {
            rb = rb.maximumPacketSize(config.restrictionsMaximumPacketSize)
        }
        if (config.restrictionsSendMaximumPacketSize > 0) {
            rb = rb.sendMaximumPacketSize(config.restrictionsSendMaximumPacketSize)
        }
        if (config.restrictionsTopicAliasMaximum > 0) {
            rb = rb.topicAliasMaximum(config.restrictionsTopicAliasMaximum)
        }
        if (config.restrictionsSendTopicAliasMaximum > 0) {
            rb = rb.sendTopicAliasMaximum(config.restrictionsSendTopicAliasMaximum)
        }

        connection = rb.applyRestrictions()

        @SuppressLint("NewApi")
        connection.send().whenComplete { _, throwable ->
            handleConnectResult(
                c,
                throwable,
                onConnected = onConnected,
                onError = onError,
                subscribe = { subscribeToTopics(c) },
            ) {
                UserSettings(context).mqttEnabled
            }
        }
    }

    /**
     * Handles a completed MQTT connection attempt. The CompletableFuture stays in
     * connectClient because Android Retrofix rewrites its JVM type at runtime.
     */
    internal fun handleConnectResult(
        c: Mqtt5AsyncClient,
        failure: Throwable?,
        onConnected: (() -> Unit)?,
        onError: ((String?) -> Unit)?,
        subscribe: () -> Unit,
        isEnabled: () -> Boolean = { config.enabled },
    ) {
        if (failure == null) {
            if (!isEnabled() || getReadyClient() !== c) {
                onError?.invoke("MQTT connection cancelled.")
                return
            }
            try {
                subscribe()
            } catch (e: Exception) {
                addDebugLog("subscribe failed", e.message)
                Log.e(
                    javaClass.simpleName,
                    "Failed to subscribe after MQTT connection",
                    e,
                )
                onError?.invoke(e.message)
                return
            }
            // Subscription setup can race with a stop, disable or replacement.
            // Never report a successful connection for a client lost meanwhile.
            if (!isEnabled() || getReadyClient() !== c) {
                onError?.invoke("MQTT connection cancelled.")
                return
            }
            onConnected?.invoke()
        } else {
            addDebugLog("connect failed", failure.message)
            Log.e(javaClass.simpleName, "Failed to subscribe/connect", failure)
            onError?.invoke(failure.message)
        }
    }

    fun publishUrlChangedEvent(url: String) {
        val c = getReadyClient() ?: return
        val event =
            OutboundUrlChangedEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                data = OutboundUrlChangedEvent.UrlData(url),
            )
        publishEventMessage(c, event)
    }

    fun publishLockEvent(lockStateType: LockStateType) {
        val c = getReadyClient() ?: return
        val event =
            OutboundLockEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                data = OutboundLockEvent.LockStateData(lockStateType),
            )
        publishEventMessage(c, event)
    }

    fun publishUnlockEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundUnlockEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    fun publishAppForegroundEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundAppForegroundEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    fun publishAppBackgroundEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundAppBackgroundEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    fun publishScreenOnEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundScreenOnEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    fun publishScreenOffEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundScreenOffEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    fun publishUserPresentEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundUserPresentEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    fun publishPowerPluggedEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundPowerPluggedEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    fun publishPowerUnpluggedEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundPowerUnpluggedEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    fun publishVolumeChangedEvent(mediaVolumePercentage: Int) {
        val c = getReadyClient() ?: return
        val event =
            OutboundVolumeChangedEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                data = OutboundVolumeChangedEvent.VolumeData(mediaVolumePercentage),
            )
        publishEventMessage(c, event)
    }

    fun publishApplicationRestrictionsChangedEvent() {
        val c = getReadyClient() ?: return
        val event =
            OutboundApplicationRestrictionsChangedEvent(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
            )
        publishEventMessage(c, event)
    }

    private fun publishEventMessage(
        c: Mqtt5AsyncClient,
        event: OutboundEventMessage,
        whenComplete: ((Mqtt5PublishResult?, Throwable?) -> Unit)? = null,
    ) {
        val payload = OutboundEventJsonParser.encodeToString(event)
        fun send() {
            homeAssistantSession?.takeIf { it.client === c }?.onEvent(event)
            val topic =
                mqttVariableReplacement(
                    config.publishEventTopic,
                    mapOf(MqttVariableName.EVENT_TYPE.name to event.getEventType()),
                )
            publishToMqtt(
                c,
                topic,
                payload,
                config.publishEventQos,
                config.publishEventRetain,
                messageId = event.messageId,
                whenComplete = whenComplete,
            )
        }

        // A disconnect acknowledgement drives shutdown, even after disablement.
        // Hold ordinary events before either the broker or HA can see them.
        if (event is OutboundDisconnectingEvent) {
            send()
        } else {
            // A local event can beat the restrictions broadcast too. Check
            // before sending to either topic, preserving order across the read.
            dispatchWhenVerified(c, payload.length * 2) { send() }
        }
    }

    suspend fun publishStatusResponse(
        statusRequest: InboundStatusRequest,
        status: WebviewKioskStatus,
        requestSession: RequestSession? = null,
    ) {
        val c = getReadyClient() ?: return
        val statusMessage =
            OutboundStatusResponse(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                requestMessageId = statusRequest.messageId,
                correlationData = statusRequest.correlationData,
                data = status,
            )
        publishResponseMessage(
            c,
            statusMessage,
            statusRequest,
            requestSession,
        )
    }

    suspend fun publishSettingsResponse(
        settingsRequest: InboundSettingsRequest,
        settings: JsonObject,
        requestSession: RequestSession? = null,
    ) {
        val c = getReadyClient() ?: return
        val settingsMessage =
            OutboundSettingsResponse(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                requestMessageId = settingsRequest.messageId,
                correlationData = settingsRequest.correlationData,
                data = OutboundSettingsResponse.SettingsResponseData(settings),
            )
        publishResponseMessage(
            c,
            settingsMessage,
            settingsRequest,
            requestSession,
        )
    }

    suspend fun publishSystemInfoResponse(
        systemInfoRequest: InboundSystemInfoRequest,
        systemInfo: SystemInfo,
        requestSession: RequestSession? = null,
    ) {
        val c = getReadyClient() ?: return
        val statusMessage =
            OutboundSystemInfoResponse(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                requestMessageId = systemInfoRequest.messageId,
                correlationData = systemInfoRequest.correlationData,
                data = systemInfo,
            )
        publishResponseMessage(
            c,
            statusMessage,
            systemInfoRequest,
            requestSession,
        )
    }

    suspend fun publishLaunchablePackagesResponse(
        request: InboundLaunchablePackagesRequest,
        packages: List<String>,
        requestSession: RequestSession? = null,
    ) {
        val c = getReadyClient() ?: return
        val message =
            OutboundLaunchablePackagesResponse(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                requestMessageId = request.messageId,
                correlationData = request.correlationData,
                data = OutboundLaunchablePackagesResponse.Data(packages),
            )
        publishResponseMessage(
            c,
            message,
            request,
            requestSession,
        )
    }

    suspend fun publishLockTaskPermittedPackagesResponse(
        request: InboundLockTaskPackagesRequest,
        packages: List<String>,
        requestSession: RequestSession? = null,
    ) {
        val c = getReadyClient() ?: return
        val message =
            OutboundLockTaskPackagesResponse(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                requestMessageId = request.messageId,
                correlationData = request.correlationData,
                data = OutboundLockTaskPackagesResponse.Data(packages),
            )
        publishResponseMessage(
            c,
            message,
            request,
            requestSession,
        )
    }

    suspend fun publishErrorResponse(
        errorRequest: InboundErrorRequest,
        requestSession: RequestSession? = null,
    ) {
        val c = getReadyClient() ?: return
        val errorMessage =
            OutboundErrorResponse(
                messageId = UUID.randomUUID().toString(),
                username = config.username,
                appInstanceId = config.appInstanceId,
                requestMessageId = errorRequest.messageId,
                correlationData = errorRequest.correlationData,
                payloadStr = errorRequest.payloadStr,
                errorMessage = errorRequest.error,
            )
        publishResponseMessage(
            c,
            errorMessage,
            errorRequest,
            requestSession,
        )
    }

    // A request can wait for its Activity or service and for Room history to load.
    // Keep its reply bound to the broker session that delivered it.
    internal fun isRequestSessionCurrent(requestSession: RequestSession?): Boolean =
        requestSession == null || responseClient(requestSession) != null

    private suspend fun awaitRequestSession(session: RequestSession): Boolean {
        val settings = effectiveSettings ?: return false
        return ManagedRestrictions.get(settings.context).awaitApproval {
            isRequestSessionCurrent(session)
        }
    }

    private fun responseClient(requestSession: RequestSession?): Mqtt5AsyncClient? =
        getReadyClient()?.takeIf { client ->
            if (requestSession == null) {
                effectiveSettings?.let {
                    ManagedRestrictions.get(it.context).isCurrent
                } == true
            } else {
                client === requestSession.client &&
                    subscriptionEpoch.get() == requestSession.epoch &&
                    requestSession.approved()
            }
        }

    private suspend fun publishResponseMessage(
        c: Mqtt5AsyncClient,
        responseMessage: OutboundResponseMessage,
        requestMessage: InboundRequestMessage,
        requestSession: RequestSession?,
    ) {
        // Stay in the request collector's FIFO slot. Resume can invalidate
        // settings after the handler has already built and approved this reply.
        val settings = effectiveSettings ?: return
        if (
            !ManagedRestrictions.get(settings.context).awaitApproval {
                responseClient(requestSession) === c
            }
        ) {
            return
        }
        if (
            homeAssistantSession
                ?.takeIf { it.client === c }
                ?.onResponse(responseMessage, requestMessage) == true
        ) {
            return
        }
        val topic =
            mqttVariableReplacement(
                requestMessage.responseTopic.takeIf { !it.isNullOrEmpty() }
                    ?: config.publishResponseTopic,
                mapOf(
                    MqttVariableName.RESPONSE_TYPE.name to responseMessage.getType(),
                ),
            )

        val payload = OutboundResponseJsonParser.encodeToString(responseMessage)
        publishToMqtt(
            c,
            topic,
            payload,
            config.publishResponseQos,
            config.publishResponseRetain,
            correlationData = requestMessage.correlationData?.toByteArray(),
            messageId = responseMessage.messageId,
        )
    }

    private fun publishToMqtt(
        c: Mqtt5AsyncClient,
        topic: String,
        payload: String,
        qos: MqttQosOption,
        retain: Boolean,
        correlationData: ByteArray? = null,
        messageId: String? = null,
        whenComplete: ((Mqtt5PublishResult?, Throwable?) -> Unit)? = null,
    ) {
        val logTopic = mqttLogTopic(topic)
        val logId = DebugLogBuffer.boundedMessageId(messageId)
        if (!isValidMqttPublishTopic(topic)) {
            val error = IllegalArgumentException("Invalid publish topic name.")
            addDebugLog(
                "publish failed",
                "$logTopic\nerror: Invalid publish topic name.",
                logId,
            )
            whenComplete?.invoke(null, error)
            return
        }

        // A completion can arrive after this client was replaced, disconnected, or
        // transparently reconnected with a different broker session.
        val publishingEpoch = subscriptionEpoch.get()
        // Only capture a bounded preview while waiting for the acknowledgement.
        // The MQTT client still receives the original payload.
        val prefix = "$logTopic\npayload: "
        val logPayload =
            boundedTextPreview(
                payload,
                DebugLogBuffer.MAX_MESSAGE_CHARS - prefix.length,
            )
        try {
            @SuppressLint("NewApi")
            c.publishWith()
                .topic(topic)
                .correlationData(correlationData)
                .qos(qos.toMqttQos())
                .retain(retain)
                .payloadFormatIndicator(Mqtt5PayloadFormatIndicator.UTF_8)
                .contentType("application/json")
                .payload(payload.toByteArray())
                .userProperties()
                .add("username", config.username)
                .add("appInstanceId", config.appInstanceId)
                .applyUserProperties()
                .send()
                .whenComplete { result, throwable ->
                    // Internal shutdown progress must be delivered even if the
                    // publish result no longer belongs to the active session.
                    whenComplete?.invoke(result, throwable)
                    if (
                        getReadyClient() !== c ||
                            subscriptionEpoch.get() != publishingEpoch
                    ) {
                        return@whenComplete
                    }
                    if (throwable == null) {
                        addDebugLog(
                            "publish success",
                            prefix + logPayload,
                            logId,
                        )
                    } else {
                        addDebugLog(
                            "publish error",
                            "$logTopic\nerror: $throwable",
                            logId,
                        )
                    }
                }
        } catch (e: Exception) {
            addDebugLog(
                "publish failed",
                "$logTopic\nerror: $e",
                logId,
            )
            whenComplete?.invoke(null, e)
        }
    }

    // Capture the owning client before the batch. A concurrent replacement must not
    // receive leftover topics from a superseded connect attempt.
    // Invoked reflectively by MQTT operation-state regression tests.
    @Suppress("unused")
    private fun subscribeToTopics() {
        val subscribingClient = getReadyClient() ?: return
        subscribeToTopics(subscribingClient)
    }

    private fun subscribeToTopics(subscribingClient: Mqtt5AsyncClient) {
        val epoch = subscriptionEpoch.get()
        homeAssistantSession?.discovery?.let { ha ->
            subscribeTopic(
                subscribingClient,
                epoch,
                ha.birthTopic,
                MqttQosOption.AT_LEAST_ONCE,
                MqttRetainHandlingOption.SEND,
                false,
            ) { _, _, payload ->
                if (payload == "online") {
                    homeAssistantSession
                        ?.takeIf { it.client === subscribingClient }
                        ?.onHomeAssistantBirth()
                }
            }
            ha.controlTopics.forEach { topic ->
                subscribeTopic(
                    subscribingClient,
                    epoch,
                    topic,
                    MqttQosOption.AT_LEAST_ONCE,
                    MqttRetainHandlingOption.DO_NOT_SEND,
                    true,
                ) { session, publish, payload ->
                    // Retained control messages must not execute after a reconnect.
                    if (!publish.isRetain) {
                        when (topic) {
                            ha.commandTopic ->
                                handleCommandMessage(
                                    session,
                                    publish,
                                    payload,
                                )
                            ha.settingsCommandTopic ->
                                handleSettingsMessage(
                                    session,
                                    publish,
                                    payload,
                                )
                            ha.requestTopic ->
                                handleRequestMessage(
                                    session,
                                    publish,
                                    payload,
                                    ha,
                                )
                        }
                    }
                }
            }
        }
        val haControlTopics =
            homeAssistantSession?.discovery?.controlTopics.orEmpty()
        val commandTopic = mqttVariableReplacement(config.subscribeCommandTopic)
        if (commandTopic !in haControlTopics) {
            subscribeTopic(
                subscribingClient,
                epoch = epoch,
                topic = commandTopic,
                qos = config.subscribeCommandQos,
                retainHandling = config.subscribeCommandRetainHandling,
                retainAsPublished = config.subscribeCommandRetainAsPublished,
            ) { session, publish, payload ->
                // A wildcard command subscription can also match the dedicated
                // HA topic. Its protected callback owns that delivery.
                if (publish.topic.toString() !in haControlTopics) {
                    handleCommandMessage(session, publish, payload)
                }
            }
        }

        val settingsTopic = mqttVariableReplacement(config.subscribeSettingsTopic)
        if (settingsTopic !in haControlTopics) {
            subscribeTopic(
                subscribingClient,
                epoch,
                settingsTopic,
                config.subscribeSettingsQos,
                config.subscribeSettingsRetainHandling,
                config.subscribeSettingsRetainAsPublished,
            ) { session, publish, payload ->
                if (publish.topic.toString() !in haControlTopics) {
                    handleSettingsMessage(session, publish, payload)
                }
            }
        }

        val requestTopic = mqttVariableReplacement(config.subscribeRequestTopic)
        if (requestTopic !in haControlTopics) {
            subscribeTopic(
                subscribingClient,
                epoch,
                requestTopic,
                config.subscribeRequestQos,
                config.subscribeRequestRetainHandling,
                config.subscribeRequestRetainAsPublished,
            ) { session, publish, payload ->
                if (publish.topic.toString() !in haControlTopics) {
                    handleRequestMessage(session, publish, payload)
                }
            }
        }
    }

    private suspend fun handleSettingsMessage(
        session: RequestSession,
        publish: Mqtt5Publish,
        payloadStr: String,
    ) {
        if (!awaitRequestSession(session)) {
            return
        }
        val settingsMessage = runCatching {
            BaseJson.decodeFromString<InboundSettingsMessage>(payloadStr)
        }
            .getOrElse { e ->
                addDebugLog(
                    "settings error",
                    e.message,
                    messageId = getValueFromPrimitiveJson(payloadStr, "messageId"),
                )
                return
            }

        val targetInstances = settingsMessage.targetInstances
        val targetUsernames = settingsMessage.targetUsernames
        if (
            (targetInstances.isNullOrEmpty() ||
                targetInstances.contains(config.appInstanceId)) &&
                (targetUsernames.isNullOrEmpty() ||
                    targetUsernames.contains(config.username))
        ) {
            addDebugLog(
                "settings received",
                mqttLogTopic(publish.topic.toString()),
                messageId = settingsMessage.messageId,
            )
            RemoteMessageManager.emitSettings(
                settingsMessage,
                RemoteMessageManager.RemoteMessage.Source.MQTT,
                canDispatch = { isRequestSessionCurrent(session) },
            )
        } else {
            addDebugLog(
                "settings received (ignored)",
                mqttLogTopic(publish.topic.toString()),
                messageId = settingsMessage.messageId,
            )
        }
    }

    private suspend fun handleRequestMessage(
        requestSession: RequestSession,
        publish: Mqtt5Publish,
        payloadStr: String,
        homeAssistant: HomeAssistantDiscovery? = null,
    ) {
        if (!awaitRequestSession(requestSession)) {
            return
        }
        @SuppressLint("NewApi")
        val responseTopic =
            publish.responseTopic.takeIf { it.isPresent }?.get()?.toString()
        @SuppressLint("NewApi")
        val correlationData =
            publish.correlationData
                .takeIf { it.isPresent }
                ?.let { buf ->
                    val bytes =
                        ByteArray(buf.get().remaining()).also {
                            buf.get().get(it)
                        }
                    String(bytes, UTF_8)
                }

        try {
            val request =
                InboundRequestJsonParser.decodeFromString<InboundRequestMessage>(
                    payloadStr,
                )

            // The generated settings request string includes every selector and
            // the full message ID, even for a request aimed at another device.
            val requestName =
                when (request) {
                    is InboundSettingsRequest -> "get_settings"
                    is InboundErrorRequest ->
                        "Request Error: ${DebugLogBuffer.boundedMessage(request.error)}"
                    else -> request.toString()
                }
            val targetInstances = request.targetInstances
            val targetUsernames = request.targetUsernames
            if (
                (targetInstances.isNullOrEmpty() ||
                    targetInstances.contains(config.appInstanceId)) &&
                    (targetUsernames.isNullOrEmpty() ||
                        targetUsernames.contains(config.username))
            ) {
                request.responseTopic =
                    if (homeAssistant == null) {
                        responseTopic ?: request.responseTopic
                    } else {
                        val requestType =
                            InboundRequestJsonParser.encodeToJsonElement<
                                    InboundRequestMessage,
                                >(
                                    request,
                                )
                                .jsonObject
                                .getValue("requestType")
                                .jsonPrimitive
                                .content
                        homeAssistant.responseTopic(requestType)
                    }
                request.correlationData = correlationData ?: request.correlationData

                addDebugLog(
                    "request received",
                    "${mqttLogTopic(publish.topic.toString())}\nrequest: $requestName",
                    request.messageId,
                )
                RemoteMessageManager.emitRequest(
                    request,
                    RemoteMessageManager.RemoteMessage.Source.MQTT,
                    requestSession,
                )
            } else {
                addDebugLog(
                    "request received (ignored)",
                    "${mqttLogTopic(publish.topic.toString())}\nrequest: $requestName",
                    request.messageId,
                )
            }
        } catch (e: Exception) {
            val messageId = getValueFromPrimitiveJson(payloadStr, "messageId")
            val errorRequest =
                InboundErrorRequest(
                    messageId = messageId,
                    responseTopic =
                        homeAssistant?.responseTopic("error")
                            ?: responseTopic
                            ?: getValueFromPrimitiveJson(
                                payloadStr,
                                "responseTopic",
                            ),
                    correlationData =
                        correlationData
                            ?: getValueFromPrimitiveJson(
                                payloadStr,
                                "correlationData",
                            ),
                    targetInstances = runCatching {
                            Json.parseToJsonElement(payloadStr)
                                .jsonObject["targetInstances"]
                                ?.jsonArray
                                ?.mapNotNull {
                                    it.jsonPrimitive.contentOrNull
                                }
                                ?.toSet()
                        }
                            .getOrNull(),
                    payloadStr = payloadStr,
                    error = e.message ?: e.toString(),
                )
            RemoteMessageManager.emitRequest(
                errorRequest,
                RemoteMessageManager.RemoteMessage.Source.MQTT,
                requestSession,
            )
            addDebugLog("request error", e.message, messageId)
        }
    }

    private fun handleCommandMessage(
        session: RequestSession,
        publish: Mqtt5Publish,
        payloadStr: String,
    ) {
        val canDispatch = { isRequestSessionCurrent(session) }
        try {
            val command =
                InboundCommandJsonParser.decodeFromString<InboundCommandMessage>(
                    payloadStr,
                )
            val targetInstances = command.targetInstances
            val targetUsernames = command.targetUsernames
            if (
                (targetInstances.isNullOrEmpty() ||
                    targetInstances.contains(config.appInstanceId)) &&
                    (targetUsernames.isNullOrEmpty() ||
                        targetUsernames.contains(config.username))
            ) {
                addDebugLog(
                    "command received",
                    "${mqttLogTopic(publish.topic.toString())}\ncommand: $command",
                    command.messageId,
                )
                RemoteMessageManager.emitCommand(
                    command,
                    RemoteMessageManager.RemoteMessage.Source.MQTT,
                    context = effectiveSettings?.context,
                    canDispatch = canDispatch,
                )
            } else {
                addDebugLog(
                    "command received (ignored)",
                    "${mqttLogTopic(publish.topic.toString())}\ncommand: $command",
                    command.messageId,
                )
            }
        } catch (e: Exception) {
            RemoteMessageManager.emitCommand(
                InboundErrorCommand(e.message ?: e.toString()),
                RemoteMessageManager.RemoteMessage.Source.MQTT,
                context = effectiveSettings?.context,
                canDispatch = canDispatch,
            )
            val messageId = getValueFromPrimitiveJson(payloadStr, "messageId")
            addDebugLog("command error", e.message, messageId)
        }
    }

    private fun getValueFromPrimitiveJson(payloadStr: String, key: String): String? {
        return runCatching {
            Json.parseToJsonElement(payloadStr)
                .jsonObject[key]
                ?.jsonPrimitive
                ?.contentOrNull
        }
            .getOrNull()
    }

    private fun getReadyClient(): Mqtt5AsyncClient? {
        val c = client
        if (
            c != null &&
                ::config.isInitialized &&
                c.state.isConnected &&
                config.enabled &&
                effectiveSettings?.mqttEnabled == true &&
                !pendingCancelConnect.get() &&
                pendingDisconnect == null &&
                c === client
        ) {
            return c
        }
        return null
    }

    // HiveMQ can reuse this callback across reconnects. Capture the session
    // at delivery, before waiting for policy or handing work to a collector.
    internal fun dispatchSubscriptionIfActive(
        c: Mqtt5AsyncClient,
        payloadBytes: Int = 0,
        dispatch: suspend (RequestSession) -> Unit,
    ): Job? = dispatchWhenVerified(c, payloadBytes, dispatch)

    private fun dispatchWhenVerified(
        c: Mqtt5AsyncClient,
        payloadBytes: Int,
        dispatch: suspend (RequestSession) -> Unit,
    ): Job? {
        val epoch = subscriptionEpoch.get()
        if (getReadyClient() !== c) {
            return null
        }
        val context = effectiveSettings?.context ?: return null
        val restrictions = ManagedRestrictions.get(context)
        if (!restrictions.isReady) {
            return null
        }
        val session =
            RequestSession(c, epoch, restrictions.captureConfigurationApproval())
        if (!PendingDeliveries.reserve(payloadBytes)) {
            addDebugLog("message ignored", "Managed settings queue full")
            return null
        }

        // Enter the FIFO before returning to HiveMQ. Only the shared restrictions
        // worker calls Android. Bound both the backlog and each delivery's wait.
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                // Request before waiting in line so bursts can share a read.
                val revision = restrictions.requestDeliveryCheck()
                val completed =
                    withTimeoutOrNull(5.seconds) {
                        deliveryOrder.withLock {
                            restrictions.awaitRevision(revision)
                            // A resume can interrupt the client state lookup
                            // immediately after the delivery check succeeds.
                            if (awaitRequestSession(session)) {
                                dispatch(session)
                            }
                        }
                        true
                    }
                if (completed == null) {
                    addDebugLog("message ignored", "Managed settings unavailable")
                } else {
                    // Keep deliveries within the payload budget while the
                    // collectors wait for a replacement activity.
                    RemoteMessageManager.awaitHandoff()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                addDebugLog("message error", e.message)
            } finally {
                PendingDeliveries.release(payloadBytes)
            }
        }
    }

    internal fun handleSubscriptionAck(
        c: Mqtt5AsyncClient,
        epoch: Long,
        topic: String,
        ack: Mqtt5SubAck?,
        failure: Throwable?,
    ) {
        if (getReadyClient() !== c || subscriptionEpoch.get() != epoch) {
            return
        }
        val logTopic = mqttLogTopic(topic)
        val rejected = ack?.reasonCodes?.filter { it.code >= 0x80 }.orEmpty()
        when {
            failure != null ->
                addDebugLog("subscribe error", "$logTopic\nerror: $failure")
            ack == null ->
                addDebugLog(
                    "subscribe error",
                    "$logTopic\nerror: Missing SUBACK",
                )
            rejected.isNotEmpty() ->
                addDebugLog(
                    "subscribe error",
                    "$logTopic\nrejected reason codes: ${rejected.joinToString()}",
                )
            else -> addDebugLog("subscribe success", logTopic)
        }
    }

    // Regular MQTT filters are already resolved. Home Assistant topics are literal.
    private fun subscribeTopic(
        c: Mqtt5AsyncClient,
        epoch: Long,
        topic: String,
        qos: MqttQosOption,
        retainHandling: MqttRetainHandlingOption,
        retainAsPublished: Boolean,
        onMessage: suspend (RequestSession, Mqtt5Publish, String) -> Unit,
    ) {
        if (getReadyClient() !== c || subscriptionEpoch.get() != epoch) {
            return
        }
        if (!isValidMqttSubscribeTopic(topic)) {
            addDebugLog(
                "subscribe failed",
                "${mqttLogTopic(topic)}\nerror: Invalid topic name",
            )
            return
        }
        try {
            @SuppressLint("NewApi")
            c.subscribeWith()
                .topicFilter(topic)
                .qos(qos.toMqttQos())
                .retainHandling(retainHandling.toMqttRetainHandling())
                .retainAsPublished(retainAsPublished)
                .noLocal(true)
                .userProperties()
                .add("username", config.username)
                .add("appInstanceId", config.appInstanceId)
                .applyUserProperties()
                .callback { publish ->
                    val size = publish.payload.getOrNull()?.remaining() ?: 0
                    dispatchSubscriptionIfActive(c, size) { session ->
                        val payloadStr = publish.payloadAsBytes.toString(UTF_8)
                        onMessage(session, publish, payloadStr)
                    }
                }
                .send()
                .whenComplete { ack, throwable ->
                    handleSubscriptionAck(c, epoch, topic, ack, throwable)
                }
        } catch (e: Exception) {
            addDebugLog(
                "subscribe failed",
                "${mqttLogTopic(topic)}\nerror: $e",
            )
            Log.e(
                javaClass.simpleName,
                "Failed to subscribe to topic $topic",
                e,
            )
        }
    }

    fun isInitialized(): Boolean = ::config.isInitialized

    fun isConnected(): Boolean = client?.state?.isConnected ?: false

    fun getState() =
        if (hasPendingConnect) {
            MqttClientState.CONNECTING
        } else {
            client?.state ?: MqttClientState.DISCONNECTED
        }

    // The socket can still report CONNECTING or CONNECTED while the last
    // activity is closing it. connect() queues behind that shutdown.
    internal fun needsServiceConnection(): Boolean =
        pendingDisconnect?.allowServiceHandoff
            ?: (pendingRestart != null || getState() == MqttClientState.DISCONNECTED)

    @Synchronized
    internal fun recordServiceStart(queued: Boolean) {
        serviceStartQueued = queued
        if (!queued && startingService == null) {
            pendingRestart?.resumeIfWaiting()
        }
    }

    // A manual stop can finish before a service waiting for policy gets
    // to claim its host. A fresh start or a later connection can restore it.
    @Synchronized
    internal fun beginServiceStart(
        requestedGeneration: Long,
    ): () -> Boolean {
        val generation = serviceStartGeneration
        // Android can deliver a queued intent in a fresh process. Only
        // stops in this process invalidate its requests.
        val allowed =
            (generation == 0L || requestedGeneration == generation) &&
                pendingDisconnect?.allowServiceHandoff != false
        val approved = {
            val current = serviceStartGeneration
            (allowed && generation == current) || handoffGeneration == current
        }
        serviceStartQueued = false
        startingService = approved
        return approved
    }

    @Synchronized
    internal fun endServiceStart(approved: () -> Boolean) {
        if (startingService === approved) {
            startingService = null
            // A rejection or teardown must also finish a waiting caller.
            pendingRestart?.resumeIfWaiting()
        }
    }

    private fun revokeServiceStarts() {
        serviceStartGeneration++
        val restart = pendingRestart
        pendingRestart = null
        pendingDisconnect?.allowServiceHandoff = false
        restart?.resumeIfWaiting()
    }

    private fun cancelConnectionCheck() {
        val check = connectionCheck
        connectionCheck = null
        check?.job?.cancel()
    }

    // Service teardown may precede provider readiness. Cancel only the pending
    // automatic check, leaving manual requests and live transports alone.
    @Synchronized
    internal fun cancelPendingHostConnection() {
        if (connectionCheck?.forHost == true) {
            disconnectRequestId++
            cancelConnectionCheck()
        }
    }

    @Synchronized
    fun cancelConnect(): Boolean {
        if (hasPendingConnect) {
            disconnectRequestId++
            revokeServiceStarts()
            cancelConnectionCheck()
            return true
        }
        val c = client ?: return false
        val operation = pendingDisconnect
        if (operation != null) {
            // Also cancel a foreground connect/restart queued behind this shutdown.
            revokeServiceStarts()
            disconnectRequestId++
            return false
        }
        if (c.state == MqttClientState.DISCONNECTED || pendingCancelConnect.get()) {
            return false
        }
        addDebugLog(
            "connect cancel requested",
            "User manually triggered cancellation request.",
        )
        disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
        return true
    }

    private fun cancelConnectedClient(c: Mqtt5AsyncClient) {
        try {
            @SuppressLint("NewApi")
            c.disconnect().whenComplete { _, throwable ->
                if (throwable != null) {
                    addDebugLog("connect cancellation failed", throwable.message)
                }
            }
        } catch (e: Exception) {
            addDebugLog("connect cancellation failed", e.message)
            Log.e(javaClass.simpleName, "Failed to cancel MQTT connection", e)
        }
    }

    @SuppressLint("NewApi")
    private fun finishDisconnect(
        operation: DisconnectOperation,
        error: Throwable? = null,
    ) {
        synchronized(this) {
            if (pendingDisconnect !== operation) {
                return
            }
            pendingDisconnect = null
            if (operation.client.state == MqttClientState.DISCONNECTED) {
                pendingCancelConnect.set(false)
            }
        }
        if (error == null) {
            operation.completion.complete(null)
        } else {
            addDebugLog("disconnect failed", error.message)
            operation.completion.completeExceptionally(error)
        }
    }

    @Synchronized
    private fun disconnectClient(operation: DisconnectOperation) {
        // The event PUBACK or its timeout can outlive a shutdown. A reconnect
        // may reuse the same HiveMQ client, so checking its state alone would
        // disconnect the *new* session on behalf of a retired operation.
        // finishDisconnect clears the operation under this same monitor before
        // completing its future; ownership therefore also guards completion.
        // Avoid CompletableFuture.isDone (API 24) on the API 21+ code path.
        if (pendingDisconnect !== operation) {
            return
        }
        val c = operation.client
        if (!c.state.isConnected || !operation.started.compareAndSet(false, true)) {
            return
        }
        try {
            var disconnect = c.disconnectWith()
            if (
                homeAssistantSession?.takeIf { it.client === c }?.discovery != null
            ) {
                // Also cover the shutdown timeout/failure path: a clean MQTT
                // disconnect would otherwise suppress the availability Last Will.
                disconnect =
                    disconnect.reasonCode(
                        Mqtt5DisconnectReasonCode.DISCONNECT_WITH_WILL_MESSAGE,
                    )
            }
            @SuppressLint("NewApi")
            disconnect
                .userProperties()
                .add("username", config.username)
                .add("appInstanceId", config.appInstanceId)
                .applyUserProperties()
                .send()
                .whenComplete { _, throwable ->
                    finishDisconnect(
                        operation,
                        if (c.state == MqttClientState.DISCONNECTED) {
                            null
                        } else {
                            throwable
                                ?: IllegalStateException(
                                    "MQTT disconnect completed while the client is still connected.",
                                )
                        },
                    )
                }
        } catch (e: Exception) {
            Log.e(javaClass.simpleName, "Failed to build MQTT disconnect", e)
            finishDisconnect(operation, e)
        }
    }

    @Synchronized
    @SuppressLint("NewApi")
    fun disconnect(
        cause: DisconnectCause,
        onDisconnected: (() -> Unit)? = null,
        onError: ((String?) -> Unit)? = null,
    ) {
        // A later stop/disable cancels any connect deferred by an earlier foreground
        // start.
        disconnectRequestId++
        val explicitStop =
            cause == DisconnectCause.USER_INITIATED_DISCONNECT ||
                cause == DisconnectCause.USER_INITIATED_SETTINGS_DISABLED
        if (explicitStop) {
            revokeServiceStarts()
        }
        cancelConnectionCheck()
        val existingOperation = pendingDisconnect
        val c = existingOperation?.client ?: client
        if (
            c == null ||
                (existingOperation == null &&
                    c.state == MqttClientState.DISCONNECTED)
        ) {
            addDebugLog("disconnect - already disconnected")
            onDisconnected?.invoke()
            return
        }

        val operation = existingOperation ?: DisconnectOperation(c)
        if (existingOperation == null) {
            operation.allowServiceHandoff = !explicitStop
            pendingDisconnect = operation
            pendingCancelConnect.set(true)
            reconnectCancellation.complete(null)
        }
        operation.completion.whenComplete { _, throwable ->
            if (throwable == null) {
                onDisconnected?.invoke()
            } else {
                onError?.invoke(throwable.message)
            }
        }
        if (existingOperation != null) {
            return
        }

        // A connection attempt can only be closed once it finishes or fails. Its
        // listeners suppress retries and close a late success before it is accepted.
        scope.launch {
            while (
                !operation.completion.isDone &&
                    c.state != MqttClientState.DISCONNECTED
            ) {
                delay(25.milliseconds)
            }
            if (!operation.completion.isDone) {
                finishDisconnect(operation)
            }
        }
        if (!c.state.isConnected) {
            return
        }

        val eventTimeout = scope.launch {
            delay(DISCONNECT_EVENT_TIMEOUT_MS.milliseconds)
            if (synchronized(this@MqttManager) { pendingDisconnect !== operation }) {
                return@launch
            }
            addDebugLog(
                "disconnect event timed out",
                "Disconnecting without waiting for the event acknowledgement.",
            )
            disconnectClient(operation)
        }
        // Cancellation also covers shutdowns that completed while the PUBACK
        // was still pending (the normal acknowledgement callback never ran).
        operation.completion.whenComplete { _, _ -> eventTimeout.cancel() }
        try {
            publishEventMessage(
                c,
                OutboundDisconnectingEvent(
                    messageId = UUID.randomUUID().toString(),
                    username = config.username,
                    appInstanceId = config.appInstanceId,
                    data = OutboundDisconnectingEvent.DisconnectingData(cause),
                ),
                whenComplete = { _, _ ->
                    synchronized(this) {
                        if (pendingDisconnect !== operation) {
                            return@publishEventMessage
                        }
                        val session = homeAssistantSession?.takeIf {
                            it.client === c
                        }
                        if (session == null) {
                            eventTimeout.cancel()
                            disconnectClient(operation)
                        } else {
                            session.disconnect {
                                eventTimeout.cancel()
                                disconnectClient(operation)
                            }
                        }
                    }
                },
            )
        } catch (e: Exception) {
            eventTimeout.cancel()
            addDebugLog("disconnect event failed", e.message)
            Log.e(javaClass.simpleName, "Failed to publish MQTT disconnect event", e)
            disconnectClient(operation)
        }
    }

    fun clearLogs() {
        logHistory.clear()
    }

    fun mqttVariableReplacement(
        value: String,
        additionalReplacementMap: Map<String, String> = emptyMap(),
    ): String {
        val currentConfig = config
        return resolveMqttVariables(
            context = checkNotNull(effectiveSettings).context,
            value = value,
            username = currentConfig.username,
            appInstanceId = currentConfig.appInstanceId,
            // Disconnect publishes synchronously under the manager lock.
            // Reuse the value prepared for this client, including a failed lookup.
            additionalReplacementMap = clientVariables + additionalReplacementMap,
        )
    }
}
