package uk.nktnet.webviewkiosk.services

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebSettings
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import com.hivemq.client.mqtt.MqttClientState
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import uk.nktnet.webviewkiosk.HomeActivity
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.config.BlockingRestrictionsShadow
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.mqtt.MqttQosOption
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundRequestMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundToastCommand
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundDisconnectingEvent.DisconnectCause
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager.RemoteMessage
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.states.LockStateSingleton
import uk.nktnet.webviewkiosk.utils.initMqttForegroundService
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartupGate

/**
 * Actual activity/Compose and service collectors, with real HiveMQ TCP deliveries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
@LooperMode(LooperMode.Mode.PAUSED)
class MqttActivityHandoffTest {
    private lateinit var context: Application
    private lateinit var settings: UserSettings
    private lateinit var broker: LoopbackMqttBroker
    private lateinit var connection: LoopbackMqttBroker.Connection
    private val activities = mutableListOf<ActivityHost>()
    private val services = mutableListOf<ServiceController<MqttForegroundService>>()
    private var serviceController: ServiceController<MqttForegroundService>? = null
    private lateinit var savedFields: Map<String, Any?>
    private var savedCancellation = false
    private var savedMonitoringJob: Job? = null
    private var savedMonitoringStarted = false
    private val publications = mutableListOf<LoopbackMqttBroker.Publication>()
    private val appliedSettings =
        CopyOnWriteArrayList<RemoteMessage<InboundSettingsMessage>>()
    private val observationScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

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
                    "clientVariables",
                    "configurationError",
                    "pendingDisconnect",
                    "disconnectRequestId",
                    "reconnectCancellation",
                    "serviceStartGeneration",
                    "handoffGeneration",
                    "serviceStartQueued",
                )
                .associateWith { mqttField(it).get(MqttManager) }
        savedCancellation =
            (mqttField("pendingCancelConnect").get(MqttManager) as AtomicBoolean)
                .getAndSet(false)
        listOf("client", "config", "configurationError", "pendingDisconnect")
            .forEach { mqttField(it).set(MqttManager, null) }
        mqttField("disconnectRequestId").set(MqttManager, 0L)
        mqttField("reconnectCancellation").let {
            it.set(MqttManager, it.type.getConstructor().newInstance())
        }
        savedMonitoringJob =
            lockField("monitoringJob").get(LockStateSingleton) as Job?
        savedMonitoringStarted =
            lockField("isStarted").getBoolean(LockStateSingleton)
        MqttManager.clearLogs()
        broker = LoopbackMqttBroker()
        settings =
            UserSettings(context).apply {
                mqttEnabled = true
                mqttUseForegroundService = false
                mqttServerHost = "127.0.0.1"
                mqttServerPort = broker.port
                mqttClientId = "activity-handoff-test"
                mqttUseTls = false
                mqttUseWebSocket = false
                mqttAutomaticReconnect = false
                // CONNACK stays gated until cold activity/Compose setup finishes.
                // Assertions still have their own short, bounded deadlines.
                mqttConnectTimeout = 30
                mqttSocketConnectTimeout = 5
                mqttPublishEventTopic = "handoff/events"
                mqttPublishEventQos = MqttQosOption.AT_LEAST_ONCE
                mqttPublishResponseTopic = "handoff/responses"
                mqttPublishResponseQos = MqttQosOption.AT_LEAST_ONCE
                mqttSubscribeCommandTopic = "handoff/commands"
                mqttSubscribeSettingsTopic = "handoff/settings"
                mqttSubscribeRequestTopic = "handoff/requests"
                homeUrl = "about:blank"
                supportPdfRendering = false
                lockOnLaunch = false
                resetOnLaunch = false
                resetOnInactivitySeconds = 0
            }
        observationScope.launch(start = CoroutineStart.UNDISPATCHED) {
            RemoteMessageManager.settingsAppliedFlow.collect {
                appliedSettings.add(it)
            }
        }
    }

    @After
    fun tearDown() {
        try {
            activities.asReversed().forEach { it.destroy() }
            services.asReversed().toList().forEach { destroyService(it) }
            MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
            if (::broker.isInitialized) {
                broker.close()
                awaitCondition {
                    MqttManager.getState() == MqttClientState.DISCONNECTED
                }
                awaitSubscriptions(0)
            }
        } finally {
            observationScope.cancel()
            if (::savedFields.isInitialized) {
                savedFields.forEach { [name, savedValue] ->
                    mqttField(name).set(MqttManager, savedValue)
                }
                (mqttField("pendingCancelConnect").get(MqttManager) as AtomicBoolean)
                    .set(savedCancellation)
            }
            val monitoringJob =
                lockField("monitoringJob").get(LockStateSingleton) as Job?
            if (monitoringJob !== savedMonitoringJob) {
                monitoringJob?.cancel()
            }
            lockField("monitoringJob").set(LockStateSingleton, savedMonitoringJob)
            lockField("isStarted")
                .setBoolean(LockStateSingleton, savedMonitoringStarted)
            ToastManager.cancel()
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun returningActivityConnectsWhenManagedEnablementArrivesAfterResume() {
        checkManagedEnablement(service = false, alreadyLoaded = false)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun returningActivityConnectsWithEnablementAlreadyLoaded() {
        checkManagedEnablement(service = false, alreadyLoaded = true)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun lateManagedEnablementSharesOneConnectionWithTheRequestedService() {
        checkManagedEnablement(service = true, alreadyLoaded = false)
    }

    private fun checkManagedEnablement(service: Boolean, alreadyLoaded: Boolean) {
        val store = ManagedRestrictions.get(context)
        settings.mqttUseForegroundService = service
        BlockingRestrictionsShadow.onRead = {
            Bundle().apply { putBoolean(UserSettingsKeys.Mqtt.ENABLED, false) }
        }
        try {
            runBlocking { store.refresh() }
            val host = createActivity(visible = false)
            runBlocking { store.awaitCurrent() }
            pumpFrames()
            assertFalse(settings.mqttEnabled)
            host.stop()
            assertEquals(0, broker.connectionCount)
            if (alreadyLoaded) {
                BlockingRestrictionsShadow.onRead = { Bundle() }
                runBlocking { store.refresh() }
                host.controller.start().resume()
            } else {
                holdRefresh {
                    host.controller.start().resume()
                    assertFalse(settings.mqttEnabled)
                    assertEquals(0, broker.connectionCount)
                }
            }
            if (service) {
                awaitCondition {
                    shadowOf(context).nextStartedService?.component?.className ==
                        MqttForegroundService::class.java.name
                }
                startService()
            }
            connect()
            assertTrue(settings.mqttEnabled)
            assertConnectionReused()
        } finally {
            BlockingRestrictionsShadow.onRead = null
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun activityConnectionOutlivesTheOneOffPolicyTimeout() {
        val store = ManagedRestrictions.get(context)
        runBlocking { store.refresh() }
        val approved = store.captureConfigurationApproval()
        holdRefresh {
            createActivity(visible = false)
            assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
            // Let the real deadline expire without relying on a sleep or a
            // simulated main looper clock to order background coroutines.
            assertFalse(runBlocking { store.awaitCurrentForPolicy() })
            assertFalse(store.isCurrent)
            assertEquals(0, broker.connectionCount)
        }
        connect()
        assertTrue(approved())
        assertConnectionReused()
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun stoppingTheLastHostCancelsAConnectionWaitingForSettings() {
        runBlocking { ManagedRestrictions.get(context).refresh() }
        holdRefresh {
            val host = createActivity(visible = false)
            assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
            host.stop()
            assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
        }
        pumpFrames()
        assertEquals(0, broker.connectionCount)
        assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
    }

    private fun holdRefresh(action: () -> Unit) {
        val store = ManagedRestrictions.get(context)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            Bundle()
        }
        try {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            action()
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
            runBlocking { store.awaitCurrent() }
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun willTemplateWaitsForWebViewAndResolvesOffTheLifecycleThread() {
        checkWillDuringWarmup(templated = true)
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun literalWillCanConnectWhileWebViewIsStillWarmingUp() {
        checkWillDuringWarmup(templated = false)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [MqttWebSettingsShadow::class],
    )
    fun disconnectResolvesEventTopicWithoutWebViewOnMain() {
        val gate = WebViewStartupGate(beginStartup = { it() })
        WebViewStartup.setGateForTests(gate)
        MqttWebSettingsShadow.unsafeLookups.set(0)
        settings.mqttPublishEventTopic =
            $$"handoff/${DEFAULT_USER_AGENT}/${EVENT_TYPE}"
        try {
            createActivity(visible = false)
            connect()
            MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
            awaitCondition { connection.disconnected.count == 0L }
            val topic = "handoff/Test WebView/${context.packageName}/disconnecting"
            assertEquals(1, connection.publications.count { it.topic == topic })
            assertEquals(0, MqttWebSettingsShadow.unsafeLookups.get())
        } finally {
            gate.complete()
            WebViewStartup.setGateForTests(null)
        }
    }

    private fun checkWillDuringWarmup(templated: Boolean) {
        val gate = WebViewStartupGate(beginStartup = {})
        WebViewStartup.setGateForTests(gate)
        MqttWebSettingsShadow.unsafeLookups.set(0)
        settings.mqttWillPayload =
            if (templated) {
                $$"${DEFAULT_USER_AGENT}"
            } else {
                "offline"
            }
        try {
            assertFalse(MqttManager.isInitialized())
            createActivity(visible = false)
            assertTrue(MqttManager.isInitialized())
            assertFalse(gate.ready.value)
            assertEquals(0, MqttWebSettingsShadow.unsafeLookups.get())
            if (templated) {
                gate.complete()
            }
            connect()
            assertEquals(
                if (templated) {
                    "Test WebView/${context.packageName}"
                } else {
                    "offline"
                },
                connection.will?.payload,
            )
            assertEquals(0, MqttWebSettingsShadow.unsafeLookups.get())
        } finally {
            gate.complete()
            WebViewStartup.setGateForTests(null)
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun activityTakesOverAServiceConnectionWaitingForWebView() {
        withPendingServiceConnection { gate ->
            createActivity(visible = false)
            awaitSubscriptions(2)
            destroyService()
            awaitSubscriptions(1)
            gate.complete()
            connect()
            publishRequest("activity-takeover")
            awaitResponse("activity-takeover")
            assertConnectionReused()
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun closingTheOnlyServiceCancelsThePendingMqttConnection() {
        withPendingServiceConnection { gate ->
            destroyService()
            awaitSubscriptions(0)
            assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
            gate.complete()
            assertEquals(0, broker.connectionCount)
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun stoppedActivityCannotOpenASocketWhenTheLastServiceGoesAway() {
        withHeldProvider { gate, _ ->
            val host = createActivity(visible = false)
            assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
            startService()
            awaitSubscriptions(2)
            host.stop()
            assertTrue(MqttForegroundService.isHandlingMessages())
            destroyService()
            assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
            gate.complete()
            assertEquals(0, broker.connectionCount)
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun serviceKeepsAConnectionWaitingForWebViewAfterActivityStops() {
        withHeldProvider { gate, _ ->
            val host = createActivity(visible = false)
            startService()
            awaitSubscriptions(2)
            host.stop()
            gate.complete()
            connect()
            publishRequest("service-takeover")
            awaitResponse("service-takeover")
            assertConnectionReused()
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun manualCancellationWhileWarmingUpSurvivesAHostHandoff() {
        withPendingServiceConnection { gate ->
            createActivity(visible = false)
            awaitSubscriptions(2)
            assertTrue(MqttManager.cancelConnect())
            destroyService()
            gate.complete()
            runBlocking { ManagedRestrictions.get(context).awaitCurrent() }
            pumpFrames()
            assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
            assertEquals(0, broker.connectionCount)
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun replacementServiceRetainsThePendingConnectionWhenTheOldServiceLeaves() {
        withPendingServiceConnection { gate ->
            val original = requireNotNull(serviceController)
            val replacement = createService()
            assertEquals(
                Service.START_STICKY,
                replacement.get().onStartCommand(null, 0, 2),
            )
            destroyService(original)
            awaitSubscriptions(1)
            gate.complete()
            connect()
            publishRequest("replacement-service")
            awaitResponse("replacement-service")
            assertConnectionReused()
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun closingTheServiceDoesNotCancelASeparateManualConnection() {
        withPendingServiceConnection { gate ->
            assertTrue(MqttManager.cancelConnect())
            val errors = CopyOnWriteArrayList<String?>()
            MqttManager.connect(context, onError = errors::add)
            destroyService()
            assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
            gate.complete()
            connect()
            assertTrue(errors.isEmpty())
            assertConnectionReused()
        }
    }

    @Test
    @Config(
        shadows = [MqttWebSettingsShadow::class, BlockingRestrictionsShadow::class],
    )
    fun serviceStillConnectsAfterASlowRefreshDuringWebViewStartup() {
        withPendingServiceConnection { gate ->
            holdRefresh {
                gate.complete()
                // Cross the five-second deadline used by one-off operations
                // while the active service is still waiting for the new policy.
                val store = ManagedRestrictions.get(context)
                assertNull(
                    runBlocking {
                        withTimeoutOrNull(6.seconds) { store.awaitCurrent() }
                    },
                )
                assertEquals(0, broker.connectionCount)
                assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
            }
            connect()
            assertConnectionReused()
        }
    }

    private fun withPendingServiceConnection(action: (WebViewStartupGate) -> Unit) {
        withHeldProvider { gate, started ->
            startService()
            awaitCondition { started.count == 0L }
            assertTrue(MqttForegroundService.isHandlingMessages())
            assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
            assertEquals(0, broker.connectionCount)
            action(gate)
        }
    }

    private fun withHeldProvider(
        action: (WebViewStartupGate, CountDownLatch) -> Unit,
    ) {
        settings.mqttUseForegroundService = true
        settings.mqttWillPayload = $$"${DEFAULT_USER_AGENT}"
        val started = CountDownLatch(1)
        val gate = WebViewStartupGate(beginStartup = { started.countDown() })
        MqttWebSettingsShadow.unsafeLookups.set(0)
        WebViewStartup.setGateForTests(gate)
        try {
            action(gate, started)
            assertEquals(0, MqttWebSettingsShadow.unsafeLookups.get())
        } finally {
            if (!gate.ready.value) {
                // An assertion may have interrupted a still pending handshake.
                MqttManager.cancelConnect()
            }
            gate.complete()
            WebViewStartup.setGateForTests(null)
        }
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class, MqttWebSettingsShadow::class],
    )
    fun settingsReplySurvivesResumeWhileEvaluatingTheUserAgent() {
        checkSettingsReplyDuringRefresh(replaceSession = false)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class, MqttWebSettingsShadow::class],
    )
    fun settingsReplyCannotCrossSessionsWhileEvaluatingTheUserAgent() {
        checkSettingsReplyDuringRefresh(replaceSession = true)
    }

    private fun checkSettingsReplyDuringRefresh(replaceSession: Boolean) {
        settings.userAgent = $$"test-${DEFAULT_USER_AGENT}"
        val host = createActivity(visible = false)
        connect()
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        MqttWebSettingsShadow.whenReading = {
            reading.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }
        try {
            val key = UserSettingsKeys.WebEngine.USER_AGENT
            val filter = JSONObject().put("key", key).put("evaluateVariables", true)
            val request =
                JSONObject()
                    .put("requestType", "get_settings")
                    .put("messageId", "evaluate")
                    .put(
                        "data",
                        JSONObject().put("settings", JSONArray().put(filter)),
                    )
            connection.publish("handoff/requests", request.toString())
            awaitCondition { reading.count == 0L }
            host.controller.pause()
            holdRefresh {
                host.controller.resume()
                val store = ManagedRestrictions.get(context)
                assertFalse(store.isCurrent)
                // Finish the filter while the refresh is still held. Wait for
                // the response worker to suspend before releasing the read.
                val waiters =
                    ReflectionHelpers.getField<MutableStateFlow<*>>(store, "current")
                        .subscriptionCount
                val before = waiters.value
                resume.countDown()
                awaitCondition { waiters.value > before }
                assertTrue(responses("evaluate").isEmpty())
                if (replaceSession) {
                    (mqttField("subscriptionEpoch").get(MqttManager) as AtomicLong)
                        .incrementAndGet()
                }
            }
            publishRequest("follow-up")
            awaitResponse("follow-up")
            assertConnectionReused()
            val replies = responses("evaluate")
            if (replaceSession) {
                assertTrue(replies.isEmpty())
            } else {
                assertEquals(1, replies.size)
                assertTrue(replies.single().payload.contains("test-Test WebView"))
            }
        } finally {
            resume.countDown()
            MqttWebSettingsShadow.whenReading = null
        }
    }

    @Test
    fun actualActivityCollectorsReplyToARealMqttRequestWithoutAService() {
        createConnectedActivity()

        publishRequest("activity-request")
        awaitResponse("activity-request")

        assertSubscriptions(1)
        assertEquals(1, responses("activity-request").size)
        assertEquals(1, broker.connectionCount)
    }

    @Test
    fun statusAfterServiceTeardownReportsTheActiveWindowBrightness() {
        settings.mqttUseForegroundService = true
        val host = createActivity(visible = false)
        connect()
        startService()
        awaitSubscriptions(2)
        destroyService()
        awaitSubscriptions(1)
        val window = host.controller.get().window
        window.attributes = window.attributes.apply { screenBrightness = 0.75f }

        connection.publish(
            "handoff/requests",
            """{"requestType":"get_status","messageId":"window"}""",
        )
        awaitResponse("window")

        val status =
            JSONObject(responses("window").single().payload).getJSONObject("data")
        assertEquals(75, status.getInt("appBrightnessPercentage"))
        assertConnectionReused()
    }

    @Test
    fun firstTransportDeliveriesAreHandledBeforeTheActivityUiComposes() {
        val host = createActivity(visible = false)
        assertSubscriptions(1)
        connect()

        publishSettings("before-ui")
        publishRequest("before-ui")
        publishToastAndAwait("before-ui-toast")
        awaitSettings("before-ui")
        awaitResponse("before-ui")
        assertEquals(
            1,
            appliedSettings.count { it.message.messageId == "before-ui" },
        )
        assertEquals(1, responses("before-ui").size)
        assertTrue(ShadowToast.showedToast("before-ui-toast"))

        host.controller.visible()
        pumpFrames()
        assertSubscriptions(1)
        assertBatchHandledOnce("after-ui")
    }

    @Test
    fun acceptedServiceTakesOverWithBothActualHostsAliveAndNoDuplicateDeliveries() {
        createConnectedActivity()
        assertBatchHandledOnce("activity")

        settings.mqttUseForegroundService = true
        startService()
        awaitSubscriptions(2)
        repeat(3) {
            assertEquals(
                Service.START_STICKY,
                serviceController!!.get().onStartCommand(null, 0, it + 2),
            )
        }
        assertBatchHandledOnce("service")

        assertSubscriptions(2)
        assertConnectionReused()
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun serviceAppliesSettingsAlreadyQueuedForTheActivityOnceInOrder() {
        takeOverBeforeActivityDrains(RemoteMessageManager.settingsFlow) {
            publishSettings(it)
        }
        publishSettings("later")
        awaitSettings("later")
        pumpFrames()

        assertEquals(
            listOf("queued", "later"),
            appliedSettings.map { it.message.messageId },
        )
        assertEquals("https://example.test/later", settings.homeUrl)
        assertConnectionReused()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun serviceAnswersRequestsAlreadyQueuedForTheActivityOnceInOrder() {
        takeOverBeforeActivityDrains(RemoteMessageManager.requestsFlow) {
            publishRequest(it)
        }
        publishRequest("later")
        awaitResponse("later")
        pumpFrames()

        assertEquals(1, responses("queued").size)
        assertEquals(1, responses("later").size)
        assertEquals(
            listOf("queued", "later"),
            publications
                .filter { it.topic == "handoff/responses" }
                .map { JSONObject(it.payload).getString("requestMessageId") },
        )
        assertConnectionReused()
    }

    private fun takeOverBeforeActivityDrains(
        deliveries: SharedFlow<*>,
        publish: (String) -> Unit,
    ) {
        settings.mqttUseForegroundService = true
        createActivity(visible = false)
        connect()
        val service = createService().get()
        pumpFrames()
        assertFalse(MqttForegroundService.isHandlingMessages())
        assertSubscriptions(1)
        val previousUrl = settings.homeUrl

        // Observe the actual TCP delivery without draining the paused main looper.
        runBlocking {
            withTimeout(5.seconds) {
                val queued =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        deliveries.first()
                    }
                publish("queued")
                queued.await()
            }
        }
        assertEquals(previousUrl, settings.homeUrl)
        assertTrue(responses("queued").isEmpty())
        assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
        assertTrue(MqttForegroundService.isHandlingMessages())
    }

    @Test
    fun aRequestedServiceLeavesTheActivityEligibleBeforeItsUiOrServiceStarts() {
        settings.mqttUseForegroundService = true
        createActivity(visible = false)
        connect()

        assertBatchHandledOnce("awaiting-service")

        assertSubscriptions(1)
        assertTrue(settings.mqttUseForegroundService)
        assertConnectionReused()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.Q])
    fun aDeniedPlatformStartRequestKeepsActualActivityHandlersAvailable() {
        settings.mqttUseForegroundService = true
        val host = createConnectedActivity(DeniedMqttServiceActivity::class.java)
        assertTrue(
            (host.controller.get() as DeniedMqttServiceActivity)
                .deniedServiceStarts > 0,
        )
        assertBatchHandledOnce("denied-request")

        assertSubscriptions(1)
        assertTrue(settings.mqttUseForegroundService)
        assertConnectionReused()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.Q])
    fun aDeniedForegroundPromotionHandsDeliveriesBackWithoutChangingThePreference() {
        settings.mqttUseForegroundService = true
        createConnectedActivity()
        val service = createService().get()
        shadowOf(service)
            .setThrowInStartForeground(SecurityException("foreground denied"))

        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 7))
        awaitSubscriptions(1)
        assertEquals(7, shadowOf(service).stopSelfId)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertBatchHandledOnce("denied-promotion")

        assertTrue(settings.mqttUseForegroundService)
        assertConnectionReused()
    }

    @Test
    fun aRejectedRepeatedStartReleasesOwnershipAndTheSameServiceCanRecover() {
        settings.mqttUseForegroundService = true
        val host = createConnectedActivity()
        startService()
        awaitSubscriptions(2)
        val service = serviceController!!.get()
        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        shadowOf(service)
            .setThrowInStartForeground(SecurityException("foreground revoked"))

        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 2))
        awaitSubscriptions(1)
        assertFalse(wakeLock.isHeld)
        assertBatchHandledOnce("revoked")

        shadowOf(service).setThrowInStartForeground(null)
        assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 3))
        awaitSubscriptions(2)
        host.stop()
        assertBatchHandledOnce("recovered-background")

        assertTrue(wakeLock.isHeld)
        assertTrue(settings.mqttUseForegroundService)
        assertConnectionReused()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun rejectedRepeatedStartClosesTheUnownedSubscriptionAndAllowsActivityReconnect() {
        settings.mqttUseForegroundService = true
        settings.mqttAutomaticReconnect = true
        val host = createActivity(visible = false)
        connect()
        startService()
        awaitCondition { MqttForegroundService.isHandlingMessages() }
        host.destroy()
        publishRequest("before-denial")
        awaitResponse("before-denial")
        val service = requireNotNull(serviceController).get()
        shadowOf(service)
            .setThrowInStartForeground(SecurityException("foreground revoked"))
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 2))
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertFalse(MqttForegroundService.isHandlingMessages())
        destroyService()
        awaitSubscriptions(0)
        awaitCondition {
            connection.disconnected.count == 0L &&
                MqttManager.getState() == MqttClientState.DISCONNECTED
        }
        assertTrue(settings.mqttUseForegroundService)
        createActivity(visible = false)
        connect()
        publishRequest("after-denial")
        awaitResponse("after-denial")
        assertEquals(2, broker.connectionCount)
        assertEquals(1, responses("after-denial").size)
    }

    @Test
    fun serviceDestructionReturnsToTheActivityAndAReplacementCanTakeOver() {
        settings.mqttUseForegroundService = true
        createConnectedActivity()
        startService()
        awaitSubscriptions(2)
        val oldWakeLock = ShadowPowerManager.getLatestWakeLock()

        destroyService()
        awaitSubscriptions(1)
        assertFalse(oldWakeLock.isHeld)
        assertBatchHandledOnce("after-service-destroy")

        startService()
        awaitSubscriptions(2)
        assertBatchHandledOnce("replacement-service")
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertTrue(settings.mqttUseForegroundService)
        assertConnectionReused()
    }

    @Test
    fun olderServiceCleanupCannotRevokeTheReplacementServiceConnection() {
        settings.mqttUseForegroundService = true
        val host = createConnectedActivity()
        startService()
        val oldService = serviceController!!
        val replacement = createService()
        assertEquals(
            Service.START_STICKY,
            replacement.get().onStartCommand(null, 0, 2),
        )

        destroyService(oldService)
        awaitSubscriptions(2)
        clearStoppedServiceIntents()
        host.destroy()
        awaitSubscriptions(1)
        assertNull(shadowOf(context).nextStoppedService)
        assertBatchHandledOnce("replacement-after-old-cleanup")

        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertConnectionReused()
    }

    @Test
    fun stoppingAFallbackActivityDisconnectsRejectsLateDeliveriesAndCanReconnect() {
        settings.mqttUseForegroundService = true
        val host = createConnectedActivity()

        host.stop()
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
        assertInactiveDeliveriesAreUnclaimed(
            "fallback-stopped",
            RemoteMessage.Source.MQTT,
        )
        host.controller.start().resume()
        connect()
        assertBatchHandledOnce("fallback-restarted")

        assertSubscriptions(1)
        assertTrue(settings.mqttUseForegroundService)
        assertEquals(2, broker.connectionCount)
    }

    @Test
    fun destroyingAFallbackActivityCancelsItsUnownedPendingHandshake() {
        settings.mqttUseForegroundService = true
        val initialCommandHosts = mqttHostCount()
        val host = createActivity()
        connection = broker.awaitConnection()

        host.destroy()
        connection.acknowledgeConnect()
        awaitSubscriptions(0)
        awaitCondition { connection.disconnected.count == 0L }
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }

        assertEquals(initialCommandHosts, mqttHostCount())
        assertTrue(connection.subscriptions.isEmpty())
        assertTrue(connection.publications.isEmpty())
        assertTrue(settings.mqttUseForegroundService)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun serviceRestoresMqttWhenActivityStopsBeforeDisconnectAcknowledgement() {
        settings.mqttUseForegroundService = true
        settings.mqttAutomaticReconnect = true
        val host = createActivity(visible = false)
        connect()
        val first = connection
        first.shouldAcknowledge = { !it.isDisconnectEvent() }

        stopWhileServiceChecksSettings(host)
        // Keep the old client CONNECTED until the service has taken ownership.
        awaitCondition { first.publications.any { it.isDisconnectEvent() } }
        assertEquals(MqttClientState.CONNECTED, MqttManager.getState())
        first.acknowledgePublication(
            first.publications.first { it.isDisconnectEvent() },
        )

        assertServiceRestoresMqtt(first)
    }

    private fun LoopbackMqttBroker.Publication.isDisconnectEvent() =
        topic == "handoff/events" &&
            JSONObject(payload).optString("eventType") == "disconnecting"

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun serviceRestoresMqttWhenActivityStopsBeforeConnectAcknowledgement() {
        settings.mqttUseForegroundService = true
        settings.mqttAutomaticReconnect = true
        val host = createActivity(visible = false)
        val first = broker.awaitConnection()

        stopWhileServiceChecksSettings(host)
        assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
        first.acknowledgeConnect()

        assertServiceRestoresMqtt(first)
        assertTrue(first.subscriptions.isEmpty())
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun delayedServiceHonoursCancellationBeforeTheFirstSocket() {
        settings.mqttUseForegroundService = true
        runBlocking { ManagedRestrictions.get(context).refresh() }
        holdRefresh {
            createActivity(visible = false)
            startService()
            assertFalse(MqttForegroundService.isHandlingMessages())
            assertEquals(MqttClientState.CONNECTING, MqttManager.getState())
            assertTrue(MqttManager.cancelConnect())
            assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
        }

        assertServiceStaysDisconnected(expectedConnections = 0)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun delayedServiceHonoursCancellationAfterALateConnectAcknowledgement() {
        settings.mqttUseForegroundService = true
        createActivity(visible = false)
        val first = broker.awaitConnection()
        holdRefresh {
            startService()
            assertFalse(MqttForegroundService.isHandlingMessages())
            assertTrue(MqttManager.cancelConnect())
            first.acknowledgeConnect()
            // Release policy only after the manager has retired the shutdown.
            awaitCondition {
                first.disconnected.count == 0L &&
                    mqttField("pendingDisconnect").get(MqttManager) == null
            }
        }

        assertServiceStaysDisconnected(expectedConnections = 1)
        assertTrue(first.subscriptions.isEmpty())
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun delayedServiceHonoursACompletedManualDisconnect() {
        settings.mqttUseForegroundService = true
        createActivity(visible = false)
        connect()
        val closed = CountDownLatch(1)
        holdRefresh {
            startService()
            assertFalse(MqttForegroundService.isHandlingMessages())
            MqttManager.disconnect(
                DisconnectCause.USER_INITIATED_DISCONNECT,
                onDisconnected = { closed.countDown() },
            )
            awaitCondition {
                connection.disconnected.count == 0L && closed.count == 0L
            }
        }

        assertServiceStaysDisconnected(expectedConnections = 1)
    }

    private fun assertServiceStaysDisconnected(expectedConnections: Int) {
        awaitCondition { MqttForegroundService.isHandlingMessages() }
        pumpFrames()
        assertEquals(MqttClientState.DISCONNECTED, MqttManager.getState())
        assertEquals(expectedConnections, broker.connectionCount)
    }

    @Test
    fun onlyAFreshServiceIntentCanRestoreMqttAfterManualDisconnect() {
        settings.mqttUseForegroundService = true
        createActivity(visible = false)
        connect()
        val first = connection
        val queued = requireNotNull(shadowOf(context).nextStartedService)
        assertEquals(
            MqttForegroundService::class.java.name,
            queued.component?.className,
        )
        val closed = CountDownLatch(1)
        MqttManager.disconnect(
            DisconnectCause.USER_INITIATED_DISCONNECT,
            onDisconnected = { closed.countDown() },
        )
        awaitCondition { first.disconnected.count == 0L && closed.count == 0L }

        val service = createService().get()
        assertEquals(Service.START_STICKY, service.onStartCommand(queued, 0, 1))
        assertServiceStaysDisconnected(expectedConnections = 1)

        initMqttForegroundService(context, start = true)
        val fresh = requireNotNull(shadowOf(context).nextStartedService)
        assertEquals(Service.START_STICKY, service.onStartCommand(fresh, 0, 2))
        awaitCondition { MqttManager.getState() == MqttClientState.CONNECTING }
        assertServiceRestoresMqtt(first)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun queuedServiceRestoresALaterManualConnectionAfterBackgrounding() {
        settings.mqttUseForegroundService = true
        settings.mqttAutomaticReconnect = true
        val host = createConnectedActivity()
        val queued = requireNotNull(shadowOf(context).nextStartedService)
        assertEquals(
            MqttForegroundService::class.java.name,
            queued.component?.className,
        )
        val closed = CountDownLatch(1)
        MqttManager.disconnect(
            DisconnectCause.USER_INITIATED_DISCONNECT,
            onDisconnected = { closed.countDown() },
        )
        awaitCondition { connection.disconnected.count == 0L && closed.count == 0L }

        MqttManager.connect(context)
        connect()
        publishRequest("manual")
        awaitResponse("manual")
        host.stop()
        awaitCondition {
            connection.disconnected.count == 0L &&
                mqttField("pendingDisconnect").get(MqttManager) == null
        }

        // Android finally delivers the original intent, with no fresh start.
        val service = createService().get()
        assertEquals(Service.START_STICKY, service.onStartCommand(queued, 0, 1))
        awaitCondition { MqttForegroundService.isHandlingMessages() }
        awaitCondition { broker.connectionCount == 3 }
        connect()
        publishRequest("restored")
        awaitResponse("restored")
        assertEquals(1, responses("restored").size)
        assertEquals(3, broker.connectionCount)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun queuedServiceRestoresManualReconnectStoppedBeforeConnack() {
        checkManualReconnectDuringHandshake(cancel = false)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun queuedServiceHonoursCancellationOfTheSecondHandshake() {
        checkManualReconnectDuringHandshake(cancel = true)
    }

    private fun checkManualReconnectDuringHandshake(cancel: Boolean) {
        settings.mqttUseForegroundService = true
        settings.mqttAutomaticReconnect = true
        val host = createActivity(visible = false)
        connect()
        val queued = requireNotNull(shadowOf(context).nextStartedService)
        val closed = CountDownLatch(1)
        MqttManager.disconnect(
            DisconnectCause.USER_INITIATED_DISCONNECT,
            onDisconnected = { closed.countDown() },
        )
        awaitCondition { connection.disconnected.count == 0L && closed.count == 0L }

        MqttManager.connect(context)
        val retry = broker.awaitConnection()
        if (cancel) {
            assertTrue(MqttManager.cancelConnect())
        }
        host.stop()
        retry.acknowledgeConnect()
        awaitCondition {
            retry.disconnected.count == 0L &&
                mqttField("pendingDisconnect").get(MqttManager) == null
        }
        assertTrue(retry.subscriptions.isEmpty())
        val service = createService().get()
        assertEquals(Service.START_STICKY, service.onStartCommand(queued, 0, 1))
        if (cancel) {
            assertServiceStaysDisconnected(expectedConnections = 2)
            return
        }
        awaitCondition { MqttForegroundService.isHandlingMessages() }
        connect()
        publishRequest("reconnected")
        awaitResponse("reconnected")
        assertEquals(1, responses("reconnected").size)
        assertEquals(3, broker.connectionCount)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun restartAcknowledgedBeforeAndroidDeliversTheStartIntentReportsSuccessOnce() {
        checkRestartBeforeDelivery(cancel = false)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun restartCanBeCancelledWhileAndroidHoldsTheStartIntent() {
        checkRestartBeforeDelivery(cancel = true)
    }

    private fun checkRestartBeforeDelivery(cancel: Boolean) {
        settings.mqttUseForegroundService = true
        val host = createActivity(visible = false)
        connect()
        val queued = requireNotNull(shadowOf(context).nextStartedService)
        val first = connection
        first.shouldAcknowledge = { !it.isDisconnectEvent() }
        val errors = CopyOnWriteArrayList<String?>()
        val successes = AtomicInteger()
        MqttManager.restart(
            context,
            DisconnectCause.USER_INITIATED_RESTART,
            onConnected = { successes.incrementAndGet() },
            onError = errors::add,
        )
        host.stop()
        awaitCondition { first.publications.any { it.isDisconnectEvent() } }
        first.acknowledgePublication(
            first.publications.first { it.isDisconnectEvent() },
        )
        awaitCondition {
            first.disconnected.count == 0L &&
                (errors.isNotEmpty() ||
                    MqttManager.getState() == MqttClientState.CONNECTING)
        }
        assertTrue(errors.isEmpty())
        assertEquals(0, successes.get())
        assertEquals(1, broker.connectionCount)
        if (cancel) {
            assertTrue(MqttManager.cancelConnect())
        }
        val service = createService().get()
        assertEquals(Service.START_STICKY, service.onStartCommand(queued, 0, 1))
        if (cancel) {
            assertServiceStaysDisconnected(expectedConnections = 1)
            assertEquals(listOf("MQTT restart cancelled."), errors.toList())
            assertEquals(0, successes.get())
            return
        }
        awaitCondition { MqttForegroundService.isHandlingMessages() }
        assertServiceRestoresMqtt(first)
        assertEquals(emptyList<String?>(), errors.toList())
        assertEquals(1, successes.get())
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun restartAcknowledgedBeforeServiceReadinessReportsSuccessOnce() {
        val errors = CopyOnWriteArrayList<String?>()
        val successes = AtomicInteger()
        withAcknowledgedRestart(
            errors,
            onConnected = { successes.incrementAndGet() },
        ) {
            assertTrue(errors.isEmpty())
            assertEquals(0, successes.get())
        }
        awaitCondition { MqttForegroundService.isHandlingMessages() }
        assertServiceRestoresMqtt(connection)
        assertTrue(errors.isEmpty())
        assertEquals(1, successes.get())
    }

    private fun withAcknowledgedRestart(
        errors: MutableList<String?>,
        onConnected: (() -> Unit)? = null,
        beforeReady: () -> Unit,
    ) {
        settings.mqttUseForegroundService = true
        val host = createActivity(visible = false)
        connect()
        holdRefresh {
            startService()
            assertFalse(MqttForegroundService.isHandlingMessages())
            MqttManager.restart(
                context,
                DisconnectCause.USER_INITIATED_RESTART,
                onConnected = onConnected,
                onError = errors::add,
            )
            host.stop()
            awaitCondition {
                connection.disconnected.count == 0L &&
                    MqttManager.getState() == MqttClientState.CONNECTING
            }
            assertEquals(1, broker.connectionCount)
            beforeReady()
        }
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun serviceFinishesAUserRestartWhenTheActivityStopsDuringStartup() {
        settings.mqttUseForegroundService = true
        val host = createActivity(visible = false)
        connect()
        val first = connection
        first.shouldAcknowledge = { !it.isDisconnectEvent() }
        val errors = CopyOnWriteArrayList<String?>()
        val successes = AtomicInteger()
        holdRefresh {
            startService()
            assertFalse(MqttForegroundService.isHandlingMessages())
            MqttManager.restart(
                context,
                DisconnectCause.USER_INITIATED_RESTART,
                onConnected = { successes.incrementAndGet() },
                onError = errors::add,
            )
            host.stop()
        }

        awaitCondition {
            MqttForegroundService.isHandlingMessages() &&
                first.publications.any { it.isDisconnectEvent() }
        }
        first.acknowledgePublication(
            first.publications.first { it.isDisconnectEvent() },
        )
        assertServiceRestoresMqtt(first)
        assertTrue(errors.isEmpty())
        assertEquals(1, successes.get())
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun manualCancellationEndsAnAcknowledgedRestartBeforeTheServiceIsReady() {
        val errors = CopyOnWriteArrayList<String?>()
        withAcknowledgedRestart(errors) {
            assertTrue(MqttManager.cancelConnect())
        }
        assertServiceStaysDisconnected(expectedConnections = 1)
        assertEquals(listOf("MQTT restart cancelled."), errors.toList())
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun serviceTeardownEndsAnAcknowledgedRestartWithoutConnecting() {
        val errors = CopyOnWriteArrayList<String?>()
        withAcknowledgedRestart(errors) { destroyService() }
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
        assertFalse(MqttForegroundService.isHandlingMessages())
        assertEquals(1, broker.connectionCount)
        assertEquals(listOf("MQTT restart cancelled."), errors.toList())
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun manualStopCanStillCancelARestartAdoptedByTheService() {
        settings.mqttUseForegroundService = true
        val host = createActivity(visible = false)
        connect()
        connection.shouldAcknowledge = { !it.isDisconnectEvent() }
        val errors = CopyOnWriteArrayList<String?>()
        holdRefresh {
            startService()
            MqttManager.restart(
                context,
                DisconnectCause.USER_INITIATED_RESTART,
                onError = errors::add,
            )
            host.stop()
        }
        awaitCondition {
            MqttForegroundService.isHandlingMessages() &&
                connection.publications.any { it.isDisconnectEvent() }
        }
        MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
        connection.acknowledgePublication(
            connection.publications.first { it.isDisconnectEvent() },
        )
        awaitCondition { connection.disconnected.count == 0L && errors.isNotEmpty() }

        assertEquals(listOf("MQTT restart cancelled."), errors.toList())
        assertServiceStaysDisconnected(expectedConnections = 1)
    }

    private fun stopWhileServiceChecksSettings(host: ActivityHost) {
        holdRefresh {
            startService()
            assertFalse(MqttForegroundService.isHandlingMessages())
            host.stop()
        }
        awaitCondition { MqttForegroundService.isHandlingMessages() }
    }

    private fun assertServiceRestoresMqtt(first: LoopbackMqttBroker.Connection) {
        awaitCondition { first.disconnected.count == 0L }
        connect()
        publishRequest("background-handoff")
        awaitResponse("background-handoff")
        assertEquals(1, responses("background-handoff").size)
        assertEquals(2, broker.connectionCount)
        assertEquals(3, connection.subscriptionCount.get())
    }

    @Test
    fun configurationReplacementRemainsEligibleWhileTheServiceIsUnavailable() {
        settings.mqttUseForegroundService = true
        val oldHost = createConnectedActivity()
        ReflectionHelpers.setField(
            oldHost.controller.get(),
            "mChangingConfigurations",
            true,
        )
        oldHost.destroy()
        assertSubscriptions(hosts = 0, collectors = 1)
        assertTrue(MqttManager.isConnected())

        createActivity(visible = false)
        assertBatchHandledOnce("fallback-replacement-before-ui")

        assertSubscriptions(1)
        assertTrue(settings.mqttUseForegroundService)
        assertConnectionReused()
    }

    @Test
    fun disablingMqttPreventsAFallbackActivityFromClaimingQueuedDeliveries() {
        settings.mqttUseForegroundService = true
        val host = createConnectedActivity()
        val service = createService().get()
        shadowOf(service)
            .setThrowInStartForeground(SecurityException("foreground denied"))
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        awaitSubscriptions(1)
        settings.mqttEnabled = false

        assertInactiveDeliveriesAreUnclaimed(
            "fallback-disabled",
            RemoteMessage.Source.MQTT,
        )
        host.stop()
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
    }

    @Test
    fun disablingForegroundModeHandsMessagesBackToTheExistingActivity() {
        settings.mqttUseForegroundService = true
        createConnectedActivity()
        startService()
        awaitSubscriptions(2)
        assertBatchHandledOnce("service")

        settings.mqttUseForegroundService = false
        assertEquals(
            Service.START_NOT_STICKY,
            serviceController!!.get().onStartCommand(null, 0, 2),
        )
        awaitSubscriptions(1)
        assertBatchHandledOnce("activity")

        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertConnectionReused()
    }

    @Test
    fun stoppingAndRestartingTheActivityKeepsAnAcceptedServiceConnectionAndOnePairOfCollectors() {
        settings.mqttUseForegroundService = true
        val host = createConnectedActivity()
        startService()
        awaitSubscriptions(2)

        host.stop()
        assertBatchHandledOnce("stopped")
        host.controller.start().resume()
        pumpFrames()
        assertBatchHandledOnce("restarted")

        assertSubscriptions(2)
        assertConnectionReused()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.Q])
    fun destroyingTheLastActivityKeepsTheOptedInServiceAndConnectionAlive() {
        settings.mqttUseForegroundService = true
        val host = createConnectedActivity()
        startService()
        awaitSubscriptions(2)
        clearStoppedServiceIntents()

        host.destroy()
        awaitSubscriptions(1)
        assertNull(shadowOf(context).nextStoppedService)
        assertBatchHandledOnce("destroyed")

        assertConnectionReused()
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun destroyingTheActivityDuringConnectDoesNotCancelTheServiceHandshake() {
        settings.mqttUseForegroundService = true
        val host = createActivity()
        connection = broker.awaitConnection()
        startService()
        awaitSubscriptions(2)
        clearStoppedServiceIntents()

        host.destroy()
        awaitSubscriptions(1)
        assertNull(shadowOf(context).nextStoppedService)
        connection.acknowledgeConnect()
        awaitCondition { connection.subscriptions.size == 3 }
        assertBatchHandledOnce("pending-connect")

        assertConnectionReused()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun settingsReceivedDuringRecreationAreAppliedOnceInOrder() {
        duringRecreation(RemoteMessageManager.settingsFlow, ::publishSettings)
        publishSettings("after")
        awaitSettings("after")
        assertEquals(
            listOf("during", "after"),
            appliedSettings.map { it.message.messageId },
        )
        assertEquals("https://example.test/after", settings.homeUrl)
        assertConnectionReused()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun requestsReceivedDuringRecreationAreAnsweredOnceInOrder() {
        duringRecreation(RemoteMessageManager.requestsFlow, ::publishRequest)
        publishRequest("after")
        awaitResponse("after")
        assertEquals(
            listOf("during", "after"),
            publications
                .filter { it.topic == "handoff/responses" }
                .map { JSONObject(it.payload).getString("requestMessageId") },
        )
        assertConnectionReused()
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class, MqttWebSettingsShadow::class],
    )
    fun recreationReplySurvivesRefreshAtPublication() {
        checkRecreationReplyAtPublication(replaceSession = false)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class, MqttWebSettingsShadow::class],
    )
    fun recreationReplyNeverReachesNewSessionAfterRefresh() {
        checkRecreationReplyAtPublication(replaceSession = true)
    }

    private fun checkRecreationReplyAtPublication(replaceSession: Boolean) {
        settings.userAgent = $$"test-${DEFAULT_USER_AGENT}"
        val store = ManagedRestrictions.get(context)
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean()
        val epoch = mqttField("subscriptionEpoch").get(MqttManager) as AtomicLong
        val filter = buildJsonObject {
            put("key", UserSettingsKeys.WebEngine.USER_AGENT)
            put("evaluateVariables", true)
        }
        try {
            duringRecreation(RemoteMessageManager.requestsFlow) { id ->
                // Use the live client and epoch. Start a second read immediately
                // after the session check for the fully evaluated response.
                val client = mqttField("client").get(MqttManager) as Mqtt5AsyncClient
                val approved = store.captureConfigurationApproval()
                MqttWebSettingsShadow.whenReading = { armed.set(true) }
                val session =
                    MqttManager.RequestSession(client, epoch.get()) {
                        val valid = approved()
                        if (valid && armed.compareAndSet(true, false)) {
                            BlockingRestrictionsShadow.onRead = {
                                reading.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                                Bundle()
                            }
                            store.requestRefresh()
                        }
                        valid
                    }
                RemoteMessageManager.emitRequest(
                    InboundSettingsRequest(
                        messageId = id,
                        data =
                            InboundSettingsRequest.SettingsRequestData(
                                arrayOf(filter),
                            ),
                    ),
                    RemoteMessage.Source.MQTT,
                    session,
                )
            }
            awaitCondition { reading.count == 0L }
            assertFalse(store.isCurrent)
            assertTrue(responses("during").isEmpty())
            if (replaceSession) {
                epoch.incrementAndGet()
            }
            release.countDown()
            publishRequest("after")
            awaitResponse("after")
            val expected =
                if (replaceSession) {
                    listOf("after")
                } else {
                    listOf("during", "after")
                }
            assertEquals(
                expected,
                publications
                    .filter { it.topic == "handoff/responses" }
                    .map { JSONObject(it.payload).getString("requestMessageId") },
            )
            assertConnectionReused()
        } finally {
            release.countDown()
            MqttWebSettingsShadow.whenReading = null
            BlockingRestrictionsShadow.onRead = null
        }
    }

    private fun duringRecreation(
        deliveries: SharedFlow<*>,
        publish: (String) -> Unit,
    ) {
        val oldHost = createActivity(visible = false)
        connect()
        ReflectionHelpers.setField(
            oldHost.controller.get(),
            "mChangingConfigurations",
            true,
        )
        oldHost.destroy()
        assertSubscriptions(hosts = 0, collectors = 1)
        assertTrue(MqttManager.isConnected())

        // Wait for the broker delivery itself before creating the replacement.
        runBlocking {
            withTimeout(5.seconds) {
                val received =
                    async(start = CoroutineStart.UNDISPATCHED) { deliveries.first() }
                publish("during")
                received.await()
            }
        }
        pumpFrames()
        assertTrue(appliedSettings.isEmpty())
        assertTrue(responses("during").isEmpty())
        createActivity(visible = false)
        assertSubscriptions(1)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun remoteForegroundOptOutClosesTheLastTransportAndAllowsActivityReconnect() {
        settings.mqttUseForegroundService = true
        settings.mqttAutomaticReconnect = true
        val host = createActivity(visible = false)
        connect()
        startService()
        awaitCondition { MqttForegroundService.isHandlingMessages() }
        host.destroy()
        publishRequest("before")
        awaitResponse("before")
        connection.publish(
            "handoff/settings",
            JSONObject()
                .put("messageId", "foreground-off")
                .put("showToast", false)
                .put(
                    "data",
                    JSONObject()
                        .put(
                            "settings",
                            JSONObject()
                                .put(
                                    UserSettingsKeys.Mqtt.USE_FOREGROUND_SERVICE,
                                    false,
                                ),
                        ),
                )
                .toString(),
        )
        awaitSettings("foreground-off")
        assertFalse(settings.mqttUseForegroundService)
        assertTrue(settings.mqttEnabled)
        awaitCondition {
            shadowOf(requireNotNull(serviceController).get()).isStoppedBySelf
        }
        destroyService()
        awaitSubscriptions(0)
        awaitCondition {
            connection.disconnected.count == 0L &&
                MqttManager.getState() == MqttClientState.DISCONNECTED
        }
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        createActivity(visible = false)
        connect()
        publishRequest("after")
        awaitResponse("after")
        assertEquals(2, broker.connectionCount)
        assertEquals(1, responses("after").size)
    }

    @Test
    fun abandonedRecreationReleasesTheCollectorsAndTransport() {
        val host = createActivity(visible = false)
        connect()
        ReflectionHelpers.setField(
            host.controller.get(),
            "mChangingConfigurations",
            true,
        )
        host.destroy()
        assertSubscriptions(hosts = 0, collectors = 1)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        awaitSubscriptions(0)
        awaitCondition {
            connection.disconnected.count == 0L &&
                MqttManager.getState() == MqttClientState.DISCONNECTED
        }
        assertEquals(1, broker.connectionCount)
    }

    @Test
    fun configurationRecreationSubscribesBeforeReusingTheExistingConnection() {
        val oldHost = createConnectedActivity()
        ReflectionHelpers.setField(
            oldHost.controller.get(),
            "mChangingConfigurations",
            true,
        )
        oldHost.destroy()
        assertSubscriptions(hosts = 0, collectors = 1)
        assertTrue(MqttManager.isConnected())

        val replacement = createActivity(visible = false)
        assertSubscriptions(1)
        assertBatchHandledOnce("replacement-before-ui")
        replacement.controller.visible()
        pumpFrames()

        assertSubscriptions(1)
        assertConnectionReused()
    }

    @Test
    fun aDisabledActivityDoesNotClaimQueuedSettingsRequestsOrNativeCommands() {
        val host = createConnectedActivity()
        settings.mqttEnabled = false

        assertInactiveDeliveriesAreUnclaimed("disabled", RemoteMessage.Source.MQTT)
        settings.mqttUseForegroundService = true
        host.stop()
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
    }

    @Test
    fun aStoppedActivityWithoutAServiceDoesNotClaimQueuedDeliveries() {
        val host = createConnectedActivity()
        host.stop()

        assertInactiveDeliveriesAreUnclaimed("stopped", RemoteMessage.Source.MQTT)
    }

    @Test
    fun activityMqttCollectorsLeaveUnifiedPushEnvelopesUnclaimed() {
        createConnectedActivity()

        assertInactiveDeliveriesAreUnclaimed(
            "unifiedpush",
            RemoteMessage.Source.UNIFIEDPUSH,
        )
    }

    @Test
    fun repeatedStartsSubscribeOnceAndDoNotDuplicateActivityDeliveries() {
        val host = createConnectedActivity()
        repeat(3) { i ->
            // Preserve the connection across this stop so subscription ownership is
            // isolated.
            ReflectionHelpers.setField(
                host.controller.get(),
                "mChangingConfigurations",
                true,
            )
            host.stop()
            host.controller.start().resume()
            ReflectionHelpers.setField(
                host.controller.get(),
                "mChangingConfigurations",
                false,
            )
            pumpFrames()
            assertBatchHandledOnce("restart-$i")
            assertSubscriptions(1)
        }

        assertConnectionReused()
    }

    @Test
    fun destroyingANonForegroundActivityDisconnectsAndRemovesItsCommandHost() {
        val initialCommandHosts = mqttHostCount()
        val host = createConnectedActivity()
        assertEquals(initialCommandHosts + 1, mqttHostCount())
        val toastCount = ShadowToast.shownToastCount()

        host.destroy()
        assertEquals(initialCommandHosts, mqttHostCount())
        awaitSubscriptions(0)
        awaitCondition { MqttManager.getState() == MqttClientState.DISCONNECTED }
        dispatchToastAndAwait("after-destroy", RemoteMessage.Source.MQTT)

        assertEquals(toastCount, ShadowToast.shownToastCount())
    }

    @Test
    fun homeAndNormalLauncherTasksTransferMqttOwnershipWithoutDuplicates() {
        val home = createConnectedActivity(HomeActivity::class.java)
        assertTrue(home.controller.get().isApplicationEventHost())
        assertBatchHandledOnce("home-active")

        val launcher = createActivity()
        awaitSubscriptions(2)
        assertFalse(home.controller.get().isApplicationEventHost())
        assertTrue(launcher.controller.get().isApplicationEventHost())
        assertBatchHandledOnce("launcher-active")

        launcher.destroy()
        awaitSubscriptions(1)
        assertTrue(home.controller.get().isApplicationEventHost())
        assertBatchHandledOnce("home-restored")
        assertConnectionReused()
    }

    @Test
    fun overlappingActivitiesShareOneClaimAndDestroyingTheOldHostKeepsTheNewHost() {
        val oldHost = createConnectedActivity()
        createActivity()
        awaitSubscriptions(2)
        assertBatchHandledOnce("overlap")

        oldHost.destroy()
        awaitSubscriptions(1)
        assertBatchHandledOnce("remaining")

        assertConnectionReused()
    }

    // A cold Compose attachment can exceed the MQTT handshake deadline on
    // busy workers. Acknowledge CONNECT before attaching the visible view.
    private fun createConnectedActivity(
        activityClass: Class<out MainActivity> = MainActivity::class.java,
    ): ActivityHost {
        val host = createActivity(visible = false, activityClass = activityClass)
        connect()
        host.controller.visible()
        pumpFrames()
        return host
    }

    private fun createActivity(
        visible: Boolean = true,
        activityClass: Class<out MainActivity> = MainActivity::class.java,
    ): ActivityHost {
        val controller = Robolectric.buildActivity(activityClass).create()
        val content = controller.get().findViewById<ViewGroup>(android.R.id.content)
        val view = content.getChildAt(0) as ComposeView
        val frameClock = BroadcastFrameClock()
        val scope =
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + frameClock)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view.setParentCompositionContext(recomposer)
        val host = ActivityHost(controller, view, frameClock, scope, recomposer)
        activities.add(host)
        controller.start().resume()
        if (visible) {
            controller.visible()
            pumpFrames()
        }
        return host
    }

    private fun connect() {
        connection = broker.awaitConnection()
        connection.acknowledgeConnect()
        awaitCondition { connection.subscriptions.size == 3 }
        assertTrue(MqttManager.isConnected())
    }

    private fun startService() {
        check(serviceController == null)
        assertEquals(
            Service.START_STICKY,
            createService().get().onStartCommand(null, 0, 1),
        )
    }

    private fun createService(): ServiceController<MqttForegroundService> =
        Robolectric.buildService(MqttForegroundService::class.java).create().also {
            services.add(it)
            serviceController = it
        }

    private fun destroyService(
        controller: ServiceController<MqttForegroundService> =
            requireNotNull(serviceController),
    ) {
        controller.destroy()
        services.remove(controller)
        if (serviceController === controller) {
            serviceController = null
        }
    }

    private fun assertConnectionReused() {
        assertTrue(MqttManager.isConnected())
        assertEquals(1, broker.connectionCount)
        assertEquals(3, connection.subscriptionCount.get())
    }

    private fun publishRequest(id: String) {
        connection.publish(
            "handoff/requests",
            JSONObject()
                .put("requestType", "get_settings")
                .put("messageId", id)
                .toString(),
        )
    }

    private fun publishSettings(id: String) {
        connection.publish(
            "handoff/settings",
            JSONObject()
                .put("messageId", id)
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
                                    "https://example.test/$id",
                                ),
                        ),
                )
                .toString(),
        )
    }

    private fun assertBatchHandledOnce(prefix: String) {
        val ids = (0..3).map { "$prefix-$it" }
        ids.forEach { id ->
            publishSettings(id)
            publishRequest(id)
        }
        ids.forEach {
            awaitSettings(it)
            awaitResponse(it)
        }
        val toastCount = ShadowToast.shownToastCount()
        publishToastAndAwait("$prefix-toast")
        // Drain the main-thread activity collectors after the eligible handlers
        // finish.
        pumpFrames()
        assertEquals(
            ids,
            appliedSettings
                .filter { it.message.messageId in ids }
                .map { it.message.messageId },
        )
        ids.forEach { id ->
            assertEquals(
                "settings $id",
                1,
                appliedSettings.count { it.message.messageId == id },
            )
            assertEquals("response $id", 1, responses(id).size)
        }
        assertTrue(
            appliedSettings
                .filter { it.message.messageId in ids }
                .all { it.source == RemoteMessage.Source.MQTT },
        )
        assertEquals("https://example.test/${ids.last()}", settings.homeUrl)
        val expectedToastCount = toastCount + 1
        // The saved pre-action count determines the expected post-action count.
        @Suppress("KotlinMisorderedAssertEqualsArguments")
        assertEquals(expectedToastCount, ShadowToast.shownToastCount())
        assertTrue(ShadowToast.showedToast("$prefix-toast"))
    }

    private fun publishToastAndAwait(id: String) = runBlocking {
        val dispatched =
            async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                RemoteMessageManager.commandsFlow.first {
                    it.message.messageId == id
                }
            }
        try {
            connection.publish(
                "handoff/commands",
                JSONObject()
                    .put("command", "toast")
                    .put("messageId", id)
                    .put("interact", false)
                    .put("data", JSONObject().put("message", id))
                    .toString(),
            )
            awaitConditionSuspending { dispatched.isCompleted }
            assertEquals(RemoteMessage.Source.MQTT, dispatched.await().source)
            pumpFrames()
        } finally {
            dispatched.cancel()
        }
    }

    private fun dispatchToastAndAwait(id: String, source: RemoteMessage.Source) =
        runBlocking {
            val dispatched =
                async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    RemoteMessageManager.commandsFlow.first {
                        it.message.messageId == id
                    }
                }
            try {
                RemoteMessageManager.emitCommand(
                    InboundToastCommand(
                        messageId = id,
                        interact = false,
                        data = InboundToastCommand.ToastData(id),
                    ),
                    source,
                    canDispatch = { true },
                )
                awaitConditionSuspending { dispatched.isCompleted }
                assertEquals(source, dispatched.await().source)
            } finally {
                dispatched.cancel()
            }
        }

    private fun assertInactiveDeliveriesAreUnclaimed(
        id: String,
        source: RemoteMessage.Source,
    ) {
        val initialHome = settings.homeUrl
        val initialToasts = ShadowToast.shownToastCount()
        val settingsEnvelope =
            RemoteMessage(
                InboundSettingsMessage(
                    messageId = id,
                    showToast = false,
                    reloadActivity = false,
                    data =
                        InboundSettingsMessage.SettingsUpdateData(
                            buildJsonObject {
                                put(
                                    UserSettingsKeys.WebContent.HOME_URL,
                                    "https://example.test/rejected",
                                )
                            },
                        ),
                ),
                source,
            )
        val requestEnvelope =
            RemoteMessage<InboundRequestMessage>(
                InboundSettingsRequest(messageId = id),
                source,
            )
        // Inject an already-decoded delivery to test a late queued event after
        // stop/disable.
        runBlocking {
            (RemoteMessageManager.settingsFlow
                    as MutableSharedFlow<RemoteMessage<InboundSettingsMessage>>)
                .emit(settingsEnvelope)
            (RemoteMessageManager.requestsFlow
                    as MutableSharedFlow<RemoteMessage<InboundRequestMessage>>)
                .emit(requestEnvelope)
        }
        pumpFrames()
        dispatchToastAndAwait("$id-toast", source)

        assertTrue(
            "inactive settings must stay unclaimed",
            settingsEnvelope.tryClaim(),
        )
        assertTrue(
            "inactive request must stay unclaimed",
            requestEnvelope.tryClaim(),
        )
        assertEquals(initialHome, settings.homeUrl)
        assertEquals(initialToasts, ShadowToast.shownToastCount())
        assertTrue(appliedSettings.none { it.message.messageId == id })
        assertTrue(responses(id).isEmpty())
    }

    private fun responses(id: String): List<LoopbackMqttBroker.Publication> {
        connection.publications.drainTo(publications)
        return publications.filter {
            it.topic == "handoff/responses" &&
                JSONObject(it.payload).optString("requestMessageId") == id
        }
    }

    private fun awaitResponse(id: String) = awaitCondition {
        responses(id).isNotEmpty()
    }

    private fun awaitSettings(id: String) = awaitCondition {
        appliedSettings.any { it.message.messageId == id }
    }

    private fun assertSubscriptions(
        hosts: Int,
        collectors: Int = hosts.coerceAtMost(1),
    ) {
        assertEquals("MQTT hosts", hosts, mqttHostCount())
        assertEquals(
            "settings collectors",
            collectors,
            (RemoteMessageManager.settingsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value,
        )
        assertEquals(
            "request collectors",
            collectors,
            (RemoteMessageManager.requestsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value,
        )
    }

    private fun awaitSubscriptions(hosts: Int) = awaitCondition {
        val count = hosts.coerceAtMost(1)
        mqttHostCount() == hosts &&
            (RemoteMessageManager.settingsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value == count &&
            (RemoteMessageManager.requestsFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value == count
    }

    private fun clearStoppedServiceIntents() {
        while (shadowOf(context).nextStoppedService != null) {
            /* drain prior onStart cleanup */
        }
    }

    private fun pumpFrames() {
        repeat(6) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            activities.filter { !it.destroyed }.forEach { it.nextFrame() }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun awaitCondition(condition: () -> Boolean) = runBlocking {
        awaitConditionSuspending(condition)
    }

    private suspend fun awaitConditionSuspending(condition: () -> Boolean) {
        try {
            withTimeout(5.seconds) {
                while (!condition()) {
                    broker.assertHealthy()
                    pumpFrames()
                    delay(1.milliseconds)
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError(
                "MQTT handoff timed out; state=${MqttManager.getState()}; logs=${MqttManager.debugLogHistory}",
                e,
            )
        }
    }

    private fun mqttField(name: String) =
        MqttManager.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun mqttHostCount() =
        (RemoteMessageManager.javaClass
                .getDeclaredField("mqttHosts")
                .apply { isAccessible = true }
                .get(RemoteMessageManager) as Collection<*>)
            .size

    private fun lockField(name: String) =
        LockStateSingleton.javaClass.getDeclaredField(name).apply {
            isAccessible = true
        }

    private class ActivityHost(
        val controller: ActivityController<out MainActivity>,
        private val view: ComposeView,
        private val frameClock: BroadcastFrameClock,
        private val scope: CoroutineScope,
        private val recomposer: Recomposer,
    ) {
        var destroyed = false
            private set

        private var frameNanos = 0L

        fun nextFrame() {
            frameNanos += 16_000_000L
            frameClock.sendFrame(frameNanos)
        }

        fun stop() {
            if (controller.get().lifecycle.currentState == Lifecycle.State.RESUMED) {
                controller.pause()
            }
            if (controller.get().lifecycle.currentState == Lifecycle.State.STARTED) {
                controller.stop()
            }
        }

        fun destroy() {
            if (destroyed) {
                return
            }
            stop()
            controller.destroy()
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            destroyed = true
        }
    }
}

/**
 * Exercises the production start helper's exception path from actual onStart
 * callbacks.
 */
class DeniedMqttServiceActivity : MainActivity() {
    var deniedServiceStarts = 0
        private set

    override fun startForegroundService(service: Intent): ComponentName? {
        if (service.component?.className == MqttForegroundService::class.java.name) {
            deniedServiceStarts++
            throw IllegalStateException("foreground service start denied")
        }
        return super.startForegroundService(service)
    }
}

@Implements(WebSettings::class)
class MqttWebSettingsShadow {
    companion object {
        val unsafeLookups = AtomicInteger()
        @Volatile var whenReading: (() -> Unit)? = null

        // Robolectric invokes the static WebSettings method reflectively.
        @Suppress("unused")
        @JvmStatic
        @Implementation
        fun getDefaultUserAgent(context: Context): String {
            whenReading?.invoke()
            if (
                !WebViewStartup.ready.value ||
                    Looper.myLooper() == Looper.getMainLooper() ||
                    Thread.holdsLock(MqttManager)
            ) {
                unsafeLookups.incrementAndGet()
            }
            return "Test WebView/${context.packageName}"
        }
    }
}
