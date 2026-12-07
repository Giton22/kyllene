package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import dev.hermeskotlin.ui.isDesktop
import kotlinx.coroutines.delay

internal class ViewerChrome {
    var visible by mutableStateOf(true)
    var toolbarFocused by mutableStateOf(false)
    var stripFocused by mutableStateOf(false)
    var pointerDown by mutableStateOf(false)
    var activity by mutableIntStateOf(0)
    var hiddenByPress by mutableStateOf(false)
        private set

    val focused: Boolean get() = toolbarFocused || stripFocused

    fun show() {
        hiddenByPress = false
        visible = true
        activity++
    }

    fun toggle() {
        if (visible) {
            hiddenByPress = true
            visible = false
            toolbarFocused = false
            stripFocused = false
        } else {
            show()
        }
    }
}

@Composable
internal fun AutoHideViewerChrome(chrome: ViewerChrome, controlsHovered: Boolean, enabled: Boolean) {
    if (!enabled) return
    val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
        2_000L, containsIcons = true, containsText = true, containsControls = true,
    ) ?: 2_000L
    LaunchedEffect(chrome.visible, chrome.activity, chrome.focused, chrome.pointerDown, controlsHovered, timeout) {
        if (chrome.visible && !chrome.focused && !chrome.pointerDown && !controlsHovered) {
            delay(timeout)
            chrome.visible = false
        }
    }
}

@Composable
internal fun Modifier.viewerChromeInput(
    chrome: ViewerChrome,
    gallery: ViewerGallery?,
    autoHide: Boolean,
    focus: FocusRequester,
): Modifier {
    if (!autoHide) return this
    if (isDesktop) LaunchedEffect(Unit) { focus.requestFocus() }
    val keyboard = if (isDesktop) Modifier.onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when {
            it.key == Key.Tab && !chrome.visible -> {
                chrome.show()
                true
            }
            gallery != null && (it.key == Key.DirectionLeft || it.key == Key.DirectionRight) -> {
                gallery.move(if (it.key == Key.DirectionLeft) -1 else 1)
                if (!chrome.hiddenByPress) chrome.show()
                true
            }
            else -> false
        }
    }.focusRequester(focus).focusable() else Modifier

    // Observe without consuming gestures so a tap, pan, pinch or thumbnail click still reaches its target.
    return then(keyboard).pointerInput(chrome, gallery) {
        awaitPointerEventScope {
            var lastMoveActivity = -100L
            var lastPosition: Offset? = null
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                chrome.pointerDown = event.changes.any { it.pressed }
                val position = event.changes.firstOrNull()?.position
                if (isDesktop && event.type == PointerEventType.Exit) {
                    lastPosition = null
                    if (!chrome.focused && !chrome.pointerDown) chrome.visible = false
                } else {
                    // Compose dispatches a synthetic Move (or Enter when no prior hover occurred) at the unchanged
                    // pointer position when layout changes (e.g. when the chrome hides); ignore unchanged-position
                    // hover events so auto-hide stays hidden.
                    val syntheticHover = (event.type == PointerEventType.Move || event.type == PointerEventType.Enter) &&
                        (position == null || position == lastPosition)
                    if (position != null) lastPosition = position
                    if (!chrome.hiddenByPress && !syntheticHover) {
                        if (gallery == null || (isDesktop && !chrome.pointerDown &&
                                (event.type == PointerEventType.Move || event.type == PointerEventType.Enter))) {
                            chrome.visible = true
                        }
                        if (chrome.visible && !chrome.pointerDown) {
                            val move = event.type == PointerEventType.Move
                            val time = event.changes.firstOrNull()?.uptimeMillis ?: 0L
                            if (!move || time - lastMoveActivity >= 100L) {
                                if (move) lastMoveActivity = time
                                chrome.activity++
                            }
                        }
                    }
                }
            }
        }
    }
}
