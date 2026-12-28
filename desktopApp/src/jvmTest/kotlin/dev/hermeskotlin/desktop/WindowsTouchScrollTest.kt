@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package dev.hermeskotlin.desktop

import androidx.compose.foundation.gestures.ScrollConfig
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import dev.hermeskotlin.desktop.web.browserWheelDelta
import java.awt.Canvas
import java.awt.event.InputEvent
import java.awt.event.MouseWheelEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WindowsTouchScrollTest {
    private val platform = object : ScrollConfig {
        override fun Density.calculateMouseWheelScroll(event: PointerEvent, bounds: IntSize) = Offset(12f, 34f)
    }
    private val config = WindowsTouchScroll(platform, 1.5f)

    private fun input(type: Int, rotation: Double, shift: Boolean = false) =
        MouseWheelEvent(
            Canvas(), MouseWheelEvent.MOUSE_WHEEL, 0L, if (shift) InputEvent.SHIFT_DOWN_MASK else 0,
            0, 0, 0, 0, 0, false, type, 1, rotation.toInt(), rotation,
        )

    private fun wheel(type: Int, rotation: Double, shift: Boolean = false): Offset {
        val wheel = input(type, rotation, shift)
        val event = PointerEvent(
            emptyList(), PointerButtons(0), PointerKeyboardModifiers(0), PointerEventType.Scroll, wheel, null,
        )
        return with(config) { Density(2f).calculateMouseWheelScroll(event, IntSize(800, 600)) }
    }

    @Test fun touchMovesByScreenPixelsAndTapsStayStill() {
        assertEquals(Offset.Zero, wheel(2, 1.0))
        assertEquals(Offset(0f, 60f), wheel(3, -40.0))
        assertEquals(Offset(0f, -15f), wheel(3, 10.0))
        assertEquals(Offset(-15f, 0f), wheel(3, 10.0, shift = true))
        assertEquals(Offset.Zero, wheel(4, 1.0))
    }

    @Test fun mouseAndTrackpadStayWithCompose() {
        for (type in listOf(MouseWheelEvent.WHEEL_UNIT_SCROLL, MouseWheelEvent.WHEEL_BLOCK_SCROLL)) {
            for (rotation in listOf(-1.0, 0.25, 1.0)) {
                assertEquals(Offset(12f, 34f), wheel(type, rotation))
                assertEquals(Offset(12f, 34f), wheel(type, rotation, shift = true))
            }
        }
    }

    @Test fun onlyHeldTouchUpdatesLoseTheSpuriousMouseButton() {
        fun held(type: Int) = MouseWheelEvent(
            Canvas(), MouseWheelEvent.MOUSE_WHEEL, 42L, InputEvent.BUTTON1_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK,
            10, 20, 110, 120, 0, false, type, 1, -2, -2.0,
        )
        assertNull(held(MouseWheelEvent.WHEEL_UNIT_SCROLL).touchWithoutButton())
        assertNull(held(MouseWheelEvent.WHEEL_BLOCK_SCROLL).touchWithoutButton())
        val update = checkNotNull(held(3).touchWithoutButton())
        assertEquals(InputEvent.SHIFT_DOWN_MASK, update.modifiersEx)
        assertEquals(-2.0, update.preciseWheelRotation)
        assertEquals(3, update.scrollType)
        assertNull(update.touchWithoutButton())
    }

    @Test fun embeddedPagesGetTouchPixelsAndWheelNotches() {
        assertEquals(0, input(2, 1.0).browserWheelDelta(windows = true))
        assertEquals(-10, input(3, -8.0).browserWheelDelta(windows = true))
        assertEquals(3, input(3, 2.0).browserWheelDelta(windows = true))
        assertEquals(12, input(3, 10.0).browserWheelDelta(windows = true))
        assertEquals(0, input(4, 1.0).browserWheelDelta(windows = true))
        assertEquals(120, input(3, 1.0).browserWheelDelta(windows = false))
        assertEquals(120, input(MouseWheelEvent.WHEEL_UNIT_SCROLL, 1.0).browserWheelDelta(windows = true))
        assertEquals(-30, input(MouseWheelEvent.WHEEL_UNIT_SCROLL, -0.25).browserWheelDelta(windows = true))
    }
}
