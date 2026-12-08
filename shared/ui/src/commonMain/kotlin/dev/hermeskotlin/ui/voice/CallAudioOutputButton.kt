package dev.hermeskotlin.ui.voice

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import com.composables.icons.lucide.Bluetooth
import com.composables.icons.lucide.Headphones
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Phone
import com.composables.icons.lucide.Volume2
import dev.hermeskotlin.core.voice.LiveAudioOutput
import dev.hermeskotlin.core.voice.LiveAudioRoute
import dev.hermeskotlin.core.voice.LiveAudioRouteKind
import dev.hermeskotlin.designsystem.components.DropdownMenu
import dev.hermeskotlin.designsystem.components.MenuChoice
import dev.hermeskotlin.designsystem.components.Toast
import dev.hermeskotlin.ui.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun CallAudioOutputButton(
    output: LiveAudioOutput?,
    above: Boolean = false,
    modifier: Modifier = Modifier,
    /** When set, switch errors are reported to the caller instead of anchored as a popup on the button. */
    onError: ((Boolean) -> Unit)? = null,
    anchor: @Composable (String, ImageVector, () -> Unit) -> Unit,
) {
    if (output == null) return
    key(output) { CallAudioOutputMenu(output, above, modifier, onError, anchor) }
}

@Composable
private fun CallAudioOutputMenu(
    output: LiveAudioOutput,
    above: Boolean,
    modifier: Modifier,
    onError: ((Boolean) -> Unit)?,
    anchor: @Composable (String, ImageVector, () -> Unit) -> Unit,
) {
    val state by output.state.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    var rejection by remember { mutableStateOf(0) }
    var requestedId by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(requestedId) {
        val id = requestedId ?: return@LaunchedEffect
        try {
            val accepted = try {
                output.select(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (accepted) {
                rejection = 0
                onError?.invoke(false)
            } else {
                if (onError != null) onError(true) else rejection++
            }
        } finally {
            requestedId = null
        }
    }
    val label = stringResource(Res.string.call_audio_output)
    LaunchedEffect(rejection) {
        if (rejection != 0) {
            delay(4_000)
            rejection = 0
        }
    }
    LaunchedEffect(state.routes.size) {
        if (state.routes.size < 2) expanded = false
    }
    val showPopupError = onError == null && rejection != 0
    if (state.routes.size < 2 && !showPopupError) return

    Box(modifier, contentAlignment = Alignment.TopCenter) {
        if (state.routes.size >= 2) {
            DropdownMenu(
                expanded = expanded,
                onExpandedChange = { expanded = it },
                above = above,
                items = {
                    for (route in state.routes) {
                        key(route.id) {
                            MenuChoice(route.label(), route.kind.icon(), route.id == state.selectedId, onClick = {
                                expanded = false
                                if (route.id != state.selectedId && requestedId == null) requestedId = route.id
                            })
                        }
                    }
                },
                anchor = {
                    val icon = state.routes.firstOrNull { it.id == state.selectedId }?.kind?.icon() ?: Lucide.Volume2
                    anchor(label, icon) { expanded = true }
                },
            )
        }
        if (showPopupError) {
            val density = LocalDensity.current
            val gap = with(density) { 8.dp.roundToPx() }
            val insets = WindowInsets.safeDrawing
            val topInset = insets.getTop(density)
            val bottomInset = insets.getBottom(density)
            Popup(
                popupPositionProvider = remember(above, gap, topInset, bottomInset) {
                    CallAudioErrorPosition(above, gap, topInset, bottomInset)
                },
            ) {
                Toast(
                    stringResource(Res.string.call_audio_output_error),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
    }
}

internal class CallAudioErrorPosition(
    private val above: Boolean,
    private val gap: Int,
    private val topInset: Int = 0,
    private val bottomInset: Int = 0,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val aboveAnchor = anchorBounds.top - popupContentSize.height - gap
        val belowAnchor = anchorBounds.bottom + gap
        val preferred = if (above) aboveAnchor else belowAnchor
        val alternate = if (above) belowAnchor else aboveAnchor
        val minTop = topInset.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0))
        val maxTop = (windowSize.height - bottomInset - popupContentSize.height).coerceAtLeast(minTop)
        val top = when {
            preferred in minTop..maxTop -> preferred
            alternate in minTop..maxTop -> alternate
            else -> preferred.coerceIn(minTop, maxTop)
        }
        val centered = anchorBounds.center.x - popupContentSize.width / 2
        val left = centered.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        return IntOffset(left, top)
    }
}

private fun LiveAudioRouteKind.icon() = when (this) {
    LiveAudioRouteKind.Earpiece -> Lucide.Phone
    LiveAudioRouteKind.Bluetooth -> Lucide.Bluetooth
    LiveAudioRouteKind.Headset -> Lucide.Headphones
    LiveAudioRouteKind.Speaker, LiveAudioRouteKind.Other -> Lucide.Volume2
}

@Composable
private fun LiveAudioRoute.label() = when (kind) {
    LiveAudioRouteKind.Earpiece -> stringResource(Res.string.call_audio_earpiece)
    LiveAudioRouteKind.Speaker -> stringResource(Res.string.call_audio_speaker)
    LiveAudioRouteKind.Bluetooth -> name ?: stringResource(Res.string.call_audio_bluetooth)
    LiveAudioRouteKind.Headset -> name ?: stringResource(Res.string.call_audio_headset)
    LiveAudioRouteKind.Other -> name ?: stringResource(Res.string.call_audio_output)
}
