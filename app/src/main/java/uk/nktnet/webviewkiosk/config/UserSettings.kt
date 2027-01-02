package uk.nktnet.webviewkiosk.config

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.webkit.WebView
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.mqtt.MqttQosOption
import uk.nktnet.webviewkiosk.config.mqtt.MqttRetainHandlingOption
import uk.nktnet.webviewkiosk.config.mqtt.MqttVariableName
import uk.nktnet.webviewkiosk.config.option.AddressBarModeOption
import uk.nktnet.webviewkiosk.config.option.AddressBarPositionOption
import uk.nktnet.webviewkiosk.config.option.AddressBarSizeOption
import uk.nktnet.webviewkiosk.config.option.BackButtonHoldActionOption
import uk.nktnet.webviewkiosk.config.option.CacheModeOption
import uk.nktnet.webviewkiosk.config.option.DeviceRotationOption
import uk.nktnet.webviewkiosk.config.option.FloatingToolbarModeOption
import uk.nktnet.webviewkiosk.config.option.ImmersiveModeOption
import uk.nktnet.webviewkiosk.config.option.KioskControlPanelRegionOption
import uk.nktnet.webviewkiosk.config.option.LayoutAlgorithmOption
import uk.nktnet.webviewkiosk.config.option.MixedContentModeOption
import uk.nktnet.webviewkiosk.config.option.OverScrollModeOption
import uk.nktnet.webviewkiosk.config.option.OverrideUrlLoadingBlockActionOption
import uk.nktnet.webviewkiosk.config.option.RefreshOnNetworkAvailableOption
import uk.nktnet.webviewkiosk.config.option.ResetActionOption
import uk.nktnet.webviewkiosk.config.option.SearchSuggestionEngineOption
import uk.nktnet.webviewkiosk.config.option.SettingsAuthRequirementOption
import uk.nktnet.webviewkiosk.config.option.SslErrorModeOption
import uk.nktnet.webviewkiosk.config.option.ThemeOption
import uk.nktnet.webviewkiosk.config.option.UnlockAuthRequirementOption
import uk.nktnet.webviewkiosk.config.option.WebViewInsetOption
import uk.nktnet.webviewkiosk.config.option.WebviewControlActionOption
import uk.nktnet.webviewkiosk.utils.GlobalVariableResolver
import uk.nktnet.webviewkiosk.utils.webview.parseMutualTlsRules

