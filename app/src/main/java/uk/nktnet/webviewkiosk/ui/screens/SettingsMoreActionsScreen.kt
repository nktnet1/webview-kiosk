package uk.nktnet.webviewkiosk.ui.screens

import android.os.Build
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DividerDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.Screen
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.data.WebViewCreation
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.ui.components.setting.SettingDivider
import uk.nktnet.webviewkiosk.ui.components.setting.SettingLabel
import uk.nktnet.webviewkiosk.ui.components.setting.bringSearchSettingIntoView
import uk.nktnet.webviewkiosk.ui.components.setting.dialog.AppLauncherDialog
import uk.nktnet.webviewkiosk.ui.components.setting.dialog.CreateShortcutDialog
import uk.nktnet.webviewkiosk.ui.placeholders.WebViewUnavailable
import uk.nktnet.webviewkiosk.utils.openAppDetailsSettings
import uk.nktnet.webviewkiosk.utils.openDataUsageSettings
import uk.nktnet.webviewkiosk.utils.openDefaultAppsSettings
import uk.nktnet.webviewkiosk.utils.openDefaultLauncherSettings
import uk.nktnet.webviewkiosk.utils.openSettings
import uk.nktnet.webviewkiosk.utils.openWifiSettings
import uk.nktnet.webviewkiosk.utils.webview.WebViewNavigation
import uk.nktnet.webviewkiosk.utils.webview.clearWebViewFormData
import uk.nktnet.webviewkiosk.utils.webview.withWebViewProvider

