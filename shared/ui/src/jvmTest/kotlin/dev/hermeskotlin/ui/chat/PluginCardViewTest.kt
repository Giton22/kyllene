package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.PluginFact
import dev.hermeskotlin.core.chat.PluginResult
import dev.hermeskotlin.core.chat.TranscriptEvent
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class PluginCardViewTest {
    @Test
    fun resultGroupsEachLabelWithItsValueAndCanReturnToText() {
        for (scheme in listOf(ColorScheme.Light, ColorScheme.Dark)) runComposeUiTest {
            var snapshot by mutableStateOf(
                PluginResult("digest", 1, "Two items", emptyList(), false, listOf(PluginFact("New items", "2")))
            )
            setContent {
                HermesTheme(scheme) {
                    Box(Modifier.size(360.dp, 500.dp)) { PluginResultText(snapshot) }
                }
            }
            onNodeWithText("New items").assertIsDisplayed()
            onNodeWithText("2").assertIsDisplayed()
            runOnUiThread { snapshot = snapshot.copy(revision = 2, text = "Done", facts = emptyList()) }
            onNodeWithText("New items").assertDoesNotExist()
            onNodeWithText("Done").assertIsDisplayed()
        }
    }


    @Test
    fun pluginCardRendersOpenByDefaultAndTogglesInBothThemesAt360dp() {
        for (scheme in listOf(ColorScheme.Light, ColorScheme.Dark)) runComposeUiTest {
            setContent {
                HermesTheme(scheme) {
                    Box(Modifier.size(360.dp, 500.dp)) {
                        TranscriptEventRow(
                            TranscriptEvent.PluginCard(
                                text = "Build 42 passed in 18s.",
                                pluginId = "example-plugin",
                                cardId = "build-42",
                            ),
                        )
                    }
                }
            }
            onNodeWithText("example-plugin").assertIsDisplayed()
            onNodeWithText("Build 42 passed in 18s.").assertIsDisplayed()
            onNodeWithText("example-plugin").performClick()
            onNodeWithText("Build 42 passed in 18s.").assertDoesNotExist()
            onNodeWithText("example-plugin").performClick()
            onNodeWithText("Build 42 passed in 18s.").assertIsDisplayed()
        }
    }

    @Test
    fun pluginCardDisclosureKeyDoesNotCollideAcrossHyphenatedIds() = runComposeUiTest {
        var card by mutableStateOf(
            TranscriptEvent.PluginCard(text = "First card body", pluginId = "card", cardId = "demo-1"),
        )
        setContent {
            HermesTheme(ColorScheme.Light) {
                Box(Modifier.size(360.dp, 500.dp)) {
                    TranscriptEventRow(card)
                }
            }
        }
        onNodeWithText("First card body").assertIsDisplayed()
        onNodeWithText("card").performClick()
        onNodeWithText("First card body").assertDoesNotExist()

        runOnUiThread {
            card = TranscriptEvent.PluginCard(text = "Second card body", pluginId = "card-demo", cardId = "1")
        }
        onNodeWithText("Second card body").assertIsDisplayed()
    }

    @Test
    fun pluginCardHandlesMissingPluginIdAndUnusualMarkdownText() = runComposeUiTest {
        val body = "Summary line\r\n\r\n```text\r\n${"x".repeat(120)}\r\n```"
        setContent {
            HermesTheme(ColorScheme.Dark) {
                Box(Modifier.size(360.dp, 500.dp)) {
                    TranscriptEventRow(TranscriptEvent.PluginCard(text = body, pluginId = null, cardId = null))
                }
            }
        }
        onNodeWithText("Plugins").assertIsDisplayed()
        onNodeWithText("Summary line", substring = true).assertIsDisplayed()
    }
}
