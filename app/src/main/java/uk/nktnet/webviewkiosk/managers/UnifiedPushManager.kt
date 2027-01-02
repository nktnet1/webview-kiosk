package uk.nktnet.webviewkiosk.managers

import android.content.Context
import android.util.Log
import java.io.IOException
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
import uk.nktnet.webviewkiosk.handlers.RemoteInboundHandler
import uk.nktnet.webviewkiosk.utils.BaseJson
import uk.nktnet.webviewkiosk.utils.GlobalVariableResolver
import uk.nktnet.webviewkiosk.utils.isPackageInstalled
import uk.nktnet.webviewkiosk.utils.isValidVapidPublicKey
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup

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

    internal suspend fun clearUnacknowledgedEndpoint(
        settings: SystemSettings,
        expected: UnifiedPushEndpoint,
        readAcknowledgement: () -> String? = { getAckDistributor(settings.context) },
    ): Boolean =
        settings.replaceEndpoint(
            expected,
            null,
            // A distributor can reconnect with identical credentials while we
            // wait for a previous write. The connector checks its database and
            // installed packages, so read it off the main thread.
            preflight = {
                withContext(Dispatchers.IO) { readAcknowledgement().isNullOrBlank() }
            },
        )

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

    suspend fun unregister(context: Context) {
        val instance = getInstance(context)
        val systemSettings = SystemSettings(context)
        val previous = systemSettings.unifiedpushEndpoint
        try {
            UnifiedPush.unregister(context, instance)
            if (previous != null) {
                // The distributor has already unregistered. Finish local cleanup
                // even if the screen closes while another write is in progress.
                withContext(NonCancellable) {
                    systemSettings.replaceEndpoint(previous, null)
                }
            }
            addDebugLog(
                "unregistered",
                """
                instance: $instance
                """
                    .trimIndent(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            addDebugLog("endpoint removal failed", "instance: $instance")
            ToastManager.show(
                context,
                context.getString(R.string.ui_settings_commit_failed),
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

    fun getInstance(context: Context): String = getInstance(UserSettings(context))

    private fun getInstance(userSettings: UserSettings): String =
        normalizeInstance(userSettings.unifiedPushInstance)

    private fun normalizeInstance(value: String): String =
        if (value.isNotEmpty()) {
            value.trim()
        } else {
            INSTANCE_DEFAULT
        }

    private fun acceptsInstance(
        expectedInstance: String,
        instance: String,
        event: String,
    ): Boolean {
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
        systemSettingsForTargets: (Context) -> SystemSettings = ::SystemSettings,
    ) {
        val restrictions = ManagedRestrictions.get(context)
        // The distributor may deliver a message before Android notifies us
        // of a policy change. Read through the shared worker on every delivery.
        val revision = restrictions.requestDeliveryCheck()
        if (!restrictions.awaitCurrentForPolicy(revision)) {
            addDebugLog(
                "message received (ignored)",
                "instance: $instance\nReason:\n- managed settings are unavailable",
            )
            return
        }
        val configurationApproval = restrictions.captureConfigurationApproval()
        suspend fun hasCurrentConfiguration(): Boolean {
            // A resume can start another read while we decode the payload.
            // Wait for that read, keeping the original configuration approval.
            if (
                configurationApproval() ||
                    (restrictions.awaitCurrentForPolicy() && configurationApproval())
            ) {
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

        // The service delivers on IO, but the queued command rechecks approval
        // on the main thread. Never enter WebView from that last check.
        val template = userSettings.raw().unifiedPushInstance
        val resolver = GlobalVariableResolver(context.applicationContext)
        val providerVariables =
            if (template.contains(GlobalVariableResolver.userAgentToken)) {
                WebViewStartup.awaitProviderReady(context)
                resolver.webViewVariables()
            } else {
                emptyMap()
            }
        fun acceptsRegistration(): Boolean =
            userSettings.raw().unifiedPushInstance == template &&
                acceptsInstance(
                    normalizeInstance(
                        resolver.replace(
                            template,
                            providerVariables,
                            trimResult = false,
                        ),
                    ),
                    instance,
                    "message received",
                )

        if (!acceptsRegistration()) {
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

                suspend fun acceptsDelivery(
                    targetInstances: Set<String>?,
                    targetUsernames: Set<String>?,
                ): Boolean {
                    val systemSettings = systemSettingsForTargets(context)
                    var matches: Boolean
                    do {
                        // Local changes do not advance the managed revision.
                        // Recheck the registration and targets after each wait.
                        if (
                            !hasCurrentConfiguration() ||
                                !userSettings.unifiedPushEnabled ||
                                !acceptsRegistration() ||
                                !(message.decrypted ||
                                    userSettings
                                        .unifiedPushProcessUnencryptedMessages)
                        ) {
                            return false
                        }
                        matches =
                            (targetInstances.isNullOrEmpty() ||
                                systemSettings.appInstanceId in targetInstances) &&
                                (targetUsernames.isNullOrEmpty() ||
                                    userSettings.mqttUsername in targetUsernames)
                    } while (!configurationApproval())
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
                            !acceptsDelivery(
                                commandMessage.targetInstances,
                                commandMessage.targetUsernames,
                            )
                        ) {
                            return
                        }
                        handleCommand(
                            context,
                            commandMessage,
                            instance,
                            message.decrypted,
                        ) {
                            configurationApproval() && acceptsRegistration()
                        }
                    }
                    "settings" -> {
                        val settingsMessage =
                            BaseJson.decodeFromString<InboundSettingsMessage>(
                                contentString,
                            )
                        if (
                            !acceptsDelivery(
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
                        ) {
                            configurationApproval() &&
                                userSettings.unifiedPushEnabled &&
                                acceptsRegistration() &&
                                (message.decrypted ||
                                    userSettings
                                        .unifiedPushProcessUnencryptedMessages) &&
                                (settingsMessage.targetUsernames.isNullOrEmpty() ||
                                    userSettings.mqttUsername in
                                        settingsMessage.targetUsernames)
                        }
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
                    if (throwable is CancellationException) {
                        throw throwable
                    }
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
        configurationApproval: () -> Boolean,
    ) {
        val appContext = context.applicationContext
        val userSettings = UserSettings(appContext)
        val systemSettings = SystemSettings(appContext)
        val targetInstances = command.targetInstances
        val targetUsernames = command.targetUsernames
        val canDispatch = {
            configurationApproval() &&
                userSettings.unifiedPushEnabled &&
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
    ) = updateRegistration(context, instance, endpoint)

    suspend fun handleUnregistered(context: Context, instance: String) =
        updateRegistration(context, instance, null)

    private suspend fun updateRegistration(
        context: Context,
        instance: String,
        endpoint: PushEndpoint?,
    ) {
        // Unlike payloads, registration changes must survive a temporary outage.
        // Recheck both the instance and credential policy if a broadcast or a
        // newer configuration supersedes the read before we save the endpoint.
        val restrictions = ManagedRestrictions.get(context)
        restrictions.awaitRevision(restrictions.requestDeliveryCheck())
        val userSettings = UserSettings(context)
        val systemSettings = SystemSettings(context)
        val event =
            if (endpoint == null) {
                "unregistered"
            } else {
                "new endpoint"
            }
        val stored: UnifiedPushEndpoint?
        while (true) {
            restrictions.awaitCurrent()
            val approved = restrictions.captureConfigurationApproval()
            val template = userSettings.raw().unifiedPushInstance
            val expected = getInstance(userSettings)
            val next =
                when {
                    endpoint == null -> null
                    userSettings.unifiedPushStoreEndpointCredentials ->
                        UnifiedPushEndpoint.fromPushEndpoint(
                            endpoint,
                            redacted = false,
                        )
                    else ->
                        UnifiedPushEndpoint.createRedactEndpoint(endpoint.temporary)
                }
            if (!approved()) {
                continue
            }
            if (!acceptsInstance(expected, instance, event)) {
                return
            }
            try {
                val saveCredentials = next?.redacted == false
                if (
                    !systemSettings.saveEndpoint(next) {
                        approved() &&
                            userSettings.raw().unifiedPushInstance == template &&
                            (next == null ||
                                userSettings.unifiedPushStoreEndpointCredentials ==
                                    saveCredentials)
                    }
                ) {
                    continue
                }
            } catch (e: IOException) {
                Log.e(javaClass.simpleName, "Could not save registration", e)
                addDebugLog("registration save failed", "instance: $instance")
                ToastManager.show(
                    context,
                    context.getString(R.string.ui_settings_commit_failed),
                )
                return
            }
            stored = next
            break
        }
        if (systemSettings.unifiedpushEndpoint != stored) {
            return
        }
        if (stored == null) {
            ToastManager.show(
                context,
                context.getString(R.string.ui_unifiedpush_unregistered_called),
            )
            addDebugLog(event, "instance: $instance")
        } else {
            ToastManager.show(
                context,
                context.getString(R.string.ui_unifiedpush_new_endpoint),
            )
            addDebugLog(
                event,
                """
                instance: $instance
                temporary: ${stored.temporary}
                url: ${stored.url}
                """
                    .trimIndent(),
            )
        }
    }

    fun handleTempUnavailable(context: Context, instance: String) {
        if (!acceptsInstance(getInstance(context), instance, "temp unavailable")) {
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
        if (!acceptsInstance(getInstance(context), instance, "register failed")) {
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
