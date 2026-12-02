package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.Waiting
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

    @Test
    fun arrowKeysMoveBetweenDesktopDockTabs() = runSkikoComposeUiTest(size = Size(240f, 640f)) {
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides true) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                    SessionsSidebarSample(sessions = emptyList(), selectedId = null)
                }
            }
        }

        val chats = onNode(hasContentDescription("Chats") and hasClickAction())
        val bots = onNode(hasContentDescription("Bots, 1") and hasClickAction())
        val hub = onNode(hasContentDescription("Hub, 2") and hasClickAction())
        chats.performSemanticsAction(SemanticsActions.RequestFocus)
        chats.performKeyInput { pressKey(Key.DirectionRight) }
        bots.assertIsSelected().assertIsFocused()
        bots.performKeyInput { pressKey(Key.DirectionRight) }
        hub.assertIsSelected().assertIsFocused()
        onNode(hasText("Inbox") and hasClickAction()).assertExists()
        hub.performKeyInput { pressKey(Key.DirectionLeft) }
        bots.assertIsSelected().assertIsFocused()
    }

    @Test
    fun statusPillsFilterTheChatsAndClickingTheActivePillClearsIt() =
        runSkikoComposeUiTest(size = Size(304f, 640f)) {
            setContent {
                CompositionLocalProvider(LocalDesktopLayout provides true) {
                    hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                        SessionsSidebarSample(
                            sessions = listOf(
                                SessionSummary("work", "Work in progress", lastActive = 1_800_000_000.0),
                                SessionSummary("wait", "Waiting chat", lastActive = 1_800_000_000.0),
                                SessionSummary("idle", "Idle chat", lastActive = 1_800_000_000.0),
                            ),
                            selectedId = null,
                            statuses = mapOf("work" to RowStatus(running = true), "wait" to RowStatus(waiting = Waiting.Unknown)),
                            nowMillis = 1_800_000_000_000L,
                        )
                    }
                }
            }

            val running = onNode(hasContentDescription("Running, 1") and hasClickAction())
            val needsYou = onNode(hasContentDescription("Needs you, 1") and hasClickAction())
            val work = onNode(hasText("Work in progress"))
            val waiting = onNode(hasText("Waiting chat"))
            val idle = onNode(hasText("Idle chat"))
            onNode(hasText("All") and hasClickAction()).assertDoesNotExist()

            running.performClick()
            work.assertExists()
            waiting.assertDoesNotExist()
            idle.assertDoesNotExist()
            running.performClick()
            idle.assertExists()

            needsYou.performClick()
            waiting.assertExists()
            work.assertDoesNotExist()
            idle.assertDoesNotExist()
            needsYou.performClick()
            work.assertExists()
            idle.assertExists()
        }
}
