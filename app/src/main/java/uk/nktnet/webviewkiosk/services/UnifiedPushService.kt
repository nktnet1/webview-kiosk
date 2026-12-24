package uk.nktnet.webviewkiosk.services

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.managers.UnifiedPushManager

class UnifiedPushService : PushService() {
    private data class PendingCallback(
        val app: Context,
        val action: (Context) -> Unit,
    )

    companion object {
        // The connector can unbind immediately after delivering a callback.
        // Keep accepted callbacks ordered across short-lived service instances.
        private val pendingCallbacks = Channel<PendingCallback>(Channel.UNLIMITED)
        private val callbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            callbackScope.launch {
                for (callback in pendingCallbacks) {
                    try {
                        ManagedRestrictions.get(callback.app).awaitReady()
                        callback.action(callback.app)
                    } catch (e: Exception) {
                        Log.e(
                            UnifiedPushService::class.java.simpleName,
                            "Failed to handle push callback",
                            e,
                        )
                    }
                }
            }
        }
    }

    private fun afterSettingsLoaded(action: (Context) -> Unit) {
        pendingCallbacks.trySend(PendingCallback(applicationContext, action))
    }

    override fun onMessage(message: PushMessage, instance: String) {
        afterSettingsLoaded {
            UnifiedPushManager.handleMessage(it, message, instance)
        }
    }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        afterSettingsLoaded {
            UnifiedPushManager.handleNewEndpoint(it, endpoint, instance)
        }
    }

    override fun onUnregistered(instance: String) {
        afterSettingsLoaded { UnifiedPushManager.handleUnregistered(it, instance) }
    }

    override fun onTempUnavailable(instance: String) {
        afterSettingsLoaded {
            UnifiedPushManager.handleTempUnavailable(it, instance)
        }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        afterSettingsLoaded {
            UnifiedPushManager.handleRegistrationFailed(it, reason, instance)
        }
    }
}
