package uk.nktnet.webviewkiosk.managers

import android.content.Context
import android.util.Log
import java.util.ArrayDeque
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.INSTANCE_DEFAULT
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandJsonParser
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.config.unifiedpush.UnifiedPushEndpoint
import uk.nktnet.webviewkiosk.config.unifiedpush.UnifiedPushVariableName
import uk.nktnet.webviewkiosk.handlers.RemoteInboundHandler
import uk.nktnet.webviewkiosk.utils.BaseJson
import uk.nktnet.webviewkiosk.utils.isPackageInstalled
import uk.nktnet.webviewkiosk.utils.isValidVapidPublicKey
import uk.nktnet.webviewkiosk.utils.replaceVariables

data class UnifiedPushLogEntry(
    val timestamp: Date,
    val tag: String,
    val message: String?,
)

object UnifiedPushManager {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val logHistory = ArrayDeque<UnifiedPushLogEntry>(100)
    val debugLog: SharedFlow<UnifiedPushLogEntry>
        field = MutableSharedFlow<UnifiedPushLogEntry>(extraBufferCapacity = 100)

    fun addDebugLog(tag: String, message: String? = null) {
        val logEntry = UnifiedPushLogEntry(Date(), tag, message)
        synchronized(logHistory) {
            if (logHistory.size >= 100) {
                logHistory.removeFirst()
            }
            logHistory.addLast(logEntry)
        }
        scope.launch {
            debugLog.emit(logEntry)
        }
    }

    val debugLogHistory: List<UnifiedPushLogEntry>
        get() = synchronized(logHistory) { logHistory.toList() }

    fun clearLogs() {
        synchronized(logHistory) {
            logHistory.clear()
        }
    }

    fun getSavedDistributor(context: Context): String? {
        return UnifiedPush.getSavedDistributor(context)
    }

    fun getAckDistributor(context: Context): String? {
        return UnifiedPush.getAckDistributor(context)
    }

    fun saveDistributor(context: Context, distributor: String) {
        try {
            UnifiedPush.saveDistributor(context, distributor)
            addDebugLog("saved success", "distributor: $distributor")
        } catch (e: Exception) {
            Log.e(javaClass.simpleName, "Failed to save distributor", e)
            addDebugLog("saved failed", "distributor: $distributor")
        }
    }

    fun register(context: Context) {
        val userSettings = UserSettings(context)
        val instance = getInstance(context)

        if (userSettings.unifiedPushDistributor.isBlank()) {
            addDebugLog(
                "register error",
                """
                instance=$instance
                messageForDistributor=${userSettings.unifiedPushMessageForDistributor}
                error: distributor cannot be blank
                """
                    .trimIndent(),
            )
            ToastManager.show(
                context,
                context.getString(R.string.ui_error_distributor_cannot_be_blank),
            )
            return
        }

        if (!isPackageInstalled(context, userSettings.unifiedPushDistributor)) {
            addDebugLog(
                "register error",
                """
                instance=$instance
                messageForDistributor=${userSettings.unifiedPushMessageForDistributor}
                error: distributor is not installed (${userSettings.unifiedPushDistributor})
                """
                    .trimIndent(),
            )
            ToastManager.show(
                context,
                context.getString(R.string.ui_error_distributor_is_not_installed),
            )
            return
        }
        if (
            userSettings.unifiedPushVapidPublicKey.isNotEmpty() &&
                !isValidVapidPublicKey(userSettings.unifiedPushVapidPublicKey)
        ) {
            addDebugLog(
                "register error",
                """
                instance=$instance
                messageForDistributor=${userSettings.unifiedPushMessageForDistributor}
                error: invalid VAPID public key
                """
                    .trimIndent(),
            )
            ToastManager.show(
                context,
                context.getString(R.string.ui_error_invalid_vapid_public_key),
            )
            return
        }

        try {
            saveDistributor(context, userSettings.unifiedPushDistributor)
            UnifiedPush.register(
                context,
                instance,
                userSettings.unifiedPushMessageForDistributor.takeIf {
                    it.isNotBlank()
                },
                userSettings.unifiedPushVapidPublicKey.takeIf {
                    it.isNotBlank()
                },
            )
            addDebugLog(
                "registered",
                """
                instance=$instance
                messageForDistributor=${userSettings.unifiedPushMessageForDistributor}
                """
                    .trimIndent(),
            )
        } catch (e: Exception) {
            Log.e(javaClass.simpleName, "Failed to register distributor", e)
            addDebugLog(
                "register error",
                """
                instance=$instance
                messageForDistributor=${userSettings.unifiedPushMessageForDistributor}
                error: $e
                """
                    .trimIndent(),
            )
        }
    }

