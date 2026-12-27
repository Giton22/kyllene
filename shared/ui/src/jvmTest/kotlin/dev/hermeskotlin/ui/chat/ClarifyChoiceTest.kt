package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertTrue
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
    fun reviewHeaderStopsTheTaskWithoutAnsweringTheQueue() = runComposeUiTest {
        val question = InputRequest.Clarify("srq-1", listOf(ClarifyQuestion(null, "[Review v1] Draft\n1. Map")))
        val next = InputRequest.Clarify("srq-2", listOf(ClarifyQuestion(null, "Color?")))
        val current = mutableStateOf(question)
        var stops = 0
        setContent {
            HermesTheme(ColorScheme.Light) {
                InputRequestPanel(listOf(current.value, next), true, { _, _ -> error("Unexpected reply") }, { stops++ })
            }
        }
        onNodeWithText("+1 more").assertExists()
        onNodeWithText("Stop task").performClick()
        runOnIdle { current.value = InputRequest.Clarify("srq-3", listOf(ClarifyQuestion(null, "[Review v1]"))) }
        onNodeWithText("Stop task").performClick()
        runOnIdle { assertEquals(2, stops) }
    }

    @Test
    fun reviewWaitsForEveryChoiceAndStartsAFreshRound() = runComposeUiTest {
        val first = InputRequest.Clarify("srq-p1", listOf(ClarifyQuestion(null, "[Review v1] Draft\n1. Title\n2. Map")))
        val remaining = InputRequest.Clarify("srq-p2", listOf(ClarifyQuestion(null, "[Review v1] Revision\n1. Map")))
        val current = mutableStateOf(first)
        val replies = mutableListOf<Pair<String, JsonObject>>()
        setContent {
            HermesTheme(ColorScheme.Light) {
                InputRequestPanel(listOf(current.value), connected = true, onAnswer = { request, result ->
                    replies += request.id to result
                    current.value = remaining
                })
            }
        }
        onNodeWithText("Submit feedback").assertIsNotEnabled()
        onNodeWithContentDescription("Title, Approve").performClick().assertIsSelected()
        onNodeWithText("Submit feedback").assertIsNotEnabled()
        onNodeWithContentDescription("Map, Skip").performClick().assertIsSelected()
        onNodeWithContentDescription("Map, Change").performClick().assertIsSelected()
        onNodeWithContentDescription("Map, Skip").assertIsNotSelected()
        onAllNodes(hasSetTextAction())[1].performTextInput("Use rail lines")
        runOnIdle { assertTrue(replies.isEmpty()) }
        onNodeWithText("Submit feedback").performScrollTo().performClick()
        runOnIdle {
            val (id, result) = replies.single()
            assertEquals("srq-p1", id)
            assertEquals(setOf("answer"), result.keys)
            val answer = result.getValue("answer").jsonPrimitive.content
            assertTrue(answer.contains("Approve"))
            assertTrue(answer.contains("Change"))
            assertTrue(answer.contains("Use rail lines"))
        }
        onNodeWithContentDescription("Map, Change").assertIsNotSelected()
        onNodeWithText("Use rail lines").assertDoesNotExist()
        onNodeWithText("Submit feedback").assertIsNotEnabled()
        onNodeWithContentDescription("Map, Skip").performClick()
        onNodeWithText("Submit feedback").performClick()
        runOnIdle {
            assertEquals(listOf("srq-p1", "srq-p2"), replies.map { it.first })
            assertTrue(replies.last().second.getValue("answer").jsonPrimitive.content.contains("Skip"))
        }
    }

    @Test
    fun remountKeepsOnlyTheSameRequestsDraft() = runComposeUiTest {
        val first = InputRequest.Clarify("srq-p1", listOf(ClarifyQuestion(null, "[Review v1] Draft\n1. Map")))
        val current = mutableStateOf<InputRequest.Clarify?>(first)
        setContent {
            HermesTheme(ColorScheme.Light) {
                current.value?.let { InputRequestPanel(listOf(it), connected = true, onAnswer = { _, _ -> }) }
            }
        }
        onNodeWithContentDescription("Map, Change").performClick()
        onAllNodes(hasSetTextAction())[0].performTextInput("North")
        runOnIdle { current.value = null }
        runOnIdle { current.value = first }
        onNodeWithContentDescription("Map, Change").assertIsSelected()
        onNodeWithText("North").assertExists()
        runOnIdle { current.value = null }
        runOnIdle { current.value = InputRequest.Clarify(first.id, first.questions) }
        onNodeWithContentDescription("Map, Change").assertIsNotSelected()
        onNodeWithText("North").assertDoesNotExist()
    }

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
