package uk.nktnet.webviewkiosk.ui.screens

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.graphics.Insets
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.animation.LinearInterpolator
import android.webkit.TestWebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.navigation.NavHostController
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.chromium.support_lib_boundary.WebResourceErrorBoundaryInterface
import org.chromium.support_lib_boundary.util.BoundaryInterfaceReflectionUtil
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowWebView
import org.unifiedpush.android.connector.data.PushMessage
import uk.nktnet.webviewkiosk.Android6KioskActivity
import uk.nktnet.webviewkiosk.HomeActivity
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.WebviewKioskAdminReceiver
import uk.nktnet.webviewkiosk.adblock.KotlinFilterEngine
import uk.nktnet.webviewkiosk.blocking.ContentBlockingService
import uk.nktnet.webviewkiosk.blocking.FilterListStore
import uk.nktnet.webviewkiosk.config.BlockingRestrictionsShadow
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.config.HistoryTestApplication
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.Screen
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.awaitMainThreadResult
import uk.nktnet.webviewkiosk.config.historyIndex
import uk.nktnet.webviewkiosk.config.historyStack
import uk.nktnet.webviewkiosk.config.option.ImmersiveModeOption
import uk.nktnet.webviewkiosk.config.option.OverrideUrlLoadingBlockActionOption
import uk.nktnet.webviewkiosk.config.option.RefreshOnNetworkAvailableOption
import uk.nktnet.webviewkiosk.config.option.UnlockAuthRequirementOption
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.config.remote.outbound.OutboundDisconnectingEvent.DisconnectCause
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.BlockingOwnerShadow
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.PdfJsManager
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager.RemoteMessage.Source
import uk.nktnet.webviewkiosk.managers.UnifiedPushManager
import uk.nktnet.webviewkiosk.managers.duringOwnerRefresh
import uk.nktnet.webviewkiosk.services.LoopbackMqttBroker
import uk.nktnet.webviewkiosk.states.UserInteractionStateSingleton
import uk.nktnet.webviewkiosk.testing.ShadowOsWithRename
import uk.nktnet.webviewkiosk.utils.WEBVIEW_RECREATION_REQUEST_KEY
import uk.nktnet.webviewkiosk.utils.compatCallbacks
import uk.nktnet.webviewkiosk.utils.navigateToWebViewScreen
import uk.nktnet.webviewkiosk.utils.openPackageAsync
import uk.nktnet.webviewkiosk.utils.requestManualLock
import uk.nktnet.webviewkiosk.utils.resolveLocalFileLink
import uk.nktnet.webviewkiosk.utils.unlockWithAuthIfRequiredAsync
import uk.nktnet.webviewkiosk.utils.webview.WebViewNavigation
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartupGate
import uk.nktnet.webviewkiosk.utils.webview.handlers.PDF_SIGN_IN_EVENT

