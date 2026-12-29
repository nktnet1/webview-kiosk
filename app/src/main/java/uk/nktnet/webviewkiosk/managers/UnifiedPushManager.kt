package uk.nktnet.webviewkiosk.managers

import android.content.Context
import android.util.Log
import java.util.Date
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.INSTANCE_DEFAULT
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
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
    private val logHistory =
        DebugLogBuffer<UnifiedPushLogEntry> {
            it.tag.length + it.message.orEmpty().length
        }
    val debugLogs = logHistory.entries

    fun addDebugLog(tag: String, message: String? = null) {
        logHistory.append(
            UnifiedPushLogEntry(
                Date(),
                DebugLogBuffer.boundedTag(tag),
                DebugLogBuffer.boundedMessage(message),
            ),
        )
    }

    val debugLogHistory: List<UnifiedPushLogEntry>
        get() = debugLogs.value

    fun clearLogs() {
        logHistory.clear()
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

    fun getInstance(context: Context): String =
        getInstance(UserSettings(context), SystemSettings(context))

    private fun getInstance(
        userSettings: UserSettings,
        systemSettings: SystemSettings,
    ): String {
        val configuredInstance = userSettings.unifiedPushInstance
        val instance =
            if (configuredInstance.isNotEmpty()) {
                replaceVariables(
                    configuredInstance,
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

    suspend fun handleMessage(
        context: Context,
        message: PushMessage,
        instance: String,
    ) {
        val restrictions = ManagedRestrictions.get(context)
        if (!restrictions.awaitCurrentForPolicy()) {
            addDebugLog(
                "message received (ignored)",
                "instance: $instance\nReason:\n- managed settings are unavailable",
            )
            return
        }
        val configurationApproval = restrictions.captureConfigurationApproval()
        fun hasCurrentConfiguration(): Boolean {
            if (configurationApproval()) {
                return true
            }
            addDebugLog(
                "message received (ignored)",
                "instance: $instance\nReason:\n- managed settings changed during message handling",
            )
            return false
        }

        if (!hasCurrentConfiguration()) {
            return
        }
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
                            ) || !hasCurrentConfiguration()
                        ) {
                            return
                        }
                        handleCommand(
                            context,
                            commandMessage,
                            instance,
                            message.decrypted,
                        )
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
                            ) || !hasCurrentConfiguration()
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
        decrypted: Boolean,
    ) {
        val appContext = context.applicationContext
        val userSettings = UserSettings(appContext)
        val systemSettings = SystemSettings(appContext)
        val targetInstances = command.targetInstances
        val targetUsernames = command.targetUsernames
        val canDispatch = {
            userSettings.unifiedPushEnabled &&
                instance == getInstance(userSettings, systemSettings) &&
                (decrypted || userSettings.unifiedPushProcessUnencryptedMessages) &&
                (targetInstances.isNullOrEmpty() ||
                    systemSettings.appInstanceId in targetInstances) &&
                (targetUsernames.isNullOrEmpty() ||
                    userSettings.mqttUsername in targetUsernames)
        }
        // Native policy work and WebView dispatch may finish after the registration
        // or its acceptance rules have changed.
        RemoteMessageManager.emitCommand(
            command,
            RemoteMessageManager.RemoteMessage.Source.UNIFIEDPUSH,
            appContext,
            canDispatch = canDispatch,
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

    suspend fun handleNewEndpoint(
        context: Context,
        endpoint: PushEndpoint,
        instance: String,
    ) {
        // Unlike payloads, registration state cannot simply be discarded if
        // a warm managed configuration read is temporarily unavailable.
        ManagedRestrictions.get(context).awaitCurrent()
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

    suspend fun handleUnregistered(context: Context, instance: String) {
        ManagedRestrictions.get(context).awaitCurrent()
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
