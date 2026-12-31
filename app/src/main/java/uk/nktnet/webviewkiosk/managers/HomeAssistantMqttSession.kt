package uk.nktnet.webviewkiosk.managers

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PayloadFormatIndicator
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult
import java.util.concurrent.CompletableFuture
import kotlin.coroutines.resume
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import uk.nktnet.webviewkiosk.BuildConfig
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.mqtt.HomeAssistantDiscovery
import uk.nktnet.webviewkiosk.config.mqtt.HomeAssistantSetting
import uk.nktnet.webviewkiosk.config.mqtt.MqttConfig
import uk.nktnet.webviewkiosk.config.option.LockStateType
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundRequestMessage
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundApplicationRestrictionsChangedEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundErrorResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundEventMessage
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundLockEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundResponseJsonParser
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundResponseMessage
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundScreenOffEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundScreenOnEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundSettingsResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundStatusResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundUnlockEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundUrlChangedEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundVolumeChangedEvent
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryRepository
import uk.nktnet.webviewkiosk.data.mqtt.mqttDiscoveryBrokerKey
import uk.nktnet.webviewkiosk.utils.BaseJson
import uk.nktnet.webviewkiosk.utils.WebviewKioskStatus
import uk.nktnet.webviewkiosk.utils.getStatus

/**
 * One broker session without Activity references or active callbacks after
 * retirement.
 */
