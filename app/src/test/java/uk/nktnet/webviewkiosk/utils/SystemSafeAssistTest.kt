package uk.nktnet.webviewkiosk.utils

import android.app.assist.AssistStructure
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewStructure
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.compositionContext
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class SystemSafeAssistTest {
    private lateinit var controller: ActivityController<AppCompatActivity>
    private val activity: AppCompatActivity
        get() = controller.get()

    @Before
    fun setUp() {
        controller =
            Robolectric.buildActivity(AppCompatActivity::class.java)
                .setup()
                .visible()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    @Test
    fun reportedFrameworkFailureDiscardsTheEntireIncompleteSubtree() {
        var visited = 0
        val root =
            AssistSafeFrameLayout(activity).apply {
                addView(
                    object : View(activity) {
                        override fun dispatchProvideStructure(
                            structure: ViewStructure,
                        ) {
                            visited++
                            structure.text = "first child"
                        }
                    },
                )
                addView(
                    object : View(activity) {
                        override fun dispatchProvideStructure(
                            structure: ViewStructure,
                        ) {
                            visited++
                            structure.childCount = 1
                            throw reportedFailure()
                        }
                    },
                )
                addView(View(activity))
            }
        layout(root)
        val [structure, node] = newStructure()

        root.dispatchProvideStructure(structure)

        assertEquals(2, visited)
        assertEquals(0, node.childCount)
    }

    @Test
    fun unrelatedExceptionsAreNotSwallowed() {
        val wrongMessage = reportedFailure("unrelated null")
        val wrongFrames =
            reportedFailure().apply {
                stackTrace =
                    arrayOf(StackTraceElement("app.View", "render", "View.kt", 1))
            }
        for (failure in listOf(wrongMessage, wrongFrames)) {
            val root =
                AssistSafeFrameLayout(activity).apply {
                    addView(
                        object : View(activity) {
                            override fun dispatchProvideStructure(
                                structure: ViewStructure,
                            ) {
                                throw failure
                            }
                        },
                    )
                }
            layout(root)
            val [structure, _] = newStructure()
            assertSame(
                failure,
                assertThrows(NullPointerException::class.java) {
                    root.dispatchProvideStructure(structure)
                },
            )
        }
    }

    @Test
    fun normalAssistAndAutofillStillDispatchToTheChild() {
        val child =
            object : View(activity) {
                    override fun dispatchProvideStructure(structure: ViewStructure) {
                        structure.text = "assist"
                    }

                    override fun dispatchProvideAutofillStructure(
                        structure: ViewStructure,
                        flags: Int,
                    ) {
                        // The SDK getter is nullable but its setter is non-nullable.
                        // Kotlin therefore exposes autofillId as a read-only
                        // property.
                        structure.setAutofillId(autofillId)
                        structure.text = "autofill"
                    }
                }
                .apply {
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                }
        val root = AssistSafeFrameLayout(activity).apply { addView(child) }
        layout(root)
        val [assist, assistNode] = newStructure()
        val [autofill, autofillNode] = newStructure()

        root.dispatchProvideStructure(assist)
        root.dispatchProvideAutofillStructure(
            autofill,
            View.AUTOFILL_FLAG_INCLUDE_NOT_IMPORTANT_VIEWS,
        )

        assertEquals(1, assistNode.childCount)
        assertEquals("assist", assistNode.getChildAt(0).text.toString())
        assertEquals(1, autofillNode.childCount)
        assertEquals("autofill", autofillNode.getChildAt(0).text.toString())
        assertEquals(child.autofillId, autofillNode.getChildAt(0).autofillId)
    }

    @Test
    fun assistGuardDoesNotCatchAutofillFailures() {
        val failure = reportedFailure()
        val child =
            object : View(activity) {
                    override fun dispatchProvideAutofillStructure(
                        structure: ViewStructure,
                        flags: Int,
                    ) {
                        throw failure
                    }
                }
                .apply {
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                }
        val root = AssistSafeFrameLayout(activity).apply { addView(child) }
        layout(root)
        val [structure, _] = newStructure()
        assertSame(
            failure,
            assertThrows(NullPointerException::class.java) {
                root.dispatchProvideAutofillStructure(
                    structure,
                    View.AUTOFILL_FLAG_INCLUDE_NOT_IMPORTANT_VIEWS,
                )
            },
        )
    }

    @Test
    fun activityContentKeepsComposeViewTreeOwners() {
        // Exercise the API 34 host on a supported host-test SDK.
        activity.installAssistSafeContent {}
        val root =
            activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                as AssistSafeFrameLayout
        val compose = root.getChildAt(0) as ComposeView

        assertSame(activity, compose.findViewTreeLifecycleOwner())
        assertSame(activity, compose.findViewTreeViewModelStoreOwner())
        assertSame(activity, compose.findViewTreeSavedStateRegistryOwner())
        assertSame(activity, compose.findViewTreeOnBackPressedDispatcherOwner())
        assertEquals(
            ViewGroup.LayoutParams.MATCH_PARENT,
            compose.layoutParams.width,
        )
        assertEquals(
            ViewGroup.LayoutParams.MATCH_PARENT,
            compose.layoutParams.height,
        )
    }

    @Test
    fun guardedLoadingScreenPreservesSavedStateWhenSettingsArrive() {
        // Exercise the Android 14 content path on the pinned host-test SDK.
        val clock = BroadcastFrameClock()
        val scope =
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        var frame = 0L
        val main = shadowOf(Looper.getMainLooper())
        fun install(content: @Composable () -> Unit) {
            activity
                .findViewById<ViewGroup>(android.R.id.content)
                .compositionContext = recomposer
            activity.installAssistSafeContent(content)
            repeat(12) {
                Snapshot.sendApplyNotifications()
                main.idle()
                clock.sendFrame(++frame * 16_000_000L)
                main.idleFor(16, TimeUnit.MILLISECONDS)
            }
        }

        var initial = "saved search"
        var observed = ""
        fun showSettings() = install { observed = rememberSaveable { initial } }

        try {
            showSettings()
            assertEquals("saved search", observed)
            val state = Bundle()
            controller.pause().saveInstanceState(state).stop().destroy()
            controller =
                Robolectric.buildActivity(AppCompatActivity::class.java)
                    .create(state)
                    .start()
                    .restoreInstanceState(state)
                    .resume()
                    .visible()

            initial = ""
            install { observed = "loading" }
            assertEquals("loading", observed)
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val guard = root.getChildAt(0) as AssistSafeFrameLayout
            showSettings()
            assertEquals("saved search", observed)
            assertSame(guard, root.getChildAt(0))
        } finally {
            recomposer.cancel()
            scope.cancel()
        }
    }

    @Test
    fun otherPlatformVersionsKeepTheOriginalComposeRoot() {
        activity.setAssistSafeContent {}
        val root =
            activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        assertTrue(root is ComposeView)
    }

    private fun layout(view: View) {
        activity.setContentView(view)
        val size = View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY)
        view.measure(size, size)
        view.layout(0, 0, 320, 320)
    }

    private fun newStructure(): Pair<ViewStructure, AssistStructure.ViewNode> {
        // Use the real framework builder on the pinned host-test SDK.
        val assist = ReflectionHelpers.callConstructor(AssistStructure::class.java)
        val node =
            ReflectionHelpers.callConstructor(AssistStructure.ViewNode::class.java)
        val builderClass =
            Class.forName($$"android.app.assist.AssistStructure$ViewNodeBuilder")
                .asSubclass(ViewStructure::class.java)
        val builder =
            ReflectionHelpers.callConstructor(
                builderClass,
                ClassParameter.from(AssistStructure::class.java, assist),
                ClassParameter.from(AssistStructure.ViewNode::class.java, node),
                ClassParameter.from(Boolean::class.javaPrimitiveType!!, false),
            )
        return builder to node
    }

    private fun reportedFailure(
        message: String =
            "Attempt to invoke virtual method 'long android.view.accessibility." +
                "AccessibilityNodeInfo.getSourceNodeId()' on a null " +
                "object reference",
    ): NullPointerException =
        NullPointerException(message).apply {
            stackTrace =
                arrayOf(
                    StackTraceElement(
                        "android.view.View",
                        "populateVirtualStructure",
                        "View.java",
                        10556,
                    ),
                    StackTraceElement(
                        "android.view.View",
                        "onProvideVirtualStructureCompat",
                        "View.java",
                        9446,
                    ),
                    StackTraceElement(
                        "android.view.View",
                        "onProvideVirtualStructure",
                        "View.java",
                        9428,
                    ),
                )
        }
}
