package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.device.owner.locktaskfeature

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.ui.components.setting.fields.BooleanSettingFieldItem

@Composable
internal fun LockTaskFeatureSettingField(
    initialValue: Boolean,
    settingKey: String,
    restricted: Boolean,
    disabledReason: String?,
    onSave: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentDisabledReason by rememberUpdatedState(disabledReason)
    BooleanSettingFieldItem(
        initialValue = initialValue,
        settingKey = settingKey,
        restricted = restricted,
        disabledReason = disabledReason,
        onSave = onSave,
        requestSaveApproval = { _, approve ->
            val settings = UserSettings(context)
            val approval =
                AuthenticationManager.captureSettingsWriteApproval(settings)
            if (approval != null) {
                scope.launch {
                    val restrictions = ManagedRestrictions.get(context)
                    val permitted =
                        restrictions.withPolicyApproval(approval) { canDispatch ->
                            val capable = DeviceOwnerManager.withPolicy {
                                DeviceOwnerManager.getCapabilities(context)
                                    .lockTaskFeatures
                            }
                            // Recheck on main after releasing the policy lock.
                            canDispatch() && capable
                        }
                    if (
                        permitted == true &&
                            currentDisabledReason == null &&
                            !settings.isRestricted(settingKey)
                    ) {
                        approve()
                    }
                }
            }
        },
    )
}
