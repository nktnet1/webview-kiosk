package uk.nktnet.webviewkiosk.utils.webview.handlers

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup.LayoutParams
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.option.SslErrorModeOption
import uk.nktnet.webviewkiosk.states.UserInteractionStateSingleton
import uk.nktnet.webviewkiosk.utils.handleKeyEvent
import uk.nktnet.webviewkiosk.utils.webview.SslErrorRequest
import uk.nktnet.webviewkiosk.utils.webview.WebViewDialogController

fun handleSslErrorPromptRequest(
    context: Context,
    userSettings: UserSettings,
    request: SslErrorRequest,
    dialogs: WebViewDialogController,
    scope: CoroutineScope,
    isRequestCurrent: () -> Boolean = { true },
) {
    // A PDF can be replaced while the same WebView waits for managed settings.
    fun isRequestActive() =
        request.isPending && dialogs.isActive() && isRequestCurrent()

    val restrictions = ManagedRestrictions.get(context)
    if (!restrictions.isReady || !isRequestActive()) {
        request.cancel()
        return
    }
    // PDF connections post to the UI thread, so the originating policy
    // can already have changed before this handler starts.
    val approved =
        request.policyApproval ?: restrictions.captureConfigurationApproval()
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        // Resume may start an identical refresh while the warning is visible.
        // Suspend only this decision, keeping it bound to the original policy.
        suspend fun mode(): SslErrorModeOption {
            if (
                !currentCoroutineContext().isActive ||
                    (!restrictions.isCurrent &&
                        !restrictions.awaitCurrentForPolicy()) ||
                    !isRequestActive()
            ) {
                return SslErrorModeOption.BLOCK
            }
            return userSettings.sslErrorMode.takeIf { approved() }
                ?: SslErrorModeOption.BLOCK
        }

        var proceed = false
        try {
            proceed =
                when (mode()) {
                    SslErrorModeOption.BLOCK -> false
                    SslErrorModeOption.PROCEED -> true
                    SslErrorModeOption.PROMPT ->
                        confirmSslError(context, request.error, dialogs) &&
                            mode() == SslErrorModeOption.PROMPT
                }
        } finally {
            try {
                if (proceed && isActive && isRequestActive() && approved()) {
                    request.proceed()
                } else {
                    request.cancel()
                }
            } catch (e: Exception) {
                Log.w(
                    Constants.APP_SCHEME,
                    "Unable to complete WebView SSL request",
                    e,
                )
            }
        }
    }
}

@SuppressLint("SetTextI18n")
private suspend fun confirmSslError(
    context: Context,
    error: SslError?,
    dialogs: WebViewDialogController,
): Boolean {
    val decision = CompletableDeferred<Boolean>()
    val layout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 60, 60, 0)
        }

    val titleView =
        TextView(context).apply {
            text = context.getString(R.string.ui_ssl_certificate_error)
            textSize = 22f
            setPadding(0, 0, 0, 30)
        }
    layout.addView(titleView)

    val errorDescription =
        when (error?.primaryError) {
            SslError.SSL_EXPIRED -> context.getString(R.string.ui_ssl_expired)
            SslError.SSL_IDMISMATCH ->
                context.getString(R.string.ui_ssl_hostname_mismatch)
            SslError.SSL_UNTRUSTED -> context.getString(R.string.ui_ssl_ca_untrusted)
            SslError.SSL_NOTYETVALID ->
                context.getString(R.string.ui_ssl_not_yet_valid)
            else -> context.getString(R.string.ui_ssl_error_unknown)
        }

    val messageView =
        TextView(context).apply {
            text =
                context.getString(
                    R.string.ui_ssl_error_details,
                    errorDescription,
                    error?.url,
                )
            setPadding(0, 0, 0, 30)
        }
    layout.addView(messageView)

    val buttonsLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams =
                LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT,
                )
        }

    val prompt =
        AlertDialog.Builder(context)
            .setView(layout)
            .setNegativeButton(context.getString(R.string.ui_cancel)) { _, _ ->
                decision.complete(false)
            }
            .setOnCancelListener {
                decision.complete(false)
            }
            .create()
    val dialog =
        dialogs.show(prompt) {
            decision.complete(false)
            UserInteractionStateSingleton.onUserInteraction()
        } ?: return false

    val proceedButton =
        Button(context).apply { text = context.getString(R.string.ui_ssl_proceed) }
    proceedButton.setOnClickListener {
        decision.complete(true)
    }

    val advancedButton =
        Button(context).apply { text = context.getString(R.string.ui_ssl_advanced) }
    buttonsLayout.addView(advancedButton)
    layout.addView(buttonsLayout)

    var advancedVisible = false
    val confirmTextView =
        TextView(context).apply {
            text = context.getString(R.string.ui_ssl_proceed_warning)
            setPadding(0, 20, 0, 20)
        }
    advancedButton.setOnClickListener {
        UserInteractionStateSingleton.onUserInteraction()
        advancedVisible = !advancedVisible
        if (advancedVisible) {
            layout.addView(confirmTextView)
            layout.addView(proceedButton)
        } else {
            layout.removeView(confirmTextView)
            layout.removeView(proceedButton)
        }
    }

    dialog.setOnKeyListener { _, _, event ->
        handleKeyEvent(context, event)
    }
    return try {
        decision.await()
    } finally {
        dialogs.dismiss(dialog)
    }
}
