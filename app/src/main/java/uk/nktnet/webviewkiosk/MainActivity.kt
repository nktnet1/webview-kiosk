package uk.nktnet.webviewkiosk

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.os.BundleCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.blocking.ContentBlockingService
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.Screen
import uk.nktnet.webviewkiosk.config.SettingsStores
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.data.DeviceOwnerMode
import uk.nktnet.webviewkiosk.config.option.ThemeOption
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundDisconnectingEvent
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.BackButtonManager
import uk.nktnet.webviewkiosk.managers.CustomNotificationManager
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.services.MqttForegroundService
import uk.nktnet.webviewkiosk.states.LockStateSingleton
import uk.nktnet.webviewkiosk.states.ThemeStateSingleton
import uk.nktnet.webviewkiosk.states.UserInteractionStateSingleton
import uk.nktnet.webviewkiosk.states.WaitingForUnlockStateSingleton
import uk.nktnet.webviewkiosk.ui.components.auth.CustomAuthPasswordDialog
import uk.nktnet.webviewkiosk.ui.components.setting.fielditems.webengine.ClientCertificateInstaller
import uk.nktnet.webviewkiosk.ui.components.webview.KeepScreenOnOption
import uk.nktnet.webviewkiosk.ui.placeholders.UploadFileProgress
import uk.nktnet.webviewkiosk.ui.resources.displayLabelRes
import uk.nktnet.webviewkiosk.ui.screens.SetupNavHost
import uk.nktnet.webviewkiosk.ui.theme.WebviewKioskTheme
import uk.nktnet.webviewkiosk.utils.ImmersiveModeRecovery
import uk.nktnet.webviewkiosk.utils.IntentResult
import uk.nktnet.webviewkiosk.utils.enterImmersiveMode
import uk.nktnet.webviewkiosk.utils.getBooleanExtraSafely
import uk.nktnet.webviewkiosk.utils.getLocalFileLink
import uk.nktnet.webviewkiosk.utils.getParcelableExtraSafely
import uk.nktnet.webviewkiosk.utils.handleKeyEvent
import uk.nktnet.webviewkiosk.utils.handleMainIntent
import uk.nktnet.webviewkiosk.utils.launchAndroid6KioskTask
import uk.nktnet.webviewkiosk.utils.navigateToAdminRestrictionsChangedIfReady
import uk.nktnet.webviewkiosk.utils.navigateToWebViewScreen
import uk.nktnet.webviewkiosk.utils.setAssistSafeContent
import uk.nktnet.webviewkiosk.utils.setupLockTaskPackage
import uk.nktnet.webviewkiosk.utils.shouldBeImmersed
import uk.nktnet.webviewkiosk.utils.tryLockTask
import uk.nktnet.webviewkiosk.utils.tryUnlockTask
import uk.nktnet.webviewkiosk.utils.updateDeviceSettings
import uk.nktnet.webviewkiosk.utils.updateLocalDeviceSettings
import uk.nktnet.webviewkiosk.utils.webview.NfcBridgeManager
import uk.nktnet.webviewkiosk.utils.webview.NfcForegroundDispatch
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup

open class MainActivity : AppCompatActivity() {
    internal enum class OwnerPreparationIssue {
        DELAYED,
        FAILED,
    }

    internal var ownerPreparationIssue by
        mutableStateOf<OwnerPreparationIssue?>(null)
        private set

    private lateinit var navController: NavHostController
    private var uploadingFileUri by mutableStateOf<Uri?>(null)
    private var pendingAdminRestrictionsNavigation by mutableStateOf(false)
    private lateinit var userSettings: UserSettings
    private lateinit var systemSettings: SystemSettings
    private lateinit var backButtonService: BackButtonManager
    private lateinit var clientCertificateInstaller: ClientCertificateInstaller
    private var pendingWebViewLaunch = false
    private var pendingHomeNavigation = false
    private var deferredHomeNavigation by mutableStateOf(false)
    private var homeNavigationJob: Job? = null
    // The browser and HOME tasks can both be waiting for a WebView. A link
    // belongs to the activity that received it, just like an attachment.
    private var pendingUrl: String? = null
    private var pendingAndroid6HomeRedirect by mutableStateOf(false)
    private var android6KioskStarting by mutableStateOf(false)
    private var pendingAndroid6LockRequest by mutableStateOf(false)
    // Keep the WebView gated until the first resumed host has a current policy.
    // Once cleared, a refresh or focus change must not replay the launch request.
    private var pendingLockOnLaunch by mutableStateOf(true)
    private var launchSettingsJob: Job? = null
    private var launchSettingsDelayed by mutableStateOf(false)
    @Volatile private var resumedSession: Any? = null
    private val resumedForLockTask: Boolean
        get() = resumedSession != null

    private var hasFocusedWindow = false
    private var activityCreatedAtMillis = 0L
    private var pendingDhizukuPermissionRequest = false
    private var deviceOwnerInitJob: Job? = null
    private var launchLockJob: Job? = null
    private var launchLockRequest = DeviceOwnerManager.LockTaskRequest()
    private var ownerReadyForLock = false
    private var restrictionBinding: AutoCloseable? = null
    private var unregisterMqttHost: (() -> Unit)? = null
    private val nfcForegroundDispatch by lazy {
        NfcForegroundDispatch(this, isAllowed = { userSettings.allowNfc })
    }

    // HOME and normal LAUNCHER tasks can coexist on any Android version (API 23
    // may also keep the private kiosk task alive). Only one activity should own
    // process-wide MQTT events, authentication and the active WebView UI.
    companion object {
        private const val LAUNCH_LOCK_ATTEMPTS = 3
        private const val PENDING_WEBVIEW_LAUNCH = "pendingWebViewLaunch"
        private const val PENDING_HOME_NAVIGATION = "pendingHomeNavigation"
        private const val DEFERRED_HOME = "deferredHome"
        private const val DEFERRED_LINK = "deferredLink"
        private const val PENDING_ATTACHMENT = "pendingAttachment"
        private const val PENDING_ANDROID6_HOME = "pendingAndroid6Home"
        private const val PENDING_ANDROID6_LOCK = "pendingAndroid6Lock"
        private val createdHosts = mutableSetOf<MainActivity>()
        // The MQTT worker only needs to know whether any activity is started.
        // Keep task ordering for lifecycle handoffs on main.
        private val startedHosts = CopyOnWriteArraySet<MainActivity>()

        internal fun hasStartedHost(): Boolean = startedHosts.isNotEmpty()

        private var activeEventHost by mutableStateOf<MainActivity?>(null)
        @Volatile private var policyEventHost: MainActivity? = null

        private fun activateEventHost(host: MainActivity?) {
            if (activeEventHost !== host) {
                // A different task may start before the previous one pauses.
                // Retire its pending worker before handing off UI ownership.
                policyEventHost = host
                activeEventHost?.launchLockJob?.cancel()
                activeEventHost = host
            }
        }
    }

