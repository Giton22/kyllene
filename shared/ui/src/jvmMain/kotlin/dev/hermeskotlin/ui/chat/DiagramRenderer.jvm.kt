package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import dev.hermeskotlin.designsystem.components.DiagramRenderer
import dev.hermeskotlin.ui.rememberDesktopWeb

@Composable
internal actual fun rememberDiagramRenderer(): DiagramRenderer? = rememberDesktopWeb() as? DiagramRenderer
