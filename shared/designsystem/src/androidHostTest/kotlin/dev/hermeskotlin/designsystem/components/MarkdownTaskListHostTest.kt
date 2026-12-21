package dev.hermeskotlin.designsystem.components

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.typography
import kotlin.math.abs
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownTaskListHostTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun mixedListShowsReadOnlyTaskStatesAndLeavesCodeAlone() {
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
        composeRule.setContent { HermesTheme(ColorScheme.Light) { MarkdownText(markdown) } }
        composeRule.waitForIdle()

        val tasks = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
        tasks.assertCountEquals(3)
        tasks[0].assertIsOff().assertHasNoClickAction()
        tasks[1].assertIsOn().assertHasNoClickAction()
        tasks[2].assertIsOn().assertHasNoClickAction()
        for (text in listOf("Draft", "Ordinary", "Review", "Ship", "[!] Invalid", "- [x] Literal")) {
            composeRule.onNodeWithText(text).assertExists()
        }
    }

    @Test
    fun orderedTaskListKeepsGapBetweenCheckboxAndText() {
        val markdown = """
            1. [ ] First
            2. [X] Second
        """.trimIndent()
        composeRule.setContent { HermesTheme(ColorScheme.Light) { MarkdownText(markdown) } }
        composeRule.waitForIdle()

        val tasks = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
        tasks.assertCountEquals(2)
        tasks[0].assertIsOff().assertHasNoClickAction()
        tasks[1].assertIsOn().assertHasNoClickAction()

        val boxBounds = tasks[0].fetchSemanticsNode().boundsInRoot
        val textBounds = composeRule.onNodeWithText("First").fetchSemanticsNode().boundsInRoot
        val gapPx = textBounds.left - boxBounds.right
        val minGapPx = with(composeRule.density) { 4.dp.toPx() }
        assertTrue(
            gapPx >= minGapPx,
            "Expected gap >= ${minGapPx}px between ordered task checkbox and text, got ${gapPx}px " +
                "(box=$boxBounds, text=$textBounds)",
        )
    }

    @Test
    fun checkboxCentersVerticallyOnLargeFontScale() {
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                HermesTheme(ColorScheme.Dark) { MarkdownText("- [X] Large") }
            }
        }
        composeRule.waitForIdle()

        val boxBounds = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))[0]
            .fetchSemanticsNode().boundsInRoot
        val textBounds = composeRule.onNodeWithText("Large").fetchSemanticsNode().boundsInRoot
        val boxCenterY = (boxBounds.top + boxBounds.bottom) / 2f
        val textCenterY = (textBounds.top + textBounds.bottom) / 2f
        val tolerancePx = with(composeRule.density) { 3.dp.toPx() }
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
    fun compactTextStyleCheckboxFitsWithinLineHeight() {
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                MarkdownText("- [x] Compact", textStyle = Theme[typography][bodySmall])
            }
        }
        composeRule.waitForIdle()

        val boxBounds = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))[0]
            .fetchSemanticsNode().boundsInRoot
        val textBounds = composeRule.onNodeWithText("Compact").fetchSemanticsNode().boundsInRoot
        assertTrue(
            boxBounds.height <= textBounds.height + 0.5f,
            "Expected compact task checkbox height (${boxBounds.height}) <= text line height (${textBounds.height})",
        )
    }

    private class RegisterHostActivity : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                base.evaluate()
            }
        }
    }
}