/** Exercises the real MainActivity -> SetupNavHost -> WebviewScreen refresh path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityWebViewRefreshTest {
    private lateinit var activityController: ActivityController<out MainActivity>
    private lateinit var activity: MainActivity
    private lateinit var view: ComposeView
    private lateinit var recomposer: Recomposer
    private var clock = BroadcastFrameClock()
    private var scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
    private var frameNanos = 0L
    private var documentRulesInstalled = false
    private var previousBlocker: ContentBlockingService? = null
    private lateinit var blockingSettings: AutoCloseable
    private val blockerField =
        ContentBlockingService::class.java.getDeclaredField("instance").apply {
            isAccessible = true
        }

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context)
            .grantPermissions(
                "${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            )
        context
            .getSharedPreferences(UserSettingsKeys.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context
            .getSharedPreferences("system_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        // Test navigation and WebView behaviour, not Robolectric's native Chromium
        // startup.
        // The real asynchronous completion/failure contract is tested separately.
        WebViewStartup.setGateForTests(
            WebViewStartupGate(beginStartup = { complete -> complete() }),
        )
        UserSettings(context).apply {
            homeUrl = "about:blank"
            mqttEnabled = false
            enableJavaScript = false
            supportPdfRendering = false
            lockOnLaunch = false
            resetOnLaunch = false
            resetOnInactivitySeconds = 0
        }
        // Robolectric replaces the Application between methods, while this app
        // singleton retains its original store. Scope a real compiler/store to
        // this fixture and run its loader deterministically.
        previousBlocker = blockerField.get(null) as? ContentBlockingService
        okhttp3.OkHttp.initialize(context)
        val store = FilterListStore(context)
        store.remove(store.list().map { it.id }.toSet())
        val blocker =
            ContentBlockingService(store, KotlinFilterEngine()) { it.run() }
        blockingSettings = blocker.bindSettings(context)
        blockerField.set(null, blocker)
        launchMainActivity()
        // Robolectric never delivers completion for the fixture's about:blank
        // home URL. End that placeholder load before each navigation assertion.
        webView().stopLoading()
        frames()
    }

    private fun launchMainActivity() {
        activityController =
            Robolectric.buildActivity(MainActivity::class.java).create()
        activity = activityController.get()
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        view = content.getChildAt(0) as ComposeView
        attachRecomposer()
        activityController.start().resume().visible()
        // A cold WebView is now mounted only after the async provider-startup
        // callback.
        // Never assert immediate native construction on the activity's first frame.
        awaitCondition {
            WebViewStartup.ready.value && mountedWebViews().size == 1
        }
    }

    @After
    fun tearDown() {
        activityController.pause().stop().destroy()
        view.disposeComposition()
        recomposer.cancel()
        scope.cancel()
        WebViewStartup.setGateForTests(null)
        if (documentRulesInstalled) {
            val store = FilterListStore(activity)
            store.remove(store.list().map { it.id }.toSet())
            reloadDocumentRules()
        }
        blockingSettings.close()
        blockerField.set(null, previousBlocker)
    }

    @Suppress("DEPRECATION")
    @Test
    fun defaultWebViewKeepsEdgeToEdgeLayoutWhenSystemBarsAreVisible() {
        val layoutFlags =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        val hiddenFlags =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val currentFlags = activity.window.decorView.systemUiVisibility

        assertEquals(layoutFlags, currentFlags and layoutFlags)
        assertEquals(0, currentFlags and hiddenFlags)
    }

    @Suppress("DEPRECATION")
    @Test
    fun regainingWindowFocusRestoresStickyImmersiveBarsOnWebView() {
        UserSettings(activity).immersiveMode = ImmersiveModeOption.ALWAYS_ON
        val decorView = activity.window.decorView
        val hiddenBars =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        // Simulate another activity clearing immersive flags while the Compose
        // destination stays mounted; losing focus must not hide the bars.
        decorView.systemUiVisibility =
            decorView.systemUiVisibility and hiddenBars.inv()
        activityController.windowFocusChanged(false)
        assertEquals(0, decorView.systemUiVisibility and hiddenBars)

        activityController.windowFocusChanged(true)
        assertEquals(hiddenBars, decorView.systemUiVisibility and hiddenBars)
    }

    @Suppress("DEPRECATION")
    @Test
    fun focusRecoveryDoesNotHideBarsWhenImmersiveModeIsDisabled() {
        UserSettings(activity).immersiveMode = ImmersiveModeOption.ALWAYS_OFF
        val decorView = activity.window.decorView
        val hiddenBars =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        decorView.systemUiVisibility =
            decorView.systemUiVisibility and hiddenBars.inv()

        activityController.windowFocusChanged(false)
        activityController.windowFocusChanged(true)
        assertEquals(0, decorView.systemUiVisibility and hiddenBars)
    }

    @Suppress("DEPRECATION")
    @Test
    fun focusRecoveryDoesNotHideBarsOnInAppSettingsScreen() {
        UserSettings(activity).immersiveMode = ImmersiveModeOption.ALWAYS_ON
        controller().navigate(Screen.Settings.route)
        frames()
        val decorView = activity.window.decorView
        val hiddenBars =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        decorView.systemUiVisibility =
            decorView.systemUiVisibility and hiddenBars.inv()

        activityController.windowFocusChanged(false)
        activityController.windowFocusChanged(true)
        assertEquals(Screen.Settings.route, controller().currentDestination?.route)
        assertEquals(0, decorView.systemUiVisibility and hiddenBars)
    }

    @Config(sdk = [Build.VERSION_CODES.R, Build.VERSION_CODES.TIRAMISU])
    @Test
    fun settingsSearchReauthenticationFinishesAnInFlightKeyboardHide() {
        UserSettings(activity).customAuthPassword = "secret"
        AuthenticationManager.resetAuthentication()
        controller().navigate(Screen.Settings.route)
        awaitCondition { AuthenticationManager.customAuthRequest.value != null }
        AuthenticationManager.customAuthSuccess(
            AuthenticationManager.customAuthRequest.value,
        )
        repeat(5) { frames() }

        val root = view.getChildAt(0) as ViewRootForTest
        fun render() {
            frames()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 480, 1000)
            root.measureAndLayoutForTest()
        }
        render()
        fun nodes() = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
        fun searchField() =
            nodes().single {
                it.config.getOrNull(SemanticsProperties.TestTag) ==
                    "settings_search_field"
            }
        fun viewportBottom() =
            nodes()
                .single {
                    SemanticsProperties.VerticalScrollAxisRange in it.config
                }
                .boundsInRoot
                .bottom
        fun keyboardInsets(height: Int): WindowInsets =
            WindowInsets.Builder()
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, height))
                .setVisible(WindowInsets.Type.ime(), height > 0)
                .build()

        assertTrue(
            searchField().config[SemanticsActions.RequestFocus].action?.invoke() ==
                true,
        )
        assertTrue(
            searchField()
                .config[SemanticsActions.SetText]
                .action
                ?.invoke(AnnotatedString("a")) == true,
        )
        render()
        assertEquals(
            "a",
            searchField().config[SemanticsProperties.EditableText].text,
        )
        val hidden = keyboardInsets(0)
        val shown = keyboardInsets(200)
        root.view.dispatchApplyWindowInsets(hidden)
        render()
        val fullViewport = viewportBottom()
        assertTrue("The settings viewport must be laid out", fullViewport > 200f)
        root.view.dispatchApplyWindowInsets(shown)
        render()
        assertEquals(fullViewport - 200f, viewportBottom(), 1f)

        // The settings destination is removed by the authentication gate while
        // the platform's keyboard hide animation is still running.
        val hide =
            WindowInsetsAnimation(
                WindowInsets.Type.ime(),
                LinearInterpolator(),
                200L,
            )
        root.view.dispatchWindowInsetsAnimationPrepare(hide)
        root.view.dispatchApplyWindowInsets(hidden)
        root.view.dispatchWindowInsetsAnimationStart(
            hide,
            WindowInsetsAnimation.Bounds(Insets.NONE, Insets.of(0, 0, 0, 200)),
        )
        activityController.pause().stop()
        render()
        assertFalse(AuthenticationManager.hasValidSession())
        assertTrue(
            nodes().none {
                it.config.getOrNull(SemanticsProperties.TestTag) ==
                    "settings_search_field"
            },
        )

        // Deliver the final animation event while only the auth placeholder is
        // mounted. Losing this callback leaves Compose's cached IME size stale.
        root.view.dispatchWindowInsetsAnimationEnd(hide)
        activityController.restart().resume().visible()
        awaitCondition { AuthenticationManager.customAuthRequest.value != null }
        AuthenticationManager.customAuthSuccess(
            AuthenticationManager.customAuthRequest.value,
        )
        repeat(5) { render() }
        root.view.dispatchApplyWindowInsets(hidden)
        render()

        assertTrue(AuthenticationManager.hasValidSession())
        assertEquals(Screen.Settings.route, controller().currentDestination?.route)
        assertEquals(fullViewport, viewportBottom(), 1f)
        // Real keyboard insets must continue to work after unlocking.
        root.view.dispatchApplyWindowInsets(shown)
        render()
        assertEquals(fullViewport - 200f, viewportBottom(), 1f)
        root.view.dispatchApplyWindowInsets(hidden)
        render()
        assertEquals(fullViewport, viewportBottom(), 1f)
    }

    @Suppress("DEPRECATION")
    @Test
    fun resumeWithExistingWindowFocusRestoresImmersiveMode() {
        UserSettings(activity).immersiveMode = ImmersiveModeOption.ALWAYS_ON
        activityController.windowFocusChanged(true)
        activityController.pause()
        val hiddenBars =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val decorView = activity.window.decorView
        decorView.systemUiVisibility =
            decorView.systemUiVisibility and hiddenBars.inv()

        // No new window-focus callback: resume itself must repair the policy.
        activityController.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(hiddenBars, decorView.systemUiVisibility and hiddenBars)
    }

    @Suppress("DEPRECATION")
    @Test
    fun lateWindowFocusCallbackCannotHideBarsWhilePaused() {
        UserSettings(activity).immersiveMode = ImmersiveModeOption.ALWAYS_ON
        activityController.pause()
        val hiddenBars =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val decorView = activity.window.decorView
        decorView.systemUiVisibility =
            decorView.systemUiVisibility and hiddenBars.inv()

        activityController.windowFocusChanged(true)
        assertEquals(0, decorView.systemUiVisibility and hiddenBars)
        activityController.resume()
    }

    @Suppress("DEPRECATION")
    @Test
    fun focusRecoveryRespectsOnlyWhenLockedAndTheCurrentLockTaskState() {
        UserSettings(activity).immersiveMode = ImmersiveModeOption.ONLY_WHEN_LOCKED
        val manager =
            activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val hiddenBars =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        val decorView = activity.window.decorView
        decorView.systemUiVisibility =
            decorView.systemUiVisibility and hiddenBars.inv()
        shadowOf(manager).setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_NONE)
        activityController.windowFocusChanged(true)
        assertEquals(0, decorView.systemUiVisibility and hiddenBars)

        shadowOf(manager).setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_LOCKED)
        activityController.windowFocusChanged(false)
        activityController.windowFocusChanged(true)
        assertEquals(hiddenBars, decorView.systemUiVisibility and hiddenBars)
        shadowOf(manager).setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_NONE)
    }

    @Test
    fun oversizedWebViewUrlDoesNotCreateAnUnboundedEditableTextField() {
        val webView = webView()
        val longUrl = "https://example.invalid/" + "x".repeat(30_000)
        webView.loadUrl(longUrl)
        webView.webViewClient.doUpdateVisitedHistory(webView, longUrl, false)
        frames()

        val nodes = mutableListOf<androidx.compose.ui.semantics.SemanticsNode>()
        fun collect(view: View) {
            if (view is ViewRootForTest) {
                nodes +=
                    view.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
                nodes +=
                    view.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
            }
            if (view is ViewGroup) {
                (0 until view.childCount).forEach { collect(view.getChildAt(it)) }
            }
        }
        collect(view)

        assertTrue(
            "Long URLs should have a copy action instead of requiring editable text layout",
            nodes.any {
                it.config
                    .getOrNull(SemanticsProperties.ContentDescription)
                    ?.contains(activity.getString(R.string.ui_copy_full_url)) == true
            },
        )
        assertTrue(
            "The full URL must not be sent to a Compose text field",
            nodes.none {
                it.config.getOrNull(SemanticsProperties.EditableText)?.text ==
                    longUrl
            },
        )
        assertTrue(
            "A bounded URL preview should still be visible",
            nodes.any {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text ->
                    text.text.startsWith("https://example.invalid/") &&
                        text.text.endsWith("\u2026") &&
                        text.text.length <= 257
                } == true
            },
        )

        // A long URL remains copyable in full even though it is not editable.
        val copyNode = nodes.first {
            it.config
                .getOrNull(SemanticsProperties.ContentDescription)
                ?.contains(activity.getString(R.string.ui_copy_full_url)) == true &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }
        assertTrue(
            copyNode.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ==
                true,
        )
        frames()
        val clipboard =
            activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(longUrl, clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        // Tapping the preview offers an empty replacement field, not a huge
        // CoreTextField that would immediately repeat the expensive measurement.
        val preview = nodes.first {
            it.config.getOrNull(SemanticsActions.OnClick)?.label ==
                activity.getString(R.string.ui_enter_a_replacement_url)
        }
        assertTrue(
            preview.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ==
                true,
        )
        frames()
        nodes.clear()
        collect(view)
        assertTrue(
            nodes.any {
                it.config.getOrNull(SemanticsProperties.EditableText)?.text == ""
            },
        )
        assertTrue(
            nodes.none {
                it.config.getOrNull(SemanticsProperties.EditableText)?.text ==
                    longUrl
            },
        )
    }

    @Test
    fun iframeProgressCannotShowTheBarBeforeOrAfterAMainFrameLoad() {
        val webView = webView()
        val client = webView.webViewClient
        val chrome = requireNotNull(webView.webChromeClient)
        chrome.onProgressChanged(webView, 10)
        frames()
        assertTrue(loadingProgress().isEmpty())
        assertFalse(hasLoadingIcon())

        val url = "https://example.invalid/signage"
        webView.loadUrl(url)
        client.onPageStarted(webView, url, null)
        chrome.onProgressChanged(webView, 40)
        frames()
        assertEquals(listOf(0.4f), loadingProgress())
        assertTrue(hasLoadingIcon())

        chrome.onProgressChanged(webView, 100)
        frames()
        assertTrue(loadingProgress().isEmpty())
        // 100% resource progress can arrive before the navigation completes.
        assertTrue(hasLoadingIcon())
        // The page-finished callback may be delayed while iframe loads continue.
        for (progress in listOf(5, 60, 20)) {
            chrome.onProgressChanged(webView, progress)
            frames()
            assertTrue(loadingProgress().isEmpty())
        }
        client.onPageFinished(webView, url)
        chrome.onProgressChanged(webView, 15)
        frames()
        assertTrue(loadingProgress().isEmpty())
        assertFalse(hasLoadingIcon())
    }

    @Test
    fun pendingPageWithoutNetworkProgressShowsLoadingUntilError() {
        val webView = webView()
        val url = "http://192.168.4.163:3000"
        webView.loadUrl(url)
        webView.webViewClient.onPageStarted(webView, url, null)
        frames()
        assertEquals(listOf(0.1f), loadingProgress())
        assertTrue(hasLoadingIcon())

        val error = TestWebResourceError(-8, "Connection timed out")
        webView.webViewClient.onReceivedError(
            webView,
            documentRequest(url),
            error,
        )
        frames()
        assertTrue(loadingProgress().isEmpty())
        assertFalse(hasLoadingIcon())
    }

    @Test
    fun addressBarSearchShowsLoadingBeforeWebViewReportsPageStart() {
        val webView = webView()
        val nodes = mutableListOf<androidx.compose.ui.semantics.SemanticsNode>()
        fun collect(current: View) {
            if (current is ViewRootForTest) {
                nodes +=
                    current.semanticsOwner.getAllSemanticsNodes(
                        mergingEnabled = true,
                    )
            }
            if (current is ViewGroup) {
                (0 until current.childCount).forEach {
                    collect(current.getChildAt(it))
                }
            }
        }
        collect(view)
        val input = nodes.firstNotNullOf {
            it.config.getOrNull(SemanticsActions.SetText)?.action
        }
        assertTrue(input(AnnotatedString("192.168.4.163:3000")))
        frames()

        nodes.clear()
        collect(view)
        val search = nodes.first {
            it.config
                .getOrNull(SemanticsProperties.ContentDescription)
                ?.contains(activity.getString(R.string.ui_search)) == true &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }
        assertTrue(
            search.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ==
                true,
        )
        frames()

        assertEquals(
            "http://192.168.4.163:3000",
            shadowOf(webView).lastLoadedUrl,
        )
        assertTrue(hasLoadingIcon())
    }

    @Test
    fun programmaticNavigationsShowSpinnerBeforePageStartCallback() {
        val webView = webView()
        val client = webView.webViewClient
        val url = "https://example.invalid/programmatic"

        // All of these navigation entry points should display feedback immediately,
        // not only searches submitted from the address bar.
        webView.loadUrl(url)
        frames()
        assertTrue(hasLoadingIcon())
        assertEquals(listOf(0.1f), loadingProgress())
        client.onPageStarted(webView, url, null)
        client.onPageFinished(webView, url)
        frames()
        assertFalse(hasLoadingIcon())

        webView.loadUrl(url, mapOf("X-Test" to "true"))
        frames()
        assertTrue(hasLoadingIcon())
        client.onPageStarted(webView, url, null)
        client.onPageFinished(webView, url)
        frames()
        assertFalse(hasLoadingIcon())

        webView.postUrl(url, "data=test".toByteArray())
        frames()
        assertTrue(hasLoadingIcon())
        client.onPageStarted(webView, url, null)
        client.onPageFinished(webView, url)
        frames()
        assertFalse(hasLoadingIcon())

        webView.reload()
        frames()
        assertTrue(hasLoadingIcon())
        client.onPageStarted(webView, url, null)
        client.onPageFinished(webView, url)
        frames()
        assertFalse(hasLoadingIcon())

        val local = "https://example.invalid/local-html"
        webView.loadDataWithBaseURL(local, "<p>Hi</p>", "text/html", "UTF-8", null)
        frames()
        assertTrue(hasLoadingIcon())
        // Robolectric does not update WebView.url for loadDataWithBaseURL,
        // so it cannot satisfy the production main-frame completion guard.
        webView.stopLoading()
        frames()
        assertFalse(hasLoadingIcon())
    }

    @Test
    fun quickPullToRefreshCompletionStopsNativeIndicatorWithoutAComposeFrame() {
        val webView = webView()
        val client = webView.webViewClient
        val url = "https://example.invalid/pull"
        webView.loadUrl(url)
        client.onPageStarted(webView, url, null)
        client.doUpdateVisitedHistory(webView, url, false)
        client.onPageFinished(webView, url)
        frames()
        assertEquals(url, SystemSettings(activity).currentUrl)

        val layout = webView.parent as SwipeRefreshLayout
        assertFalse(layout.isRefreshing)
        // The gesture starts the native indicator without waiting for Compose.
        layout.isRefreshing = true
        val listenerField =
            SwipeRefreshLayout::class.java.getDeclaredField("mListener")
        listenerField.isAccessible = true
        val refreshListener =
            listenerField.get(layout) as SwipeRefreshLayout.OnRefreshListener
        refreshListener.onRefresh()
        assertTrue(layout.isRefreshing)
        assertEquals(url, shadowOf(webView).lastLoadedUrl)

        // A fast cached page can finish before Compose applies the true state.
        client.onPageStarted(webView, url, null)
        client.onPageFinished(webView, url)
        assertFalse(
            "Completed refresh must dismiss the native indicator",
            layout.isRefreshing,
        )
        frames()
        assertFalse(layout.isRefreshing)
    }

    @Test
    fun javascriptExecutionDoesNotShowPageLoading() {
        val webView = webView()
        webView.loadUrl("javascript:void(0)")
        frames()
        assertFalse(hasLoadingIcon())
        assertTrue(loadingProgress().isEmpty())
    }

    @Test
    fun nativeMainFrameLinksAndRedirectsShowSpinnerBeforePageStart() {
        val webView = webView()
        val client = webView.webViewClient
        val current = "https://example.invalid/landing"
        webView.loadUrl(current)
        client.onPageStarted(webView, current, null)
        client.onPageFinished(webView, current)
        frames()
        assertFalse(hasLoadingIcon())

        val link = "https://example.invalid/destination"
        assertFalse(client.shouldOverrideUrlLoading(webView, documentRequest(link)))
        frames()
        assertTrue(hasLoadingIcon())
        assertEquals(listOf(0.1f), loadingProgress())

        // WebView subsequently processes the accepted request.
        webView.loadUrl(link)
        client.onPageStarted(webView, link, null)
        val redirect = "https://example.invalid/redirected"
        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest(redirect, redirect = true),
            ),
        )
        frames()
        assertTrue(hasLoadingIcon())
        webView.loadUrl(redirect)
        client.onPageStarted(webView, redirect, null)
        client.onPageFinished(webView, redirect)
        frames()
        assertFalse(hasLoadingIcon())
    }

    @Test
    fun subframesFragmentsAndPreventedLinksDoNotStartSpinner() {
        val webView = webView()
        val client = webView.webViewClient
        val current = "https://example.invalid/page"
        webView.loadUrl(current)
        client.onPageStarted(webView, current, null)
        client.onPageFinished(webView, current)
        frames()
        assertFalse(hasLoadingIcon())

        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://example.invalid/iframe", mainFrame = false),
            ),
        )
        frames()
        assertFalse(hasLoadingIcon())

        // The legacy callback has no reliable main-frame bit: it may be an iframe.
        @Suppress("DEPRECATION")
        val handled =
            client.shouldOverrideUrlLoading(
                webView,
                "https://example.invalid/legacy-iframe",
            )
        assertFalse(handled)
        frames()
        assertFalse(hasLoadingIcon())

        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("$current#section"),
            ),
        )
        frames()
        assertFalse(hasLoadingIcon())

        documentRules($$"||blocked.example^$document")
        UserSettings(activity).overrideUrlLoadingBlockAction =
            OverrideUrlLoadingBlockActionOption.PREVENT_NAVIGATION
        assertTrue(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://blocked.example/no-navigation"),
            ),
        )
        frames()
        assertFalse(hasLoadingIcon())
    }

    @Test
    fun progressBarStartsAtTenPercentAndTracksProgressAboveIt() {
        val webView = webView()
        val chrome = requireNotNull(webView.webChromeClient)
        val url = "https://example.invalid/clamp"
        webView.loadUrl(url)
        webView.webViewClient.onPageStarted(webView, url, null)
        frames()
        assertEquals(listOf(0.1f), loadingProgress())

        for (reported in listOf(1, 9, 10)) {
            chrome.onProgressChanged(webView, reported)
            frames()
            assertEquals(listOf(0.1f), loadingProgress())
        }
        chrome.onProgressChanged(webView, 34)
        frames()
        assertEquals(listOf(0.34f), loadingProgress())
        chrome.onProgressChanged(webView, 100)
        frames()
        assertTrue(loadingProgress().isEmpty())
        assertTrue(hasLoadingIcon())
        webView.webViewClient.onPageFinished(webView, url)
        frames()
        assertFalse(hasLoadingIcon())
    }

    @Test
    fun focusedAddressBarShowsSearchInsteadOfSpinnerAndRestoresSpinnerOnSubmit() {
        val webView = webView()
        val searchDescription = activity.getString(R.string.ui_search)
        val url = "http://192.168.4.163:3000"
        webView.loadUrl(url)
        webView.webViewClient.onPageStarted(webView, url, null)
        frames()
        assertTrue(hasLoadingIcon())
        assertFalse(addressBarIconHasDescription(searchDescription))

        val requestFocus =
            requireNotNull(
                addressBarField().config.getOrNull(SemanticsActions.RequestFocus),
            )
        assertTrue(requestFocus.action?.invoke() == true)
        frames()
        assertFalse(hasLoadingIcon())
        assertTrue(addressBarIconHasDescription(searchDescription))
        // Submit the same local address rather than the initial home URL.
        val setText =
            requireNotNull(
                addressBarField().config.getOrNull(SemanticsActions.SetText),
            )
        assertTrue(
            setText.action?.invoke(AnnotatedString("192.168.4.163:3000")) == true,
        )
        frames()

        // Tapping Search should clear focus and expose the spinner immediately,
        // without waiting for a new onPageStarted callback.
        val search = findAddressBarIcon(searchDescription)
        assertTrue(
            search.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ==
                true,
        )
        frames()
        assertEquals(url, shadowOf(webView).lastLoadedUrl)
        assertTrue(hasLoadingIcon())
        assertFalse(addressBarIconHasDescription(searchDescription))

        webView.webViewClient.onPageFinished(webView, url)
        frames()
        assertFalse(hasLoadingIcon())
        assertTrue(addressBarIconHasDescription(searchDescription))
    }

    @Test
    fun addressBarSpinnerIsIndependentOfLinearProgressBarSetting() {
        val settings = UserSettings(activity)
        settings.showLoadingProgressBar = false
        frames()
        val webView = webView()
        val url = "https://example.invalid/disabled-progress"
        webView.loadUrl(url)
        webView.webViewClient.onPageStarted(webView, url, null)
        frames()
        assertTrue(loadingProgress().isEmpty())
        assertTrue(hasLoadingIcon())
        webView.webViewClient.onPageFinished(webView, url)
        frames()
        assertFalse(hasLoadingIcon())
    }

    @Test
    fun mainFrameFinishHidesProgressAndReloadingTheSameUrlShowsItAgain() {
        val webView = webView()
        val client = webView.webViewClient
        val chrome = requireNotNull(webView.webChromeClient)
        val url = "https://example.invalid/signage"
        webView.loadUrl(url)
        client.onPageStarted(webView, url, null)
        chrome.onProgressChanged(webView, 45)
        frames()
        assertEquals(listOf(0.45f), loadingProgress())

        // Some providers finish the main frame before reporting 100% progress.
        client.onPageFinished(webView, url)
        chrome.onProgressChanged(webView, 15)
        frames()
        assertTrue(loadingProgress().isEmpty())

        webView.reload()
        client.onPageStarted(webView, url, null)
        chrome.onProgressChanged(webView, 35)
        frames()
        assertEquals(listOf(0.35f), loadingProgress())
    }

    @Test
    fun anOlderPageFinishCannotHideANewerMainFrameLoad() {
        val webView = webView()
        val client = webView.webViewClient
        val chrome = requireNotNull(webView.webChromeClient)
        val first = "https://example.invalid/first"
        val second = "https://example.invalid/second"
        webView.loadUrl(first)
        client.onPageStarted(webView, first, null)
        webView.loadUrl(second)
        client.onPageStarted(webView, second, null)
        chrome.onProgressChanged(webView, 60)
        client.onPageFinished(webView, first)
        frames()
        assertEquals(listOf(0.6f), loadingProgress())

        client.onPageFinished(webView, second)
        frames()
        assertTrue(loadingProgress().isEmpty())
    }

    @Test
    fun subframeErrorsKeepProgressWhileMainFrameErrorsHideIt() {
        val webView = webView()
        val client = webView.webViewClient
        val chrome = requireNotNull(webView.webChromeClient)
        val url = "https://example.invalid/signage"
        val error = TestWebResourceError(-2, "Unable to connect")
        webView.loadUrl(url)
        client.onPageStarted(webView, url, null)
        chrome.onProgressChanged(webView, 45)
        client.onReceivedError(
            webView,
            documentRequest("https://example.invalid/frame", mainFrame = false),
            error,
        )
        frames()
        assertEquals(listOf(0.45f), loadingProgress())

        client.onReceivedError(webView, documentRequest(url), error)
        chrome.onProgressChanged(webView, 20)
        frames()
        assertTrue(loadingProgress().isEmpty())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun nonstandardHttpErrorsDoNotRetryAcrossTheWebViewFixBoundary() {
        UserSettings(activity).refreshOnLoadingErrorIntervalSeconds = 5
        val url = "https://example.invalid/signage"
        // Simulate a status delivered through Chromium's unchecked constructor.
        val response =
            object : WebResourceResponse("text/plain", null, null) {
                override fun getStatusCode(): Int = 600
            }
        for ([version, expectCompat] in
            listOf("104.0.5112.97" to false, "105.0.5195.68" to true)) {
            ShadowWebView.setCurrentWebViewPackage(
                PackageInfo().apply { versionName = version },
            )
            navigateToWebViewScreen(controller())
            frames()
            val webView = webView()
            val client = webView.webViewClient
            val callbacks = compatCallbacks(client as WebViewClientCompat)
            assertEquals(
                version,
                expectCompat,
                WebViewFeature.RECEIVE_HTTP_ERROR in callbacks.supportedFeatures,
            )
            loadWithMarker(webView, url)
            if (expectCompat) {
                callbacks.onReceivedHttpError(
                    webView,
                    documentRequest(url),
                    response,
                )
            } else {
                client.onReceivedHttpError(webView, documentRequest(url), response)
            }
            frames()
            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            frames()
            assertLoadMarker(webView, expected = true)
        }
    }

    @Test
    fun mainFrameServerErrorsRetryAndANewSuccessfulLoadStopsRetries() {
        val settings = UserSettings(activity)
        settings.refreshOnLoadingErrorIntervalSeconds = 5
        val webView = webView()
        val client = webView.webViewClient
        val url = "https://example.invalid/signage"
        for (status in listOf(500, 502, 503, 599)) {
            loadWithMarker(webView, url)
            requireNotNull(webView.webChromeClient).onProgressChanged(webView, 45)
            client.onReceivedHttpError(
                webView,
                documentRequest(url),
                httpError(status),
            )
            client.onPageFinished(webView, url)
            frames()
            assertTrue(loadingProgress().isEmpty())
            assertLoadMarker(webView, expected = true)

            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            frames()
            assertEquals(url, shadowOf(webView).lastLoadedUrl)
            assertLoadMarker(webView, expected = false)

            loadWithMarker(webView, url)
            client.onPageFinished(webView, url)
            frames()
            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            frames()
            assertLoadMarker(webView, expected = true)
        }
    }

    @Test
    fun clientErrorsSubresourcesAndSupersededServerErrorsDoNotRetry() {
        UserSettings(activity).refreshOnLoadingErrorIntervalSeconds = 5
        val webView = webView()
        val client = webView.webViewClient
        val url = "https://example.invalid/signage"
        for (status in listOf(400, 401, 403, 404, 429, 499)) {
            loadWithMarker(webView, url)
            client.onReceivedHttpError(
                webView,
                documentRequest(url),
                httpError(status),
            )
            frames()
            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            frames()
            assertLoadMarker(webView, expected = true)
        }

        for (request in
            listOf(
                documentRequest(url, mainFrame = false),
                documentRequest("https://example.invalid/older"),
            )) {
            loadWithMarker(webView, url)
            requireNotNull(webView.webChromeClient).onProgressChanged(webView, 45)
            client.onReceivedHttpError(webView, request, httpError(503))
            frames()
            assertEquals(listOf(0.45f), loadingProgress())
            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            frames()
            assertLoadMarker(webView, expected = true)
        }
    }

    @Test
    fun loadingErrorRetriesAreIndependentOfAllowRefreshAndRespectInterval() {
        val settings = UserSettings(activity)
        val webView = webView()
        val client = webView.webViewClient
        val url = "https://example.invalid/signage"
        val connectionError = TestWebResourceError(-2, "Unable to connect")
        for (serverError in listOf(false, true)) {
            for ([interval, allowed, retries] in
                listOf(
                    Triple(0, false, false),
                    Triple(0, true, false),
                    Triple(5, false, true),
                    Triple(5, true, true),
                )) {
                settings.refreshOnLoadingErrorIntervalSeconds = interval
                settings.allowRefresh = allowed
                loadWithMarker(webView, url)
                if (serverError) {
                    client.onReceivedHttpError(
                        webView,
                        documentRequest(url),
                        httpError(503),
                    )
                } else {
                    client.onReceivedError(
                        webView,
                        documentRequest(url),
                        connectionError,
                    )
                }
                frames()
                assertLoadMarker(webView, expected = true)
                shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
                frames()
                assertLoadMarker(webView, expected = !retries)
            }
        }

        settings.allowRefresh = false
        settings.refreshOnLoadingErrorIntervalSeconds = 5
        loadWithMarker(webView, url)
        webView.webViewClient.onReceivedHttpError(
            webView,
            documentRequest(url),
            httpError(503),
        )
        frames()
        settings.refreshOnLoadingErrorIntervalSeconds = 0
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        frames()
        assertLoadMarker(webView, expected = true)
    }

    @Test
    fun lanReconnectionHonorsTheAutomaticRefreshPolicyWithManualRefreshDisabled() {
        val settings = UserSettings(activity).apply { allowRefresh = false }
        val webView = webView()
        val url = "http://192.168.10.15/signage"
        val connectivity =
            activity.applicationContext.getSystemService(
                Context.CONNECTIVITY_SERVICE,
            ) as ConnectivityManager
        val callback = shadowOf(connectivity).networkCallbacks.single()
        connectivity.activeNetwork?.let(callback::onLost)
        frames()
        val lan = ShadowNetwork.newInstance(101)
        val localOnly = ShadowNetworkCapabilities.newInstance()
        shadowOf(localOnly).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)

        for (policy in RefreshOnNetworkAvailableOption.entries) {
            settings.refreshOnNetworkAvailable = policy
            loadWithMarker(webView, url)
            callback.onAvailable(lan)
            callback.onCapabilitiesChanged(lan, localOnly)
            frames()

            assertEquals(url, shadowOf(webView).lastLoadedUrl)
            assertLoadMarker(
                webView,
                expected = policy != RefreshOnNetworkAvailableOption.ALWAYS,
            )
            callback.onLost(lan)
            frames()
        }
    }

    @Test
    fun lanRecoveryRetriesAnErroredPageEvenWhileAnotherNetworkIsValidated() {
        UserSettings(activity).apply {
            allowRefresh = false
            refreshOnNetworkAvailable = RefreshOnNetworkAvailableOption.ON_PAGE_ERROR
        }
        val webView = webView()
        val url = "http://192.168.10.15/signage"
        val connectivity =
            activity.applicationContext.getSystemService(
                Context.CONNECTIVITY_SERVICE,
            ) as ConnectivityManager
        val callback = shadowOf(connectivity).networkCallbacks.single()
        val upstream = connectivity.activeNetwork ?: ShadowNetwork.newInstance(104)
        val internet = ShadowNetworkCapabilities.newInstance()
        shadowOf(internet).apply {
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        callback.onCapabilitiesChanged(upstream, internet)
        val lan = ShadowNetwork.newInstance(105)
        val local = ShadowNetworkCapabilities.newInstance()
        shadowOf(local).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        callback.onCapabilitiesChanged(lan, local)
        frames()

        callback.onLost(lan)
        loadWithMarker(webView, url)
        webView.webViewClient.onReceivedHttpError(
            webView,
            documentRequest(url),
            httpError(503),
        )
        frames()
        assertLoadMarker(webView, expected = true)
        callback.onAvailable(lan)
        callback.onCapabilitiesChanged(lan, local)
        frames()

        assertEquals(url, shadowOf(webView).lastLoadedUrl)
        assertLoadMarker(webView, expected = false)
    }

    @Test
    fun upstreamInternetRecoveryRetriesAnErroredPageOnTheSameNetwork() {
        UserSettings(activity).apply {
            allowRefresh = false
            refreshOnNetworkAvailable = RefreshOnNetworkAvailableOption.ON_PAGE_ERROR
        }
        val webView = webView()
        val url = "https://example.invalid/signage"
        val connectivity =
            activity.applicationContext.getSystemService(
                Context.CONNECTIVITY_SERVICE,
            ) as ConnectivityManager
        val callback = shadowOf(connectivity).networkCallbacks.single()
        val network = connectivity.activeNetwork ?: ShadowNetwork.newInstance(102)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        val shadow = shadowOf(capabilities)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        callback.onCapabilitiesChanged(network, capabilities)
        frames()

        shadow.removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        callback.onCapabilitiesChanged(network, capabilities)
        loadWithMarker(webView, url)
        webView.webViewClient.onReceivedHttpError(
            webView,
            documentRequest(url),
            httpError(503),
        )
        frames()
        assertLoadMarker(webView, expected = true)

        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        callback.onCapabilitiesChanged(network, capabilities)
        frames()

        assertEquals(url, shadowOf(webView).lastLoadedUrl)
        assertLoadMarker(webView, expected = false)
    }

    @Suppress("DEPRECATION")
    @Test
    fun frameUnknownLegacyOverrideCannotReplaceTheFailedMainFrameRetry() {
        UserSettings(activity).apply {
            allowRefresh = false
            refreshOnNetworkAvailable = RefreshOnNetworkAvailableOption.ON_PAGE_ERROR
        }
        val webView = webView()
        val url = "https://example.invalid/signage"
        val connectivity =
            activity.applicationContext.getSystemService(
                Context.CONNECTIVITY_SERVICE,
            ) as ConnectivityManager
        val callback = shadowOf(connectivity).networkCallbacks.single()
        val network = connectivity.activeNetwork ?: ShadowNetwork.newInstance(106)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        val shadow = shadowOf(capabilities)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        callback.onCapabilitiesChanged(network, capabilities)
        frames()
        loadWithMarker(webView, url)
        webView.webViewClient.onReceivedHttpError(
            webView,
            documentRequest(url),
            httpError(503),
        )
        // Legacy callbacks have no frame identity. An iframe may navigate
        // without a new main-frame page-start callback.
        assertFalse(
            webView.webViewClient.shouldOverrideUrlLoading(
                webView,
                "https://iframe.example/secondary",
            ),
        )
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        callback.onCapabilitiesChanged(network, capabilities)
        frames()

        assertEquals(url, shadowOf(webView).lastLoadedUrl)
        assertLoadMarker(webView, expected = false)
    }

    @Test
    fun networkRecoveryDoesNotRestoreAnErrorFromASupersededNavigation() {
        val settings = UserSettings(activity).apply { allowRefresh = false }
        val webView = webView()
        val failed = "https://example.invalid/failed"
        val next = "https://example.invalid/next"
        val connectivity =
            activity.applicationContext.getSystemService(
                Context.CONNECTIVITY_SERVICE,
            ) as ConnectivityManager
        val callback = shadowOf(connectivity).networkCallbacks.single()
        val network = connectivity.activeNetwork ?: ShadowNetwork.newInstance(103)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        val shadow = shadowOf(capabilities)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        callback.onCapabilitiesChanged(network, capabilities)
        frames()

        for (policy in
            listOf(
                RefreshOnNetworkAvailableOption.ON_PAGE_ERROR,
                RefreshOnNetworkAvailableOption.ALWAYS,
            )) {
            settings.refreshOnNetworkAvailable = policy
            shadow.removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            callback.onCapabilitiesChanged(network, capabilities)
            loadWithMarker(webView, failed)
            webView.webViewClient.onReceivedHttpError(
                webView,
                documentRequest(failed),
                httpError(503),
            )
            frames()

            // A new request has been accepted but Chromium has not delivered
            // its onPageStarted or history callbacks yet.
            webView.loadUrl(next, mapOf("X-Initial-Load" to "true"))
            shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            callback.onCapabilitiesChanged(network, capabilities)
            frames()

            assertEquals(next, shadowOf(webView).lastLoadedUrl)
            assertLoadMarker(
                webView,
                expected = policy == RefreshOnNetworkAvailableOption.ON_PAGE_ERROR,
            )
        }
    }

    @Test
    fun navigationAndLeavingTheWebViewCancelServerErrorRetries() {
        UserSettings(activity).refreshOnLoadingErrorIntervalSeconds = 5
        val webView = webView()
        val failed = "https://example.invalid/failed"
        loadWithMarker(webView, failed)
        webView.webViewClient.onReceivedHttpError(
            webView,
            documentRequest(failed),
            httpError(503),
        )
        frames()
        loadWithMarker(webView, "https://example.invalid/recovered")
        frames()
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        frames()
        assertLoadMarker(webView, expected = true)

        webView.webViewClient.onReceivedHttpError(
            webView,
            documentRequest("https://example.invalid/recovered"),
            httpError(503),
        )
        frames()
        controller().navigate(Screen.SettingsWebLifecycle.route)
        frames()
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        frames()
        assertEquals(
            Screen.SettingsWebLifecycle.route,
            controller().currentDestination?.route,
        )
        assertLoadMarker(webView, expected = true)
    }

    @Test
    fun screenWakeRefreshIsOptInAndIndependentOfAllowRefresh() {
        val settings = UserSettings(activity)
        val url = "https://example.invalid/signage"
        for ([enabled, allowed, refreshes] in
            listOf(
                Triple(false, false, false),
                Triple(false, true, false),
                Triple(true, false, true),
                Triple(true, true, true),
            )) {
            settings.refreshOnScreenWake = enabled
            settings.allowRefresh = allowed
            // Apply settings through the same WebView replacement used by the UI.
            navigateToWebViewScreen(controller())
            frames()
            activityController.windowFocusChanged(true)
            val webView = webView()
            loadWithMarker(webView, url)
            screenBroadcast(Intent.ACTION_SCREEN_OFF)
            screenBroadcast(Intent.ACTION_SCREEN_ON)
            frames()
            assertLoadMarker(webView, expected = !refreshes)
            assertEquals(url, shadowOf(webView).lastLoadedUrl)
        }
    }

    @Test
    fun screenWakeCannotRefreshSettingsOrAWebViewReplacedBeforeWake() {
        UserSettings(activity).refreshOnScreenWake = true
        navigateToWebViewScreen(controller())
        frames()
        val before = webView()
        loadWithMarker(before, "https://example.invalid/signage")
        screenBroadcast(Intent.ACTION_SCREEN_OFF)
        controller().navigate(Screen.SettingsWebLifecycle.route)
        frames()
        screenBroadcast(Intent.ACTION_SCREEN_ON)
        frames()
        assertEquals(
            Screen.SettingsWebLifecycle.route,
            controller().currentDestination?.route,
        )
        assertLoadMarker(before, expected = true)

        navigateToWebViewScreen(controller())
        frames()
        val after = webView()
        activityController.windowFocusChanged(true)
        loadWithMarker(after, "https://example.invalid/new-session")
        // A new owner cannot inherit the retired owner's sleep transition.
        screenBroadcast(Intent.ACTION_SCREEN_ON)
        frames()
        assertLoadMarker(after, expected = true)
    }

    private fun httpError(status: Int) =
        WebResourceResponse("text/html", "UTF-8", status, "Error", emptyMap(), null)

    private fun loadWithMarker(webView: WebView, url: String) {
        webView.loadUrl(url, mapOf("X-Initial-Load" to "true"))
        val client = shadowOf(webView).webViewClient
        client.onPageStarted(webView, url, null)
        client.doUpdateVisitedHistory(webView, url, false)
        frames()
    }

    private fun assertLoadMarker(webView: WebView, expected: Boolean) {
        assertEquals(
            expected,
            shadowOf(webView)
                .lastAdditionalHttpHeaders
                ?.containsKey("X-Initial-Load") == true,
        )
    }

    @Suppress(
        "DEPRECATION",
    ) // Control power state and broadcast delivery separately.
    private fun screenBroadcast(action: String) {
        val power = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(power).setIsInteractive(action == Intent.ACTION_SCREEN_ON)
        activity.sendBroadcast(Intent(action))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun stoppingALoadPreventsLaterProgressFromShowingTheBar() {
        val webView = webView()
        val chrome = requireNotNull(webView.webChromeClient)
        val url = "https://example.invalid/signage"
        webView.loadUrl(url)
        webView.webViewClient.onPageStarted(webView, url, null)
        chrome.onProgressChanged(webView, 40)
        frames()
        assertEquals(listOf(0.4f), loadingProgress())

        webView.stopLoading()
        chrome.onProgressChanged(webView, 20)
        frames()
        assertTrue(loadingProgress().isEmpty())
        assertFalse(hasLoadingIcon())
    }

    @Test
    fun theVisibilitySettingStillHidesProgressDuringMainFrameLoads() {
        val settings = UserSettings(activity)
        settings.showLoadingProgressBar = false
        val webView = webView()
        val chrome = requireNotNull(webView.webChromeClient)
        val url = "https://example.invalid/signage"
        webView.loadUrl(url)
        webView.webViewClient.onPageStarted(webView, url, null)
        chrome.onProgressChanged(webView, 40)
        frames()
        assertTrue(loadingProgress().isEmpty())
        // Hiding the linear progress bar does not hide the address-bar spinner.
        assertTrue(hasLoadingIcon())

        settings.showLoadingProgressBar = true
        navigateToWebViewScreen(controller())
        frames()
        val enabledWebView = webView()
        assertNotSame(webView, enabledWebView)
        enabledWebView.loadUrl(url)
        enabledWebView.webViewClient.onPageStarted(enabledWebView, url, null)
        requireNotNull(enabledWebView.webChromeClient)
            .onProgressChanged(enabledWebView, 50)
        frames()
        assertEquals(listOf(0.5f), loadingProgress())
        assertTrue(hasLoadingIcon())
    }

    @Test
    fun directLoadsAndHeaderLoadsApplyDocumentRulesBeforeLoading() {
        documentRules($$"||blocked.example^$doc\n@@||blocked.example/safe$document")
        val webView = webView()
        val before = shadowOf(webView).lastLoadedUrl
        webView.loadUrl("https://blocked.example/")
        assertBlockedDocument(webView, "https://blocked.example/")
        assertEquals(before, shadowOf(webView).lastLoadedUrl)
        webView.loadUrl("https://blocked.example/safe")
        assertEquals("https://blocked.example/safe", shadowOf(webView).lastLoadedUrl)
        webView.loadUrl("https://blocked.example/headers", mapOf("X-Test" to "kept"))
        assertBlockedDocument(webView, "https://blocked.example/headers")
        assertEquals("https://blocked.example/safe", shadowOf(webView).lastLoadedUrl)
        webView.loadUrl("https://allowed.example/", mapOf("X-Test" to "kept"))
        assertEquals(
            mapOf("X-Test" to "kept"),
            shadowOf(webView).lastAdditionalHttpHeaders,
        )
    }

    @Test
    fun appPostUsesPostMethodAndCustomBlockPageWithoutBecomingAGet() {
        documentRules($$"||forms.example^$document,method=POST")
        val url = "https://forms.example/submit"
        val webView = webView()
        webView.loadUrl(url)
        assertEquals(url, shadowOf(webView).lastLoadedUrl)
        UserSettings(activity).customBlockPageHtml =
            "<html>Custom filter block</html>"
        webView.postUrl(url, "name=value".toByteArray())
        assertEquals(
            "<html>Custom filter block</html>",
            shadowOf(webView).lastLoadDataWithBaseURL.data,
        )
        assertEquals(url, shadowOf(webView).lastLoadDataWithBaseURL.baseUrl)
        assertEquals(url, shadowOf(webView).lastLoadedUrl)
    }

    @Implements(className = "android.webkit.WebViewFactory", isInAndroidSdk = false)
    class LegacyWebViewFactory {
        companion object {
            @JvmStatic
            @Implementation
            fun getLoadedPackageInfo() =
                PackageInfo().apply { versionName = "72.0.3626.105" }
        }
    }

    @Test
    @Config(
        sdk =
            [
                Build.VERSION_CODES.LOLLIPOP,
                Build.VERSION_CODES.LOLLIPOP_MR1,
                Build.VERSION_CODES.M,
            ],
        shadows = [LegacyWebViewFactory::class],
    )
    fun affectedLegacyWebViewDistinguishesIframesFromBlockedDocuments() {
        documentRules($$"||blocked.example^$document")
        val webView = webView()
        val callbacks =
            compatCallbacks(shadowOf(webView).webViewClient as WebViewClientCompat)
        assertFalse(WebViewFeature.RECEIVE_HTTP_ERROR in callbacks.supportedFeatures)
        assertTrue(
            WebViewFeature.SHOULD_OVERRIDE_WITH_REDIRECTS in
                callbacks.supportedFeatures,
        )
        val url = "https://blocked.example/page"
        assertFalse(
            callbacks.shouldOverrideUrlLoading(
                webView,
                documentRequest(url, mainFrame = false),
            ),
        )
        assertTrue(callbacks.shouldOverrideUrlLoading(webView, documentRequest(url)))
        assertBlockedDocument(webView, url)
    }

    @Test
    @Config(
        sdk =
            [
                Build.VERSION_CODES.LOLLIPOP,
                Build.VERSION_CODES.LOLLIPOP_MR1,
                Build.VERSION_CODES.M,
            ],
        shadows = [LegacyWebViewFactory::class],
    )
    fun affectedLegacyWebViewRetriesMainFrameConnectionErrorsOnly() {
        UserSettings(activity).refreshOnLoadingErrorIntervalSeconds = 5
        val webView = webView()
        val callbacks =
            compatCallbacks(shadowOf(webView).webViewClient as WebViewClientCompat)
        val url = "https://example.invalid/signage"
        val error =
            requireNotNull(
                BoundaryInterfaceReflectionUtil.createInvocationHandlerFor(
                    object : WebResourceErrorBoundaryInterface {
                        override fun getErrorCode() = -2

                        override fun getDescription() = "Host not found"
                    },
                ),
            )
        loadWithMarker(webView, url)
        for (mainFrame in listOf(false, true)) {
            callbacks.onReceivedError(
                webView,
                documentRequest(url, mainFrame),
                error,
            )
            frames()
            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            frames()
            assertLoadMarker(webView, expected = !mainFrame)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M], shadows = [LegacyWebViewFactory::class])
    fun affectedLegacyWebViewOnMarshmallowStillRetriesFrameworkServerErrors() {
        UserSettings(activity).refreshOnLoadingErrorIntervalSeconds = 5
        val webView = webView()
        val client = shadowOf(webView).webViewClient
        val url = "https://example.invalid/signage"
        loadWithMarker(webView, url)
        client.onReceivedHttpError(webView, documentRequest(url), httpError(503))
        frames()
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        frames()
        assertLoadMarker(webView, expected = false)
    }

    @Test
    @Suppress("DEPRECATION")
    fun nativeNavigationUsesFrameMetadataAndLegacyRequestsAreIntercepted() {
        documentRules($$"||blocked.example^$document\n@@||blocked.example/safe$doc")
        val webView = webView()
        val client = webView.webViewClient
        assertTrue(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://blocked.example/", redirect = true),
            ),
        )
        assertBlockedDocument(webView, "https://blocked.example/")
        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://blocked.example/safe", redirect = true),
            ),
        )
        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://blocked.example/frame", mainFrame = false),
            ),
        )
        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                "https://blocked.example/legacy",
            ),
        )
        val legacy = "https://blocked.example/legacy"
        assertEquals(
            403,
            client
                .shouldInterceptRequest(
                    webView,
                    documentRequest(legacy),
                )!!
                .statusCode,
        )
        assertNull(
            client.shouldInterceptRequest(
                webView,
                documentRequest(legacy, mainFrame = false),
            ),
        )
    }

    @Test
    fun nativeMainFrameInterceptionCoversPostReloadsAndKeepsSubframesSeparate() {
        documentRules($$"||forms.example^$document,method=POST")
        val webView = webView()
        val client = webView.webViewClient
        val url = "https://forms.example/submit"
        webView.loadUrl(url)
        val reloads = shadowOf(webView).reloadInvocations
        webView.reload()
        assertEquals(reloads + 1, shadowOf(webView).reloadInvocations)
        val response =
            client.shouldInterceptRequest(
                webView,
                documentRequest(url, method = "POST"),
            )!!
        assertEquals(403, response.statusCode)
        assertEquals("no-store", response.responseHeaders["Cache-Control"])
        assertTrue(
            response.data
                .bufferedReader()
                .use { it.readText() }
                .contains("URL matches a content blocking filter"),
        )
        assertNull(client.shouldInterceptRequest(webView, documentRequest(url)))
        assertNull(
            client.shouldInterceptRequest(
                webView,
                documentRequest(url, mainFrame = false, method = "POST"),
            ),
        )
    }

    @Test
    fun nativeMainFrameRequestsApplyTheWebsiteBlacklistAndWhitelist() {
        val settings = UserSettings(activity)
        settings.websiteBlacklist = """^https://forms\.example/"""
        settings.websiteWhitelist = """^https://forms\.example/allowed$"""
        navigateToWebViewScreen(controller())
        frames()
        val webView = webView()
        val client = webView.webViewClient
        val blocked = "https://forms.example/submit"

        val response =
            requireNotNull(
                client.shouldInterceptRequest(
                    webView,
                    documentRequest(blocked, method = "POST"),
                ),
            )
        assertEquals(403, response.statusCode)
        assertEquals("no-store", response.responseHeaders["Cache-Control"])
        assertTrue(
            response.data
                .bufferedReader()
                .use { it.readText() }
                .contains("URL matches blacklist"),
        )
        assertNull(
            client.shouldInterceptRequest(
                webView,
                documentRequest("https://forms.example/allowed", method = "POST"),
            ),
        )
        assertNull(
            client.shouldInterceptRequest(
                webView,
                documentRequest(blocked, mainFrame = false),
            ),
        )
    }

    @Test
    fun nativeDocumentBlockingRespectsSilentActionAndGlobalDisable() {
        documentRules($$"||blocked.example^$document")
        val webView = webView()
        val client = webView.webViewClient
        val before = shadowOf(webView).lastLoadDataWithBaseURL
        UserSettings(activity).overrideUrlLoadingBlockAction =
            OverrideUrlLoadingBlockActionOption.PREVENT_NAVIGATION
        assertTrue(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://blocked.example/"),
            ),
        )
        assertEquals(before, shadowOf(webView).lastLoadDataWithBaseURL)
        ContentBlockingService.get(activity).setEnabled(false)
        webView.loadUrl("https://blocked.example/")
        assertEquals("https://blocked.example/", shadowOf(webView).lastLoadedUrl)
        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://blocked.example/next"),
            ),
        )
    }

    @Test
    fun externalPdfWrapperIsCheckedAgainstItsOriginalDocumentUrl() {
        documentRules($$"||blocked.example/report.pdf$doc")
        val source = "https://blocked.example/report.pdf"
        val wrapper =
            "${Constants.PDF_JS_ASSETS_DUMMY_URL}?wk_pdf_url=${Uri.encode(source)}"
        activityController.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(wrapper)))
        frames()
        assertBlockedDocument(webView(), source)
        assertNull(webView().getTag(R.id.pdf_source_token))
    }

    @Test
    fun parameterRemovalCleansAppLoadsAndRetainsHeadersExceptionsAndDisable() {
        documentRules(
            $$"*$removeparam=track\n@@||site.example/safe$removeparam=track",
        )
        val webView = webView()
        val headers = mapOf("X-Test" to "kept")
        webView.loadUrl("https://site.example/?track=1&keep=2#x", headers)
        assertEquals(
            "https://site.example/?keep=2#x",
            shadowOf(webView).lastLoadedUrl,
        )
        assertEquals(headers, shadowOf(webView).lastAdditionalHttpHeaders)
        webView.loadUrl("https://site.example/safe?track=1")
        assertEquals(
            "https://site.example/safe?track=1",
            shadowOf(webView).lastLoadedUrl,
        )
        ContentBlockingService.get(activity).setEnabled(false)
        webView.loadUrl("https://site.example/?track=1")
        assertEquals(
            "https://site.example/?track=1",
            shadowOf(webView).lastLoadedUrl,
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun parameterRemovalReplaysOnlyKnownMainFrameGetCallbacks() {
        documentRules($$"*$removeparam=track")
        val webView = webView()
        val client = webView.webViewClient
        val url = "https://site.example/?track=1&keep=2"
        val headers = mapOf("X-Navigation" to "kept")
        assertTrue(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest(url, redirect = true, headers = headers),
            ),
        )
        assertEquals("https://site.example/?keep=2", shadowOf(webView).lastLoadedUrl)
        assertEquals(headers, shadowOf(webView).lastAdditionalHttpHeaders)
        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest(url, mainFrame = false),
            ),
        )
        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest(url, method = "POST"),
            ),
        )
        assertFalse(client.shouldOverrideUrlLoading(webView, url))
        assertNull(
            client.shouldInterceptRequest(
                webView,
                documentRequest(url, method = "POST"),
            ),
        )
        assertEquals("https://site.example/?keep=2", shadowOf(webView).lastLoadedUrl)
    }

    @Test
    fun parameterRemovalCannotBypassOriginalOrCleanedDocumentBlocks() {
        documentRules(
            $$"*$removeparam=track\n" +
                $$"||blocked.example/?track=$doc\n" +
                $$"|https://cleaned.example/|$doc",
        )
        val webView = webView()
        webView.loadUrl("https://blocked.example/?track=1")
        assertBlockedDocument(webView, "https://blocked.example/?track=1")
        webView.loadUrl("https://cleaned.example/?track=1")
        assertBlockedDocument(webView, "https://cleaned.example/")
        assertTrue(
            webView.webViewClient.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://blocked.example/?track=2"),
            ),
        )
        assertBlockedDocument(webView, "https://blocked.example/?track=2")
    }

    @Test
    fun externalLoadsCleanParametersBeforePdfRoutingAndCheckOriginalUrlPolicy() {
        documentRules($$"*$removeparam=track")
        // Only routing is exercised here: JavaScript stays disabled. The real
        // source fetch and redirect URLs are covered by the HTTP server tests.
        enablePdfRendering()
        val url = "https://site.example/report.pdf?track=1&id=2"
        activityController.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        frames()
        assertEquals(
            "https://site.example/report.pdf?id=2",
            Uri.parse(shadowOf(webView()).lastLoadDataWithBaseURL.baseUrl)
                .getQueryParameter("wk_pdf_url"),
        )
        UserSettings(activity).websiteBlacklist = "track=blocked"
        frames()
        val blocked = "https://site.example/?track=blocked"
        activityController.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(blocked)))
        frames()
        assertEquals(blocked, shadowOf(webView()).lastLoadDataWithBaseURL.baseUrl)
        assertTrue(
            shadowOf(webView())
                .lastLoadDataWithBaseURL
                .data
                .contains("Access Blocked"),
        )
    }

    @Test
    fun pdfSignInUsesNormalNavigationAndCanRetryWithManualRefreshOff() {
        documentRules($$"||blocked.example^$doc")
        enablePdfRendering()
        UserSettings(activity).allowRefresh = false
        val url = "https://site.example/report.pdf"
        activityController.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        frames()
        val webView = webView()
        val shadow = shadowOf(webView)
        val viewer = Uri.parse(shadow.lastLoadDataWithBaseURL.baseUrl)
        val token = requireNotNull(viewer.getQueryParameter("wk_pdf_token"))
        val eventUrl =
            "${Constants.PDF_JS_ASSETS_DUMMY_URL}/pdf_status?wk_pdf_token=$token&event=$PDF_SIGN_IN_EVENT"
        val client = webView.webViewClient

        val signIn =
            client.shouldInterceptRequest(
                webView,
                documentRequest(eventUrl, mainFrame = false),
            )
        assertEquals(200, signIn?.statusCode)
        frames()

        assertEquals(url, shadow.lastLoadedUrl)
        assertNull(webView.getTag(R.id.pdf_source_token))
        assertTrue(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://blocked.example/login", redirect = true),
            ),
        )
        assertFalse(
            client.shouldOverrideUrlLoading(
                webView,
                documentRequest("https://signin.example/login.pdf", redirect = true),
            ),
        )

        // A manual refresh must reload the sign-in page as ordinary web
        // content, not replace the active sign-in with a new PDF viewer.
        UserSettings(activity).allowRefresh = true
        val login = "https://signin.example/login.pdf"
        loadWithMarker(webView, login)
        val listenerField =
            SwipeRefreshLayout::class.java.getDeclaredField("mListener").apply {
                isAccessible = true
            }
        val listener =
            listenerField.get(webView.parent) as SwipeRefreshLayout.OnRefreshListener
        listener.onRefresh()
        frames()
        assertEquals(login, shadow.lastLoadedUrl)
        assertNull(webView.getTag(R.id.pdf_source_token))
        assertLoadMarker(webView, expected = false)
        UserSettings(activity).allowRefresh = false

        val retryLabel = activity.getString(R.string.ui_retry_pdf)
        val retryButton =
            (view.getChildAt(0) as ViewRootForTest)
                .semanticsOwner
                .getAllSemanticsNodes(mergingEnabled = true)
                .first { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any {
                        it.text == retryLabel
                    } == true
                }
        assertTrue(retryButton.config[SemanticsActions.OnClick].action!!.invoke())
        frames()

        val retried = Uri.parse(shadow.lastLoadDataWithBaseURL.baseUrl)
        assertEquals(url, retried.getQueryParameter("wk_pdf_url"))
        assertTrue(retried.getQueryParameter("wk_pdf_token") != token)
    }

    private fun enablePdfRendering() {
        val assets = java.io.File(activity.filesDir, Constants.PDF_JS_ASSETS_DIR)
        assets.mkdirs()
        val version =
            PdfJsManager::class
                .java
                .getDeclaredField("PDF_JS_VERSION")
                .apply { isAccessible = true }
                .get(null) as String
        java.io.File(assets, ".version").writeText(version)
        listOf("pdf.mjs", "pdf.worker.mjs").forEach {
            java.io.File(assets, it).writeText("// Routing test fixture")
        }
        UserSettings(activity).supportPdfRendering = true
        assertTrue(PdfJsManager.areAssetsReady(activity))
        frames()
    }

    private fun documentRules(text: String) {
        val store = FilterListStore(activity)
        store.remove(store.list().map { it.id }.toSet())
        store.importFrom("documents.txt", text.byteInputStream())
        documentRulesInstalled = true
        ContentBlockingService.get(activity).setEnabled(true)
        reloadDocumentRules()
        assertTrue(ContentBlockingService.get(activity).hasActiveRules)
    }

    private fun reloadDocumentRules() = runBlocking {
        val service = ContentBlockingService.get(activity)
        withTimeout(10.seconds) { service.awaitReload(service.reload()) }
    }

    private fun assertBlockedDocument(webView: WebView, url: String) {
        val loaded = shadowOf(webView).lastLoadDataWithBaseURL
        assertEquals(url, loaded.baseUrl)
        assertEquals("text/html", loaded.mimeType)
        assertTrue(loaded.data.contains("URL matches a content blocking filter"))
    }

    private fun documentRequest(
        url: String,
        mainFrame: Boolean = true,
        method: String = "GET",
        redirect: Boolean = false,
        headers: Map<String, String> = emptyMap(),
    ) =
        object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)

            override fun isForMainFrame() = mainFrame

            override fun isRedirect() = redirect

            override fun hasGesture() = true

            override fun getMethod() = method

            override fun getRequestHeaders() = headers
        }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun android6HomeRedirectDoesNotResetHistoryInTheRoutingTask() {
        UserSettings(activity).resetOnLaunch = true
        val history = SystemSettings(activity)
        val pages = listOf(HistoryEntry(url = "https://example.org/previous"))
        history.historyStack = pages
        history.historyIndex = 0
        activityController.pause().stop().destroy()
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        activityController =
            Robolectric.buildActivity(HomeActivity::class.java, home).create()
        attachRestoredActivity()
        activityController.start().resume().visible()
        awaitCondition { shadowOf(activity).peekNextStartedActivity() != null }
        val redirect = shadowOf(activity).nextStartedActivity
        assertEquals(
            Android6KioskActivity::class.java.name,
            redirect.component?.className,
        )
        frames()
        assertEquals(pages, history.historyStack)
        assertTrue(mountedWebViews().isEmpty())

        activityController.pause().stop().start().resume().visible()
        awaitCondition { mountedWebViews().size == 1 }
        assertEquals(pages, history.historyStack)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun android6RoutingTaskDoesNotOpenAPageBeforeThePrivateTaskTakesOver() {
        val link = Uri.parse("https://example.org/meeting")
        UserSettings(activity).lockOnLaunch = true
        activityController.pause().stop().destroy()
        activityController =
            Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent(Intent.ACTION_VIEW, link),
                )
                .create()
        attachRestoredActivity()
        activityController.start().resume().visible()
        awaitCondition { shadowOf(activity).peekNextStartedActivity() != null }
        val redirect = shadowOf(activity).nextStartedActivity
        assertEquals(
            Android6KioskActivity::class.java.name,
            redirect.component?.className,
        )
        // Starting another task is asynchronous. Frames can still arrive
        // before the current activity receives onPause.
        frames()
        assertTrue(
            "The browser rendered before the kiosk locked",
            mountedWebViews().isEmpty(),
        )
        activityController.pause().stop().start().resume().visible()
        awaitCondition { mountedWebViews().size == 1 }
        assertEquals("about:blank", shadowOf(webView()).lastLoadedUrl)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.M],
        shadows = [BlockingRestrictionsShadow::class, ShadowOsWithRename::class],
    )
    fun android6LockedDocumentIsImportedOnceByTheVisibleKiosk() {
        val uri = Uri.parse("content://test.import/plan.txt")
        val text = "Shared during the Android 6 lock redirect"
        val reads = AtomicInteger()
        shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) {
            reads.incrementAndGet()
            ByteArrayInputStream(text.toByteArray())
        }
        UserSettings(activity).lockOnLaunch = true
        activityController.pause().stop().destroy()
        val release = CountDownLatch(1)
        try {
            BlockingRestrictionsShadow.onRead = {
                check(release.await(15, TimeUnit.SECONDS))
                Bundle()
            }
            val launch = Intent(Intent.ACTION_VIEW, uri)
            activityController =
                Robolectric.buildActivity(MainActivity::class.java, launch).create()
            attachRestoredActivity()
            activityController.start().resume().visible()
            frames()
            assertFalse(activity.launchLockReady)
            assertEquals(0, reads.get())
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
        }

        awaitCondition { shadowOf(activity).peekNextStartedActivity() != null }
        val redirect = shadowOf(activity).nextStartedActivity
        assertEquals(0, reads.get())
        activityController.pause().stop().destroy()
        activityController =
            Robolectric.buildActivity(Android6KioskActivity::class.java, redirect)
                .create()
        attachRestoredActivity()
        activityController.start().resume().visible()
        awaitCondition { mountedWebViews().size == 1 }
        val link = Uri.parse(shadowOf(webView()).lastLoadedUrl)
        assertEquals(text, link.resolveLocalFileLink(activity)?.readText())
        assertEquals(1, reads.get())
        activity.stopLockTask()
    }

    @Test
    fun newerLinkSupersedesPendingAttachment() {
        val target = "https://example.invalid/newer"
        checkPendingAttachment(Intent(Intent.ACTION_VIEW, Uri.parse(target)), target)
    }

    @Test
    fun enabledHomeSupersedesPendingAttachment() {
        val settings =
            UserSettings(activity).apply {
                allowGoHome = true
                homeUrl = "https://example.invalid/home"
            }
        checkPendingAttachment(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            settings.homeUrl,
        )
    }

    private fun checkPendingAttachment(next: Intent, expected: String) {
        val uri = Uri.parse("content://test.import/incoming.pdf")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) {
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                override fun close() {
                    super.close()
                    closed.countDown()
                }
            }
        }
        try {
            activityController.newIntent(Intent(Intent.ACTION_VIEW, uri))
            awaitCondition { entered.count == 0L }
            assertTrue(mountedWebViews().isEmpty())
            activityController.newIntent(next)
            // HOME needs an asynchronous policy check before replacing the upload.
            awaitCondition { mountedWebViews().size == 1 }
            assertEquals(expected, shadowOf(webView()).lastLoadedUrl)
        } finally {
            release.countDown()
        }
        awaitCondition { closed.count == 0L }
        assertEquals(expected, shadowOf(webView()).lastLoadedUrl)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class, ShadowOsWithRename::class])
    fun homeCannotOpenAnImportedFileWhileItsPolicyReadIsPending() {
        checkHomeDuringImport(coldLaunch = false, allowHome = true)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class, ShadowOsWithRename::class])
    fun disabledHomeOpensTheCompletedImportOnlyAfterThePolicyRead() {
        checkHomeDuringImport(coldLaunch = false, allowHome = false)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class, ShadowOsWithRename::class])
    fun enabledHomeSupersedesAnInFlightLaunchImport() {
        checkHomeDuringImport(coldLaunch = true, allowHome = true)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class, ShadowOsWithRename::class])
    fun disabledHomeDoesNotRestartAnInFlightLaunchImport() {
        checkHomeDuringImport(coldLaunch = true, allowHome = false)
    }

    private fun checkHomeDuringImport(coldLaunch: Boolean, allowHome: Boolean) {
        val homePage = "https://example.invalid/home"
        UserSettings(activity).apply {
            allowGoHome = allowHome
            homeUrl = homePage
        }
        val uri = Uri.parse("content://test.import/once.txt")
        val reads = AtomicInteger()
        val release = CountDownLatch(1)
        val text = "A single document"
        shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) {
            reads.incrementAndGet()
            check(release.await(15, TimeUnit.SECONDS))
            ByteArrayInputStream(text.toByteArray())
        }
        try {
            val document = Intent(Intent.ACTION_VIEW, uri)
            if (coldLaunch) {
                activityController.pause().stop().destroy()
                activityController =
                    Robolectric.buildActivity(MainActivity::class.java, document)
                        .create()
                attachRestoredActivity()
                activityController.start().resume().visible()
            } else {
                activityController.newIntent(document)
            }
            awaitCondition { reads.get() == 1 && loadingProgress().isNotEmpty() }
            assertTrue(mountedWebViews().isEmpty())
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            whileHomePolicyIsPending(home) {
                if (!coldLaunch) {
                    // Let a warm import finish first. On a cold launch keep
                    // the provider open until the HOME decision arrives.
                    release.countDown()
                    awaitCondition {
                        mountedWebViews().isNotEmpty() || loadingProgress().isEmpty()
                    }
                }
                assertTrue(
                    "The attachment must not load before HOME is resolved",
                    mountedWebViews().isEmpty(),
                )
            }
            awaitCondition { ManagedRestrictions.get(activity).isCurrent }
        } finally {
            release.countDown()
        }
        awaitCondition { mountedWebViews().size == 1 }
        assertEquals("A shared document may only be readable once", 1, reads.get())
        val loaded = shadowOf(webView()).lastLoadedUrl
        if (allowHome) {
            assertEquals(homePage, loaded)
        } else {
            assertEquals(
                text,
                Uri.parse(loaded).resolveLocalFileLink(activity)?.readText(),
            )
        }
    }

    @Test
    fun externalLinkDuringSettingsRestorationOpensOnceWhenWebViewIsReady() {
        val link = "https://example.invalid/next"
        restoreSettingsWith(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        assertEquals(link, shadowOf(webView()).lastLoadedUrl)
    }

    @Config(shadows = [ShadowOsWithRename::class])
    @Test
    fun attachmentDuringSettingsRestorationOpensTheImportedFile() {
        val uri = Uri.parse("content://test.import/incoming.txt")
        val text = "Shared during startup"
        shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) {
            ByteArrayInputStream(text.toByteArray())
        }
        restoreSettingsWith(Intent(Intent.ACTION_VIEW, uri))
        val link = Uri.parse(shadowOf(webView()).lastLoadedUrl)
        assertEquals(
            "Loaded $link",
            text,
            link.resolveLocalFileLink(activity)?.readText(),
        )
    }

    @Test
    fun homeDuringSettingsRestorationOpensWhenWebViewIsReady() {
        val settings =
            UserSettings(activity).apply {
                allowGoHome = true
                homeUrl = "https://example.invalid/home"
            }
        restoreSettingsWith(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
        )
        assertEquals(settings.homeUrl, shadowOf(webView()).lastLoadedUrl)
    }

    @Test
    fun disabledHomeDuringSettingsRestorationKeepsSettingsOpen() {
        UserSettings(activity).allowGoHome = false
        restoreSettingsWith(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            expectedRoute = Screen.Settings.route,
        )
    }

    private fun restoreSettingsWith(
        intent: Intent,
        expectedRoute: String = Screen.WebView.route,
    ) {
        controller().navigate(Screen.Settings.route)
        frames()
        assertEquals(Screen.Settings.route, controller().currentDestination?.route)
        // Android can redeliver a launch to a restored task before the first
        // frame has installed the navigation graph.
        val state = Bundle()
        activityController.pause().saveInstanceState(state).stop().destroy()
        activityController =
            Robolectric.buildActivity(MainActivity::class.java).create(state)
        attachRestoredActivity()
        activityController
            .start()
            .restoreInstanceState(state)
            .newIntent(intent)
            .resume()
            .visible()
        awaitCondition { controller().currentBackStackEntry != null }
        repeat(3) { frames() }
        assertEquals(expectedRoute, controller().currentDestination?.route)
        assertNull(activity.consumeWebViewStartUrl())
    }

    @Test
    fun acceptedExternalUrlRecreatesTheWebViewAndLoadsTheNewTarget() {
        val before = webView()
        val url = "https://example.invalid/external?revision=2"
        activityController.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        frames()
        val after = webView()

        assertNotSame(before, after)
        assertTrue(
            "replaced WebView must be destroyed",
            shadowOf(before).wasDestroyCalled(),
        )
        assertEquals(url, shadowOf(after).lastLoadedUrl)
        assertEquals("", SystemSettings(activity).intentUrl)
    }

    @Config(shadows = [BlockingRestrictionsShadow::class])
    @Test
    fun homeCannotClearHistoryWhileTheResumeReadIsDisablingIt() {
        val store = ManagedRestrictions.get(activity)
        runBlocking { store.awaitCurrent() }
        UserSettings(activity).apply {
            allowGoHome = true
            clearHistoryOnHome = true
        }
        val history = SystemSettings(activity)
        val pages = listOf(HistoryEntry(url = "https://example.invalid/previous"))
        history.historyStack = pages
        history.historyIndex = 0
        val before = webView()
        val release = CountDownLatch(1)
        try {
            activityController.pause()
            BlockingRestrictionsShadow.onRead = {
                check(release.await(10, TimeUnit.SECONDS))
                Bundle().apply {
                    putBoolean(UserSettingsKeys.WebBrowsing.ALLOW_GO_HOME, false)
                }
            }
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            activityController.newIntent(home).resume()
            assertFalse(store.isCurrent)
            frames()
            assertEquals(pages, history.historyStack)
            assertSame(before, webView())
            release.countDown()
            awaitCondition { store.isCurrent && !UserSettings(activity).allowGoHome }
            assertEquals(pages, history.historyStack)
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
        }
    }

    @Test
    fun androidHomeClearsHistoryOnlyWhenClearHistoryOnHomeIsEnabled() {
        checkAndroidHomeHistory(holdRefresh = false)
    }

    @Config(shadows = [BlockingRestrictionsShadow::class])
    @Test
    fun resumedAndroidHomeWaitsForPolicyBeforeChangingPageOrHistory() {
        checkAndroidHomeHistory(holdRefresh = true)
    }

    private fun checkAndroidHomeHistory(holdRefresh: Boolean) {
        val settings = UserSettings(activity)
        val history = SystemSettings(activity)
        val pages =
            listOf(
                HistoryEntry(url = "https://example.invalid/private"),
                HistoryEntry(url = "https://example.invalid/previous"),
            )
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)

        for (clearOnHome in listOf(false, true)) {
            settings.clearHistoryOnHome = clearOnHome
            history.historyStack = pages
            history.historyIndex = pages.lastIndex
            val before = webView()

            if (holdRefresh) {
                whileHomePolicyIsPending(home) {
                    assertSame(before, webView())
                    assertEquals(pages, history.historyStack)
                    assertEquals(pages.lastIndex, history.historyIndex)
                }
            } else {
                activityController.newIntent(home)
            }

            // Compose frames can finish before the HOME policy read returns.
            // Wait for the replacement to mount even when no read is held.
            awaitCondition {
                val mounted = mountedWebViews().singleOrNull()
                mounted != null && mounted !== before
            }

            val after = webView()
            assertNotSame(before, after)
            assertEquals(settings.homeUrl, shadowOf(after).lastLoadedUrl)
            val expectedHistory =
                if (clearOnHome) {
                    emptyList()
                } else {
                    pages
                }
            assertEquals(expectedHistory, history.historyStack)
            assertEquals(expectedHistory.lastIndex, history.historyIndex)
        }
    }

    private fun whileHomePolicyIsPending(home: Intent, checkPending: () -> Unit) {
        val store = ManagedRestrictions.get(activity)
        awaitCondition { store.isCurrent }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            Bundle()
        }
        try {
            activityController.newIntent(home)
            awaitCondition { entered.count == 0L }
            assertFalse(store.isCurrent)
            checkPending()
        } finally {
            BlockingRestrictionsShadow.onRead = null
            release.countDown()
        }
    }

    @Test
    fun resetOnLaunchPreservesHistoryWhenReturningToTheWebView() {
        UserSettings(activity).resetOnLaunch = true
        val history = SystemSettings(activity)
        val pages =
            listOf(
                HistoryEntry(url = "https://example.invalid/one"),
                HistoryEntry(url = "https://example.invalid/two"),
            )
        history.historyStack = pages
        history.historyIndex = pages.lastIndex
        val before = webView()

        navigateToWebViewScreen(controller())
        frames()

        val after = webView()
        assertNotSame(before, after)
        assertEquals(pages.last().url, shadowOf(after).lastLoadedUrl)
        assertEquals(pages, history.historyStack)
        assertEquals(pages.lastIndex, history.historyIndex)
    }

    @Test
    fun resetOnLaunchClearsHistoryAndOpensHomeAfterClosingAndReopening() {
        val settings = UserSettings(activity).apply { resetOnLaunch = true }
        val history = SystemSettings(activity)
        history.historyStack =
            listOf(HistoryEntry(url = "https://example.invalid/previous"))
        history.historyIndex = 0

        activityController.pause().stop().destroy()
        view.disposeComposition()
        recomposer.cancel()
        scope.cancel()
        clock = BroadcastFrameClock()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        frameNanos = 0L
        launchMainActivity()

        assertEquals(settings.homeUrl, shadowOf(webView()).lastLoadedUrl)
        assertTrue(history.historyStack.isEmpty())
    }

    @Test
    fun appliedRemoteSettingsRecreateWebViewAndApplyItsUpdatedConfiguration() {
        val before = webView()
        assertTrue(!before.settings.javaScriptEnabled)
        UserSettings(activity).enableJavaScript = true
        // The process-wide flow dispatches asynchronously; wait for the activity
        // collector
        // before emitting rather than relying on frame scheduling order in the full
        // suite.
        awaitCondition {
            (RemoteMessageManager.settingsAppliedFlow as MutableSharedFlow<*>)
                .subscriptionCount
                .value > 0
        }
        RemoteMessageManager.emitSettingsApplied(
            InboundSettingsMessage(reloadActivity = true),
            Source.MQTT,
        )
        awaitCondition { webView() !== before }
        val after = webView()

        assertNotSame(before, after)
        assertTrue(
            "old WebView must be destroyed after settings reload",
            shadowOf(before).wasDestroyCalled(),
        )
        assertTrue(
            "reloaded settings must reach the replacement WebView",
            after.settings.javaScriptEnabled,
        )
        assertTrue(
            "the new WebView must remain in the view hierarchy",
            after.parent != null,
        )
    }

    @Test
    fun lateCallbacksFromRetiredWebViewCannotChangeCurrentHistory() {
        val before = webView()
        val oldClient = before.webViewClient
        val oldChrome = before.webChromeClient
        val currentUrl = "https://example.invalid/new-session"
        activityController.newIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl)),
        )
        frames()
        val after = webView()
        assertNotSame(before, after)
        assertTrue(
            "retired WebView must be destroyed",
            shadowOf(before).wasDestroyCalled(),
        )
        assertEquals(currentUrl, shadowOf(after).lastLoadedUrl)

        val settings = SystemSettings(activity)
        val currentHistory = listOf(HistoryEntry(url = currentUrl))
        settings.historyStack = currentHistory
        settings.historyIndex = 0
        after.webViewClient.onPageStarted(after, currentUrl, null)
        requireNotNull(after.webChromeClient).onProgressChanged(after, 40)
        oldClient.onPageStarted(before, "https://example.invalid/retired", null)
        oldClient.doUpdateVisitedHistory(
            before,
            "https://example.invalid/retired",
            false,
        )
        oldClient.onPageFinished(before, "https://example.invalid/retired")
        oldClient.onReceivedHttpError(
            before,
            documentRequest("https://example.invalid/retired"),
            httpError(503),
        )
        oldChrome?.onProgressChanged(before, 5)
        frames()

        assertEquals(currentHistory, settings.historyStack)
        assertEquals(0, settings.historyIndex)
        assertEquals(currentUrl, shadowOf(after).lastLoadedUrl)
        assertEquals(listOf(0.4f), loadingProgress())
    }

    @Test
    fun outgoingPageCannotRestoreHistoryWhileInactivityResetWaitsForRoom() {
        val privateUrl = "https://example.invalid/private"
        val homeUrl = "https://example.invalid/home"
        UserSettings(activity).apply {
            this.homeUrl = homeUrl
            resetOnInactivitySeconds = Constants.MIN_INACTIVITY_TIMEOUT_SECONDS
        }
        activityController.newIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse(privateUrl)),
        )
        frames()
        val webView = webView()
        val client = webView.webViewClient
        val settings = SystemSettings(activity)
        client.onPageStarted(webView, privateUrl, null)
        client.doUpdateVisitedHistory(webView, privateUrl, false)
        client.onPageFinished(webView, privateUrl)
        assertEquals(privateUrl, settings.currentUrl)

        withPausedHistoryWorker {
            // The countdown runs on the Android looper, but the elapsed-idle
            // check uses wall time.
            val interactionField =
                UserInteractionStateSingleton::class
                    .java
                    .getDeclaredField("_lastInteraction")
                    .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val lastInteraction =
                interactionField.get(UserInteractionStateSingleton)
                    as MutableStateFlow<Long>
            lastInteraction.value =
                System.currentTimeMillis() -
                    TimeUnit.SECONDS.toMillis(
                        Constants.MIN_INACTIVITY_TIMEOUT_SECONDS.toLong(),
                    )
            frames()
            shadowOf(Looper.getMainLooper())
                .idleFor(
                    Constants.INACTIVITY_COUNTDOWN_SECONDS + 2L,
                    TimeUnit.SECONDS,
                )
            assertEquals("", settings.currentUrl)
            assertEquals(privateUrl, shadowOf(webView).lastLoadedUrl)

            client.doUpdateVisitedHistory(webView, privateUrl, false)
            assertEquals("", settings.currentUrl)
        }

        frames()
        assertEquals(homeUrl, shadowOf(webView).lastLoadedUrl)
        client.onPageStarted(webView, homeUrl, null)
        client.doUpdateVisitedHistory(webView, homeUrl, false)
        client.onPageFinished(webView, homeUrl)
        assertEquals(listOf(homeUrl), settings.historyStack.map { it.url })
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun mqttBackSurvivesResumeDuringHistoryLookup() {
        checkRemoteNavigation(Source.MQTT, back = true)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun mqttForwardSurvivesResumeDuringHistoryLookup() {
        checkRemoteNavigation(Source.MQTT, back = false)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun unifiedPushBackSurvivesResumeDuringHistoryLookup() {
        checkRemoteNavigation(Source.UNIFIEDPUSH, back = true)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun unifiedPushForwardSurvivesResumeDuringHistoryLookup() {
        checkRemoteNavigation(Source.UNIFIEDPUSH, back = false)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun remoteBackCannotNavigateAfterPushIsDisabledDuringHistoryLookup() {
        checkRemoteNavigation(Source.UNIFIEDPUSH, back = true, disable = true)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun remoteForwardCannotOverrideANewerLoadWhileWaitingForSettings() {
        checkRemoteNavigation(Source.MQTT, back = false, supersede = true)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun localLockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(null, "lock")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun mqttLockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(Source.MQTT, "lock")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun unifiedPushLockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(Source.UNIFIEDPUSH, "lock")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun localUnlockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(null, "unlock")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun mqttUnlockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(Source.MQTT, "unlock")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun unifiedPushUnlockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(Source.UNIFIEDPUSH, "unlock")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun mqttDeviceLockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(Source.MQTT, "lock_device")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun unifiedPushDeviceLockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(Source.UNIFIEDPUSH, "lock_device")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun localLockedAppLaunchSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(null, "launch_package")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun mqttLockedAppLaunchSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(Source.MQTT, "launch_package")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun unifiedPushLockedAppLaunchSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(Source.UNIFIEDPUSH, "launch_package")
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun authenticatedUnlockSurvivesRefreshDuringPolicyRead() {
        checkKioskActionDuringRefresh(null, "unlock", authenticate = true)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun localLockSurvivesRefreshDuringFeaturePreparation() {
        checkKioskActionDuringRefresh(null, "lock", interruptRead = 2)
    }

    @Suppress(
        "DEPRECATION",
    ) // Robolectric exposes the per-activity lock flag only here.
    private fun checkKioskActionDuringRefresh(
        source: Source?,
        command: String,
        authenticate: Boolean = false,
        interruptRead: Int = 1,
    ) {
        val app = activity.application
        val preferences = UserSettings(app)
        val dpm = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        val player = ComponentName("example.player", "example.player.LaunchActivity")
        shadowOf(app.packageManager).apply {
            addActivityIfNotPresent(player).exported = true
            addIntentFilterForActivity(
                player,
                IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    addCategory(Intent.CATEGORY_DEFAULT)
                },
            )
        }
        shadowOf(dpm).setDeviceOwner(admin)
        dpm.setLockTaskPackages(admin, arrayOf(app.packageName, player.packageName))
        preferences.lockTaskFeatureHome = true
        awaitMainThreadResult {
            ManagedRestrictions.get(app).awaitCurrent()
            DeviceOwnerManager.init(app)
        }
        val broker =
            if (source == Source.MQTT) {
                LoopbackMqttBroker()
            } else {
                null
            }
        val locks = AtomicInteger()
        BlockingOwnerShadow.onDeviceLock = { locks.incrementAndGet() }
        try {
            val connection = connectCommandBroker(broker)
            if (command == "unlock" || command == "launch_package") {
                activity.startLockTask()
                shadowOf(app.getSystemService(ActivityManager::class.java))
                    .setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_LOCKED)
            }
            val action =
                duringOwnerRefresh(
                    app,
                    interruptRead,
                    whilePending = {
                        assertEquals(0, locks.get())
                        assertNull(shadowOf(app).peekNextStartedActivity())
                        assertEquals(
                            command == "unlock" || command == "launch_package",
                            shadowOf(activity).isLockTask,
                        )
                    },
                ) {
                    if (source == null) {
                        startLocalKioskAction(
                            command,
                            player.packageName,
                            authenticate,
                        )
                    } else {
                        val completed =
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                RemoteMessageManager.commandsFlow.first {
                                    it.source == source &&
                                        it.message.messageId == "policy"
                                }
                            }
                        val payload =
                            JSONObject()
                                .put("messageId", "policy")
                                .put("command", command)
                                .put("interact", false)
                        if (command == "launch_package") {
                            payload.put(
                                "data",
                                JSONObject().put("packageName", player.packageName),
                            )
                        }
                        sendRemoteCommand(connection, payload)
                        completed
                    }
                }
            awaitCondition { action.isCompleted }
            assertFalse(action.isCancelled)
            when (command) {
                "lock" -> {
                    assertTrue(shadowOf(activity).isLockTask)
                    val home = DevicePolicyManager.LOCK_TASK_FEATURE_HOME
                    assertEquals(home, dpm.getLockTaskFeatures(admin) and home)
                }
                "unlock" -> assertFalse(shadowOf(activity).isLockTask)
                "lock_device" -> assertEquals(1, locks.get())
                "launch_package" -> {
                    assertEquals(
                        player,
                        shadowOf(app).nextStartedActivity?.component,
                    )
                    assertNull(shadowOf(app).nextStartedActivity)
                }
            }
        } finally {
            BlockingOwnerShadow.onDeviceLock = null
            if (broker != null) {
                MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
                broker.close()
            }
        }
    }

    private fun startLocalKioskAction(
        command: String,
        packageName: String,
        authenticate: Boolean,
    ): Job {
        val preferences = UserSettings(activity)
        return when (command) {
            "lock" ->
                scope.requestManualLock(activity, activity::isApplicationEventHost)
            "launch_package" ->
                scope.launch { openPackageAsync(activity, packageName) }
            "unlock" ->
                if (authenticate) {
                    preferences.unlockAuthRequirement =
                        UnlockAuthRequirementOption.REQUIRE
                    preferences.customAuthPassword = "test-password"
                    AuthenticationManager.showUnlockAuthenticationPrompt(
                        "Unlock",
                        "Unlock",
                    )
                    AuthenticationManager.customAuthSuccess(
                        AuthenticationManager.customAuthRequest.value,
                    )
                    assertTrue(AuthenticationManager.hasValidSession())
                    checkNotNull(activity.completePendingUnlockAuthentication())
                } else {
                    preferences.unlockAuthRequirement =
                        UnlockAuthRequirementOption.OFF
                    scope.launch { unlockWithAuthIfRequiredAsync(activity) }
                }
            else -> error(command)
        }
    }

    private fun connectCommandBroker(
        broker: LoopbackMqttBroker?,
    ): LoopbackMqttBroker.Connection? {
        val app = activity.application
        return broker?.let {
            UserSettings(app).apply {
                mqttUseForegroundService = false
                mqttServerHost = "127.0.0.1"
                mqttServerPort = it.port
                mqttClientId = "webview-navigation"
                mqttUseTls = false
                mqttUseWebSocket = false
                mqttAutomaticReconnect = false
                mqttSubscribeCommandTopic = "test/navigation"
                mqttEnabled = true
            }
            MqttManager.connect(app)
            it.awaitConnection().also { socket ->
                socket.acknowledgeConnect()
                awaitCondition { "test/navigation" in socket.subscriptions }
            }
        }
    }

    private fun sendRemoteCommand(
        connection: LoopbackMqttBroker.Connection?,
        payload: JSONObject,
    ) {
        val app = activity.application
        val preferences = UserSettings(app)
        if (connection != null) {
            connection.publish("test/navigation", payload.toString())
        } else {
            preferences.unifiedPushEnabled = true
            preferences.unifiedPushInstance = "navigation"
            payload.put("type", "command")
            runBlocking {
                UnifiedPushManager.handleMessage(
                    app,
                    PushMessage(
                        payload.toString().toByteArray(),
                        decrypted = true,
                    ),
                    "navigation",
                )
            }
        }
    }

    private fun checkRemoteNavigation(
        source: Source,
        back: Boolean,
        disable: Boolean = false,
        supersede: Boolean = false,
    ) {
        val app = activity.application
        val preferences = UserSettings(app)
        val settings = SystemSettings(app)
        val view = webView()
        val pages = listOf("https://example.invalid/a", "https://example.invalid/b")
        val start =
            if (back) {
                1
            } else {
                0
            }
        val target = 1 - start
        view.loadUrl(pages[start])
        view.webViewClient.onPageStarted(view, pages[start], null)
        view.webViewClient.onPageFinished(view, pages[start])
        settings.historyStack = pages.map { HistoryEntry(url = it) }
        settings.historyIndex = start
        frames()
        assertEquals(pages[start], settings.currentUrl)
        val broker =
            if (source == Source.MQTT) {
                LoopbackMqttBroker()
            } else {
                null
            }
        val release = CountDownLatch(1)
        val completed =
            scope.async(start = CoroutineStart.UNDISPATCHED) {
                RemoteMessageManager.commandsFlow.first {
                    it.message.messageId == "navigate"
                }
            }
        try {
            val connection = connectCommandBroker(broker)
            val payload =
                JSONObject()
                    .put("messageId", "navigate")
                    .put(
                        "command",
                        if (back) {
                            "go_back"
                        } else {
                            "go_forward"
                        },
                    )
                    .put("interact", false)
            withPausedHistoryWorker { queued ->
                sendRemoteCommand(connection, payload)
                awaitCondition { queued.isNotEmpty() }
                assertFalse(completed.isCompleted)
                activityController.pause()
                BlockingRestrictionsShadow.onRead = {
                    check(release.await(10, TimeUnit.SECONDS))
                    Bundle()
                }
                activityController.resume()
                assertFalse(ManagedRestrictions.get(app).isCurrent)
            }
            // The lookup returned while the unchanged settings read is pending.
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(completed.isCompleted)
            assertEquals(start, settings.historyIndex)
            if (disable) {
                preferences.unifiedPushEnabled = false
            }
            if (supersede) {
                settings.history.onLoadStarted()
            }
            release.countDown()
            awaitCondition { completed.isCompleted }
            assertEquals(source, runBlocking { completed.await() }.source)
            assertSame(view, webView())
            val expected =
                if (disable || supersede) {
                    start
                } else {
                    target
                }
            assertEquals(pages[expected], shadowOf(view).lastLoadedUrl)
            assertEquals(pages[expected], settings.currentUrl)
            assertEquals(expected, settings.historyIndex)
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
            completed.cancel()
            if (broker != null) {
                MqttManager.disconnect(DisconnectCause.USER_INITIATED_DISCONNECT)
                broker.close()
            }
        }
    }

    @Test
    @Config(shadows = [CompletedProgressWebView::class])
    fun untrackedMainFramePageStartSupersedesPendingTraversal() {
        val previous = "https://example.invalid/previous"
        val current = "https://example.invalid/current"
        val settings = SystemSettings(activity)
        settings.historyStack =
            listOf(HistoryEntry(url = previous), HistoryEntry(url = current))
        settings.historyIndex = 1
        val webView = webView()
        val client = webView.webViewClient
        webView.loadUrl(current)
        assertEquals(0, webView.progress)
        client.onPageStarted(webView, current, null)
        (shadowOf(webView) as CompletedProgressWebView).reportedProgress = 100
        assertEquals(100, webView.progress)
        client.onPageFinished(webView, current)

        val loads = mutableListOf<String>()
        val selection = withPausedHistoryWorker {
            val pending = WebViewNavigation.goBackAsync(loads::add, settings)
            assertFalse(pending.isCompleted)
            client.onPageStarted(
                webView,
                "https://example.invalid/form-result",
                null,
            )
            pending
        }

        assertTrue(selection.isCompleted)
        assertTrue(loads.isEmpty())
        assertEquals(current, settings.currentUrl)
    }

    @Test
    @Suppress("DEPRECATION")
    fun legacyMainFrameOverrideSupersedesPendingTraversalDuringALoad() {
        val previous = "https://example.invalid/previous"
        val current = "https://example.invalid/current"
        val settings = SystemSettings(activity)
        settings.historyStack =
            listOf(HistoryEntry(url = previous), HistoryEntry(url = current))
        settings.historyIndex = 1
        val webView = webView()
        webView.loadUrl(current)

        val loads = mutableListOf<String>()
        val selection = withPausedHistoryWorker {
            val pending = WebViewNavigation.goBackAsync(loads::add, settings)
            assertFalse(pending.isCompleted)
            assertFalse(
                webView.webViewClient.shouldOverrideUrlLoading(
                    webView,
                    "https://example.invalid/new-link",
                ),
            )
            pending
        }

        assertTrue(selection.isCompleted)
        assertTrue(loads.isEmpty())
        assertEquals(current, settings.currentUrl)
    }

    @Implements(WebView::class)
    class CompletedProgressWebView : ShadowWebView() {
        var reportedProgress = 0

        @Suppress("unused") @Implementation fun getProgress(): Int = reportedProgress
    }

    private fun <T> withPausedHistoryWorker(action: (ArrayDeque<Runnable>) -> T): T {
        val application =
            RuntimeEnvironment.getApplication() as HistoryTestApplication
        val queued = ArrayDeque<Runnable>()
        val previous = application.historyWorker
        application.historyWorker = Executor(queued::addLast)
        return try {
            action(queued)
        } finally {
            application.historyWorker = previous
            while (queued.isNotEmpty()) {
                queued.removeFirst().run()
            }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    @Test
    fun recreatingActivityRemountsItsWebViewAndRetainsNavigationState() {
        val before = webView()
        activityController.newIntent(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/restore")),
        )
        frames()
        val loaded = webView()
        assertNotSame(before, loaded)
        val oldEntry = controller().getBackStackEntry(Screen.WebView.route)
        assertEquals(
            1,
            oldEntry.savedStateHandle.get<Int>(WEBVIEW_RECREATION_REQUEST_KEY),
        )
        // recreate() attaches the window before it returns. Use the test clock
        // from the first frame so Robolectric can idle during startup animations.
        val oldView = view
        activityController =
            WindowRecomposerPolicy.withFactory({ recomposer }) {
                activityController.recreate()
            }
        oldView.disposeComposition()
        activity = activityController.get()
        view =
            activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                as ComposeView
        frames()

        val restored = webView()
        assertNotSame(loaded, restored)
        assertTrue(restored.parent != null)
        assertEquals("", SystemSettings(activity).intentUrl)
        val restoredController = controller()
        val restoredEntry =
            restoredController.getBackStackEntry(Screen.WebView.route)
        assertEquals(
            Screen.WebView.route,
            restoredController.currentDestination?.route,
        )
        assertEquals(
            1,
            restoredController.currentBackStack.value.count {
                it.destination.route == Screen.WebView.route
            },
        )
        val priorRefreshCount =
            restoredEntry.savedStateHandle.get<Int>(WEBVIEW_RECREATION_REQUEST_KEY)
                ?: 0
        navigateToWebViewScreen(restoredController)
        frames()
        assertEquals(
            priorRefreshCount + 1,
            restoredEntry.savedStateHandle.get<Int>(WEBVIEW_RECREATION_REQUEST_KEY),
        )
    }

    private fun controller(): NavHostController =
        MainActivity::class
            .java
            .getDeclaredField("navController")
            .apply { isAccessible = true }
            .get(activity) as NavHostController

    private fun attachRestoredActivity() {
        view.disposeComposition()
        recomposer.cancel()
        scope.cancel()
        activity = activityController.get()
        view =
            activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                as ComposeView
        clock = BroadcastFrameClock()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        frameNanos = 0L
        attachRecomposer()
    }

    private fun attachRecomposer() {
        recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view.setParentCompositionContext(recomposer)
    }

    private fun webView(): WebView {
        val found = mountedWebViews()
        assertEquals("expected exactly one mounted WebView", 1, found.size)
        return found.single()
    }

    private fun mountedWebViews(): List<WebView> {
        val found = mutableListOf<WebView>()
        fun collect(view: View) {
            if (view is WebView) {
                found.add(view)
            }
            if (view is ViewGroup) {
                (0 until view.childCount).forEach { collect(view.getChildAt(it)) }
            }
        }
        collect(view)
        return found
    }

    private fun loadingProgress(): List<Float> {
        val progress = mutableListOf<Float>()
        fun collect(view: View) {
            if (view is ViewRootForTest) {
                view.semanticsOwner
                    .getAllSemanticsNodes(mergingEnabled = true)
                    .mapNotNullTo(progress) {
                        it.config
                            .getOrNull(SemanticsProperties.ProgressBarRangeInfo)
                            ?.takeIf { info ->
                                info.range.endInclusive > info.range.start
                            }
                            ?.current
                    }
            }
            if (view is ViewGroup) {
                (0 until view.childCount).forEach { collect(view.getChildAt(it)) }
            }
        }
        collect(view)
        return progress
    }

    private fun hasLoadingIcon(): Boolean =
        addressBarIconHasDescription(activity.getString(R.string.ui_loading_page))

    private fun addressBarIconHasDescription(description: String): Boolean =
        findAddressBarIconOrNull(description) != null

    private fun findAddressBarIcon(description: String) =
        requireNotNull(findAddressBarIconOrNull(description))

    private fun findAddressBarIconOrNull(
        description: String,
    ): androidx.compose.ui.semantics.SemanticsNode? {
        fun findIcon(view: View): androidx.compose.ui.semantics.SemanticsNode? {
            if (view is ViewRootForTest) {
                val icon =
                    view.semanticsOwner
                        .getAllSemanticsNodes(mergingEnabled = true)
                        .firstOrNull { node ->
                            node.config
                                .getOrNull(SemanticsProperties.ContentDescription)
                                ?.contains(description) == true &&
                                node.config.getOrNull(SemanticsActions.OnClick) !=
                                    null
                        }
                if (icon != null) {
                    return icon
                }
            }
            if (view is ViewGroup) {
                (0 until view.childCount).forEach {
                    findIcon(view.getChildAt(it))?.let { icon ->
                        return icon
                    }
                }
            }
            return null
        }
        return findIcon(view)
    }

    private fun addressBarField(): androidx.compose.ui.semantics.SemanticsNode {
        fun findField(view: View): androidx.compose.ui.semantics.SemanticsNode? {
            if (view is ViewRootForTest) {
                val field =
                    view.semanticsOwner
                        .getAllSemanticsNodes(mergingEnabled = true)
                        .firstOrNull {
                            it.config.getOrNull(SemanticsActions.SetText) != null
                        }
                if (field != null) {
                    return field
                }
            }
            if (view is ViewGroup) {
                (0 until view.childCount).forEach {
                    findField(view.getChildAt(it))?.let { field ->
                        return field
                    }
                }
            }
            return null
        }
        return requireNotNull(findField(view))
    }

    private fun awaitCondition(condition: () -> Boolean) {
        repeat(100) {
            frames()
            if (condition()) {
                return
            }
            Thread.sleep(10)
        }
        assertTrue(
            "Timed out waiting for asynchronously delivered settings",
            condition(),
        )
    }

    private fun frames() {
        repeat(12) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            frameNanos += 16_000_000L
            clock.sendFrame(frameNanos)
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        }
    }
}
