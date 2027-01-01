package uk.nktnet.webviewkiosk.utils.webview

import android.net.http.SslError
import java.util.concurrent.atomic.AtomicBoolean
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.option.SslErrorModeOption

// Both WebView and the PDF connection must reject invalid certificates
// while a policy refresh could revoke a previous exception.
internal val UserSettings.currentSslErrorMode: SslErrorModeOption
    get() {
        val restrictions = ManagedRestrictions.get(context)
        if (!restrictions.isCurrent) {
            return SslErrorModeOption.BLOCK
        }
        val approved = restrictions.captureConfigurationApproval()
        return sslErrorMode.takeIf { approved() } ?: SslErrorModeOption.BLOCK
    }

class SslErrorRequest(
    val error: SslError?,
    private val onProceed: () -> Unit,
    private val onCancel: () -> Unit,
    internal val policyApproval: (() -> Boolean)? = null,
) {
    private val completed = AtomicBoolean(false)

    internal val isPending: Boolean
        get() = !completed.get()

    fun proceed() {
        if (completed.compareAndSet(false, true)) {
            onProceed()
        }
    }

    fun cancel() {
        if (completed.compareAndSet(false, true)) {
            onCancel()
        }
    }
}
