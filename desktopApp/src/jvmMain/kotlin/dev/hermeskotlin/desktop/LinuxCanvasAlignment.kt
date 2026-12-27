package dev.hermeskotlin.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.awt.Container
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.beans.PropertyChangeListener
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

internal const val GRAPHICS_CONFIG_PROPERTY = "graphicsConfiguration"

internal fun isX11Toolkit(osName: String, toolkitClassName: String?): Boolean =
    osName == "Linux" && toolkitClassName == X11_TOOLKIT

private fun currentToolkitClassName(): String? =
    runCatching { Toolkit.getDefaultToolkit().javaClass.name }.getOrNull()

/**
 * Keeps Compose's heavyweight canvas aligned with the window frame on Linux X11 after a screen change.
 *
 * When a decorated window opens on or moves to another monitor under JetBrains Runtime (JBR) on X11,
 * `XComponentPeer.updateGraphicsData` calls `XWindow.syncBounds()`, which sets each heavyweight child's X11
 * position from its own Java bounds `(0, 0)` and drops the offset of its lightweight Swing ancestors (`JRootPane`
 * at `(insets.left, insets.top)`). Because `XContentWindow` sits at `(-insets.left, -insets.top)`, the canvas
 * shifts up and left until a resize runs `JRootPane.mixOnReshaping()` (same root cause as #404 and #664).
 */
@Composable
internal fun KeepX11CanvasAligned(window: Window) {
    DisposableEffect(window) {
        val remove = installX11CanvasAlignment(window)
        onDispose(remove)
    }
}

/**
 * Listens for monitor/display changes on [window] under Linux X11 and realigns any heavyweight child displaced by
 * lightweight ancestor offsets. While the window is hidden, realignment waits for `componentShown` so Skiko does
 * not perform synchronous hidden-window renders on the EDT.
 */
internal fun installX11CanvasAlignment(
    window: Container,
    osName: String = System.getProperty("os.name").orEmpty(),
    toolkitClassName: String? = if (osName == "Linux") currentToolkitClassName() else null,
): () -> Unit {
    if (!isX11Toolkit(osName, toolkitClassName)) return {}

    val disposed = AtomicBoolean(false)
    val scheduled = AtomicBoolean(false)
    val pendingRealign = AtomicBoolean(false)

    fun scheduleRealign() {
        if (disposed.get() || !scheduled.compareAndSet(false, true)) return
        SwingUtilities.invokeLater {
            scheduled.set(false)
            if (disposed.get() || !window.isDisplayable) return@invokeLater
            if (!window.isShowing) {
                pendingRealign.set(true)
                return@invokeLater
            }
            pendingRealign.set(false)
            realignOffsetHeavyweightChildren(window)
        }
    }

    val configListener = PropertyChangeListener { event ->
        if (event.newValue != null && event.oldValue != event.newValue) scheduleRealign()
    }
    val shownListener = object : ComponentAdapter() {
        override fun componentShown(event: ComponentEvent) {
            if (pendingRealign.compareAndSet(true, false)) scheduleRealign()
        }
    }

    window.addPropertyChangeListener(GRAPHICS_CONFIG_PROPERTY, configListener)
    window.addComponentListener(shownListener)

    return {
        disposed.set(true)
        pendingRealign.set(false)
        window.removePropertyChangeListener(GRAPHICS_CONFIG_PROPERTY, configListener)
        window.removeComponentListener(shownListener)
    }
}

/**
 * Nudges every displayable heavyweight descendant of [root] that has a non-zero offset from lightweight ancestors
 * so AWT's `Component.reshapeNativePeer` recomputes its native X11 position. Resets the accumulated offset at
 * nested heavyweight containers and never moves [root] itself.
 */
internal fun realignOffsetHeavyweightChildren(root: Container) {
    realignChildren(root, offsetX = 0, offsetY = 0)
}

private fun realignChildren(container: Container, offsetX: Int, offsetY: Int) {
    for (child in container.components) {
        val heavyweight = !child.isLightweight
        if (heavyweight && child.isDisplayable && (offsetX != 0 || offsetY != 0)) {
            val x = child.x
            val y = child.y
            try {
                child.setLocation(x + 1, y)
            } finally {
                child.setLocation(x, y)
            }
        }
        if (child is Container) {
            if (heavyweight) realignChildren(child, offsetX = 0, offsetY = 0)
            else realignChildren(child, offsetX + child.x, offsetY + child.y)
        }
    }
}