@Composable
fun SettingsMoreActionsScreen(navController: NavController) {
    val context = LocalContext.current

    val [webView, webViewError] =
        remember {
            val creation =
                try {
                    WebViewCreation.Success(withWebViewProvider { WebView(context) })
                } catch (e: Exception) {
                    Log.e(Constants.APP_SCHEME, "WebView creation failed", e)
                    WebViewCreation.Failure(e)
                }

            when (creation) {
                is WebViewCreation.Success -> creation.webView to null
                is WebViewCreation.Failure -> null to creation.error
            }
        }

    if (webView == null) {
        WebViewUnavailable(navController, webViewError)
        return
    }

    val systemSettings = SystemSettings(context)
    val historyScope = rememberCoroutineScope()
    var showAppLauncherDialog by remember { mutableStateOf(false) }
    var showCreateShortcutDialog by remember { mutableStateOf(false) }

    DisposableEffect(webView) {
        onDispose {
            webView.stopLoading()
            webView.removeAllViews()
            webView.destroy()
        }
    }

    Column(
        modifier =
            Modifier.fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 4.dp)
                .padding(horizontal = 16.dp),
    ) {
        SettingLabel(
            navController = navController,
            label = stringResource(R.string.settings_more_actions_title),
        )
        SettingDivider()
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).fillMaxSize(),
        ) {
            Spacer(modifier = Modifier.height(16.dp))

            SectionHeader(
                stringResource(R.string.settings_more_action_section_quick_access),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_app_info,
                    modifier = Modifier.weight(1f),
                ) {
                    openAppDetailsSettings(context)
                }
                ActionButton(
                    R.string.settings_more_action_device_settings,
                    modifier = Modifier.weight(1f),
                ) {
                    openSettings(context)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_default_launcher,
                    modifier = Modifier.weight(1f),
                ) {
                    openDefaultLauncherSettings(context)
                }
                ActionButton(
                    R.string.settings_more_action_default_apps,
                    modifier = Modifier.weight(1f),
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        openDefaultAppsSettings(context)
                    } else {
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string
                                    .settings_more_action_toast_sdk_version_error,
                                Build.VERSION_CODES.N,
                                Build.VERSION.SDK_INT,
                            ),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_wifi_settings,
                    modifier = Modifier.weight(1f),
                ) {
                    openWifiSettings(context)
                }
                ActionButton(
                    R.string.settings_more_action_data_usage,
                    modifier = Modifier.weight(1f),
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        openDataUsageSettings(context)
                    } else {
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string
                                    .settings_more_action_toast_sdk_version_error,
                                Build.VERSION_CODES.P,
                                Build.VERSION.SDK_INT,
                            ),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            SectionHeader(
                stringResource(R.string.settings_more_action_section_tools),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_create_shortcut,
                    modifier = Modifier.weight(1f),
                ) {
                    showCreateShortcutDialog = true
                }
                ActionButton(
                    R.string.settings_more_action_app_launcher,
                    modifier = Modifier.weight(1f),
                ) {
                    showAppLauncherDialog = true
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            SectionHeader(
                stringResource(R.string.settings_more_action_section_manage),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_local_files,
                    modifier = Modifier.weight(1f),
                ) {
                    navController.navigate(Screen.SettingsWebContentFiles.route)
                }
                ActionButton(
                    R.string.settings_more_action_content_blocking,
                    modifier = Modifier.weight(1f),
                ) {
                    navController.navigate(Screen.SettingsContentBlocking.route)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_site_permissions,
                    modifier = Modifier.weight(1f),
                ) {
                    navController.navigate(
                        Screen.SettingsWebBrowsingSitePermissions.route,
                    )
                }
                ActionButton(
                    R.string.settings_more_action_device_owner,
                    modifier = Modifier.weight(1f),
                ) {
                    navController.navigate(Screen.SettingsDeviceOwner.route)
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            SectionHeader(
                stringResource(R.string.settings_more_action_section_clear),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_clear_cookies,
                    modifier = Modifier.weight(1f),
                ) {
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                    ToastManager.show(
                        context,
                        context.getString(
                            R.string.settings_more_action_toast_cookies_cleared,
                        ),
                    )
                }
                ActionButton(
                    R.string.settings_more_action_clear_cache,
                    modifier = Modifier.weight(1f),
                ) {
                    webView.clearCache(true)
                    ToastManager.show(
                        context,
                        context.getString(
                            R.string.settings_more_action_toast_cache_cleared,
                        ),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_clear_form_data,
                    modifier = Modifier.weight(1f),
                ) {
                    val message =
                        try {
                            if (clearWebViewFormData(webView)) {
                                R.string.settings_more_action_toast_form_data_cleared
                            } else {
                                R.string
                                    .settings_more_action_toast_form_data_managed_by_autofill
                            }
                        } catch (error: Exception) {
                            Log.e(
                                Constants.APP_SCHEME,
                                "Failed to clear form data",
                                error,
                            )
                            R.string
                                .settings_more_action_toast_form_data_clear_failed
                        }
                    ToastManager.show(context, context.getString(message))
                }
                ActionButton(
                    R.string.settings_more_action_clear_history,
                    modifier = Modifier.weight(1f),
                ) {
                    webView.clearHistory()
                    val cleared = WebViewNavigation.clearHistory(systemSettings)
                    historyScope.launch {
                        try {
                            cleared.await()
                            ToastManager.show(
                                context,
                                context.getString(
                                    R.string
                                        .settings_more_action_toast_history_cleared,
                                ),
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            // Storage failure has already been reported.
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionButton(
                    R.string.settings_more_action_clear_ssl_preferences,
                    modifier = Modifier.weight(1f),
                ) {
                    webView.clearSslPreferences()
                    ToastManager.show(
                        context,
                        context.getString(
                            R.string
                                .settings_more_action_toast_ssl_preferences_cleared,
                        ),
                    )
                }
                ActionButton(
                    R.string.settings_more_action_clear_web_storage,
                    modifier = Modifier.weight(1f),
                ) {
                    WebStorage.getInstance().deleteAllData()
                    ToastManager.show(
                        context,
                        context.getString(
                            R.string.settings_more_action_toast_web_storage_cleared,
                        ),
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    AppLauncherDialog(
        showDialog = showAppLauncherDialog,
        onDismiss = {
            showAppLauncherDialog = false
        },
    )

    CreateShortcutDialog(
        showDialog = showCreateShortcutDialog,
        onDismiss = {
            showCreateShortcutDialog = false
        },
    )
}

@Composable
private fun ActionButton(
    @StringRes labelRes: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val label = stringResource(labelRes)
    Button(
        enabled = enabled,
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = color),
        modifier =
            modifier
                .bringSearchSettingIntoView(
                    settingsItemTargetId(
                        context,
                        SettingsSearchResultKind.ACTION,
                        labelRes,
                    ),
                )
                .padding(vertical = 2.dp),
        contentPadding = PaddingValues(vertical = 4.dp, horizontal = 8.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(bottom = 4.dp),
    )
    HorizontalDivider(
        Modifier.padding(bottom = 4.dp),
        DividerDefaults.Thickness,
        DividerDefaults.color,
    )
}
