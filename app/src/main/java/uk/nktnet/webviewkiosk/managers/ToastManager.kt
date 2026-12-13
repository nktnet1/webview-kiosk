package uk.nktnet.webviewkiosk.managers

import android.content.Context
import android.os.Handler
import android.util.Log
import android.widget.Toast

object ToastManager {
    private var toastRef: Toast? = null
    private var toastOwner: Any? = null

    fun show(
        context: Context,
        text: String,
        duration: Int = Toast.LENGTH_SHORT,
        owner: Any? = null,
    ) {
        Handler(context.mainLooper).post {
            try {
                cancel()
                toastRef =
                    Toast.makeText(
                            context,
                            text,
                            duration,
                        )
                        .apply {
                            show()
                        }
                toastOwner = owner
            } catch (e: Exception) {
                Log.e(javaClass.simpleName, "Failed to show toast", e)
            }
        }
    }

    fun cancel() {
        toastRef?.cancel()
        toastRef = null
        toastOwner = null
    }

    fun cancel(context: Context, owner: Any) {
        Handler(context.mainLooper).post {
            if (toastOwner === owner) {
                cancel()
            }
        }
    }
}
