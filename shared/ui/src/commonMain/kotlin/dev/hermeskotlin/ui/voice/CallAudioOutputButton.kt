package dev.hermeskotlin.ui.voice

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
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
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun CallAudioOutputButton(
    output: LiveAudioOutput?,
    above: Boolean = false,
    anchor: @Composable (String, ImageVector, () -> Unit) -> Unit,
) {
    if (output == null) return
    key(output) { CallAudioOutputMenu(output, above, anchor) }
}

@Composable
private fun CallAudioOutputMenu(
    output: LiveAudioOutput,
    above: Boolean,
    anchor: @Composable (String, ImageVector, () -> Unit) -> Unit,
) {
    val state by output.state.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    var rejection by remember { mutableStateOf(0) }
    var requestedId by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(requestedId) {
        val id = requestedId ?: return@LaunchedEffect
        if (!output.select(id)) rejection++
        requestedId = null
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
    if (state.routes.size < 2 && rejection == 0) return

    Box {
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
        if (rejection != 0) {
            val offset = with(LocalDensity.current) { 48.dp.roundToPx() }
            Popup(alignment = Alignment.TopCenter, offset = IntOffset(0, if (above) -offset else offset)) {
                Toast(stringResource(Res.string.call_audio_output_error))
            }
        }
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