    fun unregister(context: Context) {
        val instance = getInstance(context)
        try {
            UnifiedPush.unregister(context, instance)
            val systemSettings = SystemSettings(context)
            systemSettings.unifiedpushEndpoint = null
            addDebugLog(
                "unregistered",
                """
                instance: $instance
                """
                    .trimIndent(),
            )
        } catch (e: Exception) {
            addDebugLog(
                "unregister error",
                """
                instance: $instance
                error: $e
                """
                    .trimIndent(),
            )
        }
    }

    fun getInstance(context: Context): String {
        val userSettings = UserSettings(context)
        val systemSettings = SystemSettings(context)
        val instance =
            if (userSettings.unifiedPushInstance.isNotEmpty()) {
                replaceVariables(
                    userSettings.unifiedPushInstance,
                    mapOf(
                        UnifiedPushVariableName.APP_INSTANCE_ID.name to
                            systemSettings.appInstanceId,
                    ),
                )
            } else {
                INSTANCE_DEFAULT
            }
        return instance
    }

    private fun acceptsInstance(
        context: Context,
        instance: String,
        event: String,
    ): Boolean {
        val expectedInstance = getInstance(context)
        if (instance == expectedInstance) {
            return true
        }
        addDebugLog(
            "$event (ignored)",
            """
            instance: $instance
            expected instance: $expectedInstance

            Reason:
            - callback belongs to a different registration instance
            """
                .trimIndent(),
        )
        return false
    }

    // ===================================================================== //