    internal fun isApplicationEventHost(): Boolean = activeEventHost === this

    internal val launchLockReady: Boolean
        get() = !pendingLockOnLaunch && !pendingAndroid6LockRequest

    // The policy worker must not depend on a composable snapshot or Android
    // lifecycle inspection to notice that a different host has taken over.
    internal fun isPolicyEventHost(): Boolean = policyEventHost === this

    // A user selection expires on pause, even if this task resumes again
    // before a pending device-owner query returns.
    internal fun captureResumedSessionApproval(): () -> Boolean {
        val session = resumedSession
        return {
            session != null && resumedSession === session && isPolicyEventHost()
        }
    }

    val broadcastReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!isApplicationEventHost()) {
                    return
                }
                when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> {
                        MqttManager.publishPowerPluggedEvent()
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        MqttManager.publishPowerUnpluggedEvent()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        nfcForegroundDispatch.onScreenOn()
                        if (userSettings.allowNfc) {
                            NfcBridgeManager.rearmActiveReaders()
                        }
                    }
                    NfcAdapter.ACTION_ADAPTER_STATE_CHANGED -> {
                        val state =
                            intent.getIntExtra(NfcAdapter.EXTRA_ADAPTER_STATE, -1)
                        nfcForegroundDispatch.onAdapterStateChanged(state)
                        if (state == NfcAdapter.STATE_ON && userSettings.allowNfc) {
                            NfcBridgeManager.rearmActiveReaders()
                        }
                    }
                    else -> Unit
                }
            }
        }

    private var immersiveModeRecovery: ImmersiveModeRecovery? = null

    private fun canRecoverImmersiveMode(): Boolean =
        this::navController.isInitialized &&
            this::userSettings.isInitialized &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            !isFinishing &&
            !isDestroyed &&
            isApplicationEventHost() &&
            navController.currentDestination?.route == Screen.WebView.route &&
            shouldBeImmersed(this, userSettings)

    override fun onCreate(savedInstanceState: Bundle?) {
        activityCreatedAtMillis = SystemClock.uptimeMillis()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Register both KeyChain-related activity results before STARTED, even when
        // the
        // mutual-TLS settings screen is not composed (e.g. while the picker is
        // visible).
        clientCertificateInstaller =
            ClientCertificateInstaller(
                context = applicationContext,
                lifecycleOwner = this,
                activityResultRegistry = activityResultRegistry,
                activityScope = lifecycleScope,
            )
        // Back belongs to the kiosk even while the first managed settings
        // read is pending. Register before STARTED, without reading policy.
        backButtonService = BackButtonManager(lifecycleScope = lifecycleScope)
        onBackPressedDispatcher.addCallback(
            this,
            backButtonService.onBackPressedCallback,
        )

        createdHosts.add(this)
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.M..Build.VERSION_CODES.Q) {
            // On API 23-29, edge-to-edge uses legacy layout flags. AppCompat may
            // overwrite them during onCreate; restore them before Compose applies
            // system-bar insets, or the bars will be padded twice.
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        pendingWebViewLaunch =
            savedInstanceState?.getBoolean(PENDING_WEBVIEW_LAUNCH) ?: true
        pendingHomeNavigation =
            savedInstanceState?.getBoolean(PENDING_HOME_NAVIGATION) == true

        // A restored task may still carry its original launch intent. Restore
        // only actions that had not finished when the activity was saved.
        if (savedInstanceState == null) {
            intent?.let(::deferLaunch)
        } else {
            deferredHomeNavigation = savedInstanceState.getBoolean(DEFERRED_HOME)
            pendingUrl = savedInstanceState.getString(DEFERRED_LINK)
            uploadingFileUri =
                BundleCompat.getParcelable(
                    savedInstanceState,
                    PENDING_ATTACHMENT,
                    Uri::class.java,
                )
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.M) {
                pendingAndroid6HomeRedirect =
                    savedInstanceState.getBoolean(PENDING_ANDROID6_HOME)
                pendingAndroid6LockRequest =
                    savedInstanceState.getBoolean(PENDING_ANDROID6_LOCK)
            }
        }
        val restrictions = ManagedRestrictions.get(applicationContext)
        val browser = javaClass == MainActivity::class.java
        if (
            restrictions.isReady &&
                (!browser || SystemSettings(applicationContext).intentUrl.isEmpty())
        ) {
            initializeActivity()
        } else {
            // Do not navigate, authenticate, or handle remote commands using
            // unmanaged defaults while the first managed configuration is loading.
            setAssistSafeContent {
                WebviewKioskTheme(darkTheme = isSystemInDarkTheme()) {
                    Box(
                        Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            CircularProgressIndicator()
                            val failure by
                                SettingsStores.get(applicationContext)
                                    .loadFailure
                                    .collectAsState()
                            Text(
                                when (failure) {
                                    SettingsStores.LoadFailure.CORRUPT ->
                                        stringResource(R.string.ui_settings_corrupt)
                                    SettingsStores.LoadFailure.IO ->
                                        stringResource(
                                            R.string.ui_settings_load_failed,
                                        )
                                    null ->
                                        stringResource(
                                            R.string.ui_loading_value,
                                            stringResource(R.string.ui_settings),
                                        )
                                },
                            )
                        }
                    }
                }
            }
            lifecycleScope.launch {
                restrictions.awaitCurrent()
                if (browser && !isFinishing && !isDestroyed) {
                    val settings = SystemSettings(applicationContext)
                    // A browser created in the background may never be shown.
                    // Leave its one-time link on disk until a host can accept it.
                    if (settings.intentUrl.isNotEmpty()) {
                        lifecycle.currentStateFlow.first {
                            it == Lifecycle.State.RESUMED
                        }
                        if (isFinishing || isDestroyed) {
                            return@launch
                        }
                    }
                    try {
                        settings.prepareLegacyBrowserLink()
                    } catch (error: IOException) {
                        // Leave the link unopened for a later launch. A full
                        // disk must not prevent the kiosk from starting.
                        Log.e(
                            Constants.APP_SCHEME,
                            "Could not clear pending browser link",
                            error,
                        )
                        ToastManager.show(
                            applicationContext,
                            getString(R.string.ui_settings_commit_failed),
                        )
                    }
                    // onStart or a policy broadcast can supersede the first read
                    // while the browser waits for the one-time clear.
                    restrictions.awaitCurrent()
                }
                if (isFinishing || isDestroyed) {
                    return@launch
                }
                initializeActivity()
                if (this@MainActivity in startedHosts) {
                    startReadyHost(startedHosts.size == 1)
                }
                if (resumedForLockTask) {
                    resumeReadyHost()
                }
            }
        }
    }

    private fun initializeActivity() {
        WebViewStartup.start(applicationContext)
        CustomNotificationManager.init(applicationContext)
        userSettings = UserSettings(this)
        systemSettings = SystemSettings(this)
        immersiveModeRecovery =
            ImmersiveModeRecovery(
                windowView = window.decorView,
                canRecover = ::canRecoverImmersiveMode,
                recover = { enterImmersiveMode(this) },
            )
        pendingDhizukuPermissionRequest =
            userSettings.dhizukuRequestPermissionOnLaunch
        // https://github.com/nktnet1/webview-kiosk/pull/195
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                getExternalFilesDir(null)
            } catch (e: RuntimeException) {
                Log.w(javaClass.simpleName, "Unable to prepare external storage", e)
            }
        }

        LockStateSingleton.startMonitoring(application)

        registerReceiver(
            broadcastReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED)
            },
        )

        lifecycleScope.launch {
            SettingsStores.get(applicationContext).user.rollbacks.drop(1).collect {
                if (isApplicationEventHost()) {
                    updateDeviceSettings(this@MainActivity)
                }
            }
        }

        restrictionBinding =
            ManagedRestrictions.get(applicationContext).observeChanges {
                if (isApplicationEventHost()) {
                    discardDisabledLaunchLock()
                    // The store publishes the new snapshot before notifying
                    // consumers. Never apply the old configuration on broadcast.
                    pendingAdminRestrictionsNavigation = true
                    userSettings.refreshMutualTlsState()
                    AuthenticationManager.resetAuthentication()
                    AuthenticationManager.hideCustomAuthPrompt()
                    MqttManager.publishApplicationRestrictionsChangedEvent()
                    lifecycleScope.launch { updateDeviceSettings(this@MainActivity) }
                }
            }

        if (!MqttManager.isInitialized()) {
            MqttManager.updateConfig(applicationContext)
        }
        // Subscribe before onStart can connect, even before composition.
        unregisterMqttHost =
            RemoteMessageManager.registerMqttHost(this) {
                canHandleMqttMessages()
            }

        if (isApplicationEventHost() || startedHosts.isEmpty()) {
            AuthenticationManager.init(this)
        }

        if (pendingAndroid6HomeRedirect) {
            pendingAndroid6LockRequest = false
            pendingLockOnLaunch = false
            pendingUrl = null
            uploadingFileUri = null
            deferredHomeNavigation = false
        }
        // The initial settings read can finish after onResume. Pick up the
        // link before startReadyHost can redirect to the Android 6 kiosk.
        if (resumedForLockTask) {
            restoreLegacyBrowserLink()
        }

        setAssistSafeContent {
            // Authentication placeholders have no inset consumers. Keep the
            // activity's Compose inset listener attached across navigation, even
            // when the settings screen or NavHost temporarily leaves composition,
            // so in-flight IME animations finish and clear cached animation state.
            // This was originally a workaround for Android versions below 11, but
            // newer versions can also retain stale keyboard padding after settings
            // reauthentication.
            // On legacy Android, navigation transitions can mask the issue. To
            // reproduce it without this workaround, temporarily add the following
            // properties to the NavHost in SetupNavHost:
            //     enterTransition = { EnterTransition.None },
            //     exitTransition = { ExitTransition.None },
            //     popEnterTransition = { EnterTransition.None },
            //     popExitTransition = { ExitTransition.None },
            val _ = WindowInsets.ime
            navController = rememberNavController()
            val providerReady by WebViewStartup.ready.collectAsState()
            val historyReady by systemSettings.history.ready.collectAsState()
            // A completed import can be waiting for its first load even in an
            // already running task. Keep the current page mounted for a plain HOME.
            val awaitingHome =
                deferredHomeNavigation &&
                    (pendingWebViewLaunch ||
                        pendingUrl != null ||
                        uploadingFileUri != null)
            // The Android 6 router can still draw frames after startActivity.
            // Let the private task perform the first load and history reset.
            val awaitingRedirect =
                android6KioskStarting ||
                    pendingAndroid6HomeRedirect ||
                    (Build.VERSION.SDK_INT == Build.VERSION_CODES.M &&
                        javaClass == MainActivity::class.java &&
                        !launchLockReady)
            val webViewReady =
                providerReady &&
                    historyReady &&
                    launchLockReady &&
                    !awaitingHome &&
                    !awaitingRedirect
            val ownerIssue =
                when {
                    launchLockReady -> null
                    launchSettingsDelayed -> OwnerPreparationIssue.DELAYED
                    else -> ownerPreparationIssue
                }
            val blocker = remember { ContentBlockingService.get(applicationContext) }
            val ruleLoadStage by blocker.loadStage.collectAsState()
            val rulesReady by blocker.initialLoadComplete.collectAsState()
            val startupMessage =
                if (webViewReady) {
                    null
                } else if (ownerIssue == OwnerPreparationIssue.FAILED) {
                    stringResource(R.string.ui_launch_policy_check_failed)
                } else if (ownerIssue == OwnerPreparationIssue.DELAYED) {
                    stringResource(R.string.ui_launch_policy_check_delayed)
                } else if (awaitingHome) {
                    stringResource(
                        R.string.ui_loading_value,
                        stringResource(R.string.ui_settings),
                    )
                } else if (!launchLockReady) {
                    stringResource(
                        R.string.ui_loading_value,
                        stringResource(R.string.settings_device_owner_title),
                    )
                } else if (!historyReady) {
                    stringResource(
                        R.string.ui_loading_value,
                        stringResource(R.string.ui_history),
                    )
                } else if (rulesReady) {
                    stringResource(R.string.ui_starting_webview)
                } else {
                    ruleLoadStage?.let { stringResource(it.displayLabelRes) }
                        ?: stringResource(R.string.ui_preparing_content_blocking)
                }
            KeepScreenOnOption()

            val waitingForUnlock by
                WaitingForUnlockStateSingleton.waitingForUnlock.collectAsState()
            val biometricResult by
                AuthenticationManager.promptResults.collectAsState()
            val context = LocalContext.current

            val handlesApplicationEvents = isApplicationEventHost()
            val currentBackStackEntry by navController.currentBackStackEntryAsState()
            LaunchedEffect(
                pendingAdminRestrictionsNavigation,
                currentBackStackEntry,
                webViewReady,
                uploadingFileUri,
                handlesApplicationEvents,
            ) {
                if (
                    pendingAdminRestrictionsNavigation &&
                        handlesApplicationEvents &&
                        webViewReady &&
                        uploadingFileUri == null &&
                        currentBackStackEntry != null &&
                        navigateToAdminRestrictionsChangedIfReady(navController)
                ) {
                    pendingAdminRestrictionsNavigation = false
                }
            }
            // Only the active host may display or consume the process-wide
            // authentication result. API 23 additionally requires RESUMED because
            // its routing and private kiosk tasks may briefly overlap.
            val lifecycleState by lifecycle.currentStateFlow.collectAsState()
            val handlesAuthentication =
                handlesApplicationEvents &&
                    (Build.VERSION.SDK_INT != Build.VERSION_CODES.M ||
                        lifecycleState == Lifecycle.State.RESUMED)

            LaunchedEffect(Unit) {
                RemoteMessageManager.settingsAppliedFlow.collect { settings ->
                    if (
                        isApplicationEventHost() && settings.message.reloadActivity
                    ) {
                        lifecycleScope.launch(Dispatchers.Main) {
                            delay(100.milliseconds)
                            if (
                                settings.message.reloadActivity &&
                                    isApplicationEventHost()
                            ) {
                                updateDeviceSettings(context)
                            }
                        }

                        // Counterintuitive, but this acts as a "Refresh" of the
                        // webview screen,
                        // which will recreate + apply settings.
                        // If we're on another screen though (e.g. settings), then
                        // let the user
                        // decide when to navigate back.
                        if (
                            navController.currentDestination?.route ==
                                Screen.WebView.route
                        ) {
                            navigateToWebViewScreen(navController)
                        }
                    }
                }
            }

            LaunchedEffect(
                waitingForUnlock,
                biometricResult,
                handlesAuthentication,
                lifecycleState,
            ) {
                completePendingUnlockAuthentication()
            }

            val isDarkTheme = resolveTheme(ThemeStateSingleton.currentTheme.value)
            val window = (this as? AppCompatActivity)?.window
            val insetsController =
                remember(window) {
                    window?.let {
                        WindowInsetsControllerCompat(it, it.decorView)
                    }
                }

            LaunchedEffect(isDarkTheme) {
                insetsController?.isAppearanceLightStatusBars = !isDarkTheme
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    insetsController?.isAppearanceLightNavigationBars = !isDarkTheme
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    window?.run {
                        addFlags(
                            WindowManager.LayoutParams
                                .FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
                        )

                        // API 21-22 cannot render dark status-bar icons, so a white
                        // status bar
                        // would make the fixed light icons unreadable in light
                        // theme.
                        @Suppress("DEPRECATION")
                        statusBarColor =
                            if (
                                !isDarkTheme &&
                                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                            ) {
                                Color.WHITE
                            } else if (isDarkTheme) {
                                Color.BLACK
                            } else {
                                Color.argb(0x80, 0x1B, 0x1B, 0x1B)
                            }

                        // Dark navigation-bar icons were added in API 26. Keep a
                        // dark scrim on
                        // API 21-25 in light theme so the fixed light navigation
                        // buttons remain
                        // visible, while API 26+ retains the original light/dark bar
                        // colours.
                        @Suppress("DEPRECATION")
                        navigationBarColor =
                            if (isDarkTheme) {
                                Color.BLACK
                            } else if (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ) {
                                Color.WHITE
                            } else {
                                Color.argb(0x80, 0x1B, 0x1B, 0x1B)
                            }
                    }
                }
            }

            WebviewKioskTheme(darkTheme = isDarkTheme) {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    // A content provider may allow just one read. Defer a new
                    // import while HOME is pending, but keep an existing copy
                    // alive until HOME is approved or another launch replaces it.
                    var activeUpload by remember { mutableStateOf<Uri?>(null) }
                    val upload = uploadingFileUri.takeUnless { uri ->
                        awaitingRedirect || (awaitingHome && activeUpload != uri)
                    }
                    upload?.let { uri ->
                        DisposableEffect(uri) {
                            activeUpload = uri
                            onDispose { activeUpload = null }
                        }
                        UploadFileProgress(
                            context = this@MainActivity,
                            uri = uri,
                            onComplete = { file ->
                                // A newer launch may arrive before Compose
                                // cancels this upload on the next frame.
                                if (uploadingFileUri == uri) {
                                    pendingUrl = file.getLocalFileLink()
                                    uploadingFileUri = null
                                }
                            },
                            onFailed = {
                                if (uploadingFileUri == uri) {
                                    uploadingFileUri = null
                                }
                            },
                        )
                    }
                        ?: run {
                            if (handlesAuthentication) {
                                CustomAuthPasswordDialog()
                            }
                            if (handlesApplicationEvents) {
                                if (webViewReady) {
                                    // Avoid racing the first WebView constructor
                                    // against native startup.
                                    // Keep the controller alive while the provider
                                    // initializes.
                                    SetupNavHost(navController)
                                    LaunchedEffect(navController) {
                                        resumePendingNavigation()
                                    }
                                } else {
                                    StartupStatus(
                                        startupMessage.orEmpty(),
                                        ownerIssue,
                                    )
                                }
                            }
                        }
                }
            }
        }
        logWindowLifecycle("onCreate completed")
    }

    @Composable
    private fun StartupStatus(message: String, ownerIssue: OwnerPreparationIssue?) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                modifier =
                    Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (ownerIssue == null) {
                    CircularProgressIndicator()
                }
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    fontStyle = FontStyle.Italic,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                if (ownerIssue == OwnerPreparationIssue.FAILED) {
                    Button(onClick = ::retryOwnerPreparation) {
                        Text(stringResource(R.string.ui_retry))
                    }
                }
            }
        }
    }

    internal fun completePendingUnlockAuthentication(): Job? {
        if (
            !isApplicationEventHost() ||
                lifecycle.currentState != Lifecycle.State.RESUMED
        ) {
            return null
        }
        val result = AuthenticationManager.promptResults.value
        if (
            result == null ||
                result == AuthenticationManager.AuthenticationResult.Loading ||
                result == AuthenticationManager.AuthenticationResult.Pending ||
                !WaitingForUnlockStateSingleton.consumeWaiting()
        ) {
            return null
        }
        if (
            result !=
                AuthenticationManager.AuthenticationResult.AuthenticationSuccess &&
                result !=
                    AuthenticationManager.AuthenticationResult.AuthenticationNotSet
        ) {
            return null
        }
        val approval = AuthenticationManager.captureApproval() ?: return null
        val session = captureResumedSessionApproval()
        // Consuming the result changes the LaunchedEffect key. Run the entire
        // suspending action in the activity scope, not the cancelling effect.
        return lifecycleScope.launch {
            val unlocked =
                tryUnlockTask(
                    this@MainActivity,
                    canDispatch = { session() && approval() },
                    canUseActivity = ::isApplicationEventHost,
                )
            if (unlocked) {
                WaitingForUnlockStateSingleton.emitUnlockSuccess()
            }
        }
    }

    internal fun openClientCertificatePicker() =
        clientCertificateInstaller.openPicker()

    // Older releases could leave a browser link in preferences. A new launch
    // takes precedence, and the HOME task should never claim that link.
    private fun restoreLegacyBrowserLink() {
        if (javaClass != MainActivity::class.java) {
            return
        }
        val legacyUrl = systemSettings.takeLegacyBrowserLink() ?: return
        if (
            !pendingHomeNavigation && pendingUrl == null && uploadingFileUri == null
        ) {
            pendingUrl = legacyUrl
        }
    }

    // A restored graph can open on Settings even when a new intent arrived
    // before the first frame. The WebView already consumes its own launch,
    // and the restrictions notice returns there after acknowledgement.
    private fun resumePendingNavigation() {
        if (!isApplicationEventHost() || pendingAdminRestrictionsNavigation) {
            return
        }
        when (navController.currentDestination?.route) {
            null,
            Screen.WebView.route,
            Screen.AdminRestrictionsChanged.route -> return
        }
        if (
            pendingUrl != null || (pendingHomeNavigation && userSettings.allowGoHome)
        ) {
            navigateToWebViewScreen(navController)
        }
    }

    internal fun consumeWebViewStartUrl(): String? {
        val resetOnLaunch = pendingWebViewLaunch && userSettings.resetOnLaunch
        pendingWebViewLaunch = false
        val goHome = pendingHomeNavigation && userSettings.allowGoHome
        pendingHomeNavigation = false
        pendingUrl?.let { url ->
            pendingUrl = null
            return url
        }
        if (resetOnLaunch || (goHome && userSettings.clearHistoryOnHome)) {
            // Compose waits for Room before mounting the replacement WebView.
            systemSettings.history.enqueueClearAll()
        }
        return if (goHome || resetOnLaunch) {
            userSettings.homeUrl
        } else {
            null
        }
    }

    private fun canHandleMqttMessages(): Boolean =
        isApplicationEventHost() &&
            this in startedHosts &&
            userSettings.mqttEnabled &&
            !MqttForegroundService.isHandlingMessages()

    @Composable
    private fun resolveTheme(theme: ThemeOption): Boolean {
        return when (theme) {
            ThemeOption.SYSTEM -> isSystemInDarkTheme()
            ThemeOption.DARK -> true
            ThemeOption.LIGHT -> false
        }
    }

    internal fun queueLocalFile(link: String) {
        openContent(IntentResult(url = link))
    }

    // Only the private Android 6 task can receive a lock redirect. Transfer
    // the accepted content, never the original caller's intent or extras.
    internal fun startAndroid6LockTask(redirect: Intent) {
        pendingUrl?.let { redirect.putExtra(DEFERRED_LINK, it) }
        uploadingFileUri?.let { uri ->
            redirect.putExtra(PENDING_ATTACHMENT, uri)
            if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
                redirect.clipData = ClipData.newRawUri(null, uri)
                redirect.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        startActivity(redirect)
        android6KioskStarting = !launchLockReady
        // A failed start can be retried. Only retire the launch once Android
        // accepts it, including its one-time reset-on-launch decision.
        pendingUrl = null
        uploadingFileUri = null
        pendingWebViewLaunch = false
    }

    private fun launchContent(intent: Intent): IntentResult {
        if (this !is Android6KioskActivity || intent.action != Intent.ACTION_MAIN) {
            return handleMainIntent(intent)
        }
        val content =
            IntentResult(
                url = intent.getStringExtra(DEFERRED_LINK),
                uploadUri =
                    intent.getParcelableExtraSafely(
                        PENDING_ATTACHMENT,
                        Uri::class.java,
                    ),
            )
        intent.removeExtra(DEFERRED_LINK)
        intent.removeExtra(PENDING_ATTACHMENT)
        return content
    }

    private fun openContent(content: IntentResult): Boolean {
        if (content.url.isNullOrEmpty() && content.uploadUri == null) {
            return false
        }
        homeNavigationJob?.cancel()
        deferredHomeNavigation = false
        pendingHomeNavigation = false
        uploadingFileUri = content.uploadUri
        pendingUrl = content.url
        return true
    }

    override fun onStart() {
        val isFirstStartedHost = startedHosts.isEmpty()
        startedHosts.add(this)
        activateEventHost(this)
        super.onStart()
        // The application may have started a read before this activity existed.
        // Invalidate it even while activity initialization is suspended.
        ManagedRestrictions.get(applicationContext).requestRefresh()
        if (this::userSettings.isInitialized) {
            startReadyHost(isFirstStartedHost)
        }
    }

    private fun startReadyHost(isFirstStartedHost: Boolean) {
        RemoteMessageManager.mqttHostReady()
        if (isApplicationEventHost()) {
            AuthenticationManager.init(this)
        }
        updateLocalDeviceSettings(this)
        startOwnerPreparation()
        // onStart invalidated the previous settings. A managed enablement can
        // arrive after this host resumes, even without a foreground service.
        MqttForegroundService.connectForHost(applicationContext)
        if (
            isFirstStartedHost &&
                userSettings.mqttEnabled &&
                userSettings.mqttUseForegroundService &&
                MqttManager.isConnected()
        ) {
            MqttManager.publishAppForegroundEvent()
        }
        logWindowLifecycle("onStart completed")
    }

    internal fun retryOwnerPreparation() {
        if (
            ownerPreparationIssue != OwnerPreparationIssue.FAILED ||
                !resumedForLockTask ||
                !isApplicationEventHost() ||
                isFinishing ||
                isDestroyed
        ) {
            return
        }
        discardDisabledLaunchLock()
        startOwnerPreparation()
    }

    private fun startOwnerPreparation() {
        ownerReadyForLock = false
        deviceOwnerInitJob?.cancel()
        ownerPreparationIssue = null
        deviceOwnerInitJob = lifecycleScope.launch {
            try {
                val owner = withOwnerWarning { prepareOwnerForHost() }
                if (owner == null) {
                    // Do not fall back to pinning or admit web content when
                    // Android could not tell us who manages this device.
                    ownerPreparationIssue = OwnerPreparationIssue.FAILED
                    return@launch
                }
                ownerPreparationIssue = null
                ownerReadyForLock = true
                startPendingLaunchLockIfFocused()
                val mode =
                    if (owner.mode == DeviceOwnerMode.None) {
                        DeviceOwnerManager.initWithDhizukuRetry(applicationContext)
                    } else {
                        owner.mode
                    }
                if (mode == DeviceOwnerMode.Dhizuku || !owner.configured) {
                    configureOwnerWhenCurrent()
                }
                if (mode == DeviceOwnerMode.Dhizuku) {
                    updateLocalDeviceSettings(this@MainActivity)
                    if (
                        pendingDhizukuPermissionRequest && isApplicationEventHost()
                    ) {
                        pendingDhizukuPermissionRequest = false
                        withContext(Dispatchers.IO) {
                            DeviceOwnerManager.requestDhizukuPermission(
                                context = applicationContext,
                                onGranted = {
                                    lifecycleScope.launch {
                                        configureOwnerWhenCurrent()
                                    }
                                },
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(
                    javaClass.simpleName,
                    "Unable to refresh device owner state",
                    e,
                )
            }
        }
    }

    // A slow Binder call may still succeed. Show a notice during either
    // owner lookup without starting a second call or discarding a late result.
    private suspend fun <T> withOwnerWarning(action: suspend () -> T): T =
        coroutineScope {
            val warning = launch {
                delay(10.seconds)
                ownerPreparationIssue = OwnerPreparationIssue.DELAYED
            }
            try {
                action()
            } finally {
                warning.cancel()
                if (ownerPreparationIssue == OwnerPreparationIssue.DELAYED) {
                    ownerPreparationIssue = null
                }
            }
        }

    private data class PreparedOwner(
        val mode: DeviceOwnerMode,
        val configured: Boolean,
    )

    // Setup can skip the feature write during a refresh. Retry outside
    // the policy worker even if that refresh finished before the final check.
    private fun configureOwner(): Boolean {
        val approved =
            ManagedRestrictions.get(applicationContext)
                .captureConfigurationApproval(requireUninterrupted = true)
        if (!approved()) {
            return false
        }
        if (DeviceOwnerManager.hasOwnerPermission(applicationContext)) {
            setupLockTaskPackage(applicationContext, approved)
        }
        return approved()
    }

    private suspend fun configureOwnerWhenCurrent() {
        val restrictions = ManagedRestrictions.get(applicationContext)
        // An identical refresh emits no change notification. Wait outside the
        // policy worker and retry the skipped setup in that case too.
        do {
            restrictions.awaitCurrent()
        } while (!DeviceOwnerManager.withPolicy { configureOwner() })
    }

    private suspend fun prepareOwnerForHost(): PreparedOwner? {
        for (attempt in 1..LAUNCH_LOCK_ATTEMPTS) {
            try {
                return DeviceOwnerManager.withLockTaskOwner(
                    applicationContext,
                    launchLockRequest,
                ) {
                    val configured = configureOwner()
                    PreparedOwner(DeviceOwnerManager.status.value.mode, configured)
                } ?: PreparedOwner(DeviceOwnerMode.None, configured = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(javaClass.simpleName, "Unable to prepare device owner", e)
                if (attempt < LAUNCH_LOCK_ATTEMPTS) {
                    delay(1.seconds)
                }
            }
        }
        return null
    }

    override fun onResume() {
        super.onResume()
        backButtonService.onBackPressedCallback.isEnabled = true
        // Returning after an unlock must not repeat the redirect.
        android6KioskStarting = false
        resumedSession = Any()
        // Focus can arrive before resume. A second singleTask intent can also
        // retain focus through pause/resume without another callback.
        hasFocusedWindow = hasFocusedWindow || hasWindowFocus()
        val ready = this::userSettings.isInitialized
        if (
            this in startedHosts &&
                !pendingAndroid6HomeRedirect &&
                !isApplicationEventHost()
        ) {
            // Reclaim foreground ownership on a real resume, never when a
            // delayed managed-configuration load happens to complete.
            activateEventHost(this)
            if (ready) {
                AuthenticationManager.init(this)
            }
        }
        // A start read may already have captured the old policy, including
        // when we are still waiting for the first snapshot.
        ManagedRestrictions.get(applicationContext).requestRefresh()
        if (ready) {
            // A paused host must leave the link for its replacement if the
            // clear finished after Android saved the old activity's state.
            restoreLegacyBrowserLink()
            resumeReadyHost()
        }
    }

    private fun resumeReadyHost() {
        nfcForegroundDispatch.onResume()
        if (userSettings.allowNfc) {
            NfcBridgeManager.rearmActiveReaders()
        }

        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.M) {
            if (pendingAndroid6HomeRedirect) {
                pendingAndroid6HomeRedirect = false
                launchAndroid6KioskTask(this, fromHome = true)
                android6KioskStarting = true
                pendingWebViewLaunch = false
                return
            }
        }
        resolveDeferredHomeNavigation()
        startPendingLaunchLockIfFocused()
        immersiveModeRecovery?.resume()
        logWindowLifecycle("onResume completed")
    }

    private fun discardDisabledLaunchLock() {
        if (
            pendingLockOnLaunch &&
                resumedForLockTask &&
                ManagedRestrictions.get(applicationContext).isCurrent &&
                !userSettings.lockOnLaunch
        ) {
            pendingLockOnLaunch = false
        }
    }

    private suspend fun awaitLaunchSettings(restrictions: ManagedRestrictions) {
        try {
            if (!restrictions.awaitCurrentForPolicy()) {
                launchSettingsDelayed = true
            }
            // Another broadcast may supersede the read before main resumes.
            while (!restrictions.isCurrent) {
                restrictions.awaitCurrent()
            }
        } finally {
            launchSettingsDelayed = false
        }
    }

    private fun canStartLaunchLock(): Boolean =
        ownerReadyForLock &&
            !launchLockReady &&
            resumedForLockTask &&
            (Build.VERSION.SDK_INT == Build.VERSION_CODES.M || hasFocusedWindow) &&
            isApplicationEventHost() &&
            !isFinishing &&
            !isDestroyed

    private fun startPendingLaunchLockIfFocused() {
        if (
            !this::userSettings.isInitialized ||
                !resumedForLockTask ||
                launchLockReady ||
                launchLockJob?.isActive == true
        ) {
            return
        }
        // A warm process can have an older snapshot while the launch refresh
        // is pending. Wait independently of owner discovery and window focus so
        // disabling the lock can release the WebView even if the owner is slow.
        val restrictions = ManagedRestrictions.get(applicationContext)
        if (!pendingAndroid6LockRequest && !restrictions.isCurrent) {
            if (launchSettingsJob?.isActive != true) {
                launchSettingsJob = lifecycleScope.launch {
                    awaitLaunchSettings(restrictions)
                    startPendingLaunchLockIfFocused()
                }
            }
            return
        }
        discardDisabledLaunchLock()
        if (!canStartLaunchLock()) {
            return
        }
        // An explicit Android 6 lock request is independent of lock-on-launch.
        val explicitRequest = pendingAndroid6LockRequest
        suspend fun canAttemptLock(): Boolean {
            if (!explicitRequest && !restrictions.isCurrent) {
                awaitLaunchSettings(restrictions)
            }
            discardDisabledLaunchLock()
            return canStartLaunchLock()
        }
        launchLockJob = lifecycleScope.launch {
            var interruptedByRefresh = false
            for (attempt in 1..LAUNCH_LOCK_ATTEMPTS) {
                if (!canAttemptLock()) {
                    return@launch
                }
                val locked = withOwnerWarning {
                    tryLockTask(
                        this@MainActivity,
                        canDispatch = {
                            if (!explicitRequest && !restrictions.isCurrent) {
                                interruptedByRefresh = true
                                false
                            } else {
                                resumedForLockTask &&
                                    (explicitRequest || userSettings.lockOnLaunch)
                            }
                        },
                        canUseActivity = ::canStartLaunchLock,
                        request = launchLockRequest,
                    )
                }
                if (locked) {
                    // Focus changes after a deliberate unlock must not replay it.
                    pendingLockOnLaunch = false
                    pendingAndroid6LockRequest = false
                    return@launch
                }
                if (!canAttemptLock()) {
                    return@launch
                }
                if (attempt < LAUNCH_LOCK_ATTEMPTS) {
                    delay(1.seconds)
                }
            }
            // A reused Android 6 kiosk task has consumed its original launch.
            // The forwarded lock can run during a refresh, but deciding whether
            // a failed lock may admit web content needs the current policy.
            if (!restrictions.isCurrent) {
                awaitLaunchSettings(restrictions)
                if (!canStartLaunchLock()) {
                    return@launch
                }
            }
            val managedLock =
                restrictions
                    .snapshot()
                    .getBoolean(
                        UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH,
                    )
            if (interruptedByRefresh || managedLock) {
                ownerReadyForLock = false
                ownerPreparationIssue = OwnerPreparationIssue.FAILED
            } else {
                pendingLockOnLaunch = false
                pendingAndroid6LockRequest = false
            }
        }
    }

    private fun logWindowLifecycle(event: String) {
        Log.i(
            "MainActivityWindow",
            "${javaClass.simpleName} task=$taskId $event " +
                "elapsed=${SystemClock.uptimeMillis() - activityCreatedAtMillis}ms " +
                "eventHost=${isApplicationEventHost()}",
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        hasFocusedWindow = hasFocus
        logWindowLifecycle("windowFocus=$hasFocus")
        if (hasFocus) {
            startPendingLaunchLockIfFocused()
        } else if (Build.VERSION.SDK_INT != Build.VERSION_CODES.M) {
            launchLockJob?.cancel()
        }
        // Focus can return without onResume (e.g. after the notification shade).
        immersiveModeRecovery?.onWindowFocusChanged(hasFocus)
        if (
            hasFocus && isApplicationEventHost() && this::userSettings.isInitialized
        ) {
            nfcForegroundDispatch.onWindowFocusGained()
            if (userSettings.allowNfc) {
                NfcBridgeManager.rearmActiveReaders()
            }
        }
    }

    override fun onPause() {
        resumedSession = null
        homeNavigationJob?.cancel()
        hasFocusedWindow = false
        immersiveModeRecovery?.pause()
        launchSettingsJob?.cancel()
        launchLockJob?.cancel()
        if (this::userSettings.isInitialized) {
            nfcForegroundDispatch.onPause()
        }
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        UserInteractionStateSingleton.onUserInteraction()
        immersiveModeRecovery?.onUserInteraction()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(PENDING_WEBVIEW_LAUNCH, pendingWebViewLaunch)
        outState.putBoolean(PENDING_HOME_NAVIGATION, pendingHomeNavigation)
        outState.putBoolean(DEFERRED_HOME, deferredHomeNavigation)
        outState.putString(DEFERRED_LINK, pendingUrl)
        outState.putParcelable(PENDING_ATTACHMENT, uploadingFileUri)
        outState.putBoolean(PENDING_ANDROID6_HOME, pendingAndroid6HomeRedirect)
        outState.putBoolean(PENDING_ANDROID6_LOCK, pendingAndroid6LockRequest)
    }

    override fun onStop() {
        super.onStop()
        deviceOwnerInitJob?.cancel()
        ownerReadyForLock = false
        startedHosts.remove(this)
        if (activeEventHost === this && startedHosts.isNotEmpty()) {
            // When another task is still started, transfer ownership rather than
            // stranding process-wide events or authentication on the stopped host.
            val nextHost = startedHosts.last()
            activateEventHost(nextHost)
            if (nextHost::userSettings.isInitialized) {
                AuthenticationManager.init(nextHost)
                nextHost.startPendingLaunchLockIfFocused()
            }
        }
        if (this::userSettings.isInitialized && startedHosts.isEmpty()) {
            if (isChangingConfigurations) {
                if (
                    userSettings.mqttEnabled &&
                        !MqttForegroundService.isHandlingMessages()
                ) {
                    RemoteMessageManager.beginActivityReplacement()
                }
                return
            }
            AuthenticationManager.resetAuthentication(
                preserveExternalActivitySession = true,
            )
            if (MqttForegroundService.isHandlingMessages()) {
                if (MqttManager.isConnected()) {
                    MqttManager.publishAppBackgroundEvent()
                }
            } else {
                MqttManager.disconnect(
                    cause =
                        OutboundDisconnectingEvent.DisconnectCause
                            .SYSTEM_ACTIVITY_STOPPED,
                )
            }
        }
    }

    // Keep the latest usable content until policy decides whether HOME
    // supersedes it. A private Android 6 lock is independent of navigation.
    private fun deferLaunch(intent: Intent) {
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.M) {
            if (consumeAndroid6LockRequest(intent)) {
                pendingAndroid6LockRequest = true
            }
            if (
                javaClass == HomeActivity::class.java && isAndroidHomeIntent(intent)
            ) {
                pendingAndroid6HomeRedirect = true
                return
            }
        }
        if (isHomeNavigationIntent(intent)) {
            deferredHomeNavigation = true
        } else if (
            !intent.getBooleanExtraSafely(
                Constants.INTENT_NAVIGATE_TO_WEBVIEW_SCREEN,
                false,
            ) && openContent(launchContent(intent))
        ) {
            pendingAndroid6HomeRedirect = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!this::userSettings.isInitialized) {
            deferLaunch(intent)
            return
        }

        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.M) {
            setIntent(intent)
            if (
                javaClass == HomeActivity::class.java && isAndroidHomeIntent(intent)
            ) {
                // Always route HOME back to the private task. Reusing that task must
                // not
                // request a new lock after the user has deliberately unlocked it.
                pendingAndroid6HomeRedirect = true
                pendingAndroid6LockRequest = false
                pendingLockOnLaunch = false
                return
            }
            if (consumeAndroid6LockRequest(intent)) {
                if (launchLockReady) {
                    launchLockRequest = DeviceOwnerManager.LockTaskRequest()
                }
                pendingAndroid6LockRequest = true
            }
        }

        if (handleNfcIntent(intent)) {
            return
        }

        if (
            intent.getBooleanExtraSafely(
                Constants.INTENT_NAVIGATE_TO_WEBVIEW_SCREEN,
                false,
            )
        ) {
            if (this::navController.isInitialized && callingPackage == packageName) {
                navigateToWebViewScreen(navController)
            }
            return
        }
        if (isHomeNavigationIntent(intent)) {
            deferredHomeNavigation = true
            if (resumedForLockTask) {
                ManagedRestrictions.get(applicationContext).requestRefresh()
                resolveDeferredHomeNavigation()
            }
        } else if (openContent(launchContent(intent))) {
            openWebViewIfReady()
        }
    }

    private fun openWebViewIfReady() {
        if (
            this::navController.isInitialized &&
                navController.currentBackStackEntry != null
        ) {
            navigateToWebViewScreen(navController)
        }
    }

    private fun isHomeNavigationIntent(intent: Intent): Boolean {
        val forwardedHome =
            Build.VERSION.SDK_INT == Build.VERSION_CODES.M &&
                this is Android6KioskActivity &&
                intent.getBooleanExtraSafely(Constants.INTENT_HOME_LAUNCH, false)
        return isAndroidHomeIntent(intent) || forwardedHome
    }

    // A warm process can still hold the previous Allow Go Home setting.
    // Keep the original content until the resume read decides which wins.
    private fun resolveDeferredHomeNavigation() {
        if (!deferredHomeNavigation || homeNavigationJob?.isActive == true) {
            return
        }
        homeNavigationJob = lifecycleScope.launch {
            val restrictions = ManagedRestrictions.get(applicationContext)
            while (!restrictions.isCurrent) {
                restrictions.awaitCurrent()
            }
            if (!resumedForLockTask || !deferredHomeNavigation || isFinishing) {
                return@launch
            }
            deferredHomeNavigation = false
            if (!userSettings.allowGoHome) {
                return@launch
            }
            UserInteractionStateSingleton.onUserInteraction()
            pendingUrl = null
            uploadingFileUri = null
            pendingHomeNavigation = true
            openWebViewIfReady()
        }
    }

    private fun isAndroidHomeIntent(intent: Intent?): Boolean {
        return intent?.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_HOME)
    }

    private fun consumeAndroid6LockRequest(intent: Intent?): Boolean {
        if (
            javaClass != Android6KioskActivity::class.java ||
                intent?.getBooleanExtraSafely(
                    Constants.INTENT_ANDROID6_LOCK_TASK,
                    false,
                ) != true
        ) {
            return false
        }
        // A later recreation or HOME return must not replay a manual lock request.
        intent.removeExtra(Constants.INTENT_ANDROID6_LOCK_TASK)
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return (this::userSettings.isInitialized && handleKeyEvent(this, event)) ||
            super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        immersiveModeRecovery?.pause()
        immersiveModeRecovery = null
        createdHosts.remove(this)
        startedHosts.remove(this)
        unregisterMqttHost?.invoke()
        unregisterMqttHost = null
        if (activeEventHost === this) {
            val nextStartedHost = startedHosts.lastOrNull()
            activateEventHost(nextStartedHost ?: createdHosts.lastOrNull())
            if (
                nextStartedHost != null &&
                    nextStartedHost::userSettings.isInitialized
            ) {
                AuthenticationManager.init(nextStartedHost)
                nextStartedHost.startPendingLaunchLockIfFocused()
            }
        }
        restrictionBinding?.close()
        if (this::userSettings.isInitialized) {
            unregisterReceiver(broadcastReceiver)
        }
        if (
            this::userSettings.isInitialized &&
                !isChangingConfigurations &&
                createdHosts.isEmpty()
        ) {
            if (!MqttForegroundService.isHandlingMessages()) {
                MqttManager.disconnect(
                    cause =
                        OutboundDisconnectingEvent.DisconnectCause
                            .SYSTEM_ACTIVITY_DESTROYED,
                )
            }
            // Keep an opted-in start request queued; an accepted service can restore
            // MQTT.
            if (
                !(userSettings.mqttEnabled && userSettings.mqttUseForegroundService)
            ) {
                stopService(Intent(this, MqttForegroundService::class.java))
            }
        }
        AuthenticationManager.clear(this)
        super.onDestroy()
    }

    @Deprecated("For Android 5.0 (SDK 21-22)")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            AuthenticationManager.handleLollipopDeviceCredentialResult(
                requestCode,
                resultCode,
            )
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!this::userSettings.isInitialized) {
            return super.onKeyDown(keyCode, event)
        }
        if (handleKeyEvent(this, event)) {
            return true
        }
        if (backButtonService.onKeyDown(keyCode)) {
            // The Huawei fallback consumes Back-down; retain framework tracking for
            // short taps.
            event.startTracking()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        return (this::userSettings.isInitialized &&
            (handleKeyEvent(this, event) || backButtonService.onKeyUp(keyCode))) ||
            super.onKeyUp(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        return (this::userSettings.isInitialized &&
            backButtonService.onKeyLongPress(keyCode)) ||
            super.onKeyLongPress(keyCode, event)
    }

    private fun handleNfcIntent(intent: Intent): Boolean {
        if (!this::userSettings.isInitialized || !userSettings.allowNfc) {
            return false
        }

        @Suppress("DEPRECATION")
        if (
            intent.action != NfcAdapter.ACTION_TAG_DISCOVERED &&
                intent.action != NfcAdapter.ACTION_TECH_DISCOVERED &&
                intent.action != NfcAdapter.ACTION_NDEF_DISCOVERED
        ) {
            return false
        }

        val tag =
            intent.getParcelableExtraSafely(NfcAdapter.EXTRA_TAG, Tag::class.java)

        tag ?: return false

        lifecycleScope.launch(Dispatchers.IO) {
            NfcBridgeManager.onTagScanned(tag)
        }
        return true
    }
}
