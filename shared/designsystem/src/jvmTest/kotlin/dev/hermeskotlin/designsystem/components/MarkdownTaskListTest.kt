package dev.hermeskotlin.designsystem.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.typography
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MarkdownTaskListTest {
    @Test
    fun mixedListShowsReadOnlyTaskStatesAndLeavesCodeAlone() = runComposeUiTest {
        val markdown = """
            - [ ] **Draft**
            - Ordinary
              - [X] [Review](https://example.org)
            - [x] Ship
            - [!] Invalid

            ~~~
            - [x] Literal
            ~~~
        """.trimIndent()
        setContent { HermesTheme(ColorScheme.Light) { MarkdownText(markdown) } }

        val tasks = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
        tasks.assertCountEquals(3)
        tasks[0].assertIsOff().assertHasNoClickAction()
        tasks[1].assertIsOn().assertHasNoClickAction()
        tasks[2].assertIsOn().assertHasNoClickAction()
        for (text in listOf("Draft", "Ordinary", "Review", "Ship", "[!] Invalid", "- [x] Literal")) {
            onNodeWithText(text).assertExists()
        }
    }

    @Test
    fun orderedTaskListKeepsGapBetweenCheckboxAndText() = runComposeUiTest {
        val markdown = """
            1. [ ] First
            2. [X] Second
        """.trimIndent()
        setContent { HermesTheme(ColorScheme.Light) { MarkdownText(markdown) } }

        val tasks = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
        tasks.assertCountEquals(2)
        tasks[0].assertIsOff().assertHasNoClickAction()
        tasks[1].assertIsOn().assertHasNoClickAction()

        val boxBounds = tasks[0].fetchSemanticsNode().boundsInRoot
        val textBounds = onNodeWithText("First").fetchSemanticsNode().boundsInRoot
        val gapPx = textBounds.left - boxBounds.right
        val minGapPx = with(density) { 4.dp.toPx() }
        assertTrue(
            gapPx >= minGapPx,
            "Expected gap >= ${minGapPx}px between ordered task checkbox and text, got ${gapPx}px " +
                "(box=$boxBounds, text=$textBounds)",
        )
    }

    @Test
    fun checkboxCentersVerticallyOnLargeFontScale() = runComposeUiTest {
        setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                HermesTheme(ColorScheme.Dark) { MarkdownText("- [X] Large") }
            }
        }

        val boxBounds = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))[0]
            .fetchSemanticsNode().boundsInRoot
        val textBounds = onNodeWithText("Large").fetchSemanticsNode().boundsInRoot
        val boxCenterY = (boxBounds.top + boxBounds.bottom) / 2f
        val textCenterY = (textBounds.top + textBounds.bottom) / 2f
        val tolerancePx = with(density) { 4.dp.toPx() }
        assertTrue(
            boxBounds.top > textBounds.top,
            "Expected checkbox to be pushed down from top edge on large font scale (box=$boxBounds, text=$textBounds)",
        )
        assertTrue(
            abs(boxCenterY - textCenterY) <= tolerancePx,
            "Expected checkbox center ($boxCenterY) within ${tolerancePx}px of text center ($textCenterY) " +
                "(box=$boxBounds, text=$textBounds)",
        )
    }

    @Test
    fun compactTextStyleCheckboxFitsWithinLineHeight() = runComposeUiTest {
        setContent {
            HermesTheme(ColorScheme.Light) {
                MarkdownText("- [x] Compact", textStyle = Theme[typography][bodySmall])
            }
        }

        val boxBounds = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))[0]
            .fetchSemanticsNode().boundsInRoot
        val textBounds = onNodeWithText("Compact").fetchSemanticsNode().boundsInRoot
        assertTrue(
            boxBounds.height <= textBounds.height + 0.5f,
            "Expected compact task checkbox height (${boxBounds.height}) <= text line height (${textBounds.height})",
        )
    }

    @Test
    fun emptyAndBlockquotedTaskItemsRenderInDarkTheme() = runComposeUiTest {
        val markdown = """
            - [ ]

            > - [X] Quoted
        """.trimIndent()
        setContent { HermesTheme(ColorScheme.Dark) { MarkdownText(markdown) } }

        val tasks = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
        tasks.assertCountEquals(2)
        tasks[0].assertIsOff().assertHasNoClickAction()
        tasks[1].assertIsOn().assertHasNoClickAction()
        onNodeWithText("Quoted").assertExists()
    }
}
