package uk.nktnet.webviewkiosk.utils

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.ViewGroup
import android.view.ViewStructure
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import uk.nktnet.webviewkiosk.config.Constants

/** Keep the usual Compose content path on platform versions without this crash. */
internal fun AppCompatActivity.setAssistSafeContent(
    content: @Composable () -> Unit,
) {
    if (Build.VERSION.SDK_INT == Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        installAssistSafeContent(content)
    } else {
        setContent(content = content)
    }
}

@RequiresApi(Build.VERSION_CODES.M)
internal fun AppCompatActivity.installAssistSafeContent(
    content: @Composable () -> Unit,
) {
    // The loading screen may have already consumed the saved Compose state.
    // As in ComponentActivity.setContent, replace the content on that same view.
    val host =
        findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)
            as? AssistSafeFrameLayout
    val compose = host?.getChildAt(0) as? ComposeView
    if (compose != null) {
        compose.setContent(content)
        return
    }
    val root = AssistSafeFrameLayout(this)
    root.addView(
        ComposeView(this).apply { setContent(content) },
        FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ),
    )
    // AppCompat installs the view tree owners before attaching the content.
    setContentView(
        root,
        ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ),
    )
}

/**
 * Some Android 14 builds dereference a null AccessibilityNodeInfo while building an
 * Assist structure. Guard the activity's traversal, not accessibility itself or the
 * separate autofill traversal.
 */
@RequiresApi(Build.VERSION_CODES.M)
internal class AssistSafeFrameLayout(context: Context) : FrameLayout(context) {
    override fun dispatchProvideStructure(structure: ViewStructure) {
        try {
            super.dispatchProvideStructure(structure)
        } catch (error: NullPointerException) {
            if (!isNullVirtualAssistNode(error)) {
                throw error
            }
            // The framework may have reserved child slots it never populated.
            // Do not let the system serialise an incomplete subtree.
            structure.childCount = 0
            Log.w(Constants.APP_SCHEME, "Incomplete Android Assist structure", error)
        }
    }
}

private fun isNullVirtualAssistNode(error: NullPointerException): Boolean {
    if (
        error.message?.contains(
            "android.view.accessibility.AccessibilityNodeInfo.getSourceNodeId()",
        ) != true
    ) {
        return false
    }
    val frames = error.stackTrace
    return frames.size >= 3 &&
        frames[0].className == "android.view.View" &&
        frames[0].methodName == "populateVirtualStructure" &&
        frames[1].className == "android.view.View" &&
        frames[1].methodName == "onProvideVirtualStructureCompat" &&
        frames[2].className == "android.view.View" &&
        frames[2].methodName == "onProvideVirtualStructure"
}