class UserSettings
private constructor(
    val context: Context,
    private val resolveVariables: Boolean,
    private val store: SettingsStore,
    private val draft: ImportDraft? = null,
) {
    private class ImportDraft(val source: JSONObject, val values: MutablePreferences)

    constructor(
        context: Context,
        resolveVariables: Boolean = true,
    ) : this(context, resolveVariables, SettingsStores.get(context).user)

    internal constructor(
        context: Context,
        store: SettingsStore,
    ) : this(context, true, store)

    private val rawSettings by lazy { UserSettings(context, false, store) }

    fun raw(): UserSettings =
        if (resolveVariables) {
            rawSettings
        } else {
            this
        }

    private val variables by lazy { GlobalVariableResolver(context) }
    private val restrictions = ManagedRestrictions.get(context)

    fun isRestricted(key: String): Boolean = restrictions.snapshot().containsKey(key)

    internal fun observeChanges(
        key: Preferences.Key<*>? = null,
        listener: () -> Unit,
    ): AutoCloseable {
        val local = store.observe(key, listener)
        if (key == null) {
            return local
        }
        val managed = restrictions.observeChanges(listener)
        return AutoCloseable {
            local.close()
            managed.close()
        }
    }

    // Use for interactive edits that affect a running service or authentication.
    // Recheck after any policy refresh or queued write, including a concurrent
    // remote change to this same setting.
    internal suspend fun <T : Any> commitSetting(
        key: Preferences.Key<T>,
        value: T,
        approved: () -> Boolean,
    ): Boolean {
        val previous = store.snapshot.rawValue(key)
        return restrictions.withPolicyApproval(approved) { allowed ->
            store.commit(
                approved = {
                    allowed() &&
                        !isRestricted(key.name) &&
                        previous == store.snapshot.rawValue(key)
                },
            ) { values ->
                values[key] = value
            }
        } == true
    }

    // The storage key fixes the on-disk type. Managed values always take
    // precedence, including when the managed value is malformed.
    private inline fun <reified S : Any, T> setting(
        key: Preferences.Key<S>,
        crossinline managed: (Bundle) -> S?,
        crossinline decode: (S?) -> T,
        crossinline encode: (T) -> S,
    ) =
        object : ReadWriteProperty<Any?, T> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): T {
                val policy = restrictions.snapshot()
                return decode(
                    if (policy.containsKey(key.name)) {
                        managed(policy)
                    } else {
                        (draft?.values ?: store.snapshot).valueOrNull(key)
                    },
                )
            }

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
                // A partial import must not materialize unrelated defaults or
                // normalize values that the sender never supplied.
                if (draft != null && !draft.source.has(key.name)) {
                    return
                }
                if (isRestricted(key.name)) {
                    return
                }
                val encoded = encode(value)
                if (draft != null) {
                    draft.values[key] = encoded
                } else {
                    store.edit { it[key] = encoded }
                }
            }
        }

    private fun stringSetting(name: String, default: String? = null) =
        setting(
            stringPreferencesKey(name),
            managed = { it.getString(name) },
            decode = {
                val value =
                    if (default != null && it.isNullOrBlank()) {
                        default
                    } else {
                        it.orEmpty()
                    }
                if (resolveVariables && GlobalVariableSettings.supports(name)) {
                    variables.replace(value, trimResult = false)
                } else {
                    value
                }
            },
            encode = { it },
        )

    private fun booleanSetting(name: String, default: Boolean) =
        setting(
            booleanPreferencesKey(name),
            managed = { it.getBoolean(name) },
            decode = { it ?: default },
            encode = { it },
        )

    private fun intSetting(name: String, default: Int, min: Int, max: Int) =
        setting(
            intPreferencesKey(name),
            managed = { it.getInt(name) },
            decode = { (it ?: default).coerceIn(min, max) },
            encode = { it.coerceIn(min, max) },
        )

    private fun <T : Enum<T>> enumSetting(
        name: String,
        default: String,
        fromString: (String?) -> T,
    ) =
        setting(
            stringPreferencesKey(name),
            managed = { it.getString(name) },
            decode = { fromString(it ?: default) },
            encode = { it.name },
        )

    private fun <T : Enum<T>> enumListSetting(
        key: String,
        default: List<T>,
        itemFromString: (String?) -> T?,
    ) =
        setting(
            stringPreferencesKey(key),
            managed = {
                it.getStringArray(key)?.let { names -> JSONArray(names).toString() }
            },
            decode = { value ->
                if (value == null) {
                    default
                } else {
                    try {
                        val array = JSONArray(value)
                        (0 until array.length())
                            .mapNotNull { itemFromString(array.getString(it)) }
                            .distinct()
                    } catch (e: JSONException) {
                        Log.e(Constants.APP_SCHEME, "Invalid setting for $key", e)
                        default.distinct()
                    }
                }
            },
            encode = {
                JSONArray(it.distinct().map { item -> item.name }).toString()
            },
        )

    // Web Content
    var homeUrl by
        stringSetting(
            UserSettingsKeys.WebContent.HOME_URL,
            Constants.WEBSITE_URL,
        )
    var websiteBlacklist by
        stringSetting(
            UserSettingsKeys.WebContent.WEBSITE_BLACKLIST,
        )
    var websiteWhitelist by
        stringSetting(
            UserSettingsKeys.WebContent.WEBSITE_WHITELIST,
        )
    var websiteBookmarks by
        stringSetting(
            UserSettingsKeys.WebContent.WEBSITE_BOOKMARKS,
        )
    var supportPdfRendering by
        booleanSetting(
            UserSettingsKeys.WebContent.SUPPORT_PDF_RENDERING,
            false,
        )
    var allowLocalFiles by
        booleanSetting(
            UserSettingsKeys.WebContent.ALLOW_LOCAL_FILES,
            true,
        )
    var enableContentBlocking by
        booleanSetting(
            UserSettingsKeys.WebContent.ENABLE_CONTENT_BLOCKING,
            true,
        )

    // Web Browsing
    var allowRefresh by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_REFRESH,
            true,
        )
    var allowPullToRefresh by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_PULL_TO_REFRESH,
            true,
        )
    var allowBackwardsNavigation by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_BACKWARDS_NAVIGATION,
            true,
        )
    var allowGoHome by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_GO_HOME,
            true,
        )
    var clearHistoryOnHome by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.CLEAR_HISTORY_ON_HOME,
            false,
        )
    var replaceHistoryUrlOnRedirect by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.REPLACE_HISTORY_URL_ON_REDIRECT,
            true,
        )
    var allowHistoryAccess by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_HISTORY_ACCESS,
            true,
        )
    var allowBookmarkAccess by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_BOOKMARK_ACCESS,
            true,
        )
    var allowOtherUrlSchemes by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_OTHER_URL_SCHEMES,
            false,
        )
    var allowDefaultLongPress by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_DEFAULT_LONG_PRESS,
            true,
        )
    var allowLinkLongPressContextMenu by
        booleanSetting(
            UserSettingsKeys.WebBrowsing.ALLOW_LINK_LONG_PRESS_CONTEXT_MENU,
            true,
        )
    var overrideUrlLoadingBlockAction by
        enumSetting(
            UserSettingsKeys.WebBrowsing.OVERRIDE_URL_LOADING_BLOCK_ACTION,
            OverrideUrlLoadingBlockActionOption.SHOW_BLOCK_PAGE.name,
            fromString = OverrideUrlLoadingBlockActionOption::fromString,
        )
    var addressBarActions by
        enumListSetting(
            key = UserSettingsKeys.WebBrowsing.ADDRESS_BAR_ACTIONS,
            default = WebviewControlActionOption.getDefaultAddressBarOptions(),
            itemFromString = {
                WebviewControlActionOption.itemFromString(it)
                    ?: WebviewControlActionOption.BACK
            },
        )
    var kioskControlPanelRegion by
        enumSetting(
            UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_REGION,
            KioskControlPanelRegionOption.TOP_LEFT.name,
            fromString = KioskControlPanelRegionOption::fromString,
        )
    var kioskControlPanelRequiredTaps by
        intSetting(
            UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_TAPS,
            Constants.DEFAULT_KIOSK_CONTROL_PANEL_TAPS,
            min = Constants.MIN_KIOSK_CONTROL_PANEL_TAPS,
            max = Constants.MAX_KIOSK_CONTROL_PANEL_TAPS,
        )
    var kioskControlPanelActions by
        enumListSetting(
            key = UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_ACTIONS,
            default =
                WebviewControlActionOption.getDefaultKioskControlPanelOptions(),
            itemFromString = {
                WebviewControlActionOption.itemFromString(it)
                    ?: WebviewControlActionOption.HISTORY
            },
        )
    var searchProviderUrl by
        stringSetting(
            UserSettingsKeys.WebBrowsing.SEARCH_PROVIDER_URL,
            Constants.DEFAULT_SEARCH_PROVIDER_URL,
        )
    var searchSuggestionEngine by
        enumSetting(
            UserSettingsKeys.WebBrowsing.SEARCH_SUGGESTION_ENGINE,
            SearchSuggestionEngineOption.NONE.name,
            fromString = SearchSuggestionEngineOption::fromString,
        )

    // Web Engine
    var enableJavaScript by
        booleanSetting(
            UserSettingsKeys.WebEngine.ENABLE_JAVASCRIPT,
            true,
        )
    var enableDomStorage by
        booleanSetting(
            UserSettingsKeys.WebEngine.ENABLE_DOM_STORAGE,
            true,
        )
    var acceptCookies by
        booleanSetting(
            UserSettingsKeys.WebEngine.ACCEPT_COOKIES,
            true,
        )
    var acceptThirdPartyCookies by
        booleanSetting(
            UserSettingsKeys.WebEngine.ACCEPT_THIRD_PARTY_COOKIES,
            false,
        )
    var cacheMode by
        enumSetting(
            UserSettingsKeys.WebEngine.CACHE_MODE,
            CacheModeOption.DEFAULT.name,
            fromString = CacheModeOption::fromString,
        )
    var layoutAlgorithm by
        enumSetting(
            UserSettingsKeys.WebEngine.LAYOUT_ALGORITHM,
            LayoutAlgorithmOption.NORMAL.name,
            fromString = LayoutAlgorithmOption::fromString,
        )
    var userAgent by
        stringSetting(
            UserSettingsKeys.WebEngine.USER_AGENT,
        )
    var useWideViewport by
        booleanSetting(
            UserSettingsKeys.WebEngine.USE_WIDE_VIEWPORT,
            true,
        )
    var loadWithOverviewMode by
        booleanSetting(
            UserSettingsKeys.WebEngine.LOAD_WITH_OVERVIEW_MODE,
            true,
        )
    var supportZoom by
        booleanSetting(
            UserSettingsKeys.WebEngine.SUPPORT_ZOOM,
            true,
        )
    var builtInZoomControls by
        booleanSetting(
            UserSettingsKeys.WebEngine.BUILT_IN_ZOOM_CONTROLS,
            true,
        )
    var displayZoomControls by
        booleanSetting(
            UserSettingsKeys.WebEngine.DISPLAY_ZOOM_CONTROLS,
            false,
        )
    var initialScale by
        intSetting(
            UserSettingsKeys.WebEngine.INITIAL_SCALE,
            0,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var allowFileAccessFromFileURLs by
        booleanSetting(
            UserSettingsKeys.WebEngine.ALLOW_FILE_ACCESS_FROM_FILE_URLS,
            false,
        )
    var allowUniversalAccessFromFileURLs by
        booleanSetting(
            UserSettingsKeys.WebEngine.ALLOW_UNIVERSAL_ACCESS_FROM_FILE_URLS,
            false,
        )
    var allowFilePicker by
        booleanSetting(
            UserSettingsKeys.WebEngine.ALLOW_FILE_PICKER,
            false,
        )
    var allowFileDownload by
        booleanSetting(
            UserSettingsKeys.WebEngine.ALLOW_FILE_DOWNLOAD,
            false,
        )
    var mediaPlaybackRequiresUserGesture by
        booleanSetting(
            UserSettingsKeys.WebEngine.MEDIA_PLAYBACK_REQUIRES_USER_GESTURE,
            true,
        )
    var backgroundMediaPlayback by
        booleanSetting(
            UserSettingsKeys.WebEngine.BACKGROUND_MEDIA_PLAYBACK,
            false,
        )
    private var mutualTlsPref by
        stringSetting(
            UserSettingsKeys.WebEngine.MUTUAL_TLS,
        )
    var mutualTls: String
        get() = mutualTlsPref
        set(value) {
            val previous = mutualTlsPref
            mutualTlsPref = value
            val current = mutualTlsPref
            if (current == previous) {
                return
            }
            // Invalidate cached decisions immediately, but only discard saved
            // aliases after the new rule set survives a disk write.
            val aliases = SystemSettings(context).mutualTlsAliases
            val revision = aliases.invalidateSelections()
            val _ = runCatching { WebView.clearClientCertPreferences(null) }
            store.afterWrites {
                if (mutualTlsPref == current) {
                    aliases.enqueueRetain(activeSiteKeys(), revision)
                } else if (aliases.isCurrent(revision)) {
                    // Discard decisions made using the rolled-back rules.
                    if (mutualTlsPref != previous) {
                        // A concurrent import survived while the local edit failed.
                        refreshMutualTlsState()
                    } else {
                        aliases.invalidateSelections()
                        val _ = runCatching {
                            WebView.clearClientCertPreferences(null)
                        }
                    }
                }
            }
        }

    var sslErrorMode by
        enumSetting(
            UserSettingsKeys.WebEngine.SSL_ERROR_MODE,
            SslErrorModeOption.BLOCK.name,
            fromString = SslErrorModeOption::fromString,
        )
    var mixedContentMode by
        enumSetting(
            UserSettingsKeys.WebEngine.MIXED_CONTENT_MODE,
            MixedContentModeOption.NEVER_ALLOW.name,
            fromString = MixedContentModeOption::fromString,
        )
    var overScrollMode by
        enumSetting(
            UserSettingsKeys.WebEngine.OVER_SCROLL_MODE,
            OverScrollModeOption.IF_CONTENT_SCROLLS.name,
            fromString = OverScrollModeOption::fromString,
        )
    var requestFocusOnPageStart by
        booleanSetting(
            UserSettingsKeys.WebEngine.REQUEST_FOCUS_ON_PAGE_START,
            true,
        )

    // Web Lifecycle
    var lockOnLaunch by
        booleanSetting(
            UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH,
            false,
        )
    var resetOnLaunch by
        booleanSetting(
            UserSettingsKeys.WebLifecycle.RESET_ON_LAUNCH,
            false,
        )
    var resetOnInactivitySeconds by
        intSetting(
            UserSettingsKeys.WebLifecycle.RESET_ON_INACTIVITY_SECONDS,
            0,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var resetActions by
        enumListSetting(
            key = UserSettingsKeys.WebLifecycle.RESET_ACTIONS,
            default = ResetActionOption.defaults(),
            itemFromString = ResetActionOption::fromString,
        )
    var dimScreenOnInactivitySeconds by
        intSetting(
            UserSettingsKeys.WebLifecycle.DIM_SCREEN_ON_INACTIVITY_SECONDS,
            0,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var refreshOnNetworkAvailable by
        enumSetting(
            UserSettingsKeys.WebLifecycle.REFRESH_ON_NETWORK_AVAILABLE,
            RefreshOnNetworkAvailableOption.ON_PAGE_ERROR.name,
            fromString = RefreshOnNetworkAvailableOption::fromString,
        )
    var refreshOnLoadingErrorIntervalSeconds by
        intSetting(
            UserSettingsKeys.WebLifecycle.REFRESH_ON_LOADING_ERROR_INTERVAL_SECONDS,
            0,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )

    var refreshOnScreenWake by
        booleanSetting(
            UserSettingsKeys.WebLifecycle.REFRESH_ON_SCREEN_WAKE,
            false,
        )

    // Appearance
    var theme by
        enumSetting(
            UserSettingsKeys.Appearance.THEME,
            ThemeOption.SYSTEM.name,
            fromString = ThemeOption::fromString,
        )
    var floatingToolbarMode by
        enumSetting(
            UserSettingsKeys.Appearance.FLOATING_TOOLBAR_MODE,
            FloatingToolbarModeOption.HIDDEN_WHEN_LOCKED.name,
            fromString = FloatingToolbarModeOption::fromString,
        )
    var webViewInset by
        enumSetting(
            UserSettingsKeys.Appearance.WEBVIEW_INSET,
            WebViewInsetOption.SYSTEM_BARS.name,
            fromString = WebViewInsetOption::fromString,
        )
    var immersiveMode by
        enumSetting(
            UserSettingsKeys.Appearance.IMMERSIVE_MODE,
            ImmersiveModeOption.ONLY_WHEN_LOCKED.name,
            fromString = ImmersiveModeOption::fromString,
        )
    var blockedMessage by
        stringSetting(
            UserSettingsKeys.Appearance.BLOCKED_MESSAGE,
            "This site is blocked by ${context.getString(R.string.app_name)}.",
        )
    var customBlockPageHtml by
        stringSetting(
            UserSettingsKeys.Appearance.CUSTOM_BLOCK_PAGE_HTML,
        )
    var addressBarMode by
        enumSetting(
            UserSettingsKeys.Appearance.ADDRESS_BAR_MODE,
            AddressBarModeOption.HIDDEN_WHEN_LOCKED.name,
            fromString = AddressBarModeOption::fromString,
        )
    var addressBarSize by
        enumSetting(
            UserSettingsKeys.Appearance.ADDRESS_BAR_SIZE,
            AddressBarSizeOption.MEDIUM.name,
            fromString = AddressBarSizeOption::fromString,
        )
    var addressBarPosition by
        enumSetting(
            UserSettingsKeys.Appearance.ADDRESS_BAR_POSITION,
            AddressBarPositionOption.TOP.name,
            fromString = AddressBarPositionOption::fromString,
        )
    var showLoadingProgressBar by
        booleanSetting(
            UserSettingsKeys.Appearance.SHOW_LOADING_PROGRESS_BAR,
            true,
        )

    // Device
    var keepScreenOn by
        booleanSetting(
            UserSettingsKeys.Device.KEEP_SCREEN_ON,
            false,
        )
    var rotation by
        enumSetting(
            UserSettingsKeys.Device.DEVICE_ROTATION,
            DeviceRotationOption.AUTO.name,
            fromString = DeviceRotationOption::fromString,
        )
    var brightness by
        intSetting(
            UserSettingsKeys.Device.BRIGHTNESS,
            -1,
            min = -1,
            max = 100,
        )
    var allowCamera by
        booleanSetting(
            UserSettingsKeys.Device.ALLOW_CAMERA,
            false,
        )
    var allowMicrophone by
        booleanSetting(
            UserSettingsKeys.Device.ALLOW_MICROPHONE,
            false,
        )
    var allowNfc by
        booleanSetting(
            UserSettingsKeys.Device.ALLOW_NFC,
            false,
        )
    var allowLocation by
        booleanSetting(
            UserSettingsKeys.Device.ALLOW_LOCATION,
            false,
        )
    var useDirectGps by
        booleanSetting(
            UserSettingsKeys.Device.USE_DIRECT_GPS,
            false,
        )
    var allowNotifications by
        booleanSetting(
            UserSettingsKeys.Device.ALLOW_NOTIFICATIONS,
            false,
        )
    var backButtonHoldAction by
        enumSetting(
            UserSettingsKeys.Device.BACK_BUTTON_HOLD_ACTION,
            BackButtonHoldActionOption.OPEN_KIOSK_CONTROL_PANEL.name,
            fromString = BackButtonHoldActionOption::fromString,
        )
    var customUnlockShortcut by
        stringSetting(
            UserSettingsKeys.Device.CUSTOM_UNLOCK_SHORTCUT,
        )
    var customAuthPassword by
        stringSetting(
            UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD,
        )
    var unlockAuthRequirement by
        enumSetting(
            UserSettingsKeys.Device.UNLOCK_AUTH_REQUIREMENT,
            UnlockAuthRequirementOption.DEFAULT.name,
            fromString = UnlockAuthRequirementOption::fromString,
        )
    var settingsAuthRequirement by
        enumSetting(
            UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT,
            SettingsAuthRequirementOption.REQUIRE.name,
            fromString = SettingsAuthRequirementOption::fromString,
        )
    var blockScreenCapture by
        booleanSetting(
            UserSettingsKeys.Device.BLOCK_SCREEN_CAPTURE,
            false,
        )
    var blockVolumeKeys by
        booleanSetting(
            UserSettingsKeys.Device.BLOCK_VOLUME_KEYS,
            false,
        )

    var lockTaskFeatureHome by
        booleanSetting(
            UserSettingsKeys.Device.Owner.LockTaskFeature.HOME,
            false,
        )
    var lockTaskFeatureOverview by
        booleanSetting(
            UserSettingsKeys.Device.Owner.LockTaskFeature.OVERVIEW,
            false,
        )
    var lockTaskFeatureGlobalActions by
        booleanSetting(
            UserSettingsKeys.Device.Owner.LockTaskFeature.GLOBAL_ACTIONS,
            false,
        )
    var lockTaskFeatureNotifications by
        booleanSetting(
            UserSettingsKeys.Device.Owner.LockTaskFeature.NOTIFICATIONS,
            false,
        )
    var lockTaskFeatureSystemInfo by
        booleanSetting(
            UserSettingsKeys.Device.Owner.LockTaskFeature.SYSTEM_INFO,
            false,
        )
    var lockTaskFeatureKeyguard by
        booleanSetting(
            UserSettingsKeys.Device.Owner.LockTaskFeature.KEYGUARD,
            false,
        )
    var lockTaskFeatureBlockActivityStartInTask by
        booleanSetting(
            UserSettingsKeys.Device.Owner.LockTaskFeature
                .BLOCK_ACTIVITY_START_IN_TASK,
            true,
        )
    var dhizukuRequestPermissionOnLaunch by
        booleanSetting(
            UserSettingsKeys.Device.Owner.Dhizuku.REQUEST_PERMISSION_ON_LAUNCH,
            true,
        )

    // JS Scripts
    var applyAppTheme by
        booleanSetting(
            UserSettingsKeys.JsScripts.APPLY_APP_THEME,
            true,
        )
    var applyDesktopViewportWidth by
        intSetting(
            UserSettingsKeys.JsScripts.APPLY_DESKTOP_VIEWPORT_WIDTH,
            0,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var enableBatteryApi by
        booleanSetting(
            UserSettingsKeys.JsScripts.ENABLE_BATTERY_API,
            false,
        )
    var enableBrightnessApi by
        booleanSetting(
            UserSettingsKeys.JsScripts.ENABLE_BRIGHTNESS_API,
            false,
        )
    var enableVibrationApi by
        booleanSetting(
            UserSettingsKeys.JsScripts.ENABLE_VIBRATION_API,
            false,
        )
    var enableDarkReader by
        booleanSetting(
            UserSettingsKeys.JsScripts.ENABLE_DARK_READER,
            false,
        )
    var enableErudaConsole by
        booleanSetting(
            UserSettingsKeys.JsScripts.ENABLE_ERUDA_CONSOLE,
            false,
        )
    var customScriptOnPageStart by
        stringSetting(
            UserSettingsKeys.JsScripts.CUSTOM_SCRIPT_ON_PAGE_START,
        )
    var customScriptOnPageFinish by
        stringSetting(
            UserSettingsKeys.JsScripts.CUSTOM_SCRIPT_ON_PAGE_FINISH,
        )

    // MQTT
    var mqttEnabled by
        booleanSetting(
            UserSettingsKeys.Mqtt.ENABLED,
            false,
        )
    var mqttUseForegroundService by
        booleanSetting(
            UserSettingsKeys.Mqtt.USE_FOREGROUND_SERVICE,
            false,
        )
    var mqttHomeAssistantEnabled by
        booleanSetting(
            UserSettingsKeys.Mqtt.HomeAssistant.ENABLED,
            false,
        )
    var mqttHomeAssistantDiscoveryPrefix by
        stringSetting(
            UserSettingsKeys.Mqtt.HomeAssistant.DISCOVERY_PREFIX,
            "homeassistant",
        )
    var mqttHomeAssistantDeviceName by
        stringSetting(
            UserSettingsKeys.Mqtt.HomeAssistant.DEVICE_NAME,
        )
    var mqttHomeAssistantStatusTopic by
        stringSetting(
            UserSettingsKeys.Mqtt.HomeAssistant.STATUS_TOPIC,
            "homeassistant/status",
        )
    var mqttServerHost by
        stringSetting(
            UserSettingsKeys.Mqtt.Connection.SERVER_HOST,
            "127.0.0.1",
        )
    var mqttServerPort by
        intSetting(
            UserSettingsKeys.Mqtt.Connection.SERVER_PORT,
            1883,
            min = 1,
            max = 65535,
        )
    var mqttClientId by
        stringSetting(
            UserSettingsKeys.Mqtt.Connection.CLIENT_ID,
        )
    var mqttUseTls by
        booleanSetting(
            UserSettingsKeys.Mqtt.Connection.USE_TLS,
            false,
        )
    var mqttUsername by
        stringSetting(
            UserSettingsKeys.Mqtt.Connection.USERNAME,
        )
    var mqttPassword by
        stringSetting(
            UserSettingsKeys.Mqtt.Connection.PASSWORD,
        )
    var mqttCleanStart by
        booleanSetting(
            UserSettingsKeys.Mqtt.Connection.CLEAN_START,
            true,
        )
    var mqttKeepAlive by
        intSetting(
            UserSettingsKeys.Mqtt.Connection.KEEP_ALIVE,
            60,
            min = 0,
            max = 65535,
        )
    var mqttConnectTimeout by
        intSetting(
            UserSettingsKeys.Mqtt.Connection.CONNECT_TIMEOUT,
            30,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var mqttSocketConnectTimeout by
        intSetting(
            UserSettingsKeys.Mqtt.Connection.SOCKET_CONNECT_TIMEOUT,
            5,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var mqttAutomaticReconnect by
        booleanSetting(
            UserSettingsKeys.Mqtt.Connection.AUTOMATIC_RECONNECT,
            true,
        )
    var mqttSessionExpiryInterval by
        intSetting(
            UserSettingsKeys.Mqtt.Connection.SESSION_EXPIRY_INTERVAL,
            0,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var mqttUseWebSocket by
        booleanSetting(
            UserSettingsKeys.Mqtt.Connection.USE_WEBSOCKET,
            false,
        )
    var mqttWebSocketServerPath by
        stringSetting(
            UserSettingsKeys.Mqtt.Connection.WEBSOCKET_SERVER_PATH,
            "/mqtt",
        )

    var mqttPublishEventTopic by
        stringSetting(
            UserSettingsKeys.Mqtt.Topics.Publish.Event.TOPIC,
            $$"wk/event/${$${MqttVariableName.EVENT_TYPE.name}}",
        )
    var mqttPublishEventQos by
        enumSetting(
            UserSettingsKeys.Mqtt.Topics.Publish.Event.QOS,
            MqttQosOption.AT_MOST_ONCE.name,
            fromString = MqttQosOption::fromString,
        )
    var mqttPublishEventRetain by
        booleanSetting(
            UserSettingsKeys.Mqtt.Topics.Publish.Event.RETAIN,
            false,
        )
    var mqttPublishResponseTopic by
        stringSetting(
            UserSettingsKeys.Mqtt.Topics.Publish.Response.TOPIC,
            $$"wk/response/${$${MqttVariableName.RESPONSE_TYPE.name}}",
        )
    var mqttPublishResponseQos by
        enumSetting(
            UserSettingsKeys.Mqtt.Topics.Publish.Response.QOS,
            MqttQosOption.AT_MOST_ONCE.name,
            fromString = MqttQosOption::fromString,
        )
    var mqttPublishResponseRetain by
        booleanSetting(
            UserSettingsKeys.Mqtt.Topics.Publish.Response.RETAIN,
            false,
        )
    var mqttSubscribeCommandTopic by
        stringSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Command.TOPIC,
            "wk/command",
        )
    var mqttSubscribeCommandQos by
        enumSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Command.QOS,
            MqttQosOption.AT_MOST_ONCE.name,
            fromString = MqttQosOption::fromString,
        )
    var mqttSubscribeCommandRetainHandling by
        enumSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Command.RETAIN_HANDLING,
            MqttRetainHandlingOption.DO_NOT_SEND.name,
            fromString = MqttRetainHandlingOption::fromString,
        )
    var mqttSubscribeCommandRetainAsPublished by
        booleanSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Command.RETAIN_AS_PUBLISHED,
            false,
        )
    var mqttSubscribeSettingsTopic by
        stringSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.TOPIC,
            "wk/settings",
        )
    var mqttSubscribeSettingsQos by
        enumSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.QOS,
            MqttQosOption.AT_MOST_ONCE.name,
            fromString = MqttQosOption::fromString,
        )
    var mqttSubscribeSettingsRetainHandling by
        enumSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.RETAIN_HANDLING,
            MqttRetainHandlingOption.DO_NOT_SEND.name,
            fromString = MqttRetainHandlingOption::fromString,
        )

    var mqttSubscribeSettingsRetainAsPublished by
        booleanSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.RETAIN_AS_PUBLISHED,
            false,
        )
    var mqttSubscribeRequestTopic by
        stringSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Request.TOPIC,
            "wk/request",
        )
    var mqttSubscribeRequestQos by
        enumSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Request.QOS,
            MqttQosOption.AT_MOST_ONCE.name,
            fromString = MqttQosOption::fromString,
        )
    var mqttSubscribeRequestRetainHandling by
        enumSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Request.RETAIN_HANDLING,
            MqttRetainHandlingOption.DO_NOT_SEND.name,
            fromString = MqttRetainHandlingOption::fromString,
        )
    var mqttSubscribeRequestRetainAsPublished by
        booleanSetting(
            UserSettingsKeys.Mqtt.Topics.Subscribe.Request.RETAIN_AS_PUBLISHED,
            false,
        )

    var mqttWillTopic by
        stringSetting(
            UserSettingsKeys.Mqtt.Will.TOPIC,
            "wk/will",
        )
    var mqttWillQos by
        enumSetting(
            UserSettingsKeys.Mqtt.Will.QOS,
            MqttQosOption.AT_MOST_ONCE.name,
            fromString = MqttQosOption::fromString,
        )
    var mqttWillPayload by
        stringSetting(
            UserSettingsKeys.Mqtt.Will.PAYLOAD,
            $$"""
            {
              "message": "Client has disconnected.",
              "username": "${USERNAME}",
              "appInstanceId": "${APP_INSTANCE_ID}"
            }
            """
                .trimIndent(),
        )
    var mqttWillRetain by
        booleanSetting(
            UserSettingsKeys.Mqtt.Will.RETAIN,
            false,
        )
    var mqttWillMessageExpiryInterval by
        intSetting(
            UserSettingsKeys.Mqtt.Will.MESSAGE_EXPIRY_INTERVAL,
            0,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var mqttWillDelayInterval by
        intSetting(
            UserSettingsKeys.Mqtt.Will.DELAY_INTERVAL,
            0,
            min = 0,
            max = Constants.MAX_INT_SETTING,
        )
    var mqttRestrictionsReceiveMaximum by
        intSetting(
            UserSettingsKeys.Mqtt.Restrictions.RECEIVE_MAXIMUM,
            65_535,
            min = 0,
            max = 65_535,
        )
    var mqttRestrictionsSendMaximum by
        intSetting(
            UserSettingsKeys.Mqtt.Restrictions.SEND_MAXIMUM,
            65_535,
            min = 0,
            max = 65_535,
        )
    var mqttRestrictionsMaximumPacketSize by
        intSetting(
            UserSettingsKeys.Mqtt.Restrictions.MAXIMUM_PACKET_SIZE,
            268_435_460,
            min = 0,
            max = 268_435_460,
        )
    var mqttRestrictionsSendMaximumPacketSize by
        intSetting(
            UserSettingsKeys.Mqtt.Restrictions.SEND_MAXIMUM_PACKET_SIZE,
            268_435_460,
            min = 0,
            max = 268_435_460,
        )
    var mqttRestrictionsTopicAliasMaximum by
        intSetting(
            UserSettingsKeys.Mqtt.Restrictions.TOPIC_ALIAS_MAXIMUM,
            0,
            min = 0,
            max = 65_535,
        )
    var mqttRestrictionsSendTopicAliasMaximum by
        intSetting(
            UserSettingsKeys.Mqtt.Restrictions.SEND_TOPIC_ALIAS_MAXIMUM,
            16,
            min = 0,
            max = 65_535,
        )
    var mqttRestrictionsRequestProblemInformation by
        booleanSetting(
            UserSettingsKeys.Mqtt.Restrictions.REQUEST_PROBLEM_INFORMATION,
            true,
        )
    var mqttRestrictionsRequestResponseInformation by
        booleanSetting(
            UserSettingsKeys.Mqtt.Restrictions.REQUEST_RESPONSE_INFORMATION,
            false,
        )

    // UnifiedPush
    var unifiedPushEnabled by
        booleanSetting(
            UserSettingsKeys.UnifiedPush.ENABLED,
            false,
        )
    var unifiedPushDistributor by
        stringSetting(
            UserSettingsKeys.UnifiedPush.DISTRIBUTOR,
        )
    var unifiedPushInstance by
        stringSetting(
            UserSettingsKeys.UnifiedPush.INSTANCE,
        )
    var unifiedPushMessageForDistributor by
        stringSetting(
            UserSettingsKeys.UnifiedPush.MESSAGE_FOR_DISTRIBUTOR,
        )
    var unifiedPushVapidPublicKey by
        stringSetting(
            UserSettingsKeys.UnifiedPush.VAPID_PUBLIC_KEY,
        )
    var unifiedPushProcessUnencryptedMessages by
        booleanSetting(
            UserSettingsKeys.UnifiedPush.PROCESS_UNENCRYPTED_MESSAGES,
            false,
        )
    var unifiedPushStoreEndpointCredentials by
        booleanSetting(
            UserSettingsKeys.UnifiedPush.STORE_ENDPOINT_CREDENTIALS,
            true,
        )

    private fun activeSiteKeys() =
        parseMutualTlsRules(mutualTls)?.map { it.siteKey }?.toSet() ?: emptySet()

    fun refreshMutualTlsState() {
        SystemSettings(context).mutualTlsAliases.enqueueRetain(activeSiteKeys())
        val _ = runCatching { WebView.clearClientCertPreferences(null) }
    }

    fun exportJson(): JSONObject {
        if (resolveVariables) {
            return raw().exportJson()
        }
        val json =
            JSONObject().apply {
                put(UserSettingsKeys.WebContent.HOME_URL, homeUrl)
                put(UserSettingsKeys.WebContent.WEBSITE_BLACKLIST, websiteBlacklist)
                put(UserSettingsKeys.WebContent.WEBSITE_WHITELIST, websiteWhitelist)
                put(UserSettingsKeys.WebContent.WEBSITE_BOOKMARKS, websiteBookmarks)
                put(
                    UserSettingsKeys.WebContent.SUPPORT_PDF_RENDERING,
                    supportPdfRendering,
                )
                put(UserSettingsKeys.WebContent.ALLOW_LOCAL_FILES, allowLocalFiles)
                put(
                    UserSettingsKeys.WebContent.ENABLE_CONTENT_BLOCKING,
                    enableContentBlocking,
                )

                put(UserSettingsKeys.WebBrowsing.ALLOW_REFRESH, allowRefresh)
                put(
                    UserSettingsKeys.WebBrowsing.ALLOW_PULL_TO_REFRESH,
                    allowPullToRefresh,
                )
                put(
                    UserSettingsKeys.WebBrowsing.ALLOW_BACKWARDS_NAVIGATION,
                    allowBackwardsNavigation,
                )
                put(UserSettingsKeys.WebBrowsing.ALLOW_GO_HOME, allowGoHome)
                put(
                    UserSettingsKeys.WebBrowsing.CLEAR_HISTORY_ON_HOME,
                    clearHistoryOnHome,
                )
                put(
                    UserSettingsKeys.WebBrowsing.REPLACE_HISTORY_URL_ON_REDIRECT,
                    replaceHistoryUrlOnRedirect,
                )
                put(
                    UserSettingsKeys.WebBrowsing.ALLOW_HISTORY_ACCESS,
                    allowHistoryAccess,
                )
                put(
                    UserSettingsKeys.WebBrowsing.ALLOW_BOOKMARK_ACCESS,
                    allowBookmarkAccess,
                )
                put(
                    UserSettingsKeys.WebBrowsing.ALLOW_OTHER_URL_SCHEMES,
                    allowOtherUrlSchemes,
                )
                put(
                    UserSettingsKeys.WebBrowsing.ALLOW_DEFAULT_LONG_PRESS,
                    allowDefaultLongPress,
                )
                put(
                    UserSettingsKeys.WebBrowsing.ALLOW_LINK_LONG_PRESS_CONTEXT_MENU,
                    allowLinkLongPressContextMenu,
                )
                put(
                    UserSettingsKeys.WebBrowsing.OVERRIDE_URL_LOADING_BLOCK_ACTION,
                    overrideUrlLoadingBlockAction.name,
                )
                put(
                    UserSettingsKeys.WebBrowsing.ADDRESS_BAR_ACTIONS,
                    JSONArray(addressBarActions.map { it.name }),
                )
                put(
                    UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_REGION,
                    kioskControlPanelRegion.name,
                )
                put(
                    UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_TAPS,
                    kioskControlPanelRequiredTaps,
                )
                put(
                    UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_ACTIONS,
                    JSONArray(kioskControlPanelActions.map { it.name }),
                )
                put(
                    UserSettingsKeys.WebBrowsing.SEARCH_PROVIDER_URL,
                    searchProviderUrl,
                )
                put(
                    UserSettingsKeys.WebBrowsing.SEARCH_SUGGESTION_ENGINE,
                    searchSuggestionEngine.name,
                )

                put(UserSettingsKeys.WebEngine.ENABLE_JAVASCRIPT, enableJavaScript)
                put(UserSettingsKeys.WebEngine.ENABLE_DOM_STORAGE, enableDomStorage)
                put(UserSettingsKeys.WebEngine.ACCEPT_COOKIES, acceptCookies)
                put(
                    UserSettingsKeys.WebEngine.ACCEPT_THIRD_PARTY_COOKIES,
                    acceptThirdPartyCookies,
                )
                put(UserSettingsKeys.WebEngine.CACHE_MODE, cacheMode.name)
                put(
                    UserSettingsKeys.WebEngine.LAYOUT_ALGORITHM,
                    layoutAlgorithm.algorithm.name,
                )
                put(UserSettingsKeys.WebEngine.USER_AGENT, userAgent)
                put(UserSettingsKeys.WebEngine.USE_WIDE_VIEWPORT, useWideViewport)
                put(
                    UserSettingsKeys.WebEngine.LOAD_WITH_OVERVIEW_MODE,
                    loadWithOverviewMode,
                )
                put(UserSettingsKeys.WebEngine.SUPPORT_ZOOM, supportZoom)
                put(
                    UserSettingsKeys.WebEngine.BUILT_IN_ZOOM_CONTROLS,
                    builtInZoomControls,
                )
                put(
                    UserSettingsKeys.WebEngine.DISPLAY_ZOOM_CONTROLS,
                    displayZoomControls,
                )
                put(UserSettingsKeys.WebEngine.INITIAL_SCALE, initialScale)
                put(
                    UserSettingsKeys.WebEngine.ALLOW_FILE_ACCESS_FROM_FILE_URLS,
                    allowFileAccessFromFileURLs,
                )
                put(
                    UserSettingsKeys.WebEngine.ALLOW_UNIVERSAL_ACCESS_FROM_FILE_URLS,
                    allowUniversalAccessFromFileURLs,
                )
                put(UserSettingsKeys.WebEngine.ALLOW_FILE_PICKER, allowFilePicker)
                put(
                    UserSettingsKeys.WebEngine.ALLOW_FILE_DOWNLOAD,
                    allowFileDownload,
                )
                put(
                    UserSettingsKeys.WebEngine.MEDIA_PLAYBACK_REQUIRES_USER_GESTURE,
                    mediaPlaybackRequiresUserGesture,
                )
                put(
                    UserSettingsKeys.WebEngine.BACKGROUND_MEDIA_PLAYBACK,
                    backgroundMediaPlayback,
                )
                put(UserSettingsKeys.WebEngine.MUTUAL_TLS, mutualTls)
                put(UserSettingsKeys.WebEngine.SSL_ERROR_MODE, sslErrorMode.name)
                put(
                    UserSettingsKeys.WebEngine.MIXED_CONTENT_MODE,
                    mixedContentMode.name,
                )
                put(UserSettingsKeys.WebEngine.OVER_SCROLL_MODE, overScrollMode.name)
                put(
                    UserSettingsKeys.WebEngine.REQUEST_FOCUS_ON_PAGE_START,
                    requestFocusOnPageStart,
                )

                put(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH, lockOnLaunch)
                put(UserSettingsKeys.WebLifecycle.RESET_ON_LAUNCH, resetOnLaunch)
                put(
                    UserSettingsKeys.WebLifecycle.RESET_ON_INACTIVITY_SECONDS,
                    resetOnInactivitySeconds,
                )
                put(
                    UserSettingsKeys.WebLifecycle.RESET_ACTIONS,
                    JSONArray(resetActions.map { it.name }),
                )
                put(
                    UserSettingsKeys.WebLifecycle.DIM_SCREEN_ON_INACTIVITY_SECONDS,
                    dimScreenOnInactivitySeconds,
                )
                put(
                    UserSettingsKeys.WebLifecycle.REFRESH_ON_NETWORK_AVAILABLE,
                    refreshOnNetworkAvailable,
                )
                put(
                    UserSettingsKeys.WebLifecycle
                        .REFRESH_ON_LOADING_ERROR_INTERVAL_SECONDS,
                    refreshOnLoadingErrorIntervalSeconds,
                )
                put(
                    UserSettingsKeys.WebLifecycle.REFRESH_ON_SCREEN_WAKE,
                    refreshOnScreenWake,
                )

                put(UserSettingsKeys.Appearance.THEME, theme.name)
                put(
                    UserSettingsKeys.Appearance.FLOATING_TOOLBAR_MODE,
                    floatingToolbarMode.name,
                )
                put(UserSettingsKeys.Appearance.WEBVIEW_INSET, webViewInset.name)
                put(UserSettingsKeys.Appearance.IMMERSIVE_MODE, immersiveMode.name)
                put(UserSettingsKeys.Appearance.BLOCKED_MESSAGE, blockedMessage)
                put(
                    UserSettingsKeys.Appearance.CUSTOM_BLOCK_PAGE_HTML,
                    customBlockPageHtml,
                )
                put(
                    UserSettingsKeys.Appearance.ADDRESS_BAR_MODE,
                    addressBarMode.name,
                )
                put(
                    UserSettingsKeys.Appearance.ADDRESS_BAR_SIZE,
                    addressBarSize.name,
                )
                put(
                    UserSettingsKeys.Appearance.ADDRESS_BAR_POSITION,
                    addressBarPosition.name,
                )
                put(
                    UserSettingsKeys.Appearance.SHOW_LOADING_PROGRESS_BAR,
                    showLoadingProgressBar,
                )

                put(UserSettingsKeys.Device.KEEP_SCREEN_ON, keepScreenOn)
                put(UserSettingsKeys.Device.DEVICE_ROTATION, rotation.name)
                put(UserSettingsKeys.Device.BRIGHTNESS, brightness)
                put(UserSettingsKeys.Device.ALLOW_CAMERA, allowCamera)
                put(UserSettingsKeys.Device.ALLOW_MICROPHONE, allowMicrophone)
                put(UserSettingsKeys.Device.ALLOW_LOCATION, allowLocation)
                put(UserSettingsKeys.Device.USE_DIRECT_GPS, useDirectGps)
                put(UserSettingsKeys.Device.ALLOW_NFC, allowNfc)
                put(UserSettingsKeys.Device.ALLOW_NOTIFICATIONS, allowNotifications)
                put(
                    UserSettingsKeys.Device.BACK_BUTTON_HOLD_ACTION,
                    backButtonHoldAction.name,
                )
                put(
                    UserSettingsKeys.Device.CUSTOM_UNLOCK_SHORTCUT,
                    customUnlockShortcut,
                )
                // put(UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD,
                // customAuthPassword)
                put(
                    UserSettingsKeys.Device.UNLOCK_AUTH_REQUIREMENT,
                    unlockAuthRequirement.name,
                )
                put(
                    UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT,
                    settingsAuthRequirement.name,
                )
                put(UserSettingsKeys.Device.BLOCK_SCREEN_CAPTURE, blockScreenCapture)
                put(UserSettingsKeys.Device.BLOCK_VOLUME_KEYS, blockVolumeKeys)

                put(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.HOME,
                    lockTaskFeatureHome,
                )
                put(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.OVERVIEW,
                    lockTaskFeatureOverview,
                )
                put(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.GLOBAL_ACTIONS,
                    lockTaskFeatureGlobalActions,
                )
                put(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.NOTIFICATIONS,
                    lockTaskFeatureNotifications,
                )
                put(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.SYSTEM_INFO,
                    lockTaskFeatureSystemInfo,
                )
                put(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.KEYGUARD,
                    lockTaskFeatureKeyguard,
                )
                put(
                    UserSettingsKeys.Device.Owner.LockTaskFeature
                        .BLOCK_ACTIVITY_START_IN_TASK,
                    lockTaskFeatureBlockActivityStartInTask,
                )
                put(
                    UserSettingsKeys.Device.Owner.Dhizuku
                        .REQUEST_PERMISSION_ON_LAUNCH,
                    dhizukuRequestPermissionOnLaunch,
                )

                put(UserSettingsKeys.JsScripts.APPLY_APP_THEME, applyAppTheme)
                put(
                    UserSettingsKeys.JsScripts.APPLY_DESKTOP_VIEWPORT_WIDTH,
                    applyDesktopViewportWidth,
                )
                put(UserSettingsKeys.JsScripts.ENABLE_BATTERY_API, enableBatteryApi)
                put(
                    UserSettingsKeys.JsScripts.ENABLE_BRIGHTNESS_API,
                    enableBrightnessApi,
                )
                put(
                    UserSettingsKeys.JsScripts.ENABLE_VIBRATION_API,
                    enableVibrationApi,
                )
                put(UserSettingsKeys.JsScripts.ENABLE_DARK_READER, enableDarkReader)
                put(
                    UserSettingsKeys.JsScripts.ENABLE_ERUDA_CONSOLE,
                    enableErudaConsole,
                )
                put(
                    UserSettingsKeys.JsScripts.CUSTOM_SCRIPT_ON_PAGE_START,
                    customScriptOnPageStart,
                )
                put(
                    UserSettingsKeys.JsScripts.CUSTOM_SCRIPT_ON_PAGE_FINISH,
                    customScriptOnPageFinish,
                )

                put(UserSettingsKeys.Mqtt.ENABLED, mqttEnabled)
                put(
                    UserSettingsKeys.Mqtt.HomeAssistant.STATUS_TOPIC,
                    mqttHomeAssistantStatusTopic,
                )
                put(
                    UserSettingsKeys.Mqtt.HomeAssistant.ENABLED,
                    mqttHomeAssistantEnabled,
                )
                put(
                    UserSettingsKeys.Mqtt.HomeAssistant.DISCOVERY_PREFIX,
                    mqttHomeAssistantDiscoveryPrefix,
                )
                put(
                    UserSettingsKeys.Mqtt.HomeAssistant.DEVICE_NAME,
                    mqttHomeAssistantDeviceName,
                )
                put(
                    UserSettingsKeys.Mqtt.USE_FOREGROUND_SERVICE,
                    mqttUseForegroundService,
                )
                put(UserSettingsKeys.Mqtt.Connection.SERVER_HOST, mqttServerHost)
                put(UserSettingsKeys.Mqtt.Connection.SERVER_PORT, mqttServerPort)
                put(UserSettingsKeys.Mqtt.Connection.CLIENT_ID, mqttClientId)
                put(UserSettingsKeys.Mqtt.Connection.USE_TLS, mqttUseTls)
                put(UserSettingsKeys.Mqtt.Connection.USERNAME, mqttUsername)
                // put(UserSettingsKeys.Mqtt.Connection.PASSWORD, mqttPassword)
                put(UserSettingsKeys.Mqtt.Connection.CLEAN_START, mqttCleanStart)
                put(UserSettingsKeys.Mqtt.Connection.KEEP_ALIVE, mqttKeepAlive)
                put(
                    UserSettingsKeys.Mqtt.Connection.CONNECT_TIMEOUT,
                    mqttConnectTimeout,
                )
                put(
                    UserSettingsKeys.Mqtt.Connection.SOCKET_CONNECT_TIMEOUT,
                    mqttSocketConnectTimeout,
                )
                put(
                    UserSettingsKeys.Mqtt.Connection.AUTOMATIC_RECONNECT,
                    mqttAutomaticReconnect,
                )
                put(
                    UserSettingsKeys.Mqtt.Connection.SESSION_EXPIRY_INTERVAL,
                    mqttSessionExpiryInterval,
                )
                put(UserSettingsKeys.Mqtt.Connection.USE_WEBSOCKET, mqttUseWebSocket)
                put(
                    UserSettingsKeys.Mqtt.Connection.WEBSOCKET_SERVER_PATH,
                    mqttWebSocketServerPath,
                )

                put(
                    UserSettingsKeys.Mqtt.Topics.Publish.Event.TOPIC,
                    mqttPublishEventTopic,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Publish.Event.QOS,
                    mqttPublishEventQos.name,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Publish.Event.RETAIN,
                    mqttPublishEventRetain,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Publish.Response.TOPIC,
                    mqttPublishResponseTopic,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Publish.Response.QOS,
                    mqttPublishResponseQos.name,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Publish.Response.RETAIN,
                    mqttPublishResponseRetain,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Command.TOPIC,
                    mqttSubscribeCommandTopic,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Command.QOS,
                    mqttSubscribeCommandQos.name,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Command.RETAIN_HANDLING,
                    mqttSubscribeCommandRetainHandling.name,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Command
                        .RETAIN_AS_PUBLISHED,
                    mqttSubscribeCommandRetainAsPublished,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.TOPIC,
                    mqttSubscribeSettingsTopic,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.QOS,
                    mqttSubscribeSettingsQos.name,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.RETAIN_HANDLING,
                    mqttSubscribeSettingsRetainHandling.name,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Settings
                        .RETAIN_AS_PUBLISHED,
                    mqttSubscribeSettingsRetainAsPublished,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Request.TOPIC,
                    mqttSubscribeRequestTopic,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Request.QOS,
                    mqttSubscribeRequestQos.name,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Request.RETAIN_HANDLING,
                    mqttSubscribeRequestRetainHandling.name,
                )
                put(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Request
                        .RETAIN_AS_PUBLISHED,
                    mqttSubscribeRequestRetainAsPublished,
                )
                put(UserSettingsKeys.Mqtt.Will.TOPIC, mqttWillTopic)
                put(UserSettingsKeys.Mqtt.Will.QOS, mqttWillQos.name)
                put(UserSettingsKeys.Mqtt.Will.PAYLOAD, mqttWillPayload)
                put(UserSettingsKeys.Mqtt.Will.RETAIN, mqttWillRetain)
                put(
                    UserSettingsKeys.Mqtt.Will.MESSAGE_EXPIRY_INTERVAL,
                    mqttWillMessageExpiryInterval,
                )
                put(UserSettingsKeys.Mqtt.Will.DELAY_INTERVAL, mqttWillDelayInterval)
                put(
                    UserSettingsKeys.Mqtt.Restrictions.RECEIVE_MAXIMUM,
                    mqttRestrictionsReceiveMaximum,
                )
                put(
                    UserSettingsKeys.Mqtt.Restrictions.SEND_MAXIMUM,
                    mqttRestrictionsSendMaximum,
                )
                put(
                    UserSettingsKeys.Mqtt.Restrictions.MAXIMUM_PACKET_SIZE,
                    mqttRestrictionsMaximumPacketSize,
                )
                put(
                    UserSettingsKeys.Mqtt.Restrictions.SEND_MAXIMUM_PACKET_SIZE,
                    mqttRestrictionsSendMaximumPacketSize,
                )
                put(
                    UserSettingsKeys.Mqtt.Restrictions.TOPIC_ALIAS_MAXIMUM,
                    mqttRestrictionsTopicAliasMaximum,
                )
                put(
                    UserSettingsKeys.Mqtt.Restrictions.SEND_TOPIC_ALIAS_MAXIMUM,
                    mqttRestrictionsSendTopicAliasMaximum,
                )
                put(
                    UserSettingsKeys.Mqtt.Restrictions.REQUEST_PROBLEM_INFORMATION,
                    mqttRestrictionsRequestProblemInformation,
                )
                put(
                    UserSettingsKeys.Mqtt.Restrictions.REQUEST_RESPONSE_INFORMATION,
                    mqttRestrictionsRequestResponseInformation,
                )

                put(UserSettingsKeys.UnifiedPush.ENABLED, unifiedPushEnabled)
                put(UserSettingsKeys.UnifiedPush.DISTRIBUTOR, unifiedPushDistributor)
                put(UserSettingsKeys.UnifiedPush.INSTANCE, unifiedPushInstance)
                put(
                    UserSettingsKeys.UnifiedPush.MESSAGE_FOR_DISTRIBUTOR,
                    unifiedPushMessageForDistributor,
                )
                put(
                    UserSettingsKeys.UnifiedPush.VAPID_PUBLIC_KEY,
                    unifiedPushVapidPublicKey,
                )
                put(
                    UserSettingsKeys.UnifiedPush.PROCESS_UNENCRYPTED_MESSAGES,
                    unifiedPushProcessUnencryptedMessages,
                )
                put(
                    UserSettingsKeys.UnifiedPush.STORE_ENDPOINT_CREDENTIALS,
                    unifiedPushStoreEndpointCredentials,
                )
            }
        return json
    }

    /**
     * A credential change must not bypass the fresh verification required to disable
     * Settings auth.
     */
    fun requiresReauthenticationToChangeCustomAuthPassword(
        nextPassword: String,
    ): Boolean {
        if (
            settingsAuthRequirement != SettingsAuthRequirementOption.REQUIRE ||
                isRestricted(UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD) ||
                customAuthPassword == nextPassword
        ) {
            return false
        }

        // When no credential exists, creating the first custom password is an
        // improvement and must remain possible without an impossible challenge.
        if (customAuthPassword.isNotEmpty()) {
            return true
        }
        // Unknown device-lock state must not bypass verification.
        val keyguard =
            context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            keyguard.isDeviceSecure
        } else {
            @Suppress("DEPRECATION") keyguard.isKeyguardSecure
        }
    }

    /** Used by the manual import dialog before applying a settings file. */
    fun manualImportNeedsSettingsReauthentication(
        text: String,
        isBase64: Boolean = false,
    ): Boolean {
        return settingsAuthRequirement == SettingsAuthRequirementOption.REQUIRE &&
            try {
                val json =
                    JSONObject(
                        if (isBase64) {
                            String(
                                Base64.decode(text, Base64.NO_WRAP),
                                Charsets.UTF_8,
                            )
                        } else {
                            text
                        },
                    )
                (!isRestricted(UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT) &&
                    settingsAuthRequirement.requiresReauthenticationToChangeTo(
                        SettingsAuthRequirementOption.fromString(
                            json.optString(
                                UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT,
                                settingsAuthRequirement.name,
                            ),
                        ),
                    )) ||
                    (json.has(UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD) &&
                        requiresReauthenticationToChangeCustomAuthPassword(
                            json.optString(
                                UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD,
                                customAuthPassword,
                            ),
                        ))
            } catch (_: Exception) {
                // Invalid input cannot change credentials because import fails.
                false
            }
    }

    suspend fun importJson(
        jsonStr: String,
        approved: (() -> Boolean)? = null,
    ): Boolean {
        var changedRules: String? = null
        val saved =
            try {
                val json = JSONObject(jsonStr)
                val key = stringPreferencesKey(UserSettingsKeys.WebEngine.MUTUAL_TLS)
                val applySettings: (MutablePreferences) -> Unit = { values ->
                    val previous = values.valueOrNull(key)
                    applyImport(json, values)
                    changedRules = values.valueOrNull(key)?.takeIf { it != previous }
                }
                if (approved == null) {
                    store.commit(update = applySettings)
                } else {
                    restrictions.withPolicyApproval(approved) { allowed ->
                        store.commit(allowed, update = applySettings)
                    } == true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                Log.e(javaClass.simpleName, "Failed to import JSON", e)
                return false
            }
        if (saved && changedRules != null && mutualTls == changedRules) {
            refreshMutualTlsState()
        }
        return saved
    }

    // Parse into a single draft. Observers never see a partially imported
    // configuration and templates remain unexpanded during the round trip.
    private fun applyImport(json: JSONObject, values: MutablePreferences) {
        with(
            UserSettings(
                context,
                resolveVariables = false,
                store = store,
                draft = ImportDraft(json, values),
            ),
        ) {
            homeUrl = json.optString(UserSettingsKeys.WebContent.HOME_URL, homeUrl)
            websiteBlacklist =
                json.optString(
                    UserSettingsKeys.WebContent.WEBSITE_BLACKLIST,
                    websiteBlacklist,
                )
            websiteWhitelist =
                json.optString(
                    UserSettingsKeys.WebContent.WEBSITE_WHITELIST,
                    websiteWhitelist,
                )
            websiteBookmarks =
                json.optString(
                    UserSettingsKeys.WebContent.WEBSITE_BOOKMARKS,
                    websiteBookmarks,
                )
            supportPdfRendering =
                json.optBoolean(
                    UserSettingsKeys.WebContent.SUPPORT_PDF_RENDERING,
                    supportPdfRendering,
                )
            allowLocalFiles =
                json.optBoolean(
                    UserSettingsKeys.WebContent.ALLOW_LOCAL_FILES,
                    allowLocalFiles,
                )
            enableContentBlocking =
                json.optBoolean(
                    UserSettingsKeys.WebContent.ENABLE_CONTENT_BLOCKING,
                    enableContentBlocking,
                )

            allowRefresh =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_REFRESH,
                    allowRefresh,
                )
            allowPullToRefresh =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_PULL_TO_REFRESH,
                    allowPullToRefresh,
                )
            allowBackwardsNavigation =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_BACKWARDS_NAVIGATION,
                    allowBackwardsNavigation,
                )
            allowGoHome =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_GO_HOME,
                    allowGoHome,
                )
            clearHistoryOnHome =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.CLEAR_HISTORY_ON_HOME,
                    clearHistoryOnHome,
                )
            replaceHistoryUrlOnRedirect =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.REPLACE_HISTORY_URL_ON_REDIRECT,
                    replaceHistoryUrlOnRedirect,
                )
            allowHistoryAccess =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_HISTORY_ACCESS,
                    allowHistoryAccess,
                )
            allowBookmarkAccess =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_BOOKMARK_ACCESS,
                    allowBookmarkAccess,
                )
            allowOtherUrlSchemes =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_OTHER_URL_SCHEMES,
                    allowOtherUrlSchemes,
                )
            allowDefaultLongPress =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_DEFAULT_LONG_PRESS,
                    allowDefaultLongPress,
                )
            allowLinkLongPressContextMenu =
                json.optBoolean(
                    UserSettingsKeys.WebBrowsing.ALLOW_LINK_LONG_PRESS_CONTEXT_MENU,
                    allowLinkLongPressContextMenu,
                )
            overrideUrlLoadingBlockAction =
                OverrideUrlLoadingBlockActionOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebBrowsing
                            .OVERRIDE_URL_LOADING_BLOCK_ACTION,
                        overrideUrlLoadingBlockAction.name,
                    ),
                )
            json
                .optJSONArray(UserSettingsKeys.WebBrowsing.ADDRESS_BAR_ACTIONS)
                ?.let { arr ->
                    addressBarActions =
                        WebviewControlActionOption.parseFromJsonArray(arr)
                }
            kioskControlPanelRegion =
                KioskControlPanelRegionOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_REGION,
                        kioskControlPanelRegion.name,
                    ),
                )
            val panelTapCount =
                (json.opt(UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_TAPS)
                        as? Number)
                    ?.toDouble()
            if (panelTapCount != null && panelTapCount % 1.0 == 0.0) {
                kioskControlPanelRequiredTaps = panelTapCount.toInt()
            }
            json
                .optJSONArray(
                    UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_ACTIONS,
                )
                ?.let { arr ->
                    kioskControlPanelActions =
                        WebviewControlActionOption.parseFromJsonArray(arr)
                }
            searchProviderUrl =
                json.optString(
                    UserSettingsKeys.WebBrowsing.SEARCH_PROVIDER_URL,
                    searchProviderUrl,
                )
            searchSuggestionEngine =
                SearchSuggestionEngineOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebBrowsing.SEARCH_SUGGESTION_ENGINE,
                        searchSuggestionEngine.name,
                    ),
                )

            enableJavaScript =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.ENABLE_JAVASCRIPT,
                    enableJavaScript,
                )
            enableDomStorage =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.ENABLE_DOM_STORAGE,
                    enableDomStorage,
                )
            acceptCookies =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.ACCEPT_COOKIES,
                    acceptCookies,
                )
            acceptThirdPartyCookies =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.ACCEPT_THIRD_PARTY_COOKIES,
                    acceptThirdPartyCookies,
                )
            cacheMode =
                CacheModeOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebEngine.CACHE_MODE,
                        cacheMode.name,
                    ),
                )
            layoutAlgorithm =
                LayoutAlgorithmOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebEngine.LAYOUT_ALGORITHM,
                        layoutAlgorithm.algorithm.name,
                    ),
                )
            userAgent =
                json.optString(UserSettingsKeys.WebEngine.USER_AGENT, userAgent)
            useWideViewport =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.USE_WIDE_VIEWPORT,
                    useWideViewport,
                )
            loadWithOverviewMode =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.LOAD_WITH_OVERVIEW_MODE,
                    loadWithOverviewMode,
                )
            supportZoom =
                json.optBoolean(UserSettingsKeys.WebEngine.SUPPORT_ZOOM, supportZoom)
            builtInZoomControls =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.BUILT_IN_ZOOM_CONTROLS,
                    builtInZoomControls,
                )
            displayZoomControls =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.DISPLAY_ZOOM_CONTROLS,
                    displayZoomControls,
                )
            initialScale =
                json.optInt(UserSettingsKeys.WebEngine.INITIAL_SCALE, initialScale)
            allowFileAccessFromFileURLs =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.ALLOW_FILE_ACCESS_FROM_FILE_URLS,
                    allowFileAccessFromFileURLs,
                )
            allowUniversalAccessFromFileURLs =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.ALLOW_UNIVERSAL_ACCESS_FROM_FILE_URLS,
                    allowUniversalAccessFromFileURLs,
                )
            allowFilePicker =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.ALLOW_FILE_PICKER,
                    allowFilePicker,
                )
            allowFileDownload =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.ALLOW_FILE_DOWNLOAD,
                    allowFileDownload,
                )
            mediaPlaybackRequiresUserGesture =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.MEDIA_PLAYBACK_REQUIRES_USER_GESTURE,
                    mediaPlaybackRequiresUserGesture,
                )
            backgroundMediaPlayback =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.BACKGROUND_MEDIA_PLAYBACK,
                    backgroundMediaPlayback,
                )
            mutualTlsPref =
                json.optString(UserSettingsKeys.WebEngine.MUTUAL_TLS, mutualTls)
            sslErrorMode =
                SslErrorModeOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebEngine.SSL_ERROR_MODE,
                        sslErrorMode.name,
                    ),
                )
            mixedContentMode =
                MixedContentModeOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebEngine.MIXED_CONTENT_MODE,
                        mixedContentMode.name,
                    ),
                )
            overScrollMode =
                OverScrollModeOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebEngine.OVER_SCROLL_MODE,
                        overScrollMode.name,
                    ),
                )
            requestFocusOnPageStart =
                json.optBoolean(
                    UserSettingsKeys.WebEngine.REQUEST_FOCUS_ON_PAGE_START,
                    requestFocusOnPageStart,
                )

            lockOnLaunch =
                json.optBoolean(
                    UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH,
                    lockOnLaunch,
                )
            resetOnLaunch =
                json.optBoolean(
                    UserSettingsKeys.WebLifecycle.RESET_ON_LAUNCH,
                    resetOnLaunch,
                )
            resetOnInactivitySeconds =
                json.optInt(
                    UserSettingsKeys.WebLifecycle.RESET_ON_INACTIVITY_SECONDS,
                    resetOnInactivitySeconds,
                )
            json.optJSONArray(UserSettingsKeys.WebLifecycle.RESET_ACTIONS)?.let {
                actions ->
                resetActions =
                    (0 until actions.length())
                        .mapNotNull {
                            ResetActionOption.fromString(actions.optString(it))
                        }
                        .distinct()
            }
            dimScreenOnInactivitySeconds =
                json.optInt(
                    UserSettingsKeys.WebLifecycle.DIM_SCREEN_ON_INACTIVITY_SECONDS,
                    dimScreenOnInactivitySeconds,
                )
            refreshOnNetworkAvailable =
                RefreshOnNetworkAvailableOption.fromString(
                    json.optString(
                        UserSettingsKeys.WebLifecycle.REFRESH_ON_NETWORK_AVAILABLE,
                        refreshOnNetworkAvailable.name,
                    ),
                )
            refreshOnLoadingErrorIntervalSeconds =
                json.optInt(
                    UserSettingsKeys.WebLifecycle
                        .REFRESH_ON_LOADING_ERROR_INTERVAL_SECONDS,
                    refreshOnLoadingErrorIntervalSeconds,
                )

            refreshOnScreenWake =
                json.optBoolean(
                    UserSettingsKeys.WebLifecycle.REFRESH_ON_SCREEN_WAKE,
                    refreshOnScreenWake,
                )

            theme =
                ThemeOption.fromString(
                    json.optString(UserSettingsKeys.Appearance.THEME, theme.name),
                )
            floatingToolbarMode =
                FloatingToolbarModeOption.fromString(
                    json.optString(
                        UserSettingsKeys.Appearance.FLOATING_TOOLBAR_MODE,
                        floatingToolbarMode.name,
                    ),
                )
            webViewInset =
                WebViewInsetOption.fromString(
                    json.optString(
                        UserSettingsKeys.Appearance.WEBVIEW_INSET,
                        webViewInset.name,
                    ),
                )
            immersiveMode =
                ImmersiveModeOption.fromString(
                    json.optString(
                        UserSettingsKeys.Appearance.IMMERSIVE_MODE,
                        immersiveMode.name,
                    ),
                )
            blockedMessage =
                json.optString(
                    UserSettingsKeys.Appearance.BLOCKED_MESSAGE,
                    blockedMessage,
                )
            customBlockPageHtml =
                json.optString(
                    UserSettingsKeys.Appearance.CUSTOM_BLOCK_PAGE_HTML,
                    customBlockPageHtml,
                )
            addressBarMode =
                AddressBarModeOption.fromString(
                    json.optString(
                        UserSettingsKeys.Appearance.ADDRESS_BAR_MODE,
                        addressBarMode.name,
                    ),
                )
            addressBarSize =
                AddressBarSizeOption.fromString(
                    json.optString(
                        UserSettingsKeys.Appearance.ADDRESS_BAR_SIZE,
                        addressBarSize.name,
                    ),
                )
            addressBarPosition =
                AddressBarPositionOption.fromString(
                    json.optString(
                        UserSettingsKeys.Appearance.ADDRESS_BAR_POSITION,
                        addressBarPosition.name,
                    ),
                )
            showLoadingProgressBar =
                json.optBoolean(
                    UserSettingsKeys.Appearance.SHOW_LOADING_PROGRESS_BAR,
                    showLoadingProgressBar,
                )

            keepScreenOn =
                json.optBoolean(UserSettingsKeys.Device.KEEP_SCREEN_ON, keepScreenOn)
            rotation =
                DeviceRotationOption.fromString(
                    json.optString(
                        UserSettingsKeys.Device.DEVICE_ROTATION,
                        rotation.name,
                    ),
                )
            brightness = json.optInt(UserSettingsKeys.Device.BRIGHTNESS, brightness)
            allowCamera =
                json.optBoolean(UserSettingsKeys.Device.ALLOW_CAMERA, allowCamera)
            allowMicrophone =
                json.optBoolean(
                    UserSettingsKeys.Device.ALLOW_MICROPHONE,
                    allowMicrophone,
                )
            allowLocation =
                json.optBoolean(
                    UserSettingsKeys.Device.ALLOW_LOCATION,
                    allowLocation,
                )
            useDirectGps =
                json.optBoolean(
                    UserSettingsKeys.Device.USE_DIRECT_GPS,
                    useDirectGps,
                )
            allowNfc = json.optBoolean(UserSettingsKeys.Device.ALLOW_NFC, allowNfc)
            allowNotifications =
                json.optBoolean(
                    UserSettingsKeys.Device.ALLOW_NOTIFICATIONS,
                    allowNotifications,
                )
            backButtonHoldAction =
                BackButtonHoldActionOption.fromString(
                    json.optString(
                        UserSettingsKeys.Device.BACK_BUTTON_HOLD_ACTION,
                        backButtonHoldAction.name,
                    ),
                )
            customUnlockShortcut =
                json.optString(
                    UserSettingsKeys.Device.CUSTOM_UNLOCK_SHORTCUT,
                    customUnlockShortcut,
                )
            customAuthPassword =
                json.optString(
                    UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD,
                    customAuthPassword,
                )
            settingsAuthRequirement =
                SettingsAuthRequirementOption.fromString(
                    json.optString(
                        UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT,
                        settingsAuthRequirement.name,
                    ),
                )
            unlockAuthRequirement =
                UnlockAuthRequirementOption.fromString(
                    json.optString(
                        UserSettingsKeys.Device.UNLOCK_AUTH_REQUIREMENT,
                        unlockAuthRequirement.name,
                    ),
                )
            blockScreenCapture =
                json.optBoolean(
                    UserSettingsKeys.Device.BLOCK_SCREEN_CAPTURE,
                    blockScreenCapture,
                )
            blockVolumeKeys =
                json.optBoolean(
                    UserSettingsKeys.Device.BLOCK_VOLUME_KEYS,
                    blockVolumeKeys,
                )

            lockTaskFeatureHome =
                json.optBoolean(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.HOME,
                    lockTaskFeatureHome,
                )
            lockTaskFeatureOverview =
                json.optBoolean(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.OVERVIEW,
                    lockTaskFeatureOverview,
                )
            lockTaskFeatureGlobalActions =
                json.optBoolean(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.GLOBAL_ACTIONS,
                    lockTaskFeatureGlobalActions,
                )
            lockTaskFeatureNotifications =
                json.optBoolean(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.NOTIFICATIONS,
                    lockTaskFeatureNotifications,
                )
            lockTaskFeatureSystemInfo =
                json.optBoolean(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.SYSTEM_INFO,
                    lockTaskFeatureSystemInfo,
                )
            lockTaskFeatureKeyguard =
                json.optBoolean(
                    UserSettingsKeys.Device.Owner.LockTaskFeature.KEYGUARD,
                    lockTaskFeatureKeyguard,
                )
            lockTaskFeatureBlockActivityStartInTask =
                json.optBoolean(
                    UserSettingsKeys.Device.Owner.LockTaskFeature
                        .BLOCK_ACTIVITY_START_IN_TASK,
                    lockTaskFeatureBlockActivityStartInTask,
                )
            dhizukuRequestPermissionOnLaunch =
                json.optBoolean(
                    UserSettingsKeys.Device.Owner.Dhizuku
                        .REQUEST_PERMISSION_ON_LAUNCH,
                    dhizukuRequestPermissionOnLaunch,
                )

            applyAppTheme =
                json.optBoolean(
                    UserSettingsKeys.JsScripts.APPLY_APP_THEME,
                    applyAppTheme,
                )
            applyDesktopViewportWidth =
                json.optInt(
                    UserSettingsKeys.JsScripts.APPLY_DESKTOP_VIEWPORT_WIDTH,
                    applyDesktopViewportWidth,
                )
            enableBatteryApi =
                json.optBoolean(
                    UserSettingsKeys.JsScripts.ENABLE_BATTERY_API,
                    enableBatteryApi,
                )
            enableBrightnessApi =
                json.optBoolean(
                    UserSettingsKeys.JsScripts.ENABLE_BRIGHTNESS_API,
                    enableBrightnessApi,
                )
            enableVibrationApi =
                json.optBoolean(
                    UserSettingsKeys.JsScripts.ENABLE_VIBRATION_API,
                    enableVibrationApi,
                )
            enableDarkReader =
                json.optBoolean(
                    UserSettingsKeys.JsScripts.ENABLE_DARK_READER,
                    enableDarkReader,
                )
            enableErudaConsole =
                json.optBoolean(
                    UserSettingsKeys.JsScripts.ENABLE_ERUDA_CONSOLE,
                    enableErudaConsole,
                )
            customScriptOnPageStart =
                json.optString(
                    UserSettingsKeys.JsScripts.CUSTOM_SCRIPT_ON_PAGE_START,
                    customScriptOnPageStart,
                )
            customScriptOnPageFinish =
                json.optString(
                    UserSettingsKeys.JsScripts.CUSTOM_SCRIPT_ON_PAGE_FINISH,
                    customScriptOnPageFinish,
                )

            mqttEnabled = json.optBoolean(UserSettingsKeys.Mqtt.ENABLED, mqttEnabled)
            mqttHomeAssistantStatusTopic =
                json.optString(
                    UserSettingsKeys.Mqtt.HomeAssistant.STATUS_TOPIC,
                    mqttHomeAssistantStatusTopic,
                )
            mqttHomeAssistantEnabled =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.HomeAssistant.ENABLED,
                    mqttHomeAssistantEnabled,
                )
            mqttHomeAssistantDiscoveryPrefix =
                json.optString(
                    UserSettingsKeys.Mqtt.HomeAssistant.DISCOVERY_PREFIX,
                    mqttHomeAssistantDiscoveryPrefix,
                )
            mqttHomeAssistantDeviceName =
                json.optString(
                    UserSettingsKeys.Mqtt.HomeAssistant.DEVICE_NAME,
                    mqttHomeAssistantDeviceName,
                )
            mqttUseForegroundService =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.USE_FOREGROUND_SERVICE,
                    mqttUseForegroundService,
                )
            mqttServerHost =
                json.optString(
                    UserSettingsKeys.Mqtt.Connection.SERVER_HOST,
                    mqttServerHost,
                )
            mqttServerPort =
                json.optInt(
                    UserSettingsKeys.Mqtt.Connection.SERVER_PORT,
                    mqttServerPort,
                )
            mqttClientId =
                json.optString(
                    UserSettingsKeys.Mqtt.Connection.CLIENT_ID,
                    mqttClientId,
                )
            mqttUseTls =
                json.optBoolean(UserSettingsKeys.Mqtt.Connection.USE_TLS, mqttUseTls)
            mqttUsername =
                json.optString(
                    UserSettingsKeys.Mqtt.Connection.USERNAME,
                    mqttUsername,
                )
            mqttPassword =
                json.optString(
                    UserSettingsKeys.Mqtt.Connection.PASSWORD,
                    mqttPassword,
                )
            mqttCleanStart =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Connection.CLEAN_START,
                    mqttCleanStart,
                )
            mqttKeepAlive =
                json.optInt(
                    UserSettingsKeys.Mqtt.Connection.KEEP_ALIVE,
                    mqttKeepAlive,
                )
            mqttConnectTimeout =
                json.optInt(
                    UserSettingsKeys.Mqtt.Connection.CONNECT_TIMEOUT,
                    mqttConnectTimeout,
                )
            mqttSocketConnectTimeout =
                json.optInt(
                    UserSettingsKeys.Mqtt.Connection.SOCKET_CONNECT_TIMEOUT,
                    mqttSocketConnectTimeout,
                )
            mqttAutomaticReconnect =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Connection.AUTOMATIC_RECONNECT,
                    mqttAutomaticReconnect,
                )
            mqttSessionExpiryInterval =
                json.optInt(
                    UserSettingsKeys.Mqtt.Connection.SESSION_EXPIRY_INTERVAL,
                    mqttSessionExpiryInterval,
                )
            mqttUseWebSocket =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Connection.USE_WEBSOCKET,
                    mqttUseWebSocket,
                )
            mqttWebSocketServerPath =
                json.optString(
                    UserSettingsKeys.Mqtt.Connection.WEBSOCKET_SERVER_PATH,
                    mqttWebSocketServerPath,
                )

            mqttPublishEventTopic =
                json.optString(
                    UserSettingsKeys.Mqtt.Topics.Publish.Event.TOPIC,
                    mqttPublishEventTopic,
                )
            mqttPublishEventQos =
                MqttQosOption.fromString(
                    json.optString(
                        UserSettingsKeys.Mqtt.Topics.Publish.Event.QOS,
                        mqttPublishEventQos.name,
                    ),
                )
            mqttPublishEventRetain =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Topics.Publish.Event.RETAIN,
                    mqttPublishEventRetain,
                )
            mqttPublishResponseTopic =
                json.optString(
                    UserSettingsKeys.Mqtt.Topics.Publish.Response.TOPIC,
                    mqttPublishResponseTopic,
                )
            mqttPublishResponseQos =
                MqttQosOption.fromString(
                    json.optString(
                        UserSettingsKeys.Mqtt.Topics.Publish.Response.QOS,
                        mqttPublishResponseQos.name,
                    ),
                )
            mqttPublishResponseRetain =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Topics.Publish.Response.RETAIN,
                    mqttPublishResponseRetain,
                )
            mqttSubscribeCommandTopic =
                json.optString(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Command.TOPIC,
                    mqttSubscribeCommandTopic,
                )
            mqttSubscribeCommandQos =
                MqttQosOption.fromString(
                    json.optString(
                        UserSettingsKeys.Mqtt.Topics.Subscribe.Command.QOS,
                        mqttSubscribeCommandQos.name,
                    ),
                )
            mqttSubscribeCommandRetainHandling =
                MqttRetainHandlingOption.fromString(
                    json.optString(
                        UserSettingsKeys.Mqtt.Topics.Subscribe.Command
                            .RETAIN_HANDLING,
                        mqttSubscribeCommandRetainHandling.name,
                    ),
                )
            mqttSubscribeCommandRetainAsPublished =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Command
                        .RETAIN_AS_PUBLISHED,
                    mqttSubscribeCommandRetainAsPublished,
                )
            mqttSubscribeSettingsTopic =
                json.optString(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.TOPIC,
                    mqttSubscribeSettingsTopic,
                )
            mqttSubscribeSettingsQos =
                MqttQosOption.fromString(
                    json.optString(
                        UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.QOS,
                        mqttSubscribeSettingsQos.name,
                    ),
                )
            mqttSubscribeSettingsRetainHandling =
                MqttRetainHandlingOption.fromString(
                    json.optString(
                        UserSettingsKeys.Mqtt.Topics.Subscribe.Settings
                            .RETAIN_HANDLING,
                        mqttSubscribeSettingsRetainHandling.name,
                    ),
                )
            mqttSubscribeSettingsRetainAsPublished =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Settings
                        .RETAIN_AS_PUBLISHED,
                    mqttSubscribeSettingsRetainAsPublished,
                )
            mqttSubscribeRequestTopic =
                json.optString(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Request.TOPIC,
                    mqttSubscribeRequestTopic,
                )
            mqttSubscribeRequestQos =
                MqttQosOption.fromString(
                    json.optString(
                        UserSettingsKeys.Mqtt.Topics.Subscribe.Request.QOS,
                        mqttSubscribeRequestQos.name,
                    ),
                )
            mqttSubscribeRequestRetainHandling =
                MqttRetainHandlingOption.fromString(
                    json.optString(
                        UserSettingsKeys.Mqtt.Topics.Subscribe.Request
                            .RETAIN_HANDLING,
                        mqttSubscribeRequestRetainHandling.name,
                    ),
                )
            mqttSubscribeRequestRetainAsPublished =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Topics.Subscribe.Request
                        .RETAIN_AS_PUBLISHED,
                    mqttSubscribeRequestRetainAsPublished,
                )
            mqttWillTopic =
                json.optString(UserSettingsKeys.Mqtt.Will.TOPIC, mqttWillTopic)
            mqttWillQos =
                MqttQosOption.fromString(
                    json.optString(UserSettingsKeys.Mqtt.Will.QOS, mqttWillQos.name),
                )
            mqttWillPayload =
                json.optString(UserSettingsKeys.Mqtt.Will.PAYLOAD, mqttWillPayload)
            mqttWillRetain =
                json.optBoolean(UserSettingsKeys.Mqtt.Will.RETAIN, mqttWillRetain)
            mqttWillMessageExpiryInterval =
                json.optInt(
                    UserSettingsKeys.Mqtt.Will.MESSAGE_EXPIRY_INTERVAL,
                    mqttWillMessageExpiryInterval,
                )
            mqttWillDelayInterval =
                json.optInt(
                    UserSettingsKeys.Mqtt.Will.DELAY_INTERVAL,
                    mqttWillDelayInterval,
                )
            mqttRestrictionsReceiveMaximum =
                json.optInt(
                    UserSettingsKeys.Mqtt.Restrictions.RECEIVE_MAXIMUM,
                    mqttRestrictionsReceiveMaximum,
                )
            mqttRestrictionsSendMaximum =
                json.optInt(
                    UserSettingsKeys.Mqtt.Restrictions.SEND_MAXIMUM,
                    mqttRestrictionsSendMaximum,
                )
            mqttRestrictionsMaximumPacketSize =
                json.optInt(
                    UserSettingsKeys.Mqtt.Restrictions.MAXIMUM_PACKET_SIZE,
                    mqttRestrictionsMaximumPacketSize,
                )
            mqttRestrictionsSendMaximumPacketSize =
                json.optInt(
                    UserSettingsKeys.Mqtt.Restrictions.SEND_MAXIMUM_PACKET_SIZE,
                    mqttRestrictionsSendMaximumPacketSize,
                )
            mqttRestrictionsTopicAliasMaximum =
                json.optInt(
                    UserSettingsKeys.Mqtt.Restrictions.TOPIC_ALIAS_MAXIMUM,
                    mqttRestrictionsTopicAliasMaximum,
                )
            mqttRestrictionsSendTopicAliasMaximum =
                json.optInt(
                    UserSettingsKeys.Mqtt.Restrictions.SEND_TOPIC_ALIAS_MAXIMUM,
                    mqttRestrictionsSendTopicAliasMaximum,
                )
            mqttRestrictionsRequestProblemInformation =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Restrictions.REQUEST_PROBLEM_INFORMATION,
                    mqttRestrictionsRequestProblemInformation,
                )
            mqttRestrictionsRequestResponseInformation =
                json.optBoolean(
                    UserSettingsKeys.Mqtt.Restrictions.REQUEST_RESPONSE_INFORMATION,
                    mqttRestrictionsRequestResponseInformation,
                )

            unifiedPushEnabled =
                json.optBoolean(
                    UserSettingsKeys.UnifiedPush.ENABLED,
                    unifiedPushEnabled,
                )
            unifiedPushDistributor =
                json.optString(
                    UserSettingsKeys.UnifiedPush.DISTRIBUTOR,
                    unifiedPushDistributor,
                )
            unifiedPushInstance =
                json.optString(
                    UserSettingsKeys.UnifiedPush.INSTANCE,
                    unifiedPushInstance,
                )
            unifiedPushMessageForDistributor =
                json.optString(
                    UserSettingsKeys.UnifiedPush.MESSAGE_FOR_DISTRIBUTOR,
                    unifiedPushMessageForDistributor,
                )
            unifiedPushVapidPublicKey =
                json.optString(
                    UserSettingsKeys.UnifiedPush.VAPID_PUBLIC_KEY,
                    unifiedPushVapidPublicKey,
                )
            unifiedPushProcessUnencryptedMessages =
                json.optBoolean(
                    UserSettingsKeys.UnifiedPush.PROCESS_UNENCRYPTED_MESSAGES,
                    unifiedPushProcessUnencryptedMessages,
                )
            unifiedPushStoreEndpointCredentials =
                json.optBoolean(
                    UserSettingsKeys.UnifiedPush.STORE_ENDPOINT_CREDENTIALS,
                    unifiedPushStoreEndpointCredentials,
                )
        }
    }

    fun exportBase64(): String {
        return Base64.encodeToString(
            exportJson().toString().toByteArray(),
            Base64.NO_WRAP,
        )
    }

    suspend fun importBase64(
        base64: String,
        approved: (() -> Boolean)? = null,
    ): Boolean {
        val decoded =
            try {
                String(Base64.decode(base64, Base64.NO_WRAP), Charsets.UTF_8)
            } catch (e: IllegalArgumentException) {
                Log.e(javaClass.simpleName, "Failed to import base64", e)
                return false
            }
        return importJson(decoded, approved)
    }
}
