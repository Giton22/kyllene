package dev.hermeskotlin.ui.chat

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.HermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ShareTargetSheetTest {
    private val chats = listOf(
        SessionSummary(id = "s1", title = "Groceries"),
        SessionSummary(id = "s2", title = "Roof quotes"),
    )

    @Test
    fun aShareGoesIntoTheChatItNames() = runComposeUiTest {
        var picked: String? = null
        setContent {
            HermesTheme(ColorScheme.Dark) {
                ShareTargetSheet(visible = true, chats = chats, loading = false, onPick = { picked = it.id }, onNewChat = {}, onDismiss = {})
            }
        }

        onNodeWithText("Roof quotes").performClick()

        assertEquals("s2", picked)
    }

    @Test
    fun aShareCanStartANewChatInstead() = runComposeUiTest {
        var newChat = false
        setContent {
            HermesTheme(ColorScheme.Dark) {
                ShareTargetSheet(visible = true, chats = chats, loading = false, onPick = {}, onNewChat = { newChat = true }, onDismiss = {})
            }
        }

        onNodeWithText("New chat").performClick()

        assertTrue(newChat)
    }

    @Test
    fun aChatListStillArrivingLeavesTheNewChatRowToPick() = runComposeUiTest {
        setContent {
            HermesTheme(ColorScheme.Dark) {
                ShareTargetSheet(visible = true, chats = emptyList(), loading = true, onPick = {}, onNewChat = {}, onDismiss = {})
            }
        }

        onNodeWithText("New chat").assertIsDisplayed()
    }
}
