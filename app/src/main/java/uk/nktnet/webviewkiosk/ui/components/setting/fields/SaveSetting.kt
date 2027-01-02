package uk.nktnet.webviewkiosk.ui.components.setting.fields

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.preferences.core.Preferences
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.SettingsStore
import uk.nktnet.webviewkiosk.config.SettingsStores
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.ToastManager

@Composable
internal fun rememberSettingSave(): SettingSave {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    return remember(scope, context) {
        SettingSave(SettingsStores.get(context).user, scope)
    }
}

internal class SettingSave(
    private val store: SettingsStore,
    private val scope: CoroutineScope,
) {
    var saving by mutableStateOf(false)
        private set

    fun submit(edit: () -> Unit, onSaved: () -> Unit) {
        submitVerified({ store.saveEdit(edit) }, onSaved)
    }

    fun submitVerified(persist: suspend () -> Boolean, onSaved: () -> Unit) {
        if (saving || !scope.isActive) {
            return
        }
        saving = true
        // Apply the approved edit in the click handler. Only the wait for disk
        // may suspend, and leaving composition cancels that wait.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (persist() && isActive) {
                    onSaved()
                }
            } finally {
                saving = false
            }
        }
    }
}

/** Leave the editor open if storage fails or the original approval expires. */
internal suspend fun <T : Any> UserSettings.saveVerified(
    key: Preferences.Key<T>,
    value: T,
): Boolean {
    val approved =
        AuthenticationManager.captureSettingsWriteApproval(this) ?: return false
    val failure =
        try {
            if (commitSetting(key, value, approved)) {
                return true
            }
            R.string.ui_settings_changed_retry
        } catch (error: IOException) {
            Log.e("Settings", "Could not save ${key.name}", error)
            R.string.ui_settings_commit_failed
        }
    ToastManager.show(context, context.getString(failure))
    return false
}
