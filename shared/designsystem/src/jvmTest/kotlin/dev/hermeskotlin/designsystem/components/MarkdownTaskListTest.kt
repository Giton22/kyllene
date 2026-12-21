package dev.hermeskotlin.designsystem.components

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test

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
}