internal class HomeAssistantMqttSession(
    context: Context,
    val client: Mqtt5AsyncClient,
    private val config: MqttConfig,
    private val scope: CoroutineScope,
    private val isActive: () -> Boolean,
    private val log: (String, String) -> Unit,
    private val readStatus: suspend (Context) -> WebviewKioskStatus = ::getStatus,
) {
    private val context = context.applicationContext as Application

    val discovery =
        if (config.homeAssistantEnabled) {
            HomeAssistantDiscovery(
                config.appInstanceId,
                config.homeAssistantDiscoveryPrefix,
                config.homeAssistantStatusTopic,
            )
        } else {
            null
        }
    private val registry = MqttDiscoveryRepository.get(this.context)
    // Keep the legacy broker identity so changing brokers does not lose cleanup
    // information for retained configurations on previous brokers.
    private val brokerKey = mqttDiscoveryBrokerKey(config)
    @Volatile private var stopped = false

    private fun active() = !stopped && isActive()

    // Announcements for one session must not overlap their remove/publish/ack
    // chains. Coalesce birth messages received during an announcement.
    private val announcements = Channel<Unit>(Channel.CONFLATED)
    private var discoveryJob: Job? = null
    private val settingsCatalog by lazy { HomeAssistantSetting.load(context) }
    private val restrictions = ManagedRestrictions.get(context)
    private val userSettings = UserSettings(context)
    private val userPrefs =
        context.getSharedPreferences(
            UserSettingsKeys.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
    private var settingsUpdate: Job? = null
    private val settingsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            // Importing a settings message may change many preferences together.
            if (settingsUpdate?.isActive != true && active()) {
                settingsUpdate =
                    scope.launch(Dispatchers.Main) {
                        delay(100.milliseconds)
                        if (verifyPublication()) {
                            refreshSettings()
                        }
                    }
            }
        }
    private var status: WebviewKioskStatus? = null
    // Keep events, polls and status responses in order while a history read
    // suspends.
    private val stateUpdates = Mutex()
    private var polling: Job? = null
    private var birthAnnouncement: Job? = null

    fun start() {
        if (!active()) {
            return
        }
        discoveryJob = scope.launch discoveryScope@{
            val cleanups = mutableMapOf<String, Job>()
            if (discovery == null) {
                discoveryOperation {
                    this@discoveryScope.cleanUpObsoleteTopics(cleanups)
                }
            } else {
                for (ignored in announcements) {
                    if (!verifyPublication()) {
                        continue
                    }
                    discoveryOperation {
                        this@discoveryScope.cleanUpObsoleteTopics(cleanups)
                    }
                    discoveryOperation { announce() }
                }
            }
        }
        if (discovery == null) {
            return
        }
        userPrefs.registerOnSharedPreferenceChangeListener(settingsListener)
        announcements.trySend(Unit)
        polling =
            scope.launch(Dispatchers.Main) {
                while (active()) {
                    delay(30_000.milliseconds)
                    if (verifyPublication()) {
                        refreshState()
                        refreshSettings()
                    }
                }
            }
    }

    // Timers and preference changes do not go through the broker event queue.
    // Verify each batch on the same worker before publishing retained state.
    private suspend fun verifyPublication(): Boolean {
        if (!active()) {
            return false
        }
        // These jobs are cancelled on disconnect. Keep an announcement
        // pending across a slow read without starting its broker timeout.
        restrictions.awaitRevision(restrictions.requestDeliveryCheck())
        return active()
    }

    private suspend fun CoroutineScope.cleanUpObsoleteTopics(
        cleanups: MutableMap<String, Job>,
    ) {
        cleanups.values.removeAll { it.isCompleted }
        val topics = registry.topics(brokerKey, ::active) ?: return
        for (topic in topics) {
            if (topic == discovery?.configTopic || topic in cleanups) {
                continue
            }
            // An obsolete topic's PUBACK must not delay the current announcement.
            cleanups[topic] =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    discoveryOperation {
                        if (publishAwait(topic, "")) {
                            registry.remove(brokerKey, topic, ::active)
                        }
                    }
                }
        }
    }

    fun onHomeAssistantBirth() {
        if (discovery == null || !active()) {
            return
        }
        birthAnnouncement?.cancel()
        birthAnnouncement = scope.launch {
            // Spread announcements when many kiosks share a broker.
            delay(Random.nextLong(1_000).milliseconds)
            announcements.trySend(Unit)
        }
    }

    private suspend fun discoveryOperation(operation: suspend () -> Unit) {
        try {
            operation()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Never publish untracked discovery when persistence fails. Other
            // MQTT operations can continue, and a later announcement can retry.
            log("HA discovery failed", error.javaClass.simpleName)
        }
    }

    private suspend fun announce() {
        val ha = discovery ?: return
        if (!active()) {
            return
        }
        val payload =
            ha.payload(
                config.homeAssistantDeviceName,
                Build.MANUFACTURER,
                Build.MODEL,
                BuildConfig.VERSION_NAME,
                settingsCatalog,
            )
        // Keep the actual component platforms, not setting values or passwords.
        val currentComponents =
            payload.getValue("components").jsonObject.mapValues {
                it.value.jsonObject.getValue("platform").jsonPrimitive.content
            }
        // Persist before sending: a disconnect before PUBACK can still leave a
        // retained configuration that must be removed after changing settings.
        val plan =
            registry.prepare(brokerKey, ha.configTopic, currentComponents, ::active)
                ?: return
        val obsoleteComponents =
            plan.previousComponents.orEmpty().filter { [id, platform] ->
                currentComponents[id] != platform
            }
        // Older versions did not record their component catalogues. An interrupted
        // changed announcement also leaves an unknown catalogue. Clear those
        // retained configurations once, otherwise use targeted removals.
        val removal =
            if (plan.previouslyRegistered && plan.previousComponents == null) {
                ""
            } else {
                ha.componentRemovalPayload(obsoleteComponents).toString()
            }
        // HA requires platform-only removals followed by an updated configuration
        // omitting the removed components. Wait for each PUBACK in order.
        if (
            !publishAwait(ha.configTopic, removal) ||
                !publishAwait(ha.configTopic, payload.toString())
        ) {
            return
        }
        // The broker has accepted the configuration and its registration is already
        // tracked. Keep it online even if recording the component catalogue fails.
        discoveryOperation {
            registry.acknowledge(
                brokerKey,
                ha.configTopic,
                currentComponents,
                ::active,
            )
        }
        withContext(Dispatchers.Main) {
            restrictions.awaitCurrent()
            if (active()) {
                refreshState()
                restrictions.awaitCurrent()
                refreshSettings()
                publish(ha.availabilityTopic, "online")
            }
        }
    }

    @SuppressLint("NewApi")
    private suspend fun publishAwait(topic: String, payload: String): Boolean {
        // Discovery is cancelled on disconnect. A slow policy read must not
        // consume the broker acknowledgement timeout or lose the announcement.
        restrictions.awaitCurrent()
        val acknowledged =
            withTimeoutOrNull(10.seconds) {
                suspendCancellableCoroutine { continuation ->
                    val publication =
                        publish(topic, payload) { success ->
                            continuation.resume(success)
                        }
                    continuation.invokeOnCancellation { publication?.cancel(false) }
                }
            }
        if (acknowledged == null && active()) {
            log("HA publish timed out", mqttLogTopic(topic))
        }
        return acknowledged == true
    }

    private suspend fun refreshState() {
        stateUpdates.withLock {
            if (!active()) {
                return
            }
            try {
                val approved = restrictions.captureConfigurationApproval()
                publishState(readStatus(context), approved)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("HA state failed", error.toString())
            }
        }
    }

    fun onEvent(event: OutboundEventMessage) {
        if (discovery == null || !active()) {
            return
        }
        val approved = restrictions.captureConfigurationApproval()
        scope.launch(Dispatchers.Main) {
            if (event is OutboundApplicationRestrictionsChangedEvent) {
                refreshSettings(approved)
                return@launch
            }
            stateUpdates.withLock { applyStateEvent(event, approved) }
        }
    }

    private suspend fun applyStateEvent(
        event: OutboundEventMessage,
        approved: () -> Boolean,
    ) {
        if (!active()) {
            return
        }
        val current =
            status
                ?: try {
                    readStatus(context)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    log("HA state failed", error.toString())
                    return
                }
        if (!active()) {
            return
        }
        val next =
            when (event) {
                is OutboundUrlChangedEvent ->
                    current.copy(currentUrl = event.data.url)
                is OutboundLockEvent ->
                    current.copy(
                        isLocked = true,
                        lockStateType = event.data.lockStateType,
                    )
                is OutboundUnlockEvent ->
                    current.copy(
                        isLocked = false,
                        lockStateType = LockStateType.NONE,
                    )
                is OutboundScreenOnEvent -> current.copy(isDeviceInteractive = true)
                is OutboundScreenOffEvent ->
                    current.copy(isDeviceInteractive = false)
                is OutboundVolumeChangedEvent ->
                    current.copy(
                        mediaVolumePercentage = event.data.mediaVolumePercentage,
                    )
                else -> return
            }
        publishState(next, approved)
    }

    // Resume can start a refresh after dispatch to main or during a history read.
    // Keep the update in its original position until the policy check finishes.
    // A rejected snapshot must not feed a later event through the status cache.
    private suspend fun publishState(
        snapshot: WebviewKioskStatus,
        approved: () -> Boolean,
    ) {
        val ha = discovery ?: return
        val payload = BaseJson.encodeToString(snapshot)
        if (
            restrictions.awaitApproval { active() && approved() } &&
                publish(ha.stateTopic, payload) != null
        ) {
            status = snapshot
        }
    }

    private suspend fun refreshSettings(
        approved: () -> Boolean = restrictions.captureConfigurationApproval(),
    ) {
        val ha = discovery ?: return
        if (!restrictions.awaitApproval { active() && approved() }) {
            return
        }
        runCatching {
            val settings =
                BaseJson.parseToJsonElement(userSettings.exportJson().toString())
                    .jsonObject
            buildJsonObject {
                put("settings", publicSettings(settings))
                put(
                    "managed",
                    buildJsonObject {
                        settingsCatalog.forEach {
                            put(it.key, userSettings.isRestricted(it.key))
                        }
                    },
                )
            }
        }
            .onSuccess { publish(ha.settingsStateTopic, it.toString()) }
            .onFailure { log("HA settings failed", it.toString()) }
    }

    /** HA results have fixed topics and never retain password values. */
    fun onResponse(
        response: OutboundResponseMessage,
        request: InboundRequestMessage,
    ): Boolean {
        val ha = discovery ?: return false
        val topic = request.responseTopic ?: return false
        if (
            topic !in
                (HomeAssistantDiscovery.requestNames.keys + "error").map(
                    ha::responseTopic,
                )
        ) {
            return false
        }
        if (!active()) {
            return true
        }
        val approved = restrictions.captureConfigurationApproval()
        val encoded =
            OutboundResponseJsonParser.encodeToJsonElement<OutboundResponseMessage>(
                    response,
                )
                .jsonObject
        val data =
            when (response) {
                is OutboundSettingsResponse ->
                    buildJsonObject {
                        put("settings", publicSettings(response.data.settings))
                    }
                else -> encoded["data"]
            }
        publish(
            topic,
            buildJsonObject {
                put("updatedAt", System.currentTimeMillis())
                put("messageId", response.messageId)
                put("requestMessageId", response.requestMessageId)
                put("correlationData", response.correlationData)
                data?.let { put("result", it) }
                if (response is OutboundErrorResponse) {
                    put("error", "Request failed; see MQTT debug logs.")
                }
            }
                .toString(),
        )
        if (response is OutboundStatusResponse) {
            scope.launch(Dispatchers.Main) {
                stateUpdates.withLock { publishState(response.data, approved) }
            }
        }
        if (response is OutboundSettingsResponse) {
            scope.launch(Dispatchers.Main) { refreshSettings(approved) }
        }
        return true
    }

    private fun publicSettings(settings: JsonObject) =
        JsonObject(settings.filterKeys { it !in HomeAssistantSetting.passwordKeys })

    fun stop() {
        stopped = true
        announcements.close()
        discoveryJob?.cancel()
        discoveryJob = null
        userPrefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        settingsUpdate?.cancel()
        settingsUpdate = null
        polling?.cancel()
        polling = null
        birthAnnouncement?.cancel()
        birthAnnouncement = null
    }

    fun disconnect(onComplete: () -> Unit) {
        stop()
        val ha = discovery
        if (ha == null) {
            onComplete()
        } else {
            // The manager has already gated normal operations during shutdown.
            publish(ha.availabilityTopic, "offline", shutdown = true) {
                onComplete()
            }
        }
    }

    @SuppressLint("NewApi")
    private fun publish(
        topic: String,
        payload: String,
        shutdown: Boolean = false,
        complete: (Boolean) -> Unit = {},
    ): CompletableFuture<Mqtt5PublishResult>? {
        if (!shutdown && (!restrictions.isCurrent || !active())) {
            complete(false)
            return null
        }
        val logTopic = mqttLogTopic(topic)
        return try {
            val publication =
                client
                    .publishWith()
                    .topic(topic)
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .retain(true)
                    .payloadFormatIndicator(Mqtt5PayloadFormatIndicator.UTF_8)
                    .payload(payload.toByteArray(Charsets.UTF_8))
                    .send()
            publication.whenComplete { result, failure ->
                val error = failure ?: result?.error?.orElse(null)
                if ((active() || shutdown) && failure !is CancellationException) {
                    log(
                        if (error == null) {
                            "HA publish success"
                        } else {
                            "HA publish failed"
                        },
                        logTopic +
                            if (error == null) {
                                ""
                            } else {
                                "\nerror: $error"
                            },
                    )
                }
                complete(error == null)
            }
            publication
        } catch (e: Exception) {
            log("HA publish failed", "$logTopic\nerror: $e")
            complete(false)
            null
        }
    }
}
