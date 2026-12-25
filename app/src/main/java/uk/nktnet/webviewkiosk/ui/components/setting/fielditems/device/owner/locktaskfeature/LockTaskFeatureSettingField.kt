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
            val approval =
                AuthenticationManager.captureSettingsWriteApproval(
                    UserSettings(context),
                )
            if (approval != null) {
                scope.launch {
                    if (!ManagedRestrictions.get(context).awaitCurrentForPolicy()) {
                        return@launch
                    }
                    val permitted = DeviceOwnerManager.withPolicy {
                        DeviceOwnerManager.getCapabilities(context).lockTaskFeatures
                    }
                    if (
                        permitted &&
                            approval() &&
                            currentDisabledReason == null &&
                            !UserSettings(context).isRestricted(settingKey)
                    ) {
                        // Approval rechecks the settings authentication session on
                        // main, including expiration during a slow policy query.
                        approve()
                    }
                }
            }
        },
    )
}
