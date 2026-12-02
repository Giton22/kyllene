package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.hermesTheme
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSidebarDockTest {
    @Test
    fun hubOpensFromTheBottomDockAndChatsReturnsToTheGroupedList() =
        runSkikoComposeUiTest(size = Size(320f, 640f)) {
            setContent {
                CompositionLocalProvider(LocalDesktopLayout provides true) {
                    hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                        SessionsSidebarSample(
                            sessions = listOf(SessionSummary("sample", "Sample chat", lastActive = 1_800_000_000.0)),
                            selectedId = "sample",
                            nowMillis = 1_800_000_000_000L,
                        )
                    }
                }
            }

            val hub = onNode(hasContentDescription("Hub, 2") and hasClickAction())
            assertTrue(hub.fetchSemanticsNode().boundsInRoot.top > 550f)
            val newChat = onNode(hasContentDescription("New chat") and hasClickAction())
            assertTrue(newChat.fetchSemanticsNode().boundsInRoot.top > 550f)
            onNode(hasText("Sample chat")).assertExists()
            hub.performClick()
            onNode(hasText("Inbox") and hasClickAction()).assertExists()
            onNode(hasText("Sample chat")).assertDoesNotExist()
            onNode(hasContentDescription("Chats") and hasClickAction()).performClick()
            onNode(hasText("Sample chat")).assertExists()
            onNode(hasText("Today", ignoreCase = true)).assertExists()
        }
}
