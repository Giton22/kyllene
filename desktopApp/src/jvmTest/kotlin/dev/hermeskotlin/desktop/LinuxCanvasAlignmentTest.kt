package dev.hermeskotlin.desktop

import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.event.ComponentEvent
import java.beans.PropertyChangeEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinuxCanvasAlignmentTest {
    private class FakeContainer(
        private val lightweight: Boolean,
        var fakeDisplayable: Boolean = true,
        var fakeShowing: Boolean = true,
    ) : Container() {
        val moves = mutableListOf<Point>()
        var recordMoves = false
        override fun isLightweight(): Boolean = lightweight
        override fun isDisplayable(): Boolean = fakeDisplayable
        override fun isShowing(): Boolean = fakeShowing
        override fun setLocation(x: Int, y: Int) {
            if (recordMoves) moves += Point(x, y)
            super.setLocation(x, y)
        }
        fun notifyGraphicsConfiguration(oldValue: Any?, newValue: Any?) =
            firePropertyChange(GRAPHICS_CONFIG_PROPERTY, oldValue, newValue)
    }

    private class FakeComponent(
        private val lightweight: Boolean,
        var fakeDisplayable: Boolean = true,
    ) : Component() {
        val moves = mutableListOf<Point>()
        val onEdt = mutableListOf<Boolean>()
        var recordMoves = false
        var failOnFirstMove = false
        override fun isLightweight(): Boolean = lightweight
        override fun isDisplayable(): Boolean = fakeDisplayable
        override fun setLocation(x: Int, y: Int) {
            if (recordMoves) {
                moves += Point(x, y)
                onEdt += SwingUtilities.isEventDispatchThread()
            }
            super.setLocation(x, y)
            if (failOnFirstMove) {
                failOnFirstMove = false
                throw IllegalStateException("simulated peer reshape failure")
            }
        }
    }

    private fun simpleWindow(offsetX: Int = 8, offsetY: Int = 24, showing: Boolean = true): Pair<FakeContainer, FakeComponent> {
        val root = FakeContainer(lightweight = false, fakeShowing = showing)
        val rootPane = FakeContainer(lightweight = true).apply { setLocation(offsetX, offsetY) }
        val canvas = FakeComponent(lightweight = false).apply { setLocation(0, 0) }
        rootPane.add(canvas)
        root.add(rootPane)
        canvas.recordMoves = true
        return root to canvas
    }

    private fun flushEdt() = SwingUtilities.invokeAndWait {}

    @Test fun platformGateMatchesOnlyLinuxX11Toolkit() {
        assertTrue(isX11Toolkit("Linux", X11_TOOLKIT))
        assertFalse(isX11Toolkit("Linux", "sun.awt.wl.WLToolkit"))
        assertFalse(isX11Toolkit("Linux", "sun.awt.HeadlessToolkit"))
        assertFalse(isX11Toolkit("Linux", null))
        assertFalse(isX11Toolkit("Windows 11", "sun.awt.windows.WToolkit"))
        assertFalse(isX11Toolkit("Windows 11", X11_TOOLKIT))
        assertFalse(isX11Toolkit("Mac OS X", "sun.lwawt.macosx.LWCToolkit"))
    }

    @Test fun nudgesOffsetHeavyweightChildrenAndPreservesLocations() {
        val root = FakeContainer(lightweight = false).apply { setLocation(100, 200) }
        val rootPane = FakeContainer(lightweight = true).apply { setLocation(8, 24) }
        val skiaLayer = FakeContainer(lightweight = true).apply { setLocation(0, 0) }
        val hardwareLayer = FakeComponent(lightweight = false).apply { setLocation(0, 0) }
        val shiftedCanvas = FakeComponent(lightweight = false).apply { setLocation(10, 20) }
        val undisplayable = FakeComponent(lightweight = false, fakeDisplayable = false).apply { setLocation(0, 0) }
        val lightweightLeaf = FakeComponent(lightweight = true).apply { setLocation(4, 5) }
        val directCanvas = FakeComponent(lightweight = false).apply { setLocation(3, 4) }

        listOf(hardwareLayer, shiftedCanvas, undisplayable, lightweightLeaf).forEach(skiaLayer::add)
        rootPane.add(skiaLayer)
        root.add(rootPane)
        root.add(directCanvas)
        root.recordMoves = true
        listOf(hardwareLayer, shiftedCanvas, undisplayable, lightweightLeaf, directCanvas).forEach { it.recordMoves = true }

        realignOffsetHeavyweightChildren(root)

        assertEquals(listOf(Point(1, 0), Point(0, 0)), hardwareLayer.moves)
        assertEquals(Point(0, 0), hardwareLayer.location)
        assertEquals(listOf(Point(11, 20), Point(10, 20)), shiftedCanvas.moves)
        assertEquals(Point(10, 20), shiftedCanvas.location)
        assertTrue(undisplayable.moves.isEmpty())
        assertTrue(lightweightLeaf.moves.isEmpty())
        assertTrue(directCanvas.moves.isEmpty())
        assertTrue(root.moves.isEmpty())
        assertEquals(Point(100, 200), root.location)
    }

    @Test fun skipsHeavyweightChildrenUnderZeroLightweightOffset() {
        val (root, canvas) = simpleWindow(offsetX = 0, offsetY = 0)
        realignOffsetHeavyweightChildren(root)
        assertTrue(canvas.moves.isEmpty())
    }

    @Test fun resetsOffsetAtNestedHeavyweightContainer() {
        val root = FakeContainer(lightweight = false).apply { setLocation(40, 50) }
        val outerLw = FakeContainer(lightweight = true).apply { setLocation(8, 24) }
        val nestedHw = FakeContainer(lightweight = false).apply { setLocation(5, 6) }
        val directInner = FakeComponent(lightweight = false).apply { setLocation(3, 4) }
        val innerLw = FakeContainer(lightweight = true).apply { setLocation(12, 16) }
        val offsetInner = FakeComponent(lightweight = false).apply { setLocation(2, 7) }

        innerLw.add(offsetInner)
        nestedHw.add(directInner)
        nestedHw.add(innerLw)
        outerLw.add(nestedHw)
        root.add(outerLw)
        listOf(root, nestedHw).forEach { it.recordMoves = true }
        listOf(directInner, offsetInner).forEach { it.recordMoves = true }

        realignOffsetHeavyweightChildren(root)

        assertTrue(root.moves.isEmpty())
        assertEquals(listOf(Point(6, 6), Point(5, 6)), nestedHw.moves)
        assertTrue(directInner.moves.isEmpty())
        assertEquals(listOf(Point(3, 7), Point(2, 7)), offsetInner.moves)
    }

    @Test fun offEdtGraphicsConfigurationChangeRealignsOnEdtAndDisposesCleanly() {
        val (root, canvas) = simpleWindow(offsetX = 0, offsetY = 28)
        val remove = installX11CanvasAlignment(root, osName = "Linux", toolkitClassName = X11_TOOLKIT)
        try {
            val fired = CountDownLatch(1)
            Thread {
                root.notifyGraphicsConfiguration("screen-0", "screen-1")
                fired.countDown()
            }.start()
            assertTrue(fired.await(5, TimeUnit.SECONDS))
            flushEdt()
            assertEquals(listOf(Point(1, 0), Point(0, 0)), canvas.moves)
            assertEquals(listOf(true, true), canvas.onEdt)

            canvas.moves.clear()
            root.notifyGraphicsConfiguration("screen-1", null)
            val same = PropertyChangeEvent(root, GRAPHICS_CONFIG_PROPERTY, "screen-1", "screen-1")
            root.getPropertyChangeListeners(GRAPHICS_CONFIG_PROPERTY).forEach { it.propertyChange(same) }
            flushEdt()
            assertTrue(canvas.moves.isEmpty())
        } finally {
            remove()
        }
        assertTrue(root.getPropertyChangeListeners(GRAPHICS_CONFIG_PROPERTY).isEmpty())
        assertTrue(root.componentListeners.isEmpty())
        root.notifyGraphicsConfiguration("screen-1", "screen-2")
        flushEdt()
        assertTrue(canvas.moves.isEmpty())
    }

    @Test fun coalescesRapidGraphicsConfigurationChangesIntoOneNudge() {
        val (root, canvas) = simpleWindow()
        val remove = installX11CanvasAlignment(root, osName = "Linux", toolkitClassName = X11_TOOLKIT)
        try {
            SwingUtilities.invokeAndWait {
                root.notifyGraphicsConfiguration("screen-0", "screen-1")
                root.notifyGraphicsConfiguration("screen-1", "screen-0")
                root.notifyGraphicsConfiguration("screen-0", "screen-1")
            }
            flushEdt()
            assertEquals(listOf(Point(1, 0), Point(0, 0)), canvas.moves)
        } finally {
            remove()
        }
    }

    @Test fun defersRealignmentWhileHiddenAndFlushesOnceWhenShown() {
        val (root, canvas) = simpleWindow(offsetX = 0, offsetY = 28, showing = false)
        val remove = installX11CanvasAlignment(root, osName = "Linux", toolkitClassName = X11_TOOLKIT)
        try {
            root.notifyGraphicsConfiguration("screen-0", "screen-1")
            flushEdt()
            assertTrue(canvas.moves.isEmpty(), "Hidden window must not nudge before shown")

            SwingUtilities.invokeAndWait {
                root.fakeShowing = true
                root.dispatchEvent(ComponentEvent(root, ComponentEvent.COMPONENT_SHOWN))
            }
            flushEdt()
            assertEquals(listOf(Point(1, 0), Point(0, 0)), canvas.moves)

            canvas.moves.clear()
            SwingUtilities.invokeAndWait { root.dispatchEvent(ComponentEvent(root, ComponentEvent.COMPONENT_SHOWN)) }
            flushEdt()
            assertTrue(canvas.moves.isEmpty(), "Repeated componentShown without config change must not re-nudge")
        } finally {
            remove()
        }
    }

    @Test fun doesNothingOutsideLinuxX11() {
        val (root, canvas) = simpleWindow()
        val remove = installX11CanvasAlignment(root, osName = "Linux", toolkitClassName = "sun.awt.wl.WLToolkit")
        try {
            assertTrue(root.getPropertyChangeListeners(GRAPHICS_CONFIG_PROPERTY).isEmpty())
            assertTrue(root.componentListeners.isEmpty())
            root.notifyGraphicsConfiguration("screen-0", "screen-1")
            flushEdt()
            assertTrue(canvas.moves.isEmpty())
        } finally {
            remove()
        }
    }

    @Test fun restoresCanvasLocationIfNudgeThrows() {
        val (root, canvas) = simpleWindow()
        canvas.failOnFirstMove = true

        val failure = runCatching { realignOffsetHeavyweightChildren(root) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(listOf(Point(1, 0), Point(0, 0)), canvas.moves)
        assertEquals(Point(0, 0), canvas.location)
    }

    @Test fun skipsQueuedRealignmentIfDisposedBeforeEdtRuns() {
        val (root, canvas) = simpleWindow()
        val remove = installX11CanvasAlignment(root, osName = "Linux", toolkitClassName = X11_TOOLKIT)
        SwingUtilities.invokeAndWait {
            root.notifyGraphicsConfiguration("screen-0", "screen-1")
            remove()
        }
        flushEdt()
        assertTrue(canvas.moves.isEmpty())
    }

    @Test fun skipsUndisplayableWindowWithoutArmingPendingRealignment() {
        val (root, canvas) = simpleWindow(showing = false)
        root.fakeDisplayable = false
        val remove = installX11CanvasAlignment(root, osName = "Linux", toolkitClassName = X11_TOOLKIT)
        try {
            root.notifyGraphicsConfiguration("screen-0", "screen-1")
            flushEdt()
            assertTrue(canvas.moves.isEmpty())

            SwingUtilities.invokeAndWait {
                root.fakeDisplayable = true
                root.fakeShowing = true
                root.dispatchEvent(ComponentEvent(root, ComponentEvent.COMPONENT_SHOWN))
            }
            flushEdt()
            assertTrue(canvas.moves.isEmpty())
        } finally {
            remove()
        }
    }

    @Test fun realignsWhenInitialGraphicsConfigurationChangesFromNull() {
        val (root, canvas) = simpleWindow()
        val remove = installX11CanvasAlignment(root, osName = "Linux", toolkitClassName = X11_TOOLKIT)
        try {
            root.notifyGraphicsConfiguration(null, "screen-1")
            flushEdt()
            assertEquals(listOf(Point(1, 0), Point(0, 0)), canvas.moves)
        } finally {
            remove()
        }
    }
}
