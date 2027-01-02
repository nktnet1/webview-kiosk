package uk.nktnet.webviewkiosk.ui.components.setting.fields

import android.util.Log
import androidx.datastore.preferences.core.Preferences
import java.io.IOException
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.ToastManager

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
