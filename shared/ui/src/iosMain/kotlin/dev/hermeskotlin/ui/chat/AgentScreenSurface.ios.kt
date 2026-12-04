package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.hermeskotlin.core.chat.AgentScreen
import kotlinx.serialization.json.JsonElement

// No A2UI renderer on iOS yet: the call shows as its tool line, as on a desktop without its web renderer.
@Composable
internal actual fun agentScreenRendererAvailable(): Boolean = false

@Composable
internal actual fun AgentScreenSurface(
    key: String,
    screen: AgentScreen,
    live: Boolean,
    takesTaps: Boolean,
    onAnswer: (surfaceId: String, result: JsonElement) -> Unit,
    onFail: (surfaceId: String, message: String) -> Unit,
    modifier: Modifier,
    onRendered: (Set<String>) -> Unit,
    draftKey: String,
    revision: String,
    validateOnly: Boolean,
) = Unit
