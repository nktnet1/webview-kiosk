package uk.nktnet.webviewkiosk.handlers

import android.content.Context
import android.os.Build
import android.util.Log
import android.webkit.WebView
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundClearCacheCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundClearHistoryCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundErrorRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundLaunchPackageCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundLaunchablePackagesRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundLockDeviceCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundLockTaskPackagesRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundNotifyCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundReconnectCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundRequestMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSetVolumeCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundStatusRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSystemInfoRequest
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundToastCommand
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundDisconnectingEvent
import uk.nktnet.webviewkiosk.managers.AppFlowManager
import uk.nktnet.webviewkiosk.managers.CustomNotificationManager
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.states.UserInteractionStateSingleton
import uk.nktnet.webviewkiosk.utils.filterSettingsJson
import uk.nktnet.webviewkiosk.utils.getMediaVolumePercentage
import uk.nktnet.webviewkiosk.utils.getStatus
import uk.nktnet.webviewkiosk.utils.getSystemInfo
import uk.nktnet.webviewkiosk.utils.openPackageAsync
import uk.nktnet.webviewkiosk.utils.setMediaVolumePercentage
import uk.nktnet.webviewkiosk.utils.wakeScreen
import uk.nktnet.webviewkiosk.utils.webview.WebViewNavigation
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup
import uk.nktnet.webviewkiosk.utils.webview.withWebViewProvider

