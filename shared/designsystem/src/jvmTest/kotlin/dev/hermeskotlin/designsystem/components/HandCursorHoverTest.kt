package dev.hermeskotlin.designsystem.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The desktop title bar sits on the window's root and reads each event after the app's controls (the Main pass),
 * counting an untaken one as the bar's. The system picks who gets a press from the event before it, so a hover
 * over a button in the bar's row has to reach the root taken, or the click turns into a window drag.
 */
@OptIn(ExperimentalTestApi::class)
class HandCursorHoverTest {
    @Test
    fun aHoverOverAHandCursorControlReachesTheRootTaken() = runSkikoComposeUiTest(size = Size(200f, 100f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        var clicks = 0
        setContent {
            Box(
                Modifier.fillMaxSize().testTag("window").pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                        }
                    }
                },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(32.dp).testTag("button").handCursor().clickable { clicks++ })
            }
        }

        val window = onNodeWithTag("window")
        window.performMouseInput { moveTo(Offset(4f, 4f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken, "a hover over the empty bar must stay the bar's, so it still drags")

        onNodeWithTag("button").performMouseInput { moveTo(center) }
        waitForIdle()
        assertEquals(true, lastHoverTaken, "a hover over a control must be taken, so the next press is the app's")

        onNodeWithTag("button").performMouseInput { moveBy(Offset(2f, 0f)) }
        waitForIdle()
        assertTrue(lastHoverTaken == true)

        onNodeWithTag("button").performMouseInput { click(center) }
        waitForIdle()
        assertEquals(1, clicks, "the control still gets its click")

        window.performMouseInput { moveTo(Offset(4f, 4f)) }
        waitForIdle()
        assertFalse(lastHoverTaken ?: true, "leaving the control gives the bar its hovers back")
    }

    @Test
    fun aDisabledHandCursorLeavesHoversToTheBar() = runSkikoComposeUiTest(size = Size(200f, 100f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        setContent {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                        }
                    }
                },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(32.dp).testTag("button").handCursor(enabled = false))
            }
        }

        onNodeWithTag("button").performMouseInput { moveTo(center) }
        waitForIdle()
        onNodeWithTag("button").performMouseInput { moveBy(Offset(2f, 0f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken)
    }
}
