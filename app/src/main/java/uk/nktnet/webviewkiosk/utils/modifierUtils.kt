package uk.nktnet.webviewkiosk.utils

import android.content.Context
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import uk.nktnet.webviewkiosk.states.UserInteractionStateSingleton

/** Keep Android's accessibility text masked alongside the rendered password. */
internal fun Modifier.maskPasswordAccessibilityText(
    state: TextFieldState,
    visible: Boolean = false,
): Modifier =
    if (visible) {
        this
    } else {
        semantics { editableText = AnnotatedString("•".repeat(state.text.length)) }
    }

fun Modifier.handleUserTouchEvent(): Modifier {
    return this.pointerInteropFilter { _ ->
        UserInteractionStateSingleton.onUserInteraction()
        false
    }
}

fun Modifier.requestFocusWhenPlaced(
    focusRequester: FocusRequester,
    enabled: Boolean = true,
    requestKey: Any? = Unit,
): Modifier = composed {
    var isPlaced by remember { mutableStateOf(false) }

    LaunchedEffect(enabled, requestKey, isPlaced) {
        if (enabled && isPlaced) {
            val _ = runCatching {
                focusRequester.requestFocus()
            }
        }
    }

    this.focusRequester(focusRequester).onGloballyPositioned { coordinates ->
        isPlaced =
            coordinates.isAttached &&
                coordinates.size.width > 0 &&
                coordinates.size.height > 0
    }
}

fun Modifier.handleUserKeyEvent(
    context: Context,
    isVisible: Boolean,
): Modifier = composed {
    val focusRequester = remember { FocusRequester() }

    this.defaultMinSize(minWidth = 1.dp, minHeight = 1.dp)
        .requestFocusWhenPlaced(
            focusRequester = focusRequester,
            enabled = isVisible,
            requestKey = isVisible,
        )
        .focusable()
        .onPreviewKeyEvent { event ->
            handleKeyEvent(context, event.nativeKeyEvent)
        }
}
