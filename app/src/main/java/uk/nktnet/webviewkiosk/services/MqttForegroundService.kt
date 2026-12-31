package uk.nktnet.webviewkiosk.services

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import com.hivemq.client.mqtt.MqttClientState
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.handlers.RemoteInboundHandler
import uk.nktnet.webviewkiosk.managers.CustomNotificationManager
import uk.nktnet.webviewkiosk.managers.CustomNotificationType
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager

class MqttForegroundService : Service() {
    companion object {
        private val messageHost = AtomicReference<MqttForegroundService?>(null)

        fun isHandlingMessages(): Boolean =
            messageHost.get()?.canHandleRemoteMessages() == true

        // A single pending connection can outlive the host that requested it.
        // Check current ownership again after settings or WebView warm-up.
        internal fun connectForHost(
            context: Context,
            verifiedRevision: Long? = null,
        ) {
            MqttManager.connect(
                context,
                canStart = { MainActivity.hasStartedHost() || isHandlingMessages() },
                verifiedRevision = verifiedRevision,
                waitForSettings = true,
            )
        }
    }

    @Volatile private var isServiceActive = false
    @Volatile private var notificationGeneration = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startupJob: Job? = null
    private var pollLockTaskModeJob: Job? = null
    private var unregisterCommandHost: (() -> Unit)? = null
    private var mqttSettingsJob: Job? = null
    private var mqttRequestJob: Job? = null
    private var lastStatus: MqttClientState? = null
    private var receiverRegistered = false
    private lateinit var wakeLock: PowerManager.WakeLock

