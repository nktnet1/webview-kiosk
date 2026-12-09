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
    private val dialogs = mutableMapOf<Any, PendingDialog>()
    private val lookups = mutableMapOf<Any, PendingLookup>()
    private var disposed = false

    private class PendingLookup(val onDismiss: (Boolean) -> Unit)

    private class PendingDialog(val dialog: Dialog, val onDismiss: (Boolean) -> Unit)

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
        dismiss(key)
        if (!isActive()) {
            complete { onDismiss(true) }
            return null
        }

        val pending = PendingDialog(dialog, onDismiss)
        dialogs[key] = pending
        dialog.setOnDismissListener {
            if (dialogs[key] === pending) {
                dialogs.remove(key)
                complete { onDismiss(true) }
            }
        }
        try {
            dialog.show()
            return dialog
        } catch (e: WindowManager.BadTokenException) {
            Log.w(Constants.APP_SCHEME, "Unable to show WebView dialog", e)
        } catch (e: WindowManager.InvalidDisplayException) {
            Log.w(Constants.APP_SCHEME, "Unable to show WebView dialog", e)
        } catch (e: IllegalStateException) {
            Log.w(Constants.APP_SCHEME, "Unable to show WebView dialog", e)
        }
        dismiss(key)
        return null
    }

    /** Track a permission request before its background lookup has finished. */
    internal fun <T> resolve(
        key: Any,
        onDismiss: (Boolean) -> Unit,
        start: ((T) -> Unit) -> Unit,
        onResult: (T) -> Unit,
    ) {
        dismiss(key)
        if (!isActive()) {
            complete { onDismiss(true) }
            return
        }
        val pending = PendingLookup(onDismiss)
        lookups[key] = pending
        start { result ->
            if (lookups[key] === pending) {
                lookups.remove(key)
                if (isActive()) {
                    onResult(result)
                } else {
                    complete { onDismiss(true) }
                }
            }
        }
    }

    fun dismiss(key: Any, resolveRequest: Boolean = true) {
        // WebView cancellation hides the UI without calling the native request
        // again.
        lookups.remove(key)?.let { complete { it.onDismiss(resolveRequest) } }
        val pending = dialogs.remove(key) ?: return
        try {
            pending.dialog.dismiss()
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
        (lookups.keys + dialogs.keys).forEach { dismiss(it) }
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
