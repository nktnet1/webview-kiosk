package uk.nktnet.webviewkiosk.ui.components.setting.fielditems.appearance

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.ui.components.setting.fields.TextSettingFieldItem

// CSS percentages are literal text. Never pass the HTML through String.format.
internal fun Resources.customBlockPageHtmlExample(): String =
    getString(R.string.ui_custom_block_page_html_example)
        .replace("{url}", Constants.WEBSITE_URL)

@Composable
fun CustomBlockPageHtmlSetting() {
    val context = LocalContext.current
    val userSettings = remember { UserSettings(context) }
    val settingKey = UserSettingsKeys.Appearance.CUSTOM_BLOCK_PAGE_HTML

    TextSettingFieldItem(
        placeholder = LocalResources.current.customBlockPageHtmlExample(),
        initialValue = userSettings.customBlockPageHtml,
        settingKey = settingKey,
        restricted = userSettings.isRestricted(settingKey),
        isMultiline = true,
        onSave = { userSettings.customBlockPageHtml = it },
    )
}