    private val systemReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // A broadcast already queued by Android can arrive after a stop or
                // activity/service handoff even though the receiver was
                // unregistered.
                if (!canHandleRemoteMessages()) {
                    return
                }
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        MqttManager.publishScreenOnEvent()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        MqttManager.publishScreenOffEvent()
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        MqttManager.publishUserPresentEvent()
                    }
                    else -> Unit
                }
            }
        }

    private fun startProcessing() {
        if (!receiverRegistered) {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
            registerReceiver(systemReceiver, filter)
            receiverRegistered = true
        }
        if (!::wakeLock.isInitialized) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock =
                pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "${MqttForegroundService::class.java.name}:partial-wakelock",
                )
            wakeLock.setReferenceCounted(false)
        }
        if (!wakeLock.isHeld) {
            @SuppressLint("WakelockTimeout") wakeLock.acquire()
        }

        isServiceActive = true
        if (unregisterCommandHost == null) {
            unregisterCommandHost =
                RemoteMessageManager.registerMqttCommandHost(applicationContext) {
                    canHandleRemoteMessages()
                }
        }
        // Subscribe before restoring MQTT so its first delivery cannot race startup.
        if (mqttSettingsJob?.isActive != true) {
            mqttSettingsJob =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    RemoteMessageManager.settingsFlow.collect { settings ->
                        if (
                            settings.tryClaimMqtt(
                                this@MqttForegroundService,
                                ::canHandleRemoteMessages,
                            )
                        ) {
                            RemoteInboundHandler.handleInboundSettings(
                                this@MqttForegroundService,
                                settings.message,
                                settings.source,
                            )
                        }
                    }
                }
        }
        if (mqttRequestJob?.isActive != true) {
            mqttRequestJob =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    RemoteMessageManager.requestsFlow.collect { request ->
                        if (
                            request.tryClaimMqtt(
                                this@MqttForegroundService,
                                ::canHandleRemoteMessages,
                            )
                        ) {
                            RemoteInboundHandler.handleInboundMqttRequest(
                                this@MqttForegroundService,
                                request,
                            )
                        }
                    }
                }
        }
        // A start request alone is insufficient: keep the activity eligible until
        // all
        // service handlers are registered after a successful foreground promotion.
        messageHost.set(this)
    }

    private fun canHandleRemoteMessages(): Boolean =
        isServiceActive && messageHost.get() === this && serviceEnabled()

    private fun serviceEnabled(): Boolean {
        val settings = UserSettings(this)
        return settings.mqttEnabled && settings.mqttUseForegroundService
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val restrictions = ManagedRestrictions.get(applicationContext)
        startupJob?.cancel()
        // A known disable must release an existing host immediately.
        if (restrictions.isCurrent && !serviceEnabled()) {
            return stopAfterRejectedStart(startId)
        }
        if (
            !restrictions.isCurrent ||
                MqttManager.getState() == MqttClientState.DISCONNECTED
        ) {
            // A warm sticky restart can precede a managed change broadcast.
            // Meet the foreground deadline without acquiring a wake lock or
            // claiming messages while the worker verifies a new connection.
            try {
                promoteToForeground()
            } catch (e: Exception) {
                Log.e(javaClass.simpleName, "Unable to promote MQTT service", e)
                return stopAfterRejectedStart(startId)
            }
            startupJob =
                scope.launch(Dispatchers.Main.immediate) {
                    val revision = restrictions.requestDeliveryCheck()
                    restrictions.awaitRevision(revision)
                    startReady(startId, revision)
                }
            return START_STICKY
        }
        return startReady(startId)
    }

    private fun startReady(startId: Int, verifiedRevision: Long? = null): Int {
        if (!serviceEnabled()) {
            return stopAfterRejectedStart(startId)
        }

        notificationGeneration++
        try {
            promoteToForeground()
            startProcessing()
        } catch (e: Exception) {
            Log.e(
                javaClass.simpleName,
                "Unable to start MQTT foreground service",
                e,
            )
            return stopAfterRejectedStart(startId)
        }

        // A configured manager may still be disconnected after a failed attempt.
        // Preserve a live connect/reconnect, but restore a stopped connection.
        if (MqttManager.getState() == MqttClientState.DISCONNECTED) {
            try {
                // Remote owner actions perform their own live verification.
                // Discovery here must not block foreground-service startup.
                scope.launch {
                    try {
                        DeviceOwnerManager.init(applicationContext)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(
                            javaClass.simpleName,
                            "Unable to refresh device owner state",
                            e,
                        )
                    }
                }
                connectForHost(applicationContext, verifiedRevision)
            } catch (e: Exception) {
                Log.e(
                    javaClass.simpleName,
                    "Unable to restore MQTT after service restart",
                    e,
                )
                return stopAfterRejectedStart(startId)
            }
        }

        if (!canHandleRemoteMessages()) {
            return stopAfterRejectedStart(startId)
        }
        if (pollLockTaskModeJob?.isActive != true) {
            pollLockTaskModeJob = scope.launch {
                while (isServiceActive) {
                    val generation = notificationGeneration
                    val status = MqttManager.getState()
                    // Publish on the lifecycle thread so teardown cannot race
                    // notify().
                    withContext(Dispatchers.Main) {
                        if (!isServiceActive) {
                            return@withContext
                        }
                        if (!canHandleRemoteMessages()) {
                            stopProcessing()
                            stopSelf()
                            return@withContext
                        }
                        // A repeated start may have already shown a more recent
                        // status.
                        if (generation != notificationGeneration) {
                            return@withContext
                        }
                        if (lastStatus == null || status != lastStatus) {
                            updateNotification(status)
                            lastStatus = status
                        }
                    }
                    delay(1000.milliseconds)
                }
            }
        }
        return START_STICKY
    }

    private fun promoteToForeground() {
        val contentIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        // A sticky restart may be the first entry point in a fresh process.
        CustomNotificationManager.init(applicationContext)
        ServiceCompat.startForeground(
            this,
            CustomNotificationType.MQTT_SERVICE,
            CustomNotificationManager.buildMqttServiceNotification(
                this,
                contentIntent,
                "Status: ${MqttManager.getState().name}",
            ),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
            } else {
                0
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopProcessing()
        scope.cancel()
        super.onDestroy()
    }

    @Suppress("SameReturnValue")
    private fun stopAfterRejectedStart(startId: Int): Int {
        stopProcessing()
        stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun stopProcessing() {
        isServiceActive = false
        startupJob?.cancel()
        startupJob = null
        // A late cleanup must not revoke a replacement service's ownership.
        if (
            messageHost.compareAndSet(this, null) && !MainActivity.hasStartedHost()
        ) {
            MqttManager.cancelPendingHostConnection()
        }
        notificationGeneration++
        pollLockTaskModeJob?.cancel()
        pollLockTaskModeJob = null
        lastStatus = null
        unregisterCommandHost?.invoke()
        unregisterCommandHost = null
        mqttSettingsJob?.cancel()
        mqttSettingsJob = null
        mqttRequestJob?.cancel()
        mqttRequestJob = null
        if (receiverRegistered) {
            receiverRegistered = false
            try {
                unregisterReceiver(systemReceiver)
            } catch (e: IllegalArgumentException) {
                Log.w(
                    javaClass.simpleName,
                    "MQTT receiver was already unregistered",
                    e,
                )
            }
        }
        if (::wakeLock.isInitialized && wakeLock.isHeld) {
            wakeLock.release()
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun updateNotification(newStatus: MqttClientState) {
        val contentIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )

        val notification =
            CustomNotificationManager.buildMqttServiceNotification(
                this,
                contentIntent,
                "Status: $newStatus",
            )
        CustomNotificationManager.updateServiceNotification(
            this,
            CustomNotificationType.MQTT_SERVICE,
            notification,
        )
    }
}
