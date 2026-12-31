package dev.hermeskotlin.designsystem.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.hermesTheme
import kotlin.test.Test

/**
 * A selection dragged around a table whose cells differ in height, rendered with the real [MarkdownText].
 *
 * Compose Multiplatform 1.13.0 can hand a cell a selection whose start is after its end, and drawing it throws
 * "Start(44) or End(25) is out of range". Fixed in androidx by commit 35f4013a957cf88674ad5b5992b0e4fdfbca3507
 * (issue 595191399); this passes once `compose-multiplatform` is a release that has it.
 */
@OptIn(ExperimentalTestApi::class)
class TableSelectionTest {

    @Test
    fun draggingAcrossCellsOfDifferentHeightsDraws() = runComposeUiTest {
        setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Light) {
                SelectionContainer { Box(Modifier.width(420.dp).testTag(REPLY)) { MarkdownText(TABLE) } }
            }
        }
        val reply = onNodeWithTag(REPLY)
        val size = reply.fetchSemanticsNode().size
        val points = (0 until STEPS).flatMap { y ->
            (0 until STEPS).map { x -> Offset(size.width * (x + 0.5f) / STEPS, size.height * (y + 0.5f) / STEPS) }
        }
        points.forEach { from ->
            reply.performMouseInput { moveTo(from); press() }
            points.forEach { to ->
                reply.performMouseInput { moveTo(to) }
                // The selection is only drawn, and so only fails, when a frame is.
                reply.captureToImage()
            }
            reply.performMouseInput { release() }
            // Past the double-click time, so the next press starts a plain selection.
            mainClock.advanceTimeBy(1_000)
        }
    }

    private companion object {
        const val REPLY = "reply"
        const val STEPS = 7
        val TABLE = """
            || Shop | Good for | Notes |
            ||---|---|---|
            || Alpha | Large weekly shop | Fresh counter, bakery and a long list of other things |
            || Beta | Cheap basics, small range, open until late in the evening | Own brand |
        """.trimMargin()
    }
}
