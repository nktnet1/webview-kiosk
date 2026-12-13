package uk.nktnet.webviewkiosk.ui.components.webview

import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation.NavController
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.option.KioskControlPanelRegionOption

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
    qualifiers = "w400dp-h480dp",
)
@LooperMode(LooperMode.Mode.PAUSED)
class KioskControlPanelInputTest {
    @Test
    fun configuredTapCountOpensThePanelAndPreservesPageInput() {
        val controller =
            Robolectric.buildActivity(AppCompatActivity::class.java)
                .setup()
                .visible()
        val activity = controller.get()
        UserSettings(activity).kioskControlPanelRegion =
            KioskControlPanelRegionOption.TOP_LEFT
        var requiredTaps by mutableIntStateOf(20)
        val page = RecordingPageView(activity)
        val webView = WebView(activity)
        val navigation = NavController(activity)
        val clock = BroadcastFrameClock()
        val scope =
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        val roots = mutableListOf<ViewRootForTest>()
        ViewRootForTest.onViewCreatedCallback = { roots += it }
        val compose = ComposeView(activity)
        compose.setParentCompositionContext(recomposer)
        activity.setContentView(compose)
        try {
            compose.setContent {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        AndroidView(
                            factory = { context ->
                                WebviewAwareSwipeRefreshLayout(context, webView)
                                    .apply {
                                        addView(page)
                                    }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                        KioskControlPanel(
                            navController = navigation,
                            requiredTaps = requiredTaps,
                            showFindInPage = {},
                            showHistoryDialog = {},
                            showBookmarkDialog = {},
                            showFilesDialog = {},
                            showAppsDialog = {},
                            webView = webView,
                            customLoadUrl = {},
                            isCurrentWebView = { true },
                        )
                    }
                }
            }
            val mainLooper = shadowOf(Looper.getMainLooper())
            var frameTime = 0L
            fun renderFrames() {
                repeat(5) {
                    Snapshot.sendApplyNotifications()
                    mainLooper.idle()
                    frameTime += 16_000_000L
                    clock.sendFrame(frameTime)
                    mainLooper.idle()
                    compose.measure(
                        View.MeasureSpec.makeMeasureSpec(
                            400,
                            View.MeasureSpec.EXACTLY,
                        ),
                        View.MeasureSpec.makeMeasureSpec(
                            480,
                            View.MeasureSpec.EXACTLY,
                        ),
                    )
                    compose.layout(0, 0, 400, 480)
                    roots
                        .filter { it.view.isAttachedToWindow }
                        .forEach { it.measureAndLayoutForTest() }
                }
            }
            renderFrames()
            val inputRoot = roots.single { it.view.isAttachedToWindow }.view
            fun tapRegion(times: Int = 1) {
                repeat(times) {
                    dispatchTap(inputRoot, x = 120f)
                    mainLooper.idleFor(Duration.ofMillis(50))
                }
            }

            val expectedWheelDeltas =
                listOf(0f to -1f, 0f to -1f, 0.5f to 0f, 0f to 1f)
            val initialToasts = ShadowToast.shownToastCount()
            val initialDialog = ShadowDialog.getLatestDialog()
            for ((horizontal, vertical) in expectedWheelDeltas) {
                mainLooper.idleFor(Duration.ofMillis(16))
                dispatchWheel(inputRoot, horizontal, vertical)
            }
            assertEquals(expectedWheelDeltas, page.wheelDeltas)
            assertEquals(initialToasts, ShadowToast.shownToastCount())

            dispatchTap(inputRoot, x = 280f)
            mainLooper.idle()

            tapRegion(14)
            assertEquals(15, page.tapCount)
            assertEquals(initialToasts, ShadowToast.shownToastCount())
            tapRegion()
            val fiveTapsLeft =
                activity.getString(
                    R.string.ui_tap_value_more_times_to_open_the_kiosk_control_panel,
                    5,
                )
            assertEquals(fiveTapsLeft, ShadowToast.getTextOfLatestToast())
            renderFrames()

            val toastsAfterHint = ShadowToast.shownToastCount()
            mainLooper.idleFor(Duration.ofMillis(301))
            tapRegion()
            assertEquals(toastsAfterHint, ShadowToast.shownToastCount())

            tapRegion(14)
            assertEquals(fiveTapsLeft, ShadowToast.getTextOfLatestToast())
            val toastsBeforeSleep = ShadowToast.shownToastCount()
            assertEquals(toastsAfterHint + 1, toastsBeforeSleep)
            renderFrames()
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(2))
            tapRegion()
            assertEquals(toastsBeforeSleep, ShadowToast.shownToastCount())

            requiredTaps = 18
            renderFrames()
            tapRegion(12)
            assertEquals(toastsBeforeSleep, ShadowToast.shownToastCount())
            tapRegion()
            assertEquals(toastsBeforeSleep + 1, ShadowToast.shownToastCount())
            assertEquals(fiveTapsLeft, ShadowToast.getTextOfLatestToast())

            tapRegion(4)
            renderFrames()
            assertSame(initialDialog, ShadowDialog.getLatestDialog())
            tapRegion()
            renderFrames()
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)
            assertEquals(50, page.tapCount)
        } finally {
            compose.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
            ViewRootForTest.onViewCreatedCallback = null
        }
    }

    private fun dispatchWheel(root: View, horizontal: Float, vertical: Float) {
        val now = SystemClock.uptimeMillis()
        val event =
            MotionEvent.obtain(
                now,
                now,
                MotionEvent.ACTION_SCROLL,
                1,
                arrayOf(
                    MotionEvent.PointerProperties().apply {
                        id = 0
                        toolType = MotionEvent.TOOL_TYPE_MOUSE
                    },
                ),
                arrayOf(
                    MotionEvent.PointerCoords().apply {
                        x = 120f
                        y = 100f
                        setAxisValue(MotionEvent.AXIS_HSCROLL, horizontal)
                        setAxisValue(MotionEvent.AXIS_VSCROLL, vertical)
                    },
                ),
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_MOUSE,
                0,
            )
        try {
            root.dispatchGenericMotionEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun dispatchTap(root: View, x: Float) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, x, 100f, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                root.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }

    private class RecordingPageView(context: Context) : View(context) {
        val wheelDeltas = mutableListOf<Pair<Float, Float>>()
        var tapCount = 0
            private set

        override fun onGenericMotionEvent(event: MotionEvent): Boolean {
            if (event.actionMasked != MotionEvent.ACTION_SCROLL) {
                return super.onGenericMotionEvent(event)
            }
            wheelDeltas +=
                event.getAxisValue(MotionEvent.AXIS_HSCROLL) to
                    event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                tapCount++
            }
            return true
        }
    }
}