object RemoteInboundHandler {
    internal suspend fun handleInboundCommand(
        context: Context,
        command: InboundCommandMessage,
        approval: RemoteMessageManager.CommandApproval,
    ) {
        if (!approval.awaitCurrent()) {
            return
        }
        val userSettings = UserSettings(context)
        val systemSettings = SystemSettings(context)

        if (
            command is InboundLockDeviceCommand &&
                !DeviceOwnerManager.withPolicy {
                    DeviceOwnerManager.hasOwnerPermission(context)
                }
        ) {
            DeviceOwnerManager.initWithDhizukuRetry(context.applicationContext)
        }

        if (!approval.awaitCurrent()) {
            return
        }
        if (command.interact) {
            UserInteractionStateSingleton.onUserInteraction()
        }
        if (command.wakeScreen) {
            wakeScreen(context)
        }
        when (command) {
            is InboundReconnectCommand -> {
                MqttManager.restart(
                    context = context.applicationContext,
                    cause =
                        OutboundDisconnectingEvent.DisconnectCause
                            .MQTT_RECONNECT_COMMAND_RECEIVED,
                )
            }
            is InboundClearHistoryCommand -> {
                systemSettings.history.awaitReady()
                if (approval.awaitCurrent()) {
                    WebViewNavigation.clearHistory(systemSettings).await()
                }
            }
            is InboundClearCacheCommand -> {
                WebViewStartup.awaitReady(context.applicationContext)
                withContext(Dispatchers.Main) {
                    if (!approval.awaitCurrent()) {
                        return@withContext
                    }
                    try {
                        val webView = withWebViewProvider { WebView(context) }
                        try {
                            webView.clearCache(true)
                        } finally {
                            webView.destroy()
                        }
                    } catch (e: Exception) {
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string
                                    .settings_more_action_toast_cache_clear_failed,
                            ),
                        )
                        Log.e(
                            javaClass.simpleName,
                            "Failed to clear webView cache",
                            e,
                        )
                    }
                }
            }
            is InboundToastCommand -> {
                if (!command.data?.message.isNullOrEmpty()) {
                    ToastManager.show(context, command.data.message)
                }
            }
            is InboundLockDeviceCommand ->
                DeviceOwnerManager.withPolicy(context, approval.canDispatch) {
                    canDispatch ->
                    val canLock =
                        DeviceOwnerManager.getCapabilities(context).lockDevice
                    if (!canDispatch()) {
                        return@withPolicy
                    }
                    if (canLock) {
                        try {
                            DeviceOwnerManager.DPM.lockNow()
                        } catch (e: Exception) {
                            Log.e(javaClass.simpleName, "Failed to lock device", e)
                            ToastManager.show(
                                context,
                                context.getString(
                                    R.string.ui_failed_to_lock_device_value,
                                    e.message,
                                ),
                            )
                        }
                    } else {
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string
                                    .ui_cannot_lock_device_without_device_owner_privileges,
                            ),
                        )
                    }
                }
            is InboundNotifyCommand -> {
                if (userSettings.allowNotifications) {
                    CustomNotificationManager.sendInboundNotifyCommandNotification(
                        context,
                        command,
                    )
                } else {
                    ToastManager.show(
                        context,
                        context.getString(
                            R.string
                                .ui_cannot_execute_notify_command_notifications_disabled_i,
                        ),
                    )
                }
            }
            is InboundSetVolumeCommand -> {
                try {
                    if (setMediaVolumePercentage(context, command.data.volume)) {
                        MqttManager.publishVolumeChangedEvent(
                            getMediaVolumePercentage(context),
                        )
                    } else {
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string
                                    .ui_cannot_change_media_volume_on_this_device,
                            ),
                        )
                    }
                } catch (e: Exception) {
                    Log.e(javaClass.simpleName, "Failed to set media volume", e)
                    ToastManager.show(
                        context,
                        context.getString(
                            R.string.ui_failed_to_set_media_volume_value,
                            e.message,
                        ),
                    )
                }
            }
            is InboundLaunchPackageCommand -> {
                openPackageAsync(
                    context,
                    command.data.packageName,
                    normaliseActivityName(
                        command.data.packageName,
                        command.data.activityName,
                    ),
                    canDispatch = approval.canDispatch,
                    awaitApproval = approval::awaitCurrent,
                )
            }
            // Webview-related commands are handled in WebviewScreen.kt
            else -> Unit
        }
    }

    suspend fun handleInboundSettings(
        context: Context,
        settings: InboundSettingsMessage,
        source: RemoteMessageManager.RemoteMessage.Source,
        approved: () -> Boolean,
    ) {
        val userSettings = UserSettings(context)
        try {
            if (
                !userSettings.importJson(settings.data.settings.toString(), approved)
            ) {
                return
            }
        } catch (e: IOException) {
            Log.e(javaClass.simpleName, "Could not save inbound settings", e)
            ToastManager.show(
                context,
                context.getString(R.string.ui_settings_commit_failed),
            )
            return
        }
        RemoteMessageManager.emitSettingsApplied(settings, source)

        if (settings.showToast) {
            /** NOTE: reload action will be handled in main activity */
            val action =
                if (settings.reloadActivity) {
                    "applied"
                } else {
                    "received"
                }
            ToastManager.show(
                context,
                context.getString(R.string.ui_remote_settings_value, action),
            )
        }
    }

    private suspend fun canReply(
        context: Context,
        session: MqttManager.RequestSession?,
    ): Boolean {
        val restrictions = ManagedRestrictions.get(context)
        return restrictions.awaitApproval {
            MqttManager.isRequestSessionCurrent(session)
        }
    }

    suspend fun handleInboundMqttRequest(
        context: Context,
        delivery: RemoteMessageManager.RemoteMessage<InboundRequestMessage>,
    ) {
        val request = delivery.message
        val session = delivery.mqttRequestSession
        if (!canReply(context, session)) {
            return
        }
        try {
            processInboundMqttRequest(context, request, session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(javaClass.simpleName, "Failed to handle MQTT request", e)
            if (!canReply(context, session)) {
                return
            }
            try {
                MqttManager.publishErrorResponse(
                    InboundErrorRequest(
                        messageId = request.messageId,
                        responseTopic = request.responseTopic,
                        correlationData = request.correlationData,
                        payloadStr = request.toString(),
                        error = e.message ?: "Failed to handle MQTT request.",
                    ),
                    session,
                )
            } catch (responseError: CancellationException) {
                throw responseError
            } catch (responseError: Exception) {
                Log.e(
                    javaClass.simpleName,
                    "Failed to publish MQTT request error",
                    responseError,
                )
            }
        }
    }

    private suspend fun processInboundMqttRequest(
        context: Context,
        request: InboundRequestMessage,
        session: MqttManager.RequestSession?,
    ) {
        // Read the result first. A refresh can begin during history startup or a
        // worker lookup. Never wait for managed settings inside the policy lock.
        suspend fun <T> reply(result: T, publish: suspend (T) -> Unit) {
            if (canReply(context, session)) {
                publish(result)
            }
        }

        when (request) {
            is InboundStatusRequest -> {
                reply(getStatus(context)) {
                    MqttManager.publishStatusResponse(request, it, session)
                }
            }
            is InboundSettingsRequest -> {
                // Variable expansion can outlast the original approval. Check
                // the request session after building the complete response.
                val settings =
                    filterSettingsJson(
                        context.applicationContext,
                        UserSettings(context).exportJson(),
                        request.data.settings,
                    )
                reply(settings) {
                    MqttManager.publishSettingsResponse(request, it, session)
                }
            }
            is InboundSystemInfoRequest -> {
                reply(DeviceOwnerManager.withPolicy { getSystemInfo(context) }) {
                    MqttManager.publishSystemInfoResponse(request, it, session)
                }
            }
            is InboundLaunchablePackagesRequest -> {
                val packages =
                    withContext(Dispatchers.IO) {
                        AppFlowManager.getLaunchablePackageNames(
                                context,
                                request.data.filterLockTaskPermitted,
                            )
                            .sorted()
                    }
                reply(packages) {
                    MqttManager.publishLaunchablePackagesResponse(
                        request,
                        it,
                        session,
                    )
                }
            }
            is InboundLockTaskPackagesRequest -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val packages = DeviceOwnerManager.withPolicy {
                        AppFlowManager.getLockTaskPackageNames(context).sorted()
                    }
                    reply(packages) {
                        MqttManager.publishLockTaskPermittedPackagesResponse(
                            request,
                            it,
                            session,
                        )
                    }
                }
            }
            is InboundErrorRequest -> {
                ToastManager.show(
                    context,
                    context.getString(
                        R.string.ui_mqtt_invalid_request_see_debug_logs,
                    ),
                )
                MqttManager.publishErrorResponse(request, session)
            }
        }
    }
}

fun normaliseActivityName(packageName: String, activityName: String?): String? {
    if (activityName.isNullOrBlank()) {
        return null
    }
    return when {
        activityName.startsWith(".") -> packageName + activityName
        // The application's ID can differ from the activity's Java package.
        '.' in activityName -> activityName
        else -> "$packageName.$activityName"
    }
}
