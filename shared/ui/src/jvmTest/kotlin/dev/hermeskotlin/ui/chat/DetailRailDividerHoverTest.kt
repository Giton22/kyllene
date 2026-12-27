package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalTestApi::class)
class DetailRailDividerHoverTest {
    @Test
    fun aHoverOverTheDetailRailDividerReachesTheRootTaken() = runSkikoComposeUiTest(size = Size(300f, 160f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        setContent {
            HermesTheme {
                Box(
                    Modifier.fillMaxSize().testTag("window").pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                            }
                        }
                    },
                ) {
                    DetailRailDivider(
                        width = 300.dp,
                        limits = 240.dp..480.dp,
                        onDragWidth = {},
                        onSaveWidth = {},
                        modifier = Modifier.align(Alignment.Center).testTag("divider"),
                    )
                }
            }
        }

        val window = onNodeWithTag("window")
        window.performMouseInput { moveTo(Offset(10f, 20f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken, "empty space beside the divider stays the title bar's")

        val bounds = onNodeWithTag("divider").fetchSemanticsNode().boundsInWindow
        window.performMouseInput { moveTo(Offset(bounds.center.x, 20f)) }
        waitForIdle()
        assertEquals(true, lastHoverTaken, "hovering the detail rail divider in the top 40dp must claim hover")

        window.performMouseInput { moveTo(Offset(10f, 20f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken, "leaving the divider gives the bar its hovers back")
    }
}
