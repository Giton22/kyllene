package dev.hermeskotlin.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.Search
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.PureBlack
import dev.hermeskotlin.designsystem.hermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CommandPaletteTest {

    private fun sampleItems(count: Int = 20): List<PaletteItem> = (1..count).map { i ->
        PaletteItem(
            group = if (i <= 5) "Go to" else "Chats",
            label = "Sample item $i",
            icon = if (i <= 5) Lucide.Search else Lucide.MessageSquare,
            hint = if (i == 1) "Ctrl+Shift+F" else null,
            run = {},
        )
    }

    @Composable
    private fun DesktopTheme(scheme: ColorScheme = ColorScheme.Dark, content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalDesktopLayout provides true) {
            hermesTheme(AccentPalette.Blue)(scheme) { content() }
        }
    }

    @Test
    fun footerStaysVisibleInShortWindow() = runSkikoComposeUiTest(
        size = Size(500f, 520f),
        density = Density(1f),
    ) {
        setContent {
            DesktopTheme {
                CommandPalette(visible = true, items = sampleItems(20), onDismiss = {})
            }
        }
        waitForIdle()
        val footer = onNode(hasText("20")).fetchSemanticsNode().boundsInRoot
        assertTrue(footer.height >= 10f, "Footer count was crushed to height=${footer.height}")
        assertTrue(footer.bottom <= 520f, "Footer count overflowed short window: bottom=${footer.bottom}")
    }

    @Test
    fun placeholderStaysSingleLineOnNarrowWidth() = runSkikoComposeUiTest(
        size = Size(360f, 640f),
        density = Density(1f, fontScale = 1.3f),
    ) {
        setContent {
            DesktopTheme {
                CommandPalette(visible = true, items = sampleItems(6), onDismiss = {})
            }
        }
        waitForIdle()
        val placeholder = onNode(hasText("Search chats, pages and actions")).fetchSemanticsNode().boundsInRoot
        assertTrue(
            placeholder.height <= 32f,
            "Placeholder wrapped to multiple lines at 360dp width: height=${placeholder.height}",
        )
    }

    @Test
    fun escKeycapClipsHoverIndicationAndDismisses() = runSkikoComposeUiTest(
        size = Size(640f, 520f),
        density = Density(2f),
    ) {
        var dismissed = 0
        setContent {
            DesktopTheme(ColorScheme.Dark) {
                CommandPalette(visible = true, items = sampleItems(6), onDismiss = { dismissed++ })
            }
        }
        waitForIdle()
        val escNode = onNode(hasContentDescription("Dismiss"))
        val before = escNode.captureToImage().toPixelMap()
        escNode.performMouseInput { moveTo(center) }
        waitForIdle()
        val after = escNode.captureToImage().toPixelMap()
        // Outer corner pixel of the keycap sits outside its 6dp rounded corner (12px at 2x density).
        assertEquals(
            before[0, 0],
            after[0, 0],
            "Hover indication bled outside the rounded Esc keycap corner",
        )
        // Inside the pill (clear of the border and text), hover must still tint the background.
        assertNotEquals(
            before[before.width / 2, 4],
            after[after.width / 2, 4],
            "Hover indication did not draw inside the Esc keycap",
        )
        escNode.performClick()
        waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun clearButtonAppearsForWhitespaceQuery() = runSkikoComposeUiTest(
        size = Size(640f, 520f),
        density = Density(1f),
    ) {
        setContent {
            DesktopTheme {
                CommandPalette(visible = true, items = sampleItems(6), onDismiss = {}, initialQuery = "   ")
            }
        }
        waitForIdle()
        onNode(hasContentDescription("Clear")).performClick()
        waitForIdle()
        // Clearing restores the placeholder.
        assertTrue(onNode(hasText("Search chats, pages and actions")).fetchSemanticsNode().boundsInRoot.width > 0f)
    }

    @Test
    fun rendersAcrossThemesAndFilteredStates() {
        for (scheme in listOf(ColorScheme.Light, ColorScheme.Dark, PureBlack)) {
            runSkikoComposeUiTest(size = Size(720f, 640f), density = Density(1f)) {
                setContent {
                    DesktopTheme(scheme) {
                        CommandPalette(visible = true, items = sampleItems(12), onDismiss = {}, initialQuery = "item 12")
                    }
                }
                waitForIdle()
                val match = onNode(hasText("Sample item 12")).fetchSemanticsNode().boundsInRoot
                assertTrue(match.width > 0f && match.height > 0f, "Matched row missing in $scheme")
                val count = onNode(hasText("1 / 12")).fetchSemanticsNode().boundsInRoot
                assertTrue(count.width > 0f && count.height > 0f, "Filtered footer count missing in $scheme")
            }
        }
    }
}