    fun handleMessage(context: Context, message: PushMessage, instance: String) {
        val userSettings = UserSettings(context)
        val contentString = message.content.toString(Charsets.UTF_8)

        if (!userSettings.unifiedPushEnabled) {
            addDebugLog(
                "message received (ignored)",
                """
                instance: $instance
                decrypted: ${message.decrypted}

                Reason:
                - UnifiedPush is not enabled.
                """
                    .trimIndent(),
            )
            return
        }

        if (!acceptsInstance(context, instance, "message received")) {
            return
        }

        if (
            !(message.decrypted ||
                userSettings.unifiedPushProcessUnencryptedMessages)
        ) {
            addDebugLog(
                "message received (ignored)",
                """
                instance: $instance
                decrypted: ${false}

                Reason:
                - message failed to decrypt or was unencrypted
                """
                    .trimIndent(),
            )
            return
        }
        if (contentString.isNotEmpty()) {
            runCatching {
                val json = JSONObject(contentString)
                val messageType = json.optString("type")

                fun matchesTargets(
                    targetInstances: Set<String>?,
                    targetUsernames: Set<String>?,
                ): Boolean {
                    val appInstanceId = SystemSettings(context).appInstanceId
                    val matches =
                        ((targetInstances.isNullOrEmpty() ||
                            appInstanceId in targetInstances) &&
                            (targetUsernames.isNullOrEmpty() ||
                                userSettings.mqttUsername in targetUsernames))
                    if (!matches) {
                        addDebugLog(
                            "message received (ignored)",
                            """
                            instance: $instance
                            decrypted: ${message.decrypted}
                            type: $messageType

                            Reason:
                            - target instance or username does not match this device
                            """
                                .trimIndent(),
                        )
                    }
                    return matches
                }

                when (messageType) {
                    "command" -> {
                        val commandMessage =
                            InboundCommandJsonParser.decodeFromString<
                                InboundCommandMessage,
                            >(
                                contentString,
                            )
                        if (
                            !matchesTargets(
                                commandMessage.targetInstances,
                                commandMessage.targetUsernames,
                            )
                        ) {
                            return
                        }
                        handleCommand(context, commandMessage, instance)
                    }
                    "settings" -> {
                        val settingsMessage =
                            BaseJson.decodeFromString<InboundSettingsMessage>(
                                contentString,
                            )
                        if (
                            !matchesTargets(
                                settingsMessage.targetInstances,
                                settingsMessage.targetUsernames,
                            )
                        ) {
                            return
                        }
                        RemoteInboundHandler.handleInboundSettings(
                            context,
                            settingsMessage,
                            RemoteMessageManager.RemoteMessage.Source.UNIFIEDPUSH,
                        )
                    }
                    "" -> {
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string.ui_unifiedpush_type_property_is_empty,
                            ),
                        )
                    }
                    else -> {
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string
                                    .ui_unifiedpush_unsupported_message_type_value,
                                messageType,
                            ),
                        )
                    }
                }
                addDebugLog(
                    "message received",
                    """
                    instance: $instance
                    decrypted: ${message.decrypted}
                    type: $messageType
                    """
                        .trimIndent(),
                )
            }
                .onFailure { throwable ->
                    addDebugLog(
                        "message handler error",
                        """
                    |instance: $instance
                    |reason: ${throwable.message}
                    """
                            .trimMargin(),
                    )
                    ToastManager.show(
                        context,
                        context.getString(
                            R.string
                                .ui_unifiedpush_failed_to_handle_message_see_debug_logs_fo,
                        ),
                    )
                }
        }
    }

    private fun handleCommand(
        context: Context,
        command: InboundCommandMessage,
        instance: String,
    ) {
        val appContext = context.applicationContext
        RemoteMessageManager.emitCommand(
            command,
            RemoteMessageManager.RemoteMessage.Source.UNIFIEDPUSH,
            appContext,
        ) { e ->
            addDebugLog(
                "command handler error",
                "instance: $instance\nreason: ${e.message}",
            )
            ToastManager.show(
                appContext,
                "UnifiedPush: failed to handle command. See debug logs for details.",
            )
        }
    }

    fun handleNewEndpoint(
        context: Context,
        endpoint: PushEndpoint,
        instance: String,
    ) {
        if (!acceptsInstance(context, instance, "new endpoint")) {
            return
        }
        ToastManager.show(
            context,
            context.getString(R.string.ui_unifiedpush_new_endpoint),
        )
        val systemSettings = SystemSettings(context)
        val userSettings = UserSettings(context)
        systemSettings.unifiedpushEndpoint =
            if (userSettings.unifiedPushStoreEndpointCredentials) {
                UnifiedPushEndpoint.fromPushEndpoint(
                    endpoint,
                    redacted = false,
                )
            } else {
                UnifiedPushEndpoint.createRedactEndpoint(endpoint.temporary)
            }
        addDebugLog(
            "new endpoint",
            """
            instance: $instance
            temporary: ${endpoint.temporary}
            url: ${endpoint.url}
            """
                .trimIndent(),
        )
    }

    fun handleUnregistered(context: Context, instance: String) {
        if (!acceptsInstance(context, instance, "unregistered")) {
            return
        }
        val systemSettings = SystemSettings(context)
        systemSettings.unifiedpushEndpoint = null
        ToastManager.show(
            context,
            context.getString(R.string.ui_unifiedpush_unregistered_called),
        )
        addDebugLog(
            "unregistered",
            "instance: $instance",
        )
    }

    fun handleTempUnavailable(context: Context, instance: String) {
        if (!acceptsInstance(context, instance, "temp unavailable")) {
            return
        }
        ToastManager.show(
            context,
            context.getString(R.string.ui_unifiedpush_temporarily_unavailable),
        )
        addDebugLog(
            "temp unavailable",
            "instance: $instance",
        )
    }

    fun handleRegistrationFailed(
        context: Context,
        reason: FailedReason,
        instance: String,
    ) {
        if (!acceptsInstance(context, instance, "register failed")) {
            return
        }
        ToastManager.show(
            context,
            context.getString(R.string.ui_unifiedpush_registration_failed),
        )
        addDebugLog(
            "register failed",
            """
            instance: $instance
            reason: $reason
            """
                .trimIndent(),
        )
    }
}
