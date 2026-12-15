// Compose 1.13 has no public hook for the wheel-to-pixel conversion used by its scrollables.
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package dev.hermeskotlin.desktop

import androidx.compose.foundation.gestures.LocalScrollConfig
import androidx.compose.foundation.gestures.ScrollConfig
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.remember
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.awt.awtEventOrNull
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import java.awt.event.InputEvent.BUTTON1_DOWN_MASK
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener

internal val windowsTouch = System.getProperty("os.name").orEmpty().startsWith("Windows")
private const val TOUCH_UPDATE = 3

// Windows JBR sends touch as wheel events. Updates are already in logical pixels, including
// Shift for the horizontal axis. Begin and end carry a dummy rotation even for a tap.
internal fun MouseWheelEvent.touchPixels(): Double? = when (scrollType) {
    2, 4 -> 0.0 // TOUCH_BEGIN, TOUCH_END
    TOUCH_UPDATE -> preciseWheelRotation
    else -> null
}

@Composable
internal fun desktopScrolling(window: ComposeWindow): ProvidedValue<*> {
    val platform = LocalScrollConfig.current
    if (!windowsTouch) return LocalScrollConfig provides platform
    DisposableEffect(window) {
        val listener = MouseWheelListener { event ->
            event.touchWithoutButton()?.let { event.component.dispatchEvent(it) }
        }
        window.addMouseWheelListener(listener)
        onDispose { window.removeMouseWheelListener(listener) }
    }
    // Use the window's scale before the app applies its own zoom.
    val scale = LocalDensity.current.density
    return LocalScrollConfig provides remember(platform, scale) {
        WindowsTouchScroll(platform, scale)
    }
}

internal class WindowsTouchScroll(private val platform: ScrollConfig, private val scale: Float) : ScrollConfig by platform {
    override fun Density.calculateMouseWheelScroll(event: PointerEvent, bounds: IntSize): Offset {
        val wheel = event.awtEventOrNull as? MouseWheelEvent
        val pixels = wheel?.touchPixels() ?: return platform.scroll(this, event, bounds)
        if (pixels == 0.0) return Offset.Zero
        val distance = -pixels.toFloat() * scale
        return if (wheel.isShiftDown) Offset(distance, 0f) else Offset(0f, distance)
    }

    override fun isPreciseWheelScroll(event: PointerEvent): Boolean =
        (event.awtEventOrNull as? MouseWheelEvent)?.scrollType == TOUCH_UPDATE || platform.isPreciseWheelScroll(event)
}

private fun ScrollConfig.scroll(density: Density, event: PointerEvent, bounds: IntSize) =
    density.calculateMouseWheelScroll(event, bounds)

// After the first movement Windows reports button 1 down without a mouse press. Compose
// filters those updates out before scrolling. Forward just those once without that flag.
internal fun MouseWheelEvent.touchWithoutButton(): MouseWheelEvent? {
    if (scrollType != TOUCH_UPDATE || modifiersEx and BUTTON1_DOWN_MASK == 0 || isConsumed) return null
    return MouseWheelEvent(
        component, id, `when`, modifiersEx and BUTTON1_DOWN_MASK.inv(), x, y, xOnScreen, yOnScreen,
        clickCount, isPopupTrigger, scrollType, scrollAmount, wheelRotation, preciseWheelRotation,
    )
}
