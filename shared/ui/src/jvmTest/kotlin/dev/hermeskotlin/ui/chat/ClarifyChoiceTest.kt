package dev.hermeskotlin.ui.chat

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ClarifyQuestion
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class ClarifyChoiceTest {
    @Test
    fun choicesExposeTheirStateBeforeSending() = runComposeUiTest {
        val questions = listOf(
            ClarifyQuestion("fruit", "Fruit?", listOf("Apples", "Pears"), multiSelect = true),
            ClarifyQuestion("drink", "Drink?", listOf("Coffee", "Tea")),
        )
        setContent {
            HermesTheme(ColorScheme.Light) {
                InputRequestPanel(listOf(InputRequest.Clarify("ask", questions)), connected = true, onAnswer = { _, _ -> })
            }
        }
        onNodeWithText("Apples").assertIsOff().performClick().assertIsOn()
        onNodeWithText("Pears").assertIsOff()
        mainClock.advanceTimeBy(1_000)
        onNodeWithText("Next").performClick()
        onNodeWithText("Coffee").performClick().assertIsSelected()
        onNodeWithText("Tea").performClick().assertIsSelected()
        onNodeWithText("Coffee").assertIsNotSelected()
    }
}
