package uk.nktnet.webviewkiosk.handlers

import android.content.Context
import android.os.Build
import android.util.Log
import android.webkit.WebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.R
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
import uk.nktnet.webviewkiosk.utils.getMediaVolumePercentage
import uk.nktnet.webviewkiosk.utils.getStatus
import uk.nktnet.webviewkiosk.utils.getSystemInfo
import uk.nktnet.webviewkiosk.utils.openPackageAsync
import uk.nktnet.webviewkiosk.utils.setMediaVolumePercentage
import uk.nktnet.webviewkiosk.utils.wakeScreen
import uk.nktnet.webviewkiosk.utils.webview.WebViewNavigation
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup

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
                        val webView = WebView(context)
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
                DeviceOwnerManager.withPolicy {
                    // Never wait for a refresh while holding the policy lock.
                    if (!approval.canDispatch()) {
                        return@withPolicy
                    }
                    val canLock =
                        DeviceOwnerManager.getCapabilities(context).lockDevice
                    if (!approval.canDispatch()) {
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
                )
            }
            // Webview-related commands are handled in WebviewScreen.kt
            else -> Unit
        }
    }

    fun handleInboundSettings(
        context: Context,
        settings: InboundSettingsMessage,
        source: RemoteMessageManager.RemoteMessage.Source,
    ) {
        val userSettings = UserSettings(context)
        if (!userSettings.importJson(settings.data.settings.toString())) {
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

    suspend fun handleInboundMqttRequest(
        context: Context,
        delivery: RemoteMessageManager.RemoteMessage<InboundRequestMessage>,
    ) {
        val request = delivery.message
        val session = delivery.mqttRequestSession
        if (!MqttManager.isRequestSessionCurrent(session)) {
            return
        }
        try {
            processInboundMqttRequest(context, request, session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(javaClass.simpleName, "Failed to handle MQTT request", e)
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
        val userSettings = UserSettings(context)
        when (request) {
            is InboundStatusRequest -> {
                MqttManager.publishStatusResponse(
                    request,
                    getStatus(context),
                    session,
                )
            }
            is InboundSettingsRequest -> {
                val settings = userSettings.exportJson()
                MqttManager.publishSettingsResponse(request, settings, session)
            }
            is InboundSystemInfoRequest -> {
                MqttManager.publishSystemInfoResponse(
                    request,
                    DeviceOwnerManager.withPolicy { getSystemInfo(context) },
                    session,
                )
            }
            is InboundLaunchablePackagesRequest -> {
                MqttManager.publishLaunchablePackagesResponse(
                    request,
                    withContext(Dispatchers.IO) {
                        AppFlowManager.getLaunchablePackageNames(
                                context,
                                request.data.filterLockTaskPermitted,
                            )
                            .sorted()
                    },
                    session,
                )
            }
            is InboundLockTaskPackagesRequest -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    MqttManager.publishLockTaskPermittedPackagesResponse(
                        request,
                        DeviceOwnerManager.withPolicy {
                            AppFlowManager.getLockTaskPackageNames(context).sorted()
                        },
                        session,
                    )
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
        activityName.startsWith(packageName) -> activityName
        activityName.startsWith(".") -> packageName + activityName
        else -> "$packageName.$activityName"
    }
}
