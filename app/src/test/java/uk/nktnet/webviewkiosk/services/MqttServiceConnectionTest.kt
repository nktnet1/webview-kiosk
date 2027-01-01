package uk.nktnet.webviewkiosk.services

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import com.hivemq.client.mqtt.MqttClientState
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowPowerManager
import uk.nktnet.webviewkiosk.BuildConfig
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.config.BlockingRestrictionsShadow
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.historyIndex
import uk.nktnet.webviewkiosk.config.historyStack
import uk.nktnet.webviewkiosk.config.mqtt.HomeAssistantDiscovery
import uk.nktnet.webviewkiosk.config.mqtt.HomeAssistantSetting
import uk.nktnet.webviewkiosk.config.mqtt.MqttConfig
import uk.nktnet.webviewkiosk.config.mqtt.MqttQosOption
import uk.nktnet.webviewkiosk.config.option.SettingsAuthRequirementOption
import uk.nktnet.webviewkiosk.config.publishRestrictions
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundStatusRequest
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundDisconnectingEvent.DisconnectCause
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundScreenOffEvent
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundStatusResponse
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundUrlChangedEvent
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.mqtt.MqttDiscoveryStorage
import uk.nktnet.webviewkiosk.data.mqtt.mqttDiscoveryBrokerKey
import uk.nktnet.webviewkiosk.handlers.RemoteInboundHandler
import uk.nktnet.webviewkiosk.managers.CustomNotificationChannel
import uk.nktnet.webviewkiosk.managers.CustomNotificationType
import uk.nktnet.webviewkiosk.managers.DebugLogBuffer
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.HomeAssistantMqttSession
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.utils.WebviewKioskStatus
import uk.nktnet.webviewkiosk.utils.getStatus

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
@LooperMode(LooperMode.Mode.PAUSED)
class MqttServiceConnectionTest {
    private lateinit var context: Context
    private lateinit var settings: UserSettings
    private lateinit var systemSettings: SystemSettings
    private lateinit var broker: LoopbackMqttBroker
    private lateinit var controller: ServiceController<MqttForegroundService>
    private lateinit var savedFields: Map<String, Any?>
    private var savedCancellation = false

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences(UserSettingsKeys.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context
            .getSharedPreferences("system_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        savedFields =
            listOf(
                    "client",
                    "config",
                    "configurationError",
                    "pendingDisconnect",
                    "disconnectRequestId",
                    "reconnectCancellation",
                    "homeAssistantSession",
                )
                .associateWith { field(it).get(MqttManager) }
        savedCancellation =
            (field("pendingCancelConnect").get(MqttManager) as AtomicBoolean)
                .getAndSet(false)
        listOf(
                "client",
                "config",
                "configurationError",
                "pendingDisconnect",
                "homeAssistantSession",
            )
            .forEach { field(it).set(MqttManager, null) }
        field("disconnectRequestId").set(MqttManager, 0L)
        field("reconnectCancellation").let {
            it.set(MqttManager, it.type.getConstructor().newInstance())
        }
        MqttManager.clearLogs()
        context
            .getSharedPreferences("mqtt_home_assistant", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        broker = LoopbackMqttBroker()
        settings =
            UserSettings(context).apply {
                mqttEnabled = true
                mqttUseForegroundService = true
                mqttServerHost = "127.0.0.1"
                mqttServerPort = broker.port
                mqttClientId = "loopback-test-client"
                mqttUsername = "test-user"
                mqttUseTls = false
                mqttUseWebSocket = false
                mqttAutomaticReconnect = false
                mqttConnectTimeout = 5
                mqttSocketConnectTimeout = 5
                mqttPublishEventTopic = "test/events"
                mqttPublishEventQos = MqttQosOption.AT_LEAST_ONCE
                mqttPublishResponseTopic = "test/responses"
                mqttPublishResponseQos = MqttQosOption.AT_LEAST_ONCE
                mqttSubscribeCommandTopic = "test/commands"
                mqttSubscribeSettingsTopic = "test/settings"
                mqttSubscribeRequestTopic = "test/requests"
            }
        systemSettings =
            SystemSettings(context).apply {
                historyStack =
                    listOf(
                        HistoryEntry("first", "https://example.com/first", 100),
                        HistoryEntry("second", "https://example.com/second", 200),
                    )
                historyIndex = 1
            }
        controller =
            Robolectric.buildService(MqttForegroundService::class.java).create()
    }

    @After
    fun tearDown() {
        try {
            if (::controller.isInitialized) {
                controller.destroy()
            }
            MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
            if (::broker.isInitialized) {
                broker.close()
                awaitCondition {
                    MqttManager.getState() == MqttClientState.DISCONNECTED
                }
                awaitCondition {
                    (RemoteMessageManager.settingsFlow as MutableSharedFlow<*>)
                        .subscriptionCount
                        .value == 0 &&
                        (RemoteMessageManager.requestsFlow as MutableSharedFlow<*>)
                            .subscriptionCount
                            .value == 0
                }
            }
        } finally {
            savedFields.forEach { [name, savedValue] ->
                field(name).set(MqttManager, savedValue)
            }
            (field("pendingCancelConnect").get(MqttManager) as AtomicBoolean).set(
                savedCancellation,
            )
            ToastManager.cancel()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.Q])
    fun stickyRestartBuildsARealClientAndSubscribesWithoutAnActivity() {
        assertFalse(MqttManager.isInitialized())

        assertEquals(Service.START_STICKY, start())
        val connection = broker.awaitConnection()
        assertTrue(MqttManager.isInitialized())
        assertEquals(context.packageName, DeviceOwnerManager.DAR.packageName)
        assertNotNull(
            context
                .getSystemService(NotificationManager::class.java)
                .getNotificationChannel(CustomNotificationChannel.MqttService.ID),
        )
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertEquals(
            1,
            (RemoteMessageManager.settingsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value,
        )
        assertEquals(
            1,
            (RemoteMessageManager.requestsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value,
        )
        connection.acknowledgeConnect()

        awaitCondition { connection.subscriptions.size == 3 }
        assertTrue(MqttManager.isConnected())
        assertEquals(
            setOf("test/commands", "test/settings", "test/requests"),
            connection.subscriptions,
        )
    }

    @Test
    fun stickyRestartConnectsAnInitialisedButDisconnectedManager() {
        MqttManager.updateConfig(context)
        assertTrue(MqttManager.isInitialized())
        assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())

        assertEquals(Service.START_STICKY, start())
        val connection = broker.awaitConnection()
        connection.acknowledgeConnect()

        awaitCondition { connection.subscriptions.size == 3 }
        assertTrue(MqttManager.isConnected())
    }

    @Test
    fun repeatedStartsReuseAPendingConnectionAndDoNotResubscribeAfterSuccess() {
        start()
        val connection = broker.awaitConnection()
        val client = field("client").get(MqttManager)
        val wakeLock = ShadowPowerManager.getLatestWakeLock()

        assertEquals(Service.START_STICKY, start(2))
        assertSame(client, field("client").get(MqttManager))
        assertSame(wakeLock, ShadowPowerManager.getLatestWakeLock())
        connection.acknowledgeConnect()
        awaitCondition { connection.subscriptions.size == 3 }

        assertEquals(Service.START_STICKY, start(3))
        connection.publish(
            "test/requests",
            """{"requestType":"get_settings","messageId":"repeat-barrier"}""",
        )
        awaitResponse(connection, "repeat-barrier")
        assertSame(client, field("client").get(MqttManager))
        assertEquals(1, broker.connectionCount)
        assertEquals(3, connection.subscriptionCount.get())
        assertEquals(
            1,
            (RemoteMessageManager.settingsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value,
        )
        assertEquals(
            1,
            (RemoteMessageManager.requestsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value,
        )
    }

    @Test
    fun automaticReconnectRestoresSubscriptionsOnTheSameClient() {
        settings.mqttAutomaticReconnect = true
        val first = connect()
        val client = field("client").get(MqttManager)
        assertEquals(3, first.subscriptionCount.get())

        first.close() // Unplanned socket failure: the broker starts with an empty
        // session.
        awaitCondition { first.disconnected.count == 0L }
        val second = broker.awaitConnection()
        assertSame(
            "Automatic reconnect must retain the configured client",
            client,
            field("client").get(MqttManager),
        )
        second.acknowledgeConnect()

        awaitCondition { second.subscriptions.size == 3 }
        assertEquals(
            setOf("test/commands", "test/settings", "test/requests"),
            second.subscriptions,
        )
        assertEquals(3, second.subscriptionCount.get())
        second.publish(
            "test/requests",
            """{"requestType":"get_settings","messageId":"reconnected-request"}""",
        )
        assertEquals(
            "test/responses",
            awaitResponse(second, "reconnected-request").topic,
        )
        assertEquals(2, broker.connectionCount)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun automaticReconnectRechecksTheManagedBrokerBeforeOpeningASocket() {
        settings.mqttAutomaticReconnect = true
        val first = connect()
        awaitPublication(first, "test/events") { it.payload.contains("connected") }
        LoopbackMqttBroker().use { replacement ->
            val manager = context.getSystemService(RestrictionsManager::class.java)
            shadowOf(manager)
                .setApplicationRestrictions(
                    Bundle().apply {
                        putInt(
                            UserSettingsKeys.Mqtt.Connection.SERVER_PORT,
                            replacement.port,
                        )
                    },
                )
            try {
                first.close()
                awaitCondition {
                    broker.connectionCount > 1 || replacement.connectionCount > 0
                }
                assertEquals(1, broker.connectionCount)
                val second = replacement.awaitConnection()
                second.acknowledgeConnect()
                awaitCondition { second.subscriptions.size == 3 }
                MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
                awaitCondition {
                    MqttManager.getState() == MqttClientState.DISCONNECTED
                }
            } finally {
                shadowOf(manager).publishRestrictions(Bundle())
            }
        }
    }

    @Test
    fun aLaterStartRetriesAfterTheBrokerRejectsTheConnection() {
        start()
        val rejected = broker.awaitConnection()
        rejected.acknowledgeConnect(0x87) // MQTT 5: not authorised.
        awaitCondition {
            MqttManager.getState() == MqttClientState.DISCONNECTED &&
                MqttManager.debugLogHistory.any { it.tag == "connect failed" }
        }
        assertTrue(rejected.subscriptions.isEmpty())

        assertEquals(Service.START_STICKY, start(2))
        val retry = broker.awaitConnection()
        retry.acknowledgeConnect()

        awaitCondition { retry.subscriptions.size == 3 }
        assertTrue(MqttManager.isConnected())
        assertEquals(2, broker.connectionCount)
    }

    @Test
    fun aLaterStartUsesCorrectedSettingsAfterAnInvalidClientConfiguration() {
        settings.mqttWillTopic = "invalid/#"
        start()
        awaitCondition {
            MqttManager.getState() == MqttClientState.DISCONNECTED &&
                MqttManager.debugLogHistory.any { it.tag == "configuration invalid" }
        }
        settings.mqttWillTopic = "test/will"

        assertEquals(Service.START_STICKY, start(2))
        val connection = broker.awaitConnection()
        connection.acknowledgeConnect()

        awaitCondition { connection.subscriptions.size == 3 }
        assertEquals(1, broker.connectionCount)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun acceptedActivityMessagesSurviveAnUnchangedResumeRefresh() {
        checkAcceptedActivityMessages(Bundle())
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun acceptedActivityMessagesRunOnceWithoutARefresh() {
        checkAcceptedActivityMessages(null)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun disablingMqttDuringResumeDropsAlreadyAcceptedActivityMessages() {
        checkAcceptedActivityMessages(
            Bundle().apply { putBoolean(UserSettingsKeys.Mqtt.ENABLED, false) },
        )
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun aReplacementSessionCannotInheritAcceptedMessagesDuringResume() {
        checkAcceptedActivityMessages(Bundle(), replaceSession = true)
    }

    private fun checkAcceptedActivityMessages(
        refresh: Bundle?,
        replaceSession: Boolean = false,
    ) {
        settings.mqttUseForegroundService = false
        settings.resetOnLaunch = false
        settings.lockOnLaunch = false
        settings.supportPdfRendering = false
        settings.homeUrl = "about:blank"
        val host =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        try {
            val connection = broker.awaitConnection()
            connection.acknowledgeConnect()
            awaitCondition { connection.subscriptions.size == 3 }
            val initialRevision = systemSettings.history.state.value.revision
            val key = UserSettingsKeys.WebContent.HOME_URL
            val url = "https://example.com/accepted"

            fun request(id: String) {
                connection.publish(
                    "test/requests",
                    """{"requestType":"get_settings","messageId":"$id","data":{"settings":["$key"]}}""",
                )
            }

            fun responses() =
                connection.publications
                    .filter { it.topic == "test/responses" }
                    .map { JSONObject(it.payload).getString("requestMessageId") }

            fun assertPending() {
                assertEquals(
                    initialRevision,
                    systemSettings.history.state.value.revision,
                )
                assertEquals(
                    listOf("first", "second"),
                    systemSettings.historyStack.map { it.id },
                )
                assertEquals("about:blank", settings.homeUrl)
                assertTrue(responses().isEmpty())
            }

            // Hold the main looper until the broker has accepted all three
            // messages and queued them for the activity's collectors.
            runBlocking {
                withTimeout(5.seconds) {
                    val queuedSettings =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            RemoteMessageManager.settingsFlow.first {
                                it.message.messageId == "accepted-settings"
                            }
                        }
                    val queuedRequest =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            RemoteMessageManager.requestsFlow.first {
                                it.message.messageId == "accepted-request"
                            }
                        }
                    connection.publish(
                        "test/commands",
                        """{"command":"clear_history","messageId":"accepted-command","interact":false}""",
                    )
                    MqttManager.debugLogs.first { logs ->
                        logs.any {
                            it.tag == "command received" &&
                                it.messageId == "accepted-command"
                        }
                    }
                    connection.publish(
                        "test/settings",
                        """{"messageId":"accepted-settings","reloadActivity":false,"showToast":false,"data":{"settings":{"$key":"$url"}}}""",
                    )
                    request("accepted-request")
                    queuedSettings.await()
                    queuedRequest.await()
                }
            }
            assertPending()
            if (refresh != null) {
                val disabled =
                    !refresh.getBoolean(UserSettingsKeys.Mqtt.ENABLED, true)
                withHeldRestrictions(refresh) { release ->
                    host.pause().resume()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertPending()
                    if (replaceSession) {
                        // HiveMQ keeps the same client across an automatic
                        // reconnect.
                        (field("subscriptionEpoch").get(MqttManager) as AtomicLong)
                            .incrementAndGet()
                    }
                    release.countDown()
                    runBlocking { ManagedRestrictions.get(context).awaitCurrent() }
                    if (disabled) {
                        assertFalse(settings.mqttEnabled)
                        awaitCondition { connection.disconnected.count == 0L }
                        assertPending()
                    }
                }
                if (disabled) {
                    return
                }
                if (replaceSession) {
                    request("replacement")
                    awaitCondition { "replacement" in responses() }
                    assertEquals(listOf("replacement"), responses())
                    assertEquals(
                        initialRevision,
                        systemSettings.history.state.value.revision,
                    )
                    assertEquals("about:blank", settings.homeUrl)
                    return
                }
            }
            awaitCondition {
                systemSettings.history.state.value.count == 1 &&
                    settings.homeUrl == url &&
                    responses().isNotEmpty()
            }
            request("follow-up")
            awaitCondition { "follow-up" in responses() }
            assertEquals(listOf("accepted-request", "follow-up"), responses())
            assertEquals(listOf("second"), systemSettings.historyStack.map { it.id })
            assertEquals(
                initialRevision + 1,
                systemSettings.history.state.value.revision,
            )
            assertEquals(url, settings.homeUrl)
            assertEquals(1, broker.connectionCount)
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    fun aCommandReceivedOverTcpExecutesOnTheColdServiceHost() {
        val connection = connect()
        publishCommandAndAwait(connection, "tcp-command")

        assertEquals(listOf("second"), systemSettings.historyStack.map { it.id })
        assertEquals(0, systemSettings.historyIndex)
    }

    @Test
    fun theColdServiceAppliesTcpSettingsAndEmitsTheSourceAndMessageId() {
        val connection = connect()
        runBlocking {
            val applied =
                async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    RemoteMessageManager.settingsAppliedFlow.first {
                        it.message.messageId == "tcp-settings"
                    }
                }
            try {
                connection.publish(
                    "test/settings",
                    JSONObject()
                        .put("messageId", "tcp-settings")
                        .put("reloadActivity", false)
                        .put("showToast", false)
                        .put(
                            "data",
                            JSONObject()
                                .put(
                                    "settings",
                                    JSONObject()
                                        .put(
                                            UserSettingsKeys.WebContent.HOME_URL,
                                            "https://example.com/tcp",
                                        ),
                                ),
                        )
                        .toString(),
                )
                val delivery = withTimeout(5.seconds) { applied.await() }

                assertEquals("https://example.com/tcp", settings.homeUrl)
                assertEquals(
                    RemoteMessageManager.RemoteMessage.Source.MQTT,
                    delivery.source,
                )
            } finally {
                applied.cancel()
            }
        }
    }

    @Test
    fun aTcpRequestReturnsAResponseOnItsRequestedTopic() {
        val connection = connect()
        connection.publish(
            "test/requests",
            """{"requestType":"get_settings","messageId":"tcp-request","responseTopic":"test/replies","data":{"settings":["${UserSettingsKeys.WebContent.HOME_URL}"]}}""",
        )

        val response = awaitResponse(connection, "tcp-request")

        assertEquals("test/replies", response.topic)
        assertEquals(
            settings.homeUrl,
            JSONObject(response.payload)
                .getJSONObject("data")
                .getJSONObject("settings")
                .getString(UserSettingsKeys.WebContent.HOME_URL),
        )
    }

    @Test
    fun largeRequestIdsAndResponsePayloadsAreClippedOnlyInDebugLogs() {
        val connection = connect()
        val id = "id-" + "x".repeat(32_768) + "-end"
        val topic = "test/replies/".padEnd(1_022, 'x') + "😀end"
        connection.publish(
            "test/requests",
            """{"requestType":"get_settings","messageId":"$id","responseTopic":"$topic","data":{"settings":["${UserSettingsKeys.WebContent.HOME_URL}"]}}""",
        )
        val response = awaitResponse(connection, id)
        assertEquals(topic, response.topic)
        val json = JSONObject(response.payload)
        assertEquals(id, json.getString("requestMessageId"))
        val responseId = json.getString("messageId")
        awaitCondition {
            MqttManager.debugLogs.value.any {
                it.tag == "publish success" && it.messageId == responseId
            }
        }
        val logs = MqttManager.debugLogHistory
        val received = logs.single { it.tag == "request received" }
        assertEquals(id.take(511) + "…", received.messageId)
        assertEquals("topic: test/requests\nrequest: get_settings", received.message)
        val published = logs.single { it.messageId == responseId }
        val full = "topic: ${topic.take(1_022)}…\npayload: ${response.payload}"
        assertEquals(
            full.take(DebugLogBuffer.MAX_MESSAGE_CHARS - 1) + "…",
            published.message,
        )
    }

    @Test
    fun mqttResponsePropertiesOverrideJsonAndPreserveUtf8CorrelationData() {
        val connection = connect()
        val correlation = "correlation-雪"
        val properties =
            ByteArrayOutputStream()
                .also { bytes ->
                    DataOutputStream(bytes).use { output ->
                        output.writeByte(0x08) // Response Topic.
                        output.writeUTF("test/wire-replies")
                        output.writeByte(0x09) // Correlation Data.
                        val data = correlation.toByteArray(Charsets.UTF_8)
                        output.writeShort(data.size)
                        output.write(data)
                    }
                }
                .toByteArray()
        connection.publish(
            "test/requests",
            """{"requestType":"get_settings","messageId":"wire-request","responseTopic":"test/json-replies","correlationData":"json-correlation"}""",
            properties,
        )

        val response = awaitResponse(connection, "wire-request")

        assertEquals("test/wire-replies", response.topic)
        assertEquals(
            correlation,
            JSONObject(response.payload).getString("correlationData"),
        )
        assertArrayEquals(
            correlation.toByteArray(Charsets.UTF_8),
            broker.correlationData(response),
        )
    }

    @Test
    fun malformedSettingsDoNotKillTheTransportOrTheServiceCollector() {
        val connection = connect()
        connection.publish(
            "test/settings",
            """{"messageId":"malformed","data":false}""",
        )
        connection.publish(
            "test/settings",
            JSONObject()
                .put("messageId", "recovery")
                .put("showToast", false)
                .put("reloadActivity", false)
                .put(
                    "data",
                    JSONObject()
                        .put(
                            "settings",
                            JSONObject()
                                .put(
                                    UserSettingsKeys.WebContent.HOME_URL,
                                    "https://example.com/recovered",
                                ),
                        ),
                )
                .toString(),
        )

        awaitCondition { settings.homeUrl == "https://example.com/recovered" }
        connection.publish(
            "test/requests",
            """{"requestType":"get_settings","messageId":"after-recovery"}""",
        )

        assertEquals(
            "test/responses",
            awaitResponse(connection, "after-recovery").topic,
        )
        assertTrue(MqttManager.isConnected())
        assertTrue(
            MqttManager.debugLogHistory.any {
                it.tag == "settings error" && it.messageId == "malformed"
            },
        )
    }

    @Test
    fun disablingMqttWhileConnectingRejectsTheLateBrokerSuccess() {
        start()
        val connection = broker.awaitConnection()
        settings.mqttEnabled = false

        connection.acknowledgeConnect()

        awaitCondition { connection.disconnected.count == 0L }
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
        awaitCondition { !ShadowPowerManager.getLatestWakeLock().isHeld }
        assertTrue(
            "A disabled connection must not subscribe",
            connection.subscriptions.isEmpty(),
        )
        assertTrue(
            "A disabled connection must not announce a successful start",
            connection.publications.isEmpty(),
        )
        assertTrue(shadowOf(controller.get()).isForegroundStopped)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun settingsDeliveryChecksAndroidEvenBeforeTheDisableBroadcast() {
        val connection = connect()
        val original = "https://example.com/previous"
        settings.homeUrl = original
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            Bundle().apply { putBoolean(UserSettingsKeys.Mqtt.ENABLED, false) }
        }
        try {
            // No broadcast has reached the app. The packet must trigger a fresh
            // read before the foreground service can claim this settings update.
            connection.publish(
                "test/settings",
                """
                {
                  "messageId": "before-broadcast",
                  "reloadActivity": false,
                  "showToast": false,
                  "data": {"settings": {"web_content.home_url": "https://example.com/unwanted"}}
                }
                """
                    .trimIndent(),
            )
            awaitCondition { entered.count == 0L }
            assertEquals(original, settings.homeUrl)
            release.countDown()
            awaitCondition { connection.disconnected.count == 0L }
            assertFalse(settings.mqttEnabled)
            assertEquals(original, UserSettings(context).homeUrl)
            assertFalse(
                MqttManager.debugLogHistory.any {
                    it.messageId == "before-broadcast"
                },
            )
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
            runBlocking { ManagedRestrictions.get(context).refresh() }
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun outboundUrlHonoursManagedDisableBeforeBroadcast() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        val before = "https://example.com/before"
        MqttManager.publishUrlChangedEvent(before)
        awaitPublication(connection, "test/events") { it.payload.contains(before) }
        awaitPublication(connection, ha.stateTopic) { it.payload.contains(before) }

        val after = "https://example.com/after"
        withUnannouncedDisable {
            MqttManager.publishUrlChangedEvent(after)
            awaitCondition {
                connection.disconnected.count == 0L ||
                    connection.publications.any { it.payload.contains(after) }
            }
            assertFalse(connection.publications.any { it.payload.contains(after) })
            assertFalse(settings.mqttEnabled)
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun periodicHomeAssistantStateHonoursManagedDisableBeforeBroadcast() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        awaitPublication(connection, "test/events") {
            it.payload.contains("connected")
        }
        withUnannouncedDisable {
            connection.publications.clear()
            shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS)
            awaitCondition {
                connection.disconnected.count == 0L ||
                    connection.publications.any { it.topic == ha.stateTopic }
            }
            assertFalse(
                connection.publications.any {
                    it.topic == ha.stateTopic || it.topic == ha.settingsStateTopic
                },
            )
            assertFalse(settings.mqttEnabled)
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun warmServiceVerifiesEnablementBeforeConnectingWithoutBroadcast() {
        withUnannouncedDisable {
            start()
            // The settings worker can publish before the service processes
            // the result. Wait for the service's decision on the main looper.
            awaitCondition { shadowOf(controller.get()).isStoppedBySelf }
            assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
            assertEquals(0, broker.connectionCount)
            assertFalse(settings.mqttEnabled)
        }
    }

    private fun withUnannouncedDisable(action: () -> Unit) {
        val store = ManagedRestrictions.get(context)
        runBlocking { store.refresh() }
        val manager = context.getSystemService(RestrictionsManager::class.java)
        shadowOf(manager)
            .setApplicationRestrictions(
                Bundle().apply { putBoolean(UserSettingsKeys.Mqtt.ENABLED, false) },
            )
        try {
            assertTrue(store.isCurrent)
            assertTrue(settings.mqttEnabled)
            action()
        } finally {
            shadowOf(manager).publishRestrictions(Bundle())
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun warmRestartCannotConnectWhileAReadIsDisablingMqtt() {
        withHeldRestrictions(
            Bundle().apply { putBoolean(UserSettingsKeys.Mqtt.ENABLED, false) },
        ) { release ->
            assertEquals(Service.START_STICKY, start())
            assertFalse(MqttForegroundService.isHandlingMessages())
            assertEquals(0, broker.connectionCount)
            release.countDown()
            awaitCondition { shadowOf(controller.get()).isStoppedBySelf }
            assertFalse(settings.mqttEnabled)
            assertEquals(0, broker.connectionCount)
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun warmRestartBuildsTheClientForTheNewManagedBrokerOnly() {
        LoopbackMqttBroker().use { replacement ->
            val changed =
                Bundle().apply {
                    putInt(
                        UserSettingsKeys.Mqtt.Connection.SERVER_PORT,
                        replacement.port,
                    )
                }
            withHeldRestrictions(changed) { release ->
                assertEquals(Service.START_STICKY, start())
                release.countDown()
                awaitCondition {
                    broker.connectionCount + replacement.connectionCount > 0
                }
                assertEquals(0, broker.connectionCount)
                val connection = replacement.awaitConnection()
                connection.acknowledgeConnect()
                awaitCondition { connection.subscriptions.size == 3 }
                val url = "https://example.com/new-broker"
                MqttManager.publishUrlChangedEvent(url)
                awaitPublication(connection, "test/events") {
                    it.payload.contains(url)
                }
                assertEquals(0, broker.connectionCount)
            }
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun replacementServiceAloneOwnsTheDeferredStart() {
        withHeldRestrictions(Bundle()) { release ->
            assertEquals(Service.START_STICKY, start())
            controller.destroy()
            controller =
                Robolectric.buildService(MqttForegroundService::class.java).create()
            assertEquals(Service.START_STICKY, start(2))
            assertFalse(MqttForegroundService.isHandlingMessages())
            release.countDown()
            val connection = broker.awaitConnection()
            connection.acknowledgeConnect()
            awaitCondition { connection.subscriptions.size == 3 }
            assertTrue(MqttForegroundService.isHandlingMessages())
            assertEquals(1, broker.connectionCount)
        }
    }

    @Test
    fun failedConnectionCheckDoesNotStrandTheNextStart() {
        val errors = CopyOnWriteArrayList<String?>()
        MqttManager.connect(
            context,
            onError = errors::add,
            canStart = { error("check failed") },
        )
        awaitCondition { errors.isNotEmpty() }
        assertEquals(1, errors.size)
        assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
        assertEquals(0, broker.connectionCount)
        connect()
        assertEquals(1, broker.connectionCount)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun stopDuringPolicyCheckCancelsTheDeferredConnection() {
        val errors = CopyOnWriteArrayList<String?>()
        withHeldRestrictions(Bundle()) { release ->
            MqttManager.connect(context, onError = errors::add)
            assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
            MqttManager.disconnect(DisconnectCause.SYSTEM_ACTIVITY_STOPPED)
            release.countDown()
            awaitCondition { errors.isNotEmpty() }
            assertEquals(listOf("MQTT connection cancelled."), errors.toList())
            assertEquals(0, broker.connectionCount)
            assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
        }
    }

    private fun withHeldRestrictions(
        result: Bundle,
        action: (CountDownLatch) -> Unit,
    ) {
        val store = ManagedRestrictions.get(context)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            result
        }
        try {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(store.isCurrent)
            action(release)
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
            runBlocking { store.refresh() }
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun pendingDisableBlocksBrowsingEventsAndRetainedHomeAssistantState() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        val store = ManagedRestrictions.get(context)

        fun publishDuringRefresh(url: String, disable: Boolean) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            BlockingRestrictionsShadow.onRead = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                Bundle().apply {
                    if (disable) {
                        putBoolean(UserSettingsKeys.Mqtt.ENABLED, false)
                    }
                }
            }
            try {
                store.requestRefresh()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertFalse(store.isCurrent)
                MqttManager.publishUrlChangedEvent(url)
                // HA also sends preference changes independently of events.
                if (disable) {
                    settings.homeUrl = "$url/home"
                }
                shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            } finally {
                release.countDown()
            }
        }

        try {
            val allowed = "https://example.com/unchanged"
            publishDuringRefresh(allowed, disable = false)
            awaitPublication(connection, "test/events") {
                it.payload.contains(allowed)
            }
            awaitPublication(connection, ha.stateTopic) {
                it.payload.contains(allowed)
            }

            val blocked = "https://example.com/after-disable"
            publishDuringRefresh(blocked, disable = true)
            // The broker consumes the disconnect after all earlier publications.
            awaitCondition { connection.disconnected.count == 0L }
            assertFalse(connection.publications.any { it.payload.contains(blocked) })
        } finally {
            BlockingRestrictionsShadow.onRead = null
            runBlocking { store.refresh() }
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun disableInFlightRejectsNewAndPreviouslyApprovedDeliveries() {
        checkPendingDelivery(disable = true)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun unchangedPolicyPreservesDeliveryOrderAndPreviousApproval() {
        checkPendingDelivery(disable = false)
    }

    private fun checkPendingDelivery(disable: Boolean) {
        val connection = connect()
        val client = field("client").get(MqttManager) as Mqtt5AsyncClient
        val accepted = CopyOnWriteArrayList<Int>()
        lateinit var previous: MqttManager.RequestSession
        runBlocking {
            MqttManager.dispatchSubscriptionIfActive(client) {
                    previous = it
                    accepted.add(0)
                }
                ?.join()
        }
        assertTrue(MqttManager.isRequestSessionCurrent(previous))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        BlockingRestrictionsShadow.onRead = {
            reads.incrementAndGet()
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            Bundle().apply {
                if (disable) {
                    putBoolean(UserSettingsKeys.Mqtt.ENABLED, false)
                }
            }
        }
        try {
            context.sendBroadcast(
                Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)
                    .setPackage(context.packageName),
            )
            awaitCondition { entered.count == 0L }
            assertFalse(MqttManager.isRequestSessionCurrent(previous))
            val deliveries =
                (1..3).map { i ->
                    requireNotNull(
                        MqttManager.dispatchSubscriptionIfActive(client) {
                            accepted.add(i)
                        },
                    )
                }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(deliveries.all { it.isActive })
            assertEquals(listOf(0), accepted.toList())
            release.countDown()
            awaitCondition { deliveries.all { it.isCompleted } }
            // The three queued packets shared one check after the blocked read.
            assertEquals(2, reads.get())
            if (disable) {
                awaitCondition { connection.disconnected.count == 0L }
                assertFalse(MqttManager.isRequestSessionCurrent(previous))
                assertEquals(listOf(0), accepted.toList())
            } else {
                assertTrue(MqttManager.isRequestSessionCurrent(previous))
                assertEquals(listOf(0, 1, 2, 3), accepted.toList())
            }
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
            runBlocking { ManagedRestrictions.get(context).refresh() }
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun stalledVerificationBoundsPayloadsAndCannotCrossAReconnect() {
        val connection = connect()
        // The connected event shares the delivery budget. Wait for the send
        // and the worker's finally block before reserving the full four MiB.
        awaitPublication(connection, "test/events") {
            it.payload.contains("connected")
        }
        awaitCondition { !MqttManager.hasPendingDeliveries }
        val client = field("client").get(MqttManager) as Mqtt5AsyncClient
        val epoch = field("subscriptionEpoch").get(MqttManager) as AtomicLong
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = AtomicInteger()
        val approval =
            ManagedRestrictions.get(context).captureConfigurationApproval()
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            Bundle()
        }
        try {
            fun deliver(size: Int) =
                MqttManager.dispatchSubscriptionIfActive(client, size) {
                    delivered.incrementAndGet()
                }
            val pending = requireNotNull(deliver(4 * 1024 * 1024))
            awaitCondition { entered.count == 0L }
            // The broker check must not interrupt an unrelated local action.
            assertTrue(approval())
            assertNull(deliver(1))
            epoch.incrementAndGet()
            release.countDown()
            awaitCondition { pending.isCompleted }
            assertEquals(0, delivered.get())
            val current = requireNotNull(deliver(1))
            awaitCondition { current.isCompleted }
            assertEquals(1, delivered.get())
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
            runBlocking { ManagedRestrictions.get(context).refresh() }
        }
    }

    @Test
    fun managedMqttDisableDisconnectsAnAlreadyConnectedService() {
        val connection = connect()
        val restrictions =
            context.getSystemService(Context.RESTRICTIONS_SERVICE)
                as RestrictionsManager
        shadowOf(restrictions)
            .setApplicationRestrictions(
                Bundle().apply { putBoolean(UserSettingsKeys.Mqtt.ENABLED, false) },
            )
        try {
            context.sendBroadcast(
                Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)
                    .setPackage(context.packageName),
            )
            awaitCondition { connection.disconnected.count == 0L }
            awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
            assertFalse(settings.mqttEnabled)
        } finally {
            shadowOf(restrictions).publishRestrictions(Bundle())
        }
    }

    @Test
    fun changingForegroundModeDuringConnectReleasesTheServiceHost() {
        start()
        val connection = broker.awaitConnection()
        settings.mqttUseForegroundService = false
        assertEquals(Service.START_NOT_STICKY, start(2))
        connection.acknowledgeConnect()
        awaitCondition { connection.disconnected.count == 0L }
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
        assertTrue(connection.subscriptions.isEmpty())
        assertTrue(connection.publications.isEmpty())
        assertTrue(settings.mqttEnabled)

        assertEquals(2, systemSettings.historyStack.size)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertEquals(
            0,
            (RemoteMessageManager.settingsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value,
        )
        assertEquals(
            0,
            (RemoteMessageManager.requestsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value,
        )
        assertTrue(
            context
                .getSystemService(NotificationManager::class.java)
                .activeNotifications
                .none { it.id == CustomNotificationType.MQTT_SERVICE },
        )
    }

    @Test
    fun discoveryPublishesRetainedDeviceStateAndADedicatedAvailabilityWill() {
        settings.mqttHomeAssistantEnabled = true
        settings.mqttHomeAssistantDeviceName = "Home kiosk"
        val connection = connect()
        val ha = homeAssistant()
        val announcement = awaitDiscovery(connection, ha)
        val device = JSONObject(announcement.payload)

        val removal = connection.publications.first { it.topic == ha.configTopic }
        assertTrue(removal.retain)
        assertEquals(ha.componentRemovalPayload().toString(), removal.payload)
        assertEquals(
            listOf(removal.payload, announcement.payload),
            connection.publications
                .filter { it.topic == ha.configTopic }
                .map { it.payload },
        )
        assertTrue(announcement.retain)
        assertEquals(
            "Home kiosk",
            device.getJSONObject("device").getString("name"),
        )
        val expectedSettingKeys =
            settings.exportJson().keys().asSequence().toSet() +
                HomeAssistantSetting.passwordKeys
        val settingControls =
            device
                .getJSONObject("components")
                .keys()
                .asSequence()
                .filter { it.startsWith("setting_") }
                .toSet()
        assertEquals(expectedSettingKeys.size, settingControls.size)
        assertEquals(
            expectedSettingKeys.map { "setting_${it.replace('.', '_')}" }.toSet(),
            settingControls,
        )
        assertEquals(
            ha.availabilityTopic,
            device.getJSONArray("availability").getJSONObject(0).getString("topic"),
        )
        val state = awaitPublication(connection, ha.stateTopic)
        assertTrue(state.retain)
        assertEquals(
            systemSettings.currentUrl,
            JSONObject(state.payload).getString("currentUrl"),
        )
        assertTrue(
            awaitPublication(connection, ha.availabilityTopic, "online").retain,
        )

        val will = requireNotNull(connection.will)
        assertEquals(ha.availabilityTopic, will.topic)
        assertEquals("offline", will.payload)
        assertEquals(1, will.qos)
        assertTrue(will.retain)
        assertNull(will.messageExpiryInterval)
        assertTrue(
            connection.subscriptions.containsAll(ha.controlTopics + ha.birthTopic),
        )
    }

    @Test
    fun aDowngradeWithoutASavedCatalogClearsUnknownRetainedEntities() {
        settings.mqttHomeAssistantEnabled = true
        val first = connect()
        val ha = homeAssistant()
        awaitPublication(first, ha.availabilityTopic, "online")
        // Simulate a previously registered topic whose catalogue is unknown.
        val brokerKey = currentBrokerKey()
        discoveryStorage {
            prepare(brokerKey, ha.configTopic, emptyMap())
        }
        assertNull(discoveryStorage { catalog(brokerKey, ha.configTopic) })

        MqttManager.restart(context, DisconnectCause.USER_INITIATED_RESTART)
        val second = broker.awaitConnection()
        second.acknowledgeConnect()
        val announcement = awaitDiscovery(second, ha)
        assertTrue(awaitPublication(second, ha.configTopic, "").retain)
        assertEquals(
            listOf("", announcement.payload),
            second.publications
                .filter { it.topic == ha.configTopic }
                .map { it.payload },
        )
        awaitPublication(second, ha.availabilityTopic, "online")
        assertNotNull(discoveryStorage { catalog(brokerKey, ha.configTopic) })
    }

    @Test
    fun aDowngradeRemovesObsoleteComponentsWithoutResettingExistingEntities() {
        settings.mqttHomeAssistantEnabled = true
        val first = connect()
        val ha = homeAssistant()
        awaitPublication(first, ha.availabilityTopic, "online")
        val brokerKey = currentBrokerKey()
        val savedCatalog =
            requireNotNull(discoveryStorage { catalog(brokerKey, ha.configTopic) })
        val currentIds = savedCatalog.keys
        val obsoleteComponents =
            savedCatalog.values
                .distinct()
                .mapIndexed { index, platform ->
                    "removed_component_$index" to platform
                }
                .toMap()
        assertTrue(obsoleteComponents.isNotEmpty())
        assertTrue(obsoleteComponents.keys.intersect(currentIds).isEmpty())
        assertTrue(
            discoveryStorage {
                acknowledge(
                    brokerKey,
                    ha.configTopic,
                    savedCatalog + obsoleteComponents,
                )
            },
        )

        MqttManager.restart(context, DisconnectCause.USER_INITIATED_RESTART)
        val second = broker.awaitConnection()
        second.acknowledgeConnect()
        val announcement = awaitDiscovery(second, ha)
        val removed =
            JSONObject(awaitPublication(second, ha.configTopic).payload)
                .getJSONObject("components")
        val removedIds = removed.keys().asSequence().toSet()
        assertTrue(removedIds.intersect(currentIds).isEmpty())
        obsoleteComponents.forEach { [id, platform] ->
            assertEquals(platform, removed.getJSONObject(id).getString("platform"))
            assertEquals(
                setOf("platform"),
                removed.getJSONObject(id).keys().asSequence().toSet(),
            )
        }
        assertEquals(
            currentIds,
            JSONObject(announcement.payload)
                .getJSONObject("components")
                .keys()
                .asSequence()
                .toSet(),
        )
        awaitPublication(second, ha.availabilityTopic, "online")
        assertEquals(
            savedCatalog,
            discoveryStorage { catalog(brokerKey, ha.configTopic) },
        )
    }

    @Test
    fun onlyConfiguredMqttSubscriptionsExpandVariablesAndOnlyOnce() {
        settings.mqttHomeAssistantEnabled = true
        val birthTopic = $$"homeassistant/${APP_VERSION}/${USERNAME}/status"
        settings.mqttHomeAssistantStatusTopic = birthTopic
        val username = $$"kiosk-${APP_VERSION}"
        settings.mqttUsername = username
        settings.mqttSubscribeCommandTopic = $$"wk/${USERNAME}/commands"
        settings.mqttSubscribeSettingsTopic = $$"wk/${APP_VERSION}/settings"
        settings.mqttSubscribeRequestTopic =
            $$"wk/${USERNAME}/${APP_VERSION}/requests"

        val connection = connect()

        assertEquals(
            homeAssistant().controlTopics +
                setOf(
                    birthTopic,
                    "wk/$username/commands",
                    "wk/${BuildConfig.VERSION_NAME}/settings",
                    "wk/$username/${BuildConfig.VERSION_NAME}/requests",
                ),
            connection.subscriptions,
        )
    }

    @Test
    fun homeAssistantBirthResendsDiscoveryStateAndAvailability() {
        settings.mqttHomeAssistantEnabled = true
        settings.mqttHomeAssistantDiscoveryPrefix = "custom/discovery"
        settings.mqttHomeAssistantStatusTopic = "custom/ha-status"
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        connection.publications.clear()

        connection.publish(ha.birthTopic, "online")

        assertTrue(awaitDiscovery(connection, ha).retain)
        assertEquals(
            ha.componentRemovalPayload().toString(),
            connection.publications.first { it.topic == ha.configTopic }.payload,
        )
        assertTrue(awaitPublication(connection, ha.stateTopic).retain)
        assertEquals(
            "online",
            awaitPublication(connection, ha.availabilityTopic).payload,
        )
        assertEquals(7, connection.subscriptionCount.get())
    }

    @Test
    fun homeAssistantStateUpdatesImmediatelyFromKioskEvents() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        connection.publications.clear()

        MqttManager.publishUrlChangedEvent("https://example.com/changed")

        val state = awaitPublication(connection, ha.stateTopic)
        assertEquals(
            "https://example.com/changed",
            JSONObject(state.payload).getString("currentUrl"),
        )
        connection.publications.clear()
        MqttManager.publishScreenOffEvent()
        assertFalse(
            JSONObject(awaitPublication(connection, ha.stateTopic).payload)
                .getBoolean("isDeviceInteractive"),
        )
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun homeAssistantUrlEventSurvivesRefreshBeforeMainDispatch() {
        checkHomeAssistantRefresh { connection, ha ->
            val url = "https://example.com/queued-event"
            MqttManager.publishUrlChangedEvent(url)
            awaitEventWithoutMain(connection, url)
            ha.stateTopic to url
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun homeAssistantManagedSettingsEventSurvivesRefreshBeforeMainDispatch() {
        checkHomeAssistantRefresh { connection, ha ->
            MqttManager.publishApplicationRestrictionsChangedEvent()
            awaitEventWithoutMain(connection, "application_restrictions_changed")
            ha.settingsStateTopic to "device.brightness"
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun homeAssistantStatusReplySurvivesRefreshBeforeMainDispatch() {
        checkHomeAssistantRefresh { _, ha ->
            val url = "https://example.com/queued-response"
            MqttManager.publishStatusResponse(
                InboundStatusRequest(responseTopic = ha.responseTopic("get_status")),
                getStatus(context).copy(currentUrl = url),
            )
            ha.stateTopic to url
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun homeAssistantSettingsReplySurvivesRefreshBeforeMainDispatch() {
        checkHomeAssistantRefresh { _, ha ->
            MqttManager.publishSettingsResponse(
                InboundSettingsRequest(
                    responseTopic = ha.responseTopic("get_settings"),
                ),
                JsonObject(emptyMap()),
            )
            ha.settingsStateTopic to "device.brightness"
        }
    }

    // The ordinary MQTT publication follows the handoff to Home Assistant.
    // Keep main paused until the broker sees it so the refresh lands in that gap.
    private suspend fun awaitEventWithoutMain(
        connection: LoopbackMqttBroker.Connection,
        marker: String,
    ) {
        withTimeout(5.seconds) {
            while (
                connection.publications.none {
                    it.topic == "test/events" && marker in it.payload
                }
            ) {
                broker.assertHealthy()
                delay(1.milliseconds)
            }
        }
    }

    private fun checkHomeAssistantRefresh(
        queue:
            suspend (LoopbackMqttBroker.Connection, HomeAssistantDiscovery) -> Pair<
                    String,
                    String,
                >,
    ) {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        connection.publications.clear()
        val [topic, marker] = runBlocking { queue(connection, ha) }
        withHeldRestrictions(Bundle()) {
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(connection.publications.any { it.topic == topic })
        }
        val publication =
            awaitPublication(connection, topic) { marker in it.payload }
        assertTrue(publication.retain)
        assertEquals(1, connection.publications.count { it.topic == topic })
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun homeAssistantRejectedUrlCannotResurfaceInTheNextState() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        connection.publications.clear()
        val url = "https://example.com/old-policy"
        MqttManager.publishUrlChangedEvent(url)
        runBlocking { awaitEventWithoutMain(connection, url) }
        withHeldRestrictions(Bundle().apply { putInt("device.brightness", 19) }) {
            release ->
            shadowOf(Looper.getMainLooper()).idle()
            release.countDown()
            runBlocking { ManagedRestrictions.get(context).awaitCurrent() }
        }
        MqttManager.publishScreenOffEvent()
        awaitPublication(connection, ha.stateTopic) {
            !JSONObject(it.payload).getBoolean("isDeviceInteractive")
        }
        assertFalse(
            connection.publications.any {
                it.topic == ha.stateTopic && url in it.payload
            },
        )
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun homeAssistantAnnouncementWaitsForStateAcrossRefreshDuringHistoryRead() {
        val connection = connect()
        val config =
            (field("config").get(MqttManager) as MqttConfig).copy(
                homeAssistantEnabled = true,
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val reading = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<WebviewKioskStatus>()
        val session =
            HomeAssistantMqttSession(
                context,
                field("client").get(MqttManager) as Mqtt5AsyncClient,
                config,
                scope,
                isActive = MqttManager::isConnected,
                log = { _, _ -> },
                readStatus = {
                    reading.complete(Unit)
                    gate.await()
                },
            )
        try {
            val ha = requireNotNull(session.discovery)
            val initial = runBlocking { getStatus(context) }
            session.start()
            awaitCondition { reading.isCompleted }
            withHeldRestrictions(Bundle()) {
                gate.complete(initial)
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(
                    connection.publications.any { it.topic == ha.stateTopic },
                )
            }
            awaitPublication(connection, ha.availabilityTopic, "online")
            assertEquals(
                listOf(ha.stateTopic, ha.settingsStateTopic, ha.availabilityTopic),
                connection.publications
                    .map { it.topic }
                    .filter {
                        it == ha.stateTopic ||
                            it == ha.settingsStateTopic ||
                            it == ha.availabilityTopic
                    },
            )
        } finally {
            session.stop()
            scope.cancel()
        }
    }

    @Test
    fun homeAssistantEventsDuringStatusInitialisationPreserveEarlierUpdates() {
        // Use the connected client without starting a second discovery chain.
        val connection = connect()
        val config =
            (field("config").get(MqttManager) as MqttConfig).copy(
                homeAssistantEnabled = true,
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val initial = runBlocking {
            getStatus(context)
        }
            .copy(isDeviceInteractive = true)
        val gate = CompletableDeferred<WebviewKioskStatus>()
        var reads = 0
        val session =
            HomeAssistantMqttSession(
                context,
                field("client").get(MqttManager) as Mqtt5AsyncClient,
                config,
                scope,
                isActive = MqttManager::isConnected,
                log = { _, _ -> },
                readStatus = {
                    reads++
                    gate.await()
                },
            )
        try {
            val url = "https://example.com/changed-during-import"
            session.onEvent(
                OutboundUrlChangedEvent(
                    "url",
                    config.username,
                    config.appInstanceId,
                    OutboundUrlChangedEvent.UrlData(url),
                ),
            )
            session.onEvent(
                OutboundScreenOffEvent(
                    "screen",
                    config.username,
                    config.appInstanceId,
                ),
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, reads)
            gate.complete(initial)
            val state =
                awaitPublication(
                    connection,
                    requireNotNull(session.discovery).stateTopic,
                ) {
                    !JSONObject(it.payload).getBoolean("isDeviceInteractive")
                }
            assertEquals(url, JSONObject(state.payload).getString("currentUrl"))
            assertEquals(1, reads)
        } finally {
            session.stop()
            scope.cancel()
        }
    }

    @Test
    fun newerStatusResponseWinsWhenAnEarlierUrlEventWaitsForHistory() {
        checkQueuedStateOrder(refresh = false)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun homeAssistantRetainsEventAndReplyOrderAcrossRefreshDuringHistoryRead() {
        checkQueuedStateOrder(refresh = true)
    }

    private fun checkQueuedStateOrder(refresh: Boolean) {
        val connection = connect()
        val config =
            (field("config").get(MqttManager) as MqttConfig).copy(
                homeAssistantEnabled = true,
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val initial = runBlocking { getStatus(context) }
        val gate = CompletableDeferred<WebviewKioskStatus>()
        val session =
            HomeAssistantMqttSession(
                context,
                field("client").get(MqttManager) as Mqtt5AsyncClient,
                config,
                scope,
                isActive = MqttManager::isConnected,
                log = { _, _ -> },
                readStatus = { gate.await() },
            )
        try {
            val ha = requireNotNull(session.discovery)
            val oldUrl = "https://example.com/earlier"
            val newUrl = "https://example.com/later"
            session.onEvent(
                OutboundUrlChangedEvent(
                    "earlier",
                    config.username,
                    config.appInstanceId,
                    OutboundUrlChangedEvent.UrlData(oldUrl),
                ),
            )
            shadowOf(Looper.getMainLooper()).idle()
            val topic = ha.responseTopic("get_status")
            assertTrue(
                session.onResponse(
                    OutboundStatusResponse(
                        "later",
                        config.username,
                        config.appInstanceId,
                        null,
                        null,
                        initial.copy(currentUrl = newUrl),
                    ),
                    InboundStatusRequest(responseTopic = topic),
                ),
            )
            awaitPublication(connection, topic)
            shadowOf(Looper.getMainLooper()).idle()
            if (refresh) {
                withHeldRestrictions(Bundle()) {
                    gate.complete(initial)
                    shadowOf(Looper.getMainLooper()).idle()
                    assertFalse(
                        connection.publications.any { it.topic == ha.stateTopic },
                    )
                }
            } else {
                gate.complete(initial)
            }

            awaitCondition {
                connection.publications.count { it.topic == ha.stateTopic } == 2
            }
            assertEquals(
                listOf(oldUrl, newUrl),
                connection.publications
                    .filter { it.topic == ha.stateTopic }
                    .map {
                        JSONObject(it.payload).getString("currentUrl")
                    },
            )
        } finally {
            session.stop()
            scope.cancel()
        }
    }

    @Test
    fun dedicatedCommandsIgnoreRetainedMessagesAndOtherInstances() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        val command =
            JSONObject()
                .put("command", "clear_history")
                .put("interact", false)
                .put(
                    "targetInstances",
                    org.json.JSONArray().put(systemSettings.appInstanceId),
                )
        connection.publish(ha.commandTopic, command.toString(), retain = true)
        connection.publish(
            ha.commandTopic,
            command
                .put("targetInstances", org.json.JSONArray().put("another-instance"))
                .toString(),
        )
        connection.publish(
            "test/requests",
            """{"requestType":"get_settings","messageId":"ha-ignored-barrier"}""",
        )
        awaitResponse(connection, "ha-ignored-barrier")
        assertEquals(2, systemSettings.historyStack.size)

        // Await the command completion event as well as its native side effect.
        // Otherwise an unfinished main-thread handoff can hold the shared command
        // mutex after Robolectric tears down this test's looper.
        publishCommandAndAwait(connection, "ha-command", ha.commandTopic)
        assertEquals(1, systemSettings.historyStack.size)
        assertEquals("second", systemSettings.historyStack.single().id)
    }

    @Test
    fun disablingDiscoveryRemovesTheRetainedConfigAndRestoresTheCustomWill() {
        settings.mqttHomeAssistantEnabled = true
        val first = connect()
        val ha = homeAssistant()
        awaitPublication(first, ha.availabilityTopic, "online")
        settings.mqttHomeAssistantEnabled = false

        MqttManager.restart(context, DisconnectCause.USER_INITIATED_RESTART)
        val second = broker.awaitConnection()
        second.acknowledgeConnect()
        awaitCondition { second.subscriptions.size == 3 }

        assertTrue(awaitPublication(first, ha.availabilityTopic, "offline").retain)
        assertTrue(awaitPublication(second, ha.configTopic, "").retain)
        assertEquals("wk/will", second.will?.topic)
        assertFalse(second.subscriptions.contains(ha.birthTopic))
    }

    @Test
    fun changingDiscoveryPrefixRemovesTheOldConfigWithoutChangingEntityIds() {
        settings.mqttHomeAssistantEnabled = true
        val first = connect()
        val previous = homeAssistant()
        val oldConfig = JSONObject(awaitDiscovery(first, previous).payload)
        awaitPublication(first, previous.availabilityTopic, "online")
        settings.mqttHomeAssistantDiscoveryPrefix = "another/prefix"

        MqttManager.restart(context, DisconnectCause.USER_INITIATED_RESTART)
        val second = broker.awaitConnection()
        second.acknowledgeConnect()
        awaitCondition { second.subscriptions.size == 7 }
        val current = homeAssistant()

        assertTrue(awaitPublication(second, previous.configTopic, "").retain)
        val newConfig = JSONObject(awaitDiscovery(second, current).payload)
        assertEquals(
            oldConfig.getJSONObject("components").toString(),
            newConfig.getJSONObject("components").toString(),
        )
        assertTrue(second.subscriptions.contains(current.birthTopic))
    }

    private fun receiveRequest(
        connection: LoopbackMqttBroker.Connection,
        id: String,
        type: String = "get_status",
    ) = runBlocking {
        withTimeout(5.seconds) {
            val delivery =
                async(start = CoroutineStart.UNDISPATCHED) {
                    RemoteMessageManager.requestsFlow.first {
                        it.message.messageId == id
                    }
                }
            connection.publish(
                "test/requests",
                """{"requestType":"$type","messageId":"$id"}""",
            )
            delivery.await()
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun aRefreshWhileReturningFromThePolicyWorkerPreservesTheReply() {
        MqttManager.connect(context)
        val connection = broker.awaitConnection()
        connection.acknowledgeConnect()
        awaitCondition { connection.subscriptions.size == 3 }
        val request =
            receiveRequest(connection, "packages", "get_lock_task_packages")
        val continuations = LinkedBlockingQueue<Runnable>()
        val dispatcher = Executor { continuations.add(it) }.asCoroutineDispatcher()
        val scope = CoroutineScope(dispatcher)
        try {
            // Hold the worker until the request has actually suspended, then
            // deliver the worker's result during a pending lifecycle refresh.
            val reply =
                synchronized(DeviceOwnerManager) {
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        RemoteInboundHandler.handleInboundMqttRequest(
                            context,
                            request,
                        )
                    }
                }
            val result = requireNotNull(continuations.poll(5, TimeUnit.SECONDS))
            withHeldRestrictions(Bundle()) {
                result.run()
                assertFalse(reply.isCompleted)
                assertTrue(
                    connection.publications.none { it.topic == "test/responses" },
                )
            }
            requireNotNull(continuations.poll(5, TimeUnit.SECONDS)).run()
            assertTrue(reply.isCompleted)
            runBlocking { reply.await() }
            assertEquals(
                "test/responses",
                awaitResponse(connection, "packages").topic,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun statusRequestsFromAnEarlierConnectionCannotReplyOnItsReplacement() {
        MqttManager.connect(context)
        val first = broker.awaitConnection()
        first.acknowledgeConnect()
        awaitCondition { first.subscriptions.size == 3 }
        val previous = receiveRequest(first, "previous")

        MqttManager.restart(context, DisconnectCause.USER_INITIATED_RESTART)
        val second = broker.awaitConnection()
        second.acknowledgeConnect()
        awaitCondition { second.subscriptions.size == 3 }
        val current = receiveRequest(second, "current")

        runBlocking {
            RemoteInboundHandler.handleInboundMqttRequest(context, previous)
            RemoteInboundHandler.handleInboundMqttRequest(context, current)
        }
        awaitCondition {
            second.publications.any {
                JSONObject(it.payload).optString("requestMessageId") == "current"
            }
        }
        assertFalse(
            second.publications.any {
                JSONObject(it.payload).optString("requestMessageId") == "previous"
            },
        )
    }

    @Test
    fun automaticReconnectReannouncesDiscoveryWithoutDuplicatingSubscriptions() {
        settings.mqttHomeAssistantEnabled = true
        settings.mqttAutomaticReconnect = true
        val first = connect()
        val ha = homeAssistant()
        awaitPublication(first, ha.availabilityTopic, "online")
        val originalClient = field("client").get(MqttManager)

        first.close()
        val second = broker.awaitConnection()
        second.acknowledgeConnect()
        awaitCondition { second.subscriptions.size == 7 }

        assertSame(originalClient, field("client").get(MqttManager))
        assertTrue(awaitDiscovery(second, ha).retain)
        assertEquals(
            "online",
            awaitPublication(second, ha.availabilityTopic).payload,
        )
        assertEquals(7, second.subscriptionCount.get())
        second.publications.clear()
        second.publish(ha.birthTopic, "online")
        awaitDiscovery(second, ha)
    }

    @Test
    fun batteryStateIsRefreshedPeriodicallyAndPollingStopsOnDisconnect() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        connection.publications.clear()
        shadowOf(context.getSystemService(BatteryManager::class.java))
            .setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 76)

        shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS)

        assertEquals(
            76,
            JSONObject(awaitPublication(connection, ha.stateTopic).payload)
                .getInt("batteryPercentage"),
        )
        MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
        connection.publications.clear()
        shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS)
        assertTrue(connection.publications.isEmpty())
    }

    @Test
    fun shutdownTimeoutStillRequestsTheOfflineAvailabilityWill() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        awaitPublication(connection, homeAssistant().availabilityTopic, "online")
        connection.acknowledgePublishes = false

        MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)

        assertTrue(connection.disconnected.await(8, TimeUnit.SECONDS))
        assertEquals(0x04, connection.disconnectReason)
        assertTrue(
            MqttManager.debugLogHistory.any {
                it.tag == "disconnect event timed out"
            },
        )
    }

    @Test
    fun homeAssistantSettingsApplyAndPublishAuthoritativeStateWithoutPasswords() {
        settings.mqttHomeAssistantEnabled = true
        settings.mqttPassword = "broker-secret"
        settings.customAuthPassword = "unlock-secret"
        val connection = connect()
        val ha = homeAssistant()
        val initial = awaitPublication(connection, ha.settingsStateTopic)
        assertTrue(initial.retain)
        assertFalse(initial.payload.contains("broker-secret"))
        assertFalse(initial.payload.contains("unlock-secret"))
        connection.publications.clear()
        connection.publish(
            ha.settingsCommandTopic,
            """{"showToast":false,"reloadActivity":false,"data":{"settings":{"device.brightness":24,"web_engine.enable_javascript":false,"appearance.theme":"DARK","web_lifecycle.reset_actions":["CACHE"],"device.custom_auth_password":"new-secret","device.settings_auth_requirement":"OFF"}}}""",
        )
        awaitCondition {
            settings.brightness == 24 &&
                settings.customAuthPassword == "new-secret" &&
                settings.settingsAuthRequirement == SettingsAuthRequirementOption.OFF
        }
        assertFalse(settings.enableJavaScript)
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        val state =
            JSONObject(awaitPublication(connection, ha.settingsStateTopic).payload)
                .getJSONObject("settings")
        assertEquals(24, state.getInt("device.brightness"))
        assertEquals("OFF", state.getString("device.settings_auth_requirement"))
        assertFalse(state.getBoolean("web_engine.enable_javascript"))
        assertEquals("DARK", state.getString("appearance.theme"))
        assertEquals(
            "CACHE",
            state.getJSONArray("web_lifecycle.reset_actions").getString(0),
        )
        assertFalse(state.has("device.custom_auth_password"))
        assertFalse(state.has("mqtt.connection.password"))
    }

    @Test
    fun homeAssistantRetainedControlsAndForeignTargetsDoNotApplySettingsOrRequests() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        awaitPublication(connection, ha.availabilityTopic, "online")
        val original = settings.brightness
        connection.publish(
            ha.settingsCommandTopic,
            """{"data":{"settings":{"device.brightness":33}}}""",
            retain = true,
        )
        connection.publish(
            ha.settingsCommandTopic,
            """{"targetInstances":["elsewhere"],"data":{"settings":{"device.brightness":34}}}""",
        )
        connection.publish(
            ha.requestTopic,
            """{"requestType":"get_status","messageId":"retained-ha"}""",
            retain = true,
        )
        connection.publish(
            ha.requestTopic,
            """{"requestType":"get_status","messageId":"foreign-ha","targetInstances":["elsewhere"]}""",
        )
        awaitCondition {
            MqttManager.debugLogHistory.any {
                it.tag == "request received (ignored)" &&
                    it.messageId == "foreign-ha"
            }
        }
        assertEquals(original, settings.brightness)
        assertFalse(
            connection.publications.any {
                it.topic == ha.responseTopic("get_status")
            },
        )
    }

    @Test
    fun homeAssistantManagedSettingsStayEnforcedAndAreMarkedUnavailable() {
        settings.mqttHomeAssistantEnabled = true
        val restrictions =
            context.getSystemService(Context.RESTRICTIONS_SERVICE)
                as RestrictionsManager
        shadowOf(restrictions)
            .publishRestrictions(
                Bundle().apply { putInt("device.brightness", 19) },
            )
        try {
            val connection = connect()
            val ha = homeAssistant()
            val state =
                JSONObject(
                    awaitPublication(connection, ha.settingsStateTopic).payload,
                )
            assertTrue(
                state.getJSONObject("managed").getBoolean("device.brightness"),
            )
            connection.publications.clear()
            connection.publish(
                ha.settingsCommandTopic,
                """{"showToast":false,"reloadActivity":false,"data":{"settings":{"device.brightness":68}}}""",
            )
            awaitCondition {
                MqttManager.debugLogHistory.any { it.tag == "settings received" }
            }
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals(19, settings.brightness)
        } finally {
            shadowOf(restrictions).publishRestrictions(Bundle())
        }
    }

    @Test
    fun homeAssistantRequestButtonsReturnEachResultOnItsDedicatedTopic() {
        settings.mqttHomeAssistantEnabled = true
        settings.customAuthPassword = "private-setting"
        val connection = connect()
        val ha = homeAssistant()
        val components =
            JSONObject(awaitDiscovery(connection, ha).payload)
                .getJSONObject("components")
        HomeAssistantDiscovery.requestNames.keys.forEach { request ->
            connection.publications.clear()
            connection.publish(
                ha.requestTopic,
                components.getJSONObject(request).getString("payload_press"),
            )
            val response = awaitPublication(connection, ha.responseTopic(request))
            assertTrue(response.retain)
            val result = JSONObject(response.payload)
            assertTrue(result.has("result"))
            assertTrue(result.has("updatedAt"))
            assertFalse(response.payload.contains("private-setting"))
        }
    }

    @Test
    fun homeAssistantRequestOptionsAndErrorResultsUseProtectedResponseTopics() {
        settings.mqttHomeAssistantEnabled = true
        val connection = connect()
        val ha = homeAssistant()
        connection.publish(
            ha.requestTopic,
            """{"requestType":"get_settings","responseTopic":"unrelated/topic","data":{"settings":["device.brightness","device.custom_auth_password"]}}""",
        )
        val result =
            JSONObject(
                    awaitPublication(connection, ha.responseTopic("get_settings"))
                        .payload,
                )
                .getJSONObject("result")
                .getJSONObject("settings")
        assertEquals(setOf("device.brightness"), result.keys().asSequence().toSet())
        assertFalse(connection.publications.any { it.topic == "unrelated/topic" })
        connection.publish(ha.requestTopic, """{"requestType":"invalid"}""")
        assertTrue(
            JSONObject(
                    awaitPublication(connection, ha.responseTopic("error")).payload,
                )
                .has("error"),
        )
    }

    @Test
    fun discoveryRegistrationPrecedesPublicationAndCatalogueWaitsForPuback() {
        settings.mqttHomeAssistantEnabled = true
        val ha = homeAssistant()
        start()
        val connection = broker.awaitConnection()
        connection.shouldAcknowledge = { it.topic != ha.configTopic }
        connection.acknowledgeConnect()
        val removal = awaitPublication(connection, ha.configTopic)
        val brokerKey = currentBrokerKey()
        assertTrue(ha.configTopic in discoveryStorage { topics(brokerKey) })
        assertNull(discoveryStorage { catalog(brokerKey, ha.configTopic) })
        connection.acknowledgePublication(removal)
        val announcement = awaitDiscovery(connection, ha)
        assertNull(discoveryStorage { catalog(brokerKey, ha.configTopic) })
        assertFalse(
            connection.publications.any {
                it.topic == ha.availabilityTopic && it.payload == "online"
            },
        )
        connection.acknowledgePublication(announcement)
        awaitPublication(connection, ha.availabilityTopic, "online")
        val announced = JSONObject(announcement.payload).getJSONObject("components")
        assertEquals(
            announced.keys().asSequence().associateWith {
                announced.getJSONObject(it).getString("platform")
            },
            discoveryStorage { catalog(brokerKey, ha.configTopic) },
        )
    }

    @Test
    fun legacyDiscoveryCleanupWaitsForSuccessfulPubackAndPreservesOtherBrokers() {
        // Discovery is disabled, but the retained configuration of this broker
        // still needs cleanup. A different broker's data must not be touched.
        val ha = homeAssistant()
        val brokerKey = legacyBrokerKey()
        val otherBroker = """["other","1883","false","false","","instance"]"""
        val prefs =
            context.getSharedPreferences(
                MqttDiscoveryStorage.LEGACY_PREFS,
                Context.MODE_PRIVATE,
            )
        val saved = mapOf("old" to "sensor")
        prefs
            .edit()
            .putStringSet(brokerKey, setOf(ha.configTopic))
            .putStringSet(otherBroker, setOf(ha.configTopic))
            .putString(
                "components:$brokerKey:${ha.configTopic}",
                Json.encodeToString(saved),
            )
            .putString(
                "components:$otherBroker:${ha.configTopic}",
                Json.encodeToString(saved),
            )
            .commit()
        start()
        val first = broker.awaitConnection()
        first.shouldAcknowledge = { it.topic != ha.configTopic }
        first.acknowledgeConnect()
        val removal = awaitPublication(first, ha.configTopic, "")
        assertEquals(saved, discoveryStorage { catalog(brokerKey, ha.configTopic) })
        first.acknowledgePublication(removal, reasonCode = 0x80)
        awaitCondition {
            MqttManager.debugLogHistory.any { it.tag == "HA publish failed" }
        }
        assertEquals(listOf(ha.configTopic), discoveryStorage { topics(brokerKey) })
        MqttManager.restart(context, DisconnectCause.USER_INITIATED_RESTART)
        val second = broker.awaitConnection()
        second.shouldAcknowledge = { it.topic != ha.configTopic }
        second.acknowledgeConnect()
        val retry = awaitPublication(second, ha.configTopic, "")
        assertEquals(saved, discoveryStorage { catalog(brokerKey, ha.configTopic) })
        second.acknowledgePublication(retry)
        awaitCondition { discoveryStorage { topics(brokerKey) }.isEmpty() }
        assertNull(discoveryStorage { catalog(brokerKey, ha.configTopic) })
        assertEquals(
            saved,
            discoveryStorage { catalog(otherBroker, ha.configTopic) },
        )
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun failedRegistrationDoesNotPublishUntrackedDiscoveryAndOtherMqttOperationsContinue() {
        settings.mqttHomeAssistantEnabled = true
        val ha = homeAssistant()
        // Inject an actual database error before the discovery worker starts.
        runBlocking(Dispatchers.IO) {
            WebviewKioskDatabase.get(context)
                .openHelper
                .writableDatabase
                .execSQL(
                    "CREATE TRIGGER reject_discovery BEFORE INSERT ON mqtt_discovery_registrations BEGIN SELECT RAISE(ABORT, 'test write failure'); END",
                )
        }
        try {
            val connection = connect()
            awaitCondition {
                MqttManager.debugLogHistory.any { it.tag == "HA discovery failed" }
            }
            assertTrue(connection.publications.none { it.topic == ha.configTopic })
            assertTrue(discoveryStorage { topics(currentBrokerKey()) }.isEmpty())
            assertTrue(MqttManager.isConnected())
            runBlocking(Dispatchers.IO) {
                WebviewKioskDatabase.get(context)
                    .openHelper
                    .writableDatabase
                    .execSQL("DROP TRIGGER reject_discovery")
            }
            connection.publish(ha.birthTopic, "online")
            awaitDiscovery(connection, ha)
            awaitPublication(connection, ha.availabilityTopic, "online")
        } finally {
            runBlocking(Dispatchers.IO) {
                WebviewKioskDatabase.get(context)
                    .openHelper
                    .writableDatabase
                    .execSQL("DROP TRIGGER IF EXISTS reject_discovery")
            }
        }
    }

    @Test
    fun homeAssistantBirthCanRecoverFromAnUnacknowledgedAnnouncement() {
        val connection = connect()
        val config =
            (field("config").get(MqttManager) as MqttConfig).copy(
                homeAssistantEnabled = true,
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val logs = CopyOnWriteArrayList<String>()
        val session =
            HomeAssistantMqttSession(
                context,
                field("client").get(MqttManager) as Mqtt5AsyncClient,
                config,
                scope,
                isActive = MqttManager::isConnected,
                log = { tag, _ -> logs.add(tag) },
            )
        try {
            val ha = requireNotNull(session.discovery)
            connection.shouldAcknowledge = { it.topic != ha.configTopic }
            session.start()
            awaitPublication(connection, ha.configTopic)
            assertNull(
                discoveryStorage { catalog(currentBrokerKey(), ha.configTopic) },
            )

            connection.shouldAcknowledge = { true }
            session.onHomeAssistantBirth()
            // Expire only the withheld PUBACK. Advancing another 10 seconds can
            // time out the retry before the real broker thread can acknowledge it.
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)

            awaitDiscovery(connection, ha)
            awaitPublication(connection, ha.availabilityTopic, "online")
            assertEquals(1, logs.count { it == "HA publish timed out" })
            assertNotNull(
                discoveryStorage { catalog(currentBrokerKey(), ha.configTopic) },
            )
        } finally {
            session.stop()
            scope.cancel()
        }
    }

    @Test
    fun catalogueWriteFailureKeepsSuccessfullyAnnouncedDeviceOnline() {
        settings.mqttHomeAssistantEnabled = true
        val ha = homeAssistant()
        val database = WebviewKioskDatabase.get(context)
        runBlocking(Dispatchers.IO) {
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_catalogue BEFORE INSERT ON mqtt_discovery_components BEGIN SELECT RAISE(ABORT, 'test write failure'); END",
            )
        }
        try {
            val connection = connect()
            awaitDiscovery(connection, ha)
            awaitCondition {
                MqttManager.debugLogHistory.any { it.tag == "HA discovery failed" }
            }

            awaitPublication(connection, ha.availabilityTopic, "online")
            assertTrue(
                ha.configTopic in discoveryStorage { topics(currentBrokerKey()) },
            )
            assertNull(
                discoveryStorage { catalog(currentBrokerKey(), ha.configTopic) },
            )

            runBlocking(Dispatchers.IO) {
                database.openHelper.writableDatabase.execSQL(
                    "DROP TRIGGER reject_catalogue",
                )
            }
            connection.publications.clear()
            connection.publish(ha.birthTopic, "online")
            awaitPublication(connection, ha.configTopic, "")
            awaitPublication(connection, ha.availabilityTopic, "online")
            assertNotNull(
                discoveryStorage { catalog(currentBrokerKey(), ha.configTopic) },
            )
        } finally {
            runBlocking(Dispatchers.IO) {
                database.openHelper.writableDatabase.execSQL(
                    "DROP TRIGGER IF EXISTS reject_catalogue",
                )
            }
        }
    }

    @Test
    fun homeAssistantBirthRetriesFailedObsoleteTopicCleanupOnTheSameConnection() {
        settings.mqttHomeAssistantEnabled = true
        val ha = homeAssistant()
        val obsolete = "old-prefix/device/${systemSettings.appInstanceId}/config"
        val brokerKey = legacyBrokerKey()
        context
            .getSharedPreferences(
                MqttDiscoveryStorage.LEGACY_PREFS,
                Context.MODE_PRIVATE,
            )
            .edit()
            .putStringSet(brokerKey, setOf(obsolete))
            .commit()

        start()
        val connection = broker.awaitConnection()
        connection.shouldAcknowledge = { it.topic != obsolete }
        connection.acknowledgeConnect()
        val firstRemoval = awaitPublication(connection, obsolete, "")
        awaitPublication(connection, ha.availabilityTopic, "online")
        connection.acknowledgePublication(firstRemoval, reasonCode = 0x80)
        awaitCondition {
            MqttManager.debugLogHistory.any { it.tag == "HA publish failed" }
        }
        assertTrue(obsolete in discoveryStorage { topics(brokerKey) })
        connection.publications.clear()

        connection.publish(ha.birthTopic, "online")
        val retry = awaitPublication(connection, obsolete, "")
        assertTrue(obsolete in discoveryStorage { topics(brokerKey) })
        connection.acknowledgePublication(retry)
        awaitCondition { obsolete !in discoveryStorage { topics(brokerKey) } }
    }

    private fun currentBrokerKey(): String =
        mqttDiscoveryBrokerKey(field("config").get(MqttManager) as MqttConfig)

    // Reproduce the exact pre-Room key without changing the live manager
    // configuration.
    private fun legacyBrokerKey(): String =
        Json.encodeToString(
            listOf(
                settings.mqttServerHost,
                settings.mqttServerPort.toString(),
                settings.mqttUseTls.toString(),
                settings.mqttUseWebSocket.toString(),
                settings.mqttWebSocketServerPath,
                systemSettings.appInstanceId,
            ),
        )

    private fun <T> discoveryStorage(operation: MqttDiscoveryStorage.() -> T): T =
        runBlocking {
            withContext(Dispatchers.IO) {
                MqttDiscoveryStorage(WebviewKioskDatabase.get(context)).operation()
            }
        }

    private fun homeAssistant() =
        HomeAssistantDiscovery(
            systemSettings.appInstanceId,
            settings.mqttHomeAssistantDiscoveryPrefix,
            settings.mqttHomeAssistantStatusTopic,
        )

    private fun awaitDiscovery(
        connection: LoopbackMqttBroker.Connection,
        discovery: HomeAssistantDiscovery,
    ) =
        awaitPublication(connection, discovery.configTopic) {
            it.payload.isNotEmpty() &&
                JSONObject(it.payload).getJSONObject("components").let { components
                    ->
                    components.keys().asSequence().any { id ->
                        components.getJSONObject(id).has("unique_id")
                    }
                }
        }

    private fun awaitPublication(
        connection: LoopbackMqttBroker.Connection,
        topic: String,
        payload: String? = null,
        matches: (LoopbackMqttBroker.Publication) -> Boolean = { true },
    ): LoopbackMqttBroker.Publication {
        var result: LoopbackMqttBroker.Publication? = null
        awaitCondition {
            result =
                connection.publications.firstOrNull {
                    it.topic == topic &&
                        (payload == null || it.payload == payload) &&
                        matches(it)
                }
            result != null
        }
        return requireNotNull(result)
    }

    private fun connect(): LoopbackMqttBroker.Connection {
        assertEquals(Service.START_STICKY, start())
        val connection = broker.awaitConnection()
        connection.acknowledgeConnect()
        val count =
            if (settings.mqttHomeAssistantEnabled) {
                7
            } else {
                3
            }
        awaitCondition { connection.subscriptions.size == count }
        return connection
    }

    private fun publishCommandAndAwait(
        connection: LoopbackMqttBroker.Connection,
        id: String,
        topic: String = "test/commands",
    ) = runBlocking {
        val dispatched =
            async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                RemoteMessageManager.commandsFlow.first {
                    it.message.messageId == id
                }
            }
        try {
            connection.publish(
                topic,
                """{"command":"clear_history","messageId":"$id","interact":false}""",
            )
            awaitConditionSuspending { dispatched.isCompleted }
            dispatched.await()
        } finally {
            dispatched.cancel()
        }
    }

    private fun awaitResponse(
        connection: LoopbackMqttBroker.Connection,
        id: String,
    ): LoopbackMqttBroker.Publication {
        var response: LoopbackMqttBroker.Publication? = null
        awaitCondition {
            val publication = connection.publications.poll()
            if (
                publication != null &&
                    runCatching {
                        JSONObject(publication.payload).optString("requestMessageId")
                    }
                        .getOrNull() == id
            ) {
                response = publication
            }
            response != null
        }
        return requireNotNull(response)
    }

    private fun start(startId: Int = 1) =
        controller.get().onStartCommand(null, 0, startId)

    private fun awaitCondition(condition: () -> Boolean) = runBlocking {
        awaitConditionSuspending(condition)
    }

    private suspend fun awaitConditionSuspending(condition: () -> Boolean) {
        try {
            withTimeout(5.seconds) {
                while (!condition()) {
                    broker.assertHealthy()
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(1.milliseconds)
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError(
                "MQTT condition timed out; state=${MqttManager.getState()}; logs=${MqttManager.debugLogHistory}",
                e,
            )
        }
    }

    private fun field(name: String) =
        MqttManager.javaClass.getDeclaredField(name).apply { isAccessible = true }
}
