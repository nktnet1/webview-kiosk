package uk.nktnet.webviewkiosk.utils

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.managers.ToastManager

// DeadSystemRuntimeException is hidden, and DeadSystemException was added after our
// minimum SDK.
private val systemRestartExceptionNames =
    setOf(
        "android.os.DeadSystemRuntimeException",
        "android.os.DeadSystemException",
    )

internal fun hasCauseNamed(failure: Throwable, names: Set<String>): Boolean {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var cause: Throwable? = failure
    while (cause != null && visited.add(cause)) {
        if (cause.javaClass.name in names) {
            return true
        }
        cause = cause.cause
    }
    return false
}

internal fun isSystemRestartFailure(failure: Throwable): Boolean =
    hasCauseNamed(failure, systemRestartExceptionNames)

internal class SystemSafeClipboard(
    private val delegate: Clipboard,
    private val onSystemRestart: (RuntimeException) -> Unit,
    private val onWriteFailure: (RuntimeException) -> Unit,
    private val isSystemRestart: (Throwable) -> Boolean = ::isSystemRestartFailure,
) : Clipboard by delegate {
    override suspend fun getClipEntry(): ClipEntry? =
        try {
            delegate.getClipEntry()
        } catch (error: RuntimeException) {
            handleFailure(error)
            null
        }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        if (!trySetClipEntry(clipEntry)) {
            // Compose removes selected text after a successful Cut write. Cancel
            // the operation rather than return normally after a failed write.
            throw CancellationException("Clipboard write failed")
        }
    }

    // Android and OEM clipboard services can throw runtime exceptions without a
    // system-restart cause, including failures when marshalling large clips.
    suspend fun trySetClipEntry(clipEntry: ClipEntry?): Boolean =
        try {
            delegate.setClipEntry(clipEntry)
            true
        } catch (error: RuntimeException) {
            if (error is CancellationException) {
                throw error
            }
            onWriteFailure(error)
            false
        }

    private fun handleFailure(error: RuntimeException) {
        if (error is CancellationException || !isSystemRestart(error)) {
            throw error
        }
        onSystemRestart(error)
    }
}

private fun Clipboard.asSystemSafeClipboard(context: Context): SystemSafeClipboard =
    this as? SystemSafeClipboard
        ?: SystemSafeClipboard(
            delegate = this,
            onSystemRestart = { error ->
                Log.w(
                    Constants.APP_SCHEME,
                    "Clipboard unavailable during Android system restart",
                    error,
                )
            },
            onWriteFailure = { error ->
                // Exception messages can contain sensitive clipboard contents.
                Log.w(
                    Constants.APP_SCHEME,
                    "Clipboard write failed: ${error.javaClass.name}" +
                        (error.cause?.let { " (${it.javaClass.name})" } ?: ""),
                )
                ToastManager.show(
                    context,
                    context.getString(R.string.ui_clipboard_update_failed),
                )
            },
        )

/**
 * Returns false if the clipboard write threw, including when no guard was provided.
 */
internal suspend fun Clipboard.trySetClipEntry(
    context: Context,
    clipEntry: ClipEntry?,
): Boolean = asSystemSafeClipboard(context).trySetClipEntry(clipEntry)

/** Install inside each Compose root, including dialogs and embedded ComposeViews. */
@Composable
fun ProvideSystemSafeClipboard(content: @Composable () -> Unit) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val guardedClipboard =
        remember(clipboard, context) { clipboard.asSystemSafeClipboard(context) }
    CompositionLocalProvider(
        LocalClipboard provides guardedClipboard,
        content = content,
    )
}
