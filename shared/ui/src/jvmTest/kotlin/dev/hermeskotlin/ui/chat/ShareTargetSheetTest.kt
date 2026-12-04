package dev.hermeskotlin.ui.chat

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.preview.ChatSamples
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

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

    @Test
    fun olderPinnedChatsPastTheTwelveRowCapStillShowUnderPinned() = runComposeUiTest {
        val many = (1..13).map { SessionSummary(id = "r$it", title = "Recent chat $it") } +
            SessionSummary(id = "p1", title = "Older pinned chat", pinned = true)
        var picked: String? = null
        setContent {
            HermesTheme(ColorScheme.Dark) {
                ShareTargetSheet(visible = true, chats = many, loading = false, onPick = { picked = it.id }, onNewChat = {}, onDismiss = {})
            }
        }

        onNodeWithContentDescription("Pinned").assertIsDisplayed()
        onNodeWithContentDescription("Recent").assertIsDisplayed()
        onNodeWithText("Older pinned chat").assertIsDisplayed().performClick()
        assertEquals("p1", picked)
        onNodeWithText("Recent chat 12").assertDoesNotExist()
    }

    @Test
    fun subtitleSkipsDuplicatesAndFallsBackPastBlankPreview() = runComposeUiTest {
        val rows = listOf(
            SessionSummary(id = "dup", title = "Weekend trip", preview = "  Weekend trip  \nSecond line"),
            SessionSummary(id = "blank", title = "Budget notes", preview = "   ", snippet = "March totals\nExtra"),
            SessionSummary(id = "notitle", title = null, preview = "First prompt only"),
        )
        setContent {
            HermesTheme(ColorScheme.Dark) {
                ShareTargetSheet(visible = true, chats = rows, loading = false, onPick = {}, onNewChat = {}, onDismiss = {})
            }
        }

        onAllNodesWithText("Weekend trip", useUnmergedTree = true).assertCountEquals(1)
        onNodeWithText("March totals", useUnmergedTree = true).assertIsDisplayed()
        onAllNodesWithText("First prompt only", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun unreadRowExposesAccessibilityDescriptionAndAge() = runComposeUiTest {
        val nowSeconds = Clock.System.now().epochSeconds.toDouble()
        val rows = listOf(
            SessionSummary(id = "u1", title = "Unread thread", unread = false, lastActive = nowSeconds - 180),
            SessionSummary(id = "r1", title = "Already read", unread = true, lastActive = nowSeconds - 3600),
        )
        setContent {
            HermesTheme(ColorScheme.Dark) {
                ShareTargetSheet(
                    visible = true,
                    chats = rows,
                    loading = false,
                    onPick = {},
                    onNewChat = {},
                    onDismiss = {},
                    unreadIds = setOf("u1"),
                )
            }
        }

        onAllNodesWithContentDescription("New reply", useUnmergedTree = true).assertCountEquals(1)
        onNodeWithText("3m", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("1h", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun emptySectionHeadingsAreHidden() = runComposeUiTest {
        setContent {
            HermesTheme(ColorScheme.Dark) {
                ShareTargetSheet(
                    visible = true,
                    chats = listOf(SessionSummary(id = "p1", title = "Only pinned", pinned = true)),
                    loading = false,
                    onPick = {},
                    onNewChat = {},
                    onDismiss = {},
                )
            }
        }

        onNodeWithContentDescription("Pinned").assertIsDisplayed()
        onNodeWithContentDescription("Recent").assertDoesNotExist()
    }

    @Test
    fun sheetFitsAt360DpInLightAndDarkThemes() {
        val nowSeconds = Clock.System.now().epochSeconds.toDouble()
        val longTitle = "Very long conversation title that must ellipsize cleanly on narrow screens"
        val longSubtitle = "First line of a very long preview message that should not push the recency age off screen"
        val rows = listOf(
            SessionSummary(
                id = "long-unread",
                title = longTitle,
                preview = longSubtitle,
                pinned = true,
                lastActive = nowSeconds - 420,
            ),
        ) + ChatSamples.sessions(nowSeconds)

        for (scheme in listOf(ColorScheme.Dark, ColorScheme.Light)) {
            runSkikoComposeUiTest(size = Size(360f, 800f)) {
                setContent {
                    HermesTheme(scheme) {
                        ShareTargetSheet(
                            visible = true,
                            chats = rows,
                            loading = false,
                            onPick = {},
                            onNewChat = {},
                            onDismiss = {},
                            unreadIds = setOf("long-unread", "s3"),
                        )
                    }
                }

                onNodeWithText("Share to a chat").assertIsDisplayed()
                onNodeWithText("New chat").assertIsDisplayed()
                onNodeWithContentDescription("Pinned").assertIsDisplayed()
                onNodeWithContentDescription("Recent").assertIsDisplayed()
                val ageBounds = onNodeWithText("7m", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue(ageBounds.right <= 360.dp, "Age clipped past 360dp in $scheme: $ageBounds")
            }
        }
    }
}
