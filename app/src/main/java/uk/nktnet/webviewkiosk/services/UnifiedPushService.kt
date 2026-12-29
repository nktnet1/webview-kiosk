package uk.nktnet.webviewkiosk.services

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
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
        val registrationInstance: String?,
        val action: suspend (Context) -> Unit,
    )

    companion object {
        // The connector can unbind immediately after delivering a callback.
        // Keep accepted callbacks ordered across short-lived service instances.
        internal const val MAX_PENDING_CALLBACKS = 64

        private val queueLock = Any()
        private val pendingCallbacks =
            ArrayDeque<PendingCallback>(MAX_PENDING_CALLBACKS)
        private val callbackReady = Channel<Unit>(Channel.CONFLATED)
        private val callbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        init {
            callbackScope.launch {
                while (true) {
                    callbackReady.receive()
                    while (true) {
                        val callback =
                            synchronized(queueLock) {
                                pendingCallbacks.removeFirstOrNull()
                            } ?: break
                        try {
                            ManagedRestrictions.get(callback.app).awaitReady()
                            callback.action(callback.app)
                        } catch (e: CancellationException) {
                            throw e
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
    }

    private fun afterSettingsLoaded(
        registrationInstance: String? = null,
        action: suspend (Context) -> Unit,
    ) {
        val callback =
            PendingCallback(applicationContext, registrationInstance, action)
        var evicted = false
        val accepted =
            synchronized(queueLock) {
                if (pendingCallbacks.size == MAX_PENDING_CALLBACKS) {
                    if (registrationInstance == null) {
                        return@synchronized false
                    }
                    // A burst of ordinary payloads must not wedge the stored
                    // registration state. Preserve the newest endpoint or
                    // unregistration, evicting a message first and superseded
                    // state for the same instance only if necessary.
                    val messageIndex = pendingCallbacks.indexOfFirst {
                        it.registrationInstance == null
                    }
                    val replaceIndex =
                        if (messageIndex >= 0) {
                            messageIndex
                        } else {
                            pendingCallbacks.indexOfFirst {
                                it.registrationInstance == registrationInstance &&
                                    it.app === callback.app
                            }
                        }
                    if (replaceIndex < 0) {
                        return@synchronized false
                    }
                    pendingCallbacks.removeAt(replaceIndex)
                    evicted = true
                }
                pendingCallbacks.addLast(callback)
                true
            }
        if (accepted) {
            callbackReady.trySend(Unit)
            if (evicted) {
                Log.w(
                    javaClass.simpleName,
                    "Push callback evicted to retain registration state",
                )
            }
        } else {
            Log.w(
                javaClass.simpleName,
                "Push callback rejected because the pending queue is full",
            )
        }
    }

    override fun onMessage(message: PushMessage, instance: String) {
        afterSettingsLoaded {
            UnifiedPushManager.handleMessage(it, message, instance)
        }
    }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        afterSettingsLoaded(registrationInstance = instance) {
            UnifiedPushManager.handleNewEndpoint(it, endpoint, instance)
        }
    }

    override fun onUnregistered(instance: String) {
        afterSettingsLoaded(registrationInstance = instance) {
            UnifiedPushManager.handleUnregistered(it, instance)
        }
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
