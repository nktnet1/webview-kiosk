package uk.nktnet.webviewkiosk

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.states.LockStateSingleton
import uk.nktnet.webviewkiosk.utils.setupLockTaskPackage
import uk.nktnet.webviewkiosk.utils.webview.mutualTlsSiteKey
import uk.nktnet.webviewkiosk.utils.webview.parseMutualTlsRules

class WebviewKioskAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        val app = context.applicationContext
        // Owner setup is repeated at activity startup. Do not wait for system
        // services from the broadcast receiver's lifecycle thread.
        val result = goAsync()
        val finished = AtomicBoolean(false)
        fun finish() {
            if (finished.compareAndSet(false, true)) {
                result?.finish()
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // A wedged system service must not turn this into a broadcast ANR.
        // Avoid holding the receiver result indefinitely. Activity startup also
        // performs this setup if Android kills the process before it completes.
        val deadline = scope.launch {
            delay(5.seconds)
            finish()
        }
        scope.launch {
            try {
                ManagedRestrictions.get(app).awaitReady()
                DeviceOwnerManager.withPolicy {
                    DeviceOwnerManager.initBlocking(app)
                    setupLockTaskPackage(app)
                }
            } catch (e: Exception) {
                Log.e(javaClass.simpleName, "Unable to set up device owner", e)
            } finally {
                deadline.cancel()
                finish()
            }
        }
    }

    override fun onLockTaskModeEntering(
        context: Context,
        intent: Intent,
        pkg: String,
    ) {
        LockStateSingleton.onLockTaskModeChanged(true)
        super.onLockTaskModeEntering(context, intent, pkg)
    }

    override fun onLockTaskModeExiting(context: Context, intent: Intent) {
        LockStateSingleton.onLockTaskModeChanged(false)
        super.onLockTaskModeExiting(context, intent)
    }

    override fun onChoosePrivateKeyAlias(
        context: Context,
        intent: Intent,
        uid: Int,
        uri: Uri?,
        alias: String?,
    ): String? {
        if (uid != context.applicationInfo.uid || alias.isNullOrBlank()) {
            return null
        }
        // The framework requires a synchronous decision. Never wait for a
        // restrictions read on the receiver thread or use a stale alias.
        val restrictions = ManagedRestrictions.get(context)
        if (!restrictions.isCurrent) {
            return null
        }
        val approved = restrictions.captureConfigurationApproval()
        val host = uri?.host ?: return null
        val port = uri.port.takeIf { it != -1 } ?: 443
        val siteKey = mutualTlsSiteKey(host, port)
        val configuredAlias =
            parseMutualTlsRules(UserSettings(context).mutualTls)
                ?.firstOrNull { it.siteKey == siteKey }
                ?.alias

        return alias.takeIf { it == configuredAlias && approved() }
    }
}
