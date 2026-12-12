package uk.nktnet.webviewkiosk.utils.webview

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import android.view.WindowManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import uk.nktnet.webviewkiosk.config.Constants

class WebViewDialogController(
    context: Context,
    private val isOwnerActive: () -> Boolean = { true },
) {
    private val activity = findActivity(context)
    private val lifecycle = (activity as? LifecycleOwner)?.lifecycle
    private val requests = mutableMapOf<Any, PendingRequest>()
    private var disposed = false

    private class PendingRequest(
        val onDismiss: (Boolean) -> Unit,
        val dialog: Dialog? = null,
    )

    private val observer =
        object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                dispose()
            }
        }

    init {
        lifecycle?.addObserver(observer)
    }

    fun isActive(): Boolean =
        (!disposed &&
            isOwnerActive() &&
            activity != null &&
            !activity.isFinishing &&
            !activity.isDestroyed &&
            lifecycle?.currentState != Lifecycle.State.DESTROYED)

    fun <T : Dialog> show(
        dialog: T,
        key: Any = dialog,
        onDismiss: (resolveRequest: Boolean) -> Unit,
    ): T? {
        val pending = PendingRequest(onDismiss, dialog)
        if (!replace(key, pending)) {
            return null
        }
        dialog.setOnDismissListener {
            if (requests[key] === pending) {
                requests.remove(key)
                complete { onDismiss(true) }
            }
        }
        try {
            dialog.show()
            return dialog.takeIf { requests[key] === pending }
        } catch (e: WindowManager.BadTokenException) {
            Log.w(Constants.APP_SCHEME, "Unable to show WebView dialog", e)
        } catch (e: WindowManager.InvalidDisplayException) {
            Log.w(Constants.APP_SCHEME, "Unable to show WebView dialog", e)
        } catch (e: IllegalStateException) {
            Log.w(Constants.APP_SCHEME, "Unable to show WebView dialog", e)
        }
        if (requests[key] === pending) {
            dismiss(key)
        }
        return null
    }

    /** Track a permission request before its background lookup has finished. */
    internal fun <T> resolve(
        key: Any,
        onDismiss: (Boolean) -> Unit,
        start: ((T) -> Unit) -> Unit,
        onResult: (T) -> Unit,
    ) {
        val pending = PendingRequest(onDismiss)
        if (!replace(key, pending)) {
            return
        }
        start { result ->
            if (requests[key] === pending) {
                requests.remove(key)
                if (isActive()) {
                    onResult(result)
                } else {
                    complete { onDismiss(true) }
                }
            }
        }
    }

    private fun replace(key: Any, pending: PendingRequest): Boolean {
        // Completing an older native request can synchronously open another prompt.
        requests.put(key, pending)?.let { dismiss(it, true) }
        if (requests[key] !== pending) {
            return false
        }
        if (!isActive()) {
            dismiss(key)
            return false
        }
        return true
    }

    fun dismiss(key: Any, resolveRequest: Boolean = true) {
        // WebView cancellation hides the UI without calling the native request
        // again.
        requests.remove(key)?.let { dismiss(it, resolveRequest) }
    }

    private fun dismiss(pending: PendingRequest, resolveRequest: Boolean) {
        try {
            pending.dialog?.dismiss()
        } catch (e: IllegalArgumentException) {
            Log.w(Constants.APP_SCHEME, "Unable to dismiss WebView dialog", e)
        } finally {
            complete { pending.onDismiss(resolveRequest) }
        }
    }

    fun dispose() {
        if (disposed) {
            return
        }
        disposed = true
        lifecycle?.removeObserver(observer)
        requests.keys.toList().forEach { dismiss(it) }
    }

    private fun complete(callback: () -> Unit) {
        try {
            callback()
        } catch (e: Exception) {
            Log.w(
                Constants.APP_SCHEME,
                "Unable to complete WebView dialog request",
                e,
            )
        }
    }

    companion object {
        val GEOLOCATION_PROMPT: Any = Any()

        private fun findActivity(context: Context): Activity? {
            var current = context
            while (current is ContextWrapper) {
                if (current is Activity) {
                    return current
                }
                val base = current.baseContext
                if (base === current) {
                    return null
                }
                current = base
            }
            return null
        }
    }
}
