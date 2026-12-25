package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.hermesTheme
import dev.hermeskotlin.ui.LocalShortcuts
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutBus
import dev.hermeskotlin.ui.preview.PreviewChatActions
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.VoiceChatState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Opening the real transcript while the saved copy gives way to the gateway's paged history. */
@OptIn(ExperimentalTestApi::class)
class ChatOpeningPositionTest {
    private fun rows(range: IntRange) = range.map {
        ChatMessage.Assistant("row-$it", text = "Reply $it", timestamp = it * 10.0)
    }

    private inner class History(range: IntRange) {
        var state by mutableStateOf(ChatState(
            storedSessionId = "chat", historyLoaded = true, savedCopyAt = 1,
            messages = rows(range),
        ))
        var owner by mutableStateOf("first-owner")
        var readUpTo by mutableStateOf<Double?>(50.0)
        var visit by mutableStateOf<Any?>("first-visit")
        var shown by mutableStateOf(true)
        var viewport: TranscriptViewport? = null
        var onReadLatest by mutableStateOf<(() -> Unit)?>(null)
        var connected by mutableStateOf(true)
        val shortcuts = ShortcutBus()
        var pages = 0
        val actions = object : ChatActions by PreviewChatActions() {
            override fun loadOlder() {
                if (!state.loadingOlder) {
                    pages++
                    state = state.copy(loadingOlder = true)
                }
            }
        }
    }

    private fun ComposeUiTest.show(history: History, readUpTo: Double? = 50.0, dark: Boolean = true) {
        history.readUpTo = readUpTo
        setContent {
            hermesTheme(AccentPalette.Blue)(if (dark) ColorScheme.Dark else ColorScheme.Light) {
                CompositionLocalProvider(LocalDesktopLayout provides true, LocalShortcuts provides history.shortcuts) {
                    Box(Modifier.size(360.dp, 640.dp)) { if (history.shown) history.Conversation() }
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun aPageOfOnlyUnreadMessagesOpensAtTheNewestWithoutLoadingMore() = runComposeUiTest {
        val history = History(11..30)
        show(history)
        runOnIdle { history.state = history.state.copy(messages = rows(21..40), savedCopyAt = null, olderMessages = true) }
        waitForIdle()

        assertEquals(0, history.pages)
        onNodeWithText("New messages").assertDoesNotExist()
        onNodeWithText("Reply 40").assertIsDisplayed()
    }

    /** Few messages, as a page mostly of tool calls gives, that still fill the screen. */
    private fun tallRows(range: IntRange) = range.map {
        ChatMessage.Assistant("row-$it", text = "Reply $it\n\n" + "A line of the answer.\n\n".repeat(20), timestamp = it * 10.0)
    }

    private fun History.pageArrives(messages: List<ChatMessage>) {
        state = state.copy(messages = messages, loadingOlder = false)
    }

    @Test
    fun olderPagesLoadOnlyAsTheReaderScrollsUp() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = tallRows(39..40), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        assertEquals(0, history.pages)

        val list = onNode(hasScrollToIndexAction())
        list.performTouchInput { swipeDown() }
        waitForIdle()
        assertEquals(1, history.pages)
        // A page that adds nothing to see doesn't bring the next one by itself.
        runOnIdle { history.pageArrives(tallRows(39..40)) }
        waitForIdle()
        assertEquals(1, history.pages)

        list.performTouchInput { swipeDown() }
        waitForIdle()
        assertEquals(2, history.pages)
        runOnIdle { history.pageArrives(tallRows(38..40)) }
        waitForIdle()
        assertEquals(2, history.pages)

        list.performTouchInput { swipeUp() }
        waitForIdle()
        assertEquals(2, history.pages)
    }

    @Test
    fun theWheelAtTheVeryTopLoadsAnotherPage() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = tallRows(39..40), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        val list = onNode(hasScrollToIndexAction())
        list.performMouseInput { moveTo(center); scroll(-10000f) }
        waitForIdle()
        assertEquals(1, history.pages)
        runOnIdle { history.pageArrives(tallRows(39..40)) }
        waitForIdle()
        assertEquals(1, history.pages)

        list.performMouseInput { scroll(-10f) }
        waitForIdle()
        assertEquals(2, history.pages)
    }

    @Test
    fun aPageThatLeavesRoomOnTheScreenGetsOneMore() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = rows(40..40), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        assertEquals(1, history.pages)
        runOnIdle { history.pageArrives(rows(39..40)) }
        waitForIdle()
        assertEquals(1, history.pages)

        // The list is too short to scroll; pulling it down still asks for more.
        onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
        waitForIdle()
        assertEquals(2, history.pages)
    }

    /** A background turn the bot kept silent about: a hidden prompt, and no reply. */
    private fun silentTurn(row: Int) = ChatMessage.User("row-$row", "", timestamp = row * 10.0, hidden = true)

    @Test
    fun pagesLoadUntilOneShowsSomething() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = listOf(silentTurn(40)), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        assertEquals(1, history.pages)
        runOnIdle { history.pageArrives(listOf(silentTurn(39), silentTurn(40))) }
        waitForIdle()
        assertEquals(2, history.pages)

        // The short page that does show something isn't followed by another to fill the screen.
        runOnIdle { history.pageArrives(rows(38..38) + silentTurn(39) + silentTurn(40)) }
        waitForIdle()
        assertEquals(2, history.pages)
        onNodeWithText("Reply 38").assertIsDisplayed()
    }

    @Test
    fun aNewestPageOfNoMessagesIsNotShownAsANewChat() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = emptyList(), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = 385.0)
        assertEquals(1, history.pages)
        runOnIdle { history.pageArrives(tallRows(38..39)) }
        waitForIdle()
        assertEquals(1, history.pages)
        // The unread line waited for messages to go by.
        onNodeWithText("New messages").assertIsDisplayed()
    }

    @Test
    fun aPageThatCantBeReadIsNotAskedForOverAndOver() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = listOf(silentTurn(40)), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        assertEquals(1, history.pages)
        runOnIdle { history.state = history.state.copy(loadingOlder = false, error = "Couldn't load earlier messages.") }
        waitForIdle()
        assertEquals(1, history.pages)

        // Pulling the empty list down asks again.
        onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
        waitForIdle()
        assertEquals(2, history.pages)

        // So does the link coming back.
        runOnIdle { history.state = history.state.copy(loadingOlder = false) }
        waitForIdle()
        assertEquals(2, history.pages)
        runOnIdle { history.connected = false }
        waitForIdle()
        runOnIdle { history.connected = true }
        waitForIdle()
        assertEquals(3, history.pages)
    }

    @Test
    fun theSavedCopysLayoutDoesNotDecideThatThePageLeavesRoom() = runComposeUiTest {
        val history = History(39..40)
        show(history, readUpTo = null)
        // The same messages, grown since: as many as before, and now more than a screenful.
        runOnIdle { history.state = history.state.copy(messages = tallRows(39..40), savedCopyAt = null, olderMessages = true) }
        waitForIdle()
        assertEquals(0, history.pages)

        // Settled for this visit, also when what's loaded gets shorter.
        runOnIdle { history.state = history.state.copy(messages = rows(39..40)) }
        waitForIdle()
        assertEquals(0, history.pages)
    }

    @Test
    fun aChatBackOnScreenDoesNotFillItAgain() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = rows(40..40), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        assertEquals(1, history.pages)
        runOnIdle { history.pageArrives(rows(39..40)) }
        waitForIdle()
        runOnIdle { history.shown = false }
        waitForIdle()
        runOnIdle { history.shown = true }
        waitForIdle()
        assertEquals(1, history.pages)

        // Opened again at another position, it's a new visit.
        runOnIdle { history.visit = "second-visit" }
        waitForIdle()
        assertEquals(2, history.pages)
    }

    @Test
    fun onlyTheKeysThatGoUpLoadOlderMessages() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = tallRows(39..40), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        for (key in listOf(Shortcut.PageDown, Shortcut.ScrollBottom)) {
            runOnIdle { assertTrue(history.shortcuts.fire(key)) }
            waitForIdle()
            assertEquals(0, history.pages, "$key")
        }
        runOnIdle { assertTrue(history.shortcuts.fire(Shortcut.PageUp)) }
        waitForIdle()
        assertEquals(1, history.pages)
        runOnIdle { history.pageArrives(tallRows(39..40)) }
        waitForIdle()

        // Down again after having gone up.
        for (key in listOf(Shortcut.PageDown, Shortcut.ScrollBottom)) {
            runOnIdle { assertTrue(history.shortcuts.fire(key)) }
            waitForIdle()
            assertEquals(1, history.pages, "$key")
        }
        runOnIdle { assertTrue(history.shortcuts.fire(Shortcut.ScrollTop)) }
        waitForIdle()
        assertEquals(2, history.pages)
    }

    @Test
    fun jumpingToTheLatestMessageLoadsNothing() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = tallRows(38..40), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        onNode(hasScrollToIndexAction()).performMouseInput { moveTo(center); scroll(-10000f) }
        waitForIdle()
        assertEquals(1, history.pages)
        runOnIdle { history.pageArrives(tallRows(38..40)) }
        waitForIdle()
        onNodeWithContentDescription("Jump to latest").performClick()
        waitForIdle()
        assertEquals(1, history.pages)
    }

    @Test
    fun findingAMessageLoadsOlderOnesOnlyWhenItIsFurtherUp() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = tallRows(38..40), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = 385.0)
        onNodeWithText("New messages").assertIsDisplayed()
        assertEquals(0, history.pages)
        runOnIdle { assertTrue(history.shortcuts.fire(Shortcut.FindInChat)) }
        onNode(hasSetTextAction() and isFocused()).performTextInput("Reply 40")
        waitForIdle()
        assertEquals(0, history.pages)

        onNode(hasSetTextAction() and isFocused()).performTextReplacement("Reply 38")
        waitForIdle()
        assertEquals(1, history.pages)
    }

    @Test
    fun theScrollbarLoadsOlderMessagesOnlyOnTheWayUp() = runComposeUiTest {
        val history = History(1..1)
        history.state = history.state.copy(messages = tallRows(31..40), savedCopyAt = null, olderMessages = true)
        show(history, readUpTo = null)
        val list = onNode(hasScrollToIndexAction())
        list.performMouseInput { moveTo(center); scroll(-3f) }
        waitForIdle()
        // Its thumb, at the list's right edge above the composer.
        list.performMouseInput { moveTo(Offset(right - 5f, bottom - 135f)); press() }
        repeat(9) {
            list.performMouseInput { moveBy(Offset(0f, -50f)) }
            waitForIdle()
        }
        onNodeWithText("Reply 31", substring = true).assertExists()
        assertEquals(1, history.pages)
        runOnIdle { history.pageArrives(tallRows(31..40)) }
        waitForIdle()

        list.performMouseInput { moveBy(Offset(0f, 60f)) }
        waitForIdle()
        list.performMouseInput { release() }
        waitForIdle()
        assertEquals(1, history.pages)
    }

    @Test
    fun removingTheCachedUnreadMessagesOpensAtTheCurrentBottom() = runComposeUiTest {
        val history = History(11..30)
        show(history, readUpTo = 150.0)
        runOnIdle { history.state = history.state.copy(messages = rows(1..12), savedCopyAt = null) }
        waitForIdle()

        onNodeWithText("New messages").assertDoesNotExist()
        onNodeWithText("Reply 12").assertIsDisplayed()
    }

    @Test
    fun currentHistoryWithoutAReadBoundaryOpensAtTheBottom() = runComposeUiTest {
        val history = History(11..30)
        show(history, readUpTo = null, dark = false)
        runOnIdle { history.state = history.state.copy(messages = rows(21..40), savedCopyAt = null) }
        waitForIdle()

        onNodeWithText("New messages").assertDoesNotExist()
        onNodeWithText("Reply 40").assertIsDisplayed()
    }

    @Test
    fun theUnreadLineIsPlacedOnceTheReadPositionArrives() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = null)
        onNodeWithText("Reply 40").assertIsDisplayed()
        onNodeWithText("New messages").assertDoesNotExist()
        runOnIdle { history.readUpTo = 150.0 }
        waitForIdle()

        onNodeWithText("New messages").assertIsDisplayed()
        onNodeWithText("Reply 16").assertIsDisplayed()
    }

    @Test
    fun aReaderWhoMovedStaysThereWhenTheReadPositionArrives() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = null)
        onNode(hasScrollToIndexAction()).performMouseInput { moveTo(center); scroll(-10000f) }
        waitForIdle()
        onNodeWithText("Reply 1").assertIsDisplayed()
        runOnIdle { history.readUpTo = 250.0 }
        waitForIdle()

        onNodeWithText("Reply 1").assertIsDisplayed()
    }

    @Test
    fun wheelingPastTheEndDoesNotSkipTheUnreadJumpOrMarkTheChatRead() = runComposeUiTest {
        val history = History(1..40)
        history.state = history.state.copy(savedCopyAt = null)
        show(history, readUpTo = null)
        onNodeWithText("Reply 40").assertIsDisplayed()
        onNode(hasScrollToIndexAction()).performMouseInput { moveTo(center); scroll(1000f) }
        waitForIdle()

        var reads = 0
        runOnIdle {
            history.readUpTo = 150.0
            history.onReadLatest = { reads++ }
        }
        waitForIdle()
        assertEquals(0, reads)
        onNodeWithText("Reply 16").assertIsDisplayed()
        onNodeWithContentDescription("Jump to latest").performClick()
        waitForIdle()
        assertTrue(reads > 0)
    }

    @Test
    fun aReadPositionArrivingWhileAwayKeepsTheReadersPlaceOnReturn() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = null)
        onNode(hasScrollToIndexAction()).performMouseInput { moveTo(center); scroll(-10000f) }
        waitForIdle()
        onNodeWithText("Reply 1").assertIsDisplayed()
        runOnIdle { history.shown = false }
        waitForIdle()
        runOnIdle {
            history.readUpTo = 150.0
            history.shown = true
        }
        waitForIdle()
        onNodeWithText("Reply 1").assertIsDisplayed()
    }

    @Test
    fun aPromptSentBeforeTheReadPositionArrivesStaysInView() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = null)
        runOnIdle { history.state = history.state.copy(messages = rows(1..40) + ChatMessage.User("local-1", "New prompt", rowId = 41)) }
        waitForIdle()
        runOnIdle { history.readUpTo = 150.0 }
        waitForIdle()

        onNodeWithText("New prompt").assertIsDisplayed()
        onNodeWithText("New messages").assertDoesNotExist()
    }

    @Test
    fun keyboardNavigationWhileLoadingTakesPrecedenceOverTheUnreadJump() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = 150.0)
        runOnIdle { assertTrue(history.shortcuts.fire(Shortcut.ScrollTop)) }
        waitForIdle()
        onNodeWithText("Reply 1").assertIsDisplayed()
        runOnIdle { history.state = history.state.copy(messages = rows(1..45), savedCopyAt = null) }
        waitForIdle()

        onNodeWithText("Reply 1").assertIsDisplayed()
    }

    @Test
    fun wheelNavigationWhileLoadingTakesPrecedenceOverTheUnreadJump() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = 150.0)
        onNode(hasScrollToIndexAction()).performMouseInput { moveTo(center); scroll(-10000f) }
        waitForIdle()
        onNodeWithText("Reply 1").assertIsDisplayed()
        runOnIdle { history.state = history.state.copy(messages = rows(1..45), savedCopyAt = null) }
        waitForIdle()

        onNodeWithText("Reply 1").assertIsDisplayed()
    }

    @Test
    fun aTapThatDoesNotMoveTheListKeepsTheUnreadJump() = runComposeUiTest {
        val history = History(11..30)
        show(history)
        onNode(hasScrollToIndexAction()).performTouchInput { click(center) }
        waitForIdle()
        runOnIdle { history.state = history.state.copy(messages = rows(1..40), savedCopyAt = null) }
        waitForIdle()

        onNodeWithText("New messages").assertIsDisplayed()
        onNodeWithText("Reply 6").assertIsDisplayed()
    }

    @Test
    fun aTouchDragWhileLoadingTakesPrecedenceOverTheUnreadJump() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = 150.0)
        onNodeWithText("Reply 16").assertIsDisplayed()
        repeat(3) { onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() } }
        waitForIdle()
        onNodeWithText("Reply 16").assertDoesNotExist()
        runOnIdle { history.state = history.state.copy(messages = rows(1..45), savedCopyAt = null) }
        waitForIdle()

        onNodeWithText("Reply 16").assertDoesNotExist()
    }

    @Test
    fun jumpingToTheLatestWhileLoadingIsNotUndoneByTheUnreadLine() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = 150.0)
        onNodeWithText("Reply 16").assertIsDisplayed()
        onNodeWithContentDescription("Jump to latest").performClick()
        waitForIdle()
        onNodeWithText("Reply 40").assertIsDisplayed()
        runOnIdle { history.state = history.state.copy(messages = rows(1..45), savedCopyAt = null) }
        waitForIdle()

        onNodeWithText("Reply 16").assertDoesNotExist()
    }

    @Test
    fun savedHistoryStillShowsTheUnreadPositionWhileOffline() = runComposeUiTest {
        val history = History(1..40)
        history.state = history.state.copy(historyError = "Offline")
        show(history, readUpTo = 150.0, dark = false)

        onNodeWithText("New messages").assertIsDisplayed()
        onNodeWithText("Reply 16").assertIsDisplayed()
        assertEquals(0, history.pages)
    }

    @Test
    fun anotherConversationDoesNotInheritTheReadersNavigation() = runComposeUiTest {
        val history = History(1..40)
        history.state = history.state.copy(savedCopyAt = null)
        show(history, readUpTo = 150.0)
        runOnIdle { history.shortcuts.fire(Shortcut.ScrollTop) }
        waitForIdle()
        onNodeWithText("Reply 1").assertIsDisplayed()
        runOnIdle { history.state = history.state.copy(storedSessionId = "other", messages = rows(1..45)) }
        waitForIdle()

        onNodeWithText("New messages").assertIsDisplayed()
        onNodeWithText("Reply 16").assertIsDisplayed()
    }

    @Test
    fun anotherOwnerWithTheSameStoredIdGetsItsOwnOpeningPosition() = runComposeUiTest {
        val history = History(1..40)
        history.state = history.state.copy(savedCopyAt = null)
        show(history, readUpTo = 150.0)
        runOnIdle { history.shortcuts.fire(Shortcut.ScrollTop) }
        waitForIdle()
        runOnIdle { history.owner = "another-gateway-and-profile" }
        waitForIdle()

        onNodeWithText("New messages").assertIsDisplayed()
        onNodeWithText("Reply 16").assertIsDisplayed()
    }

    @Test
    fun reopeningWithANewReadBoundaryStartsANewVisit() = runComposeUiTest {
        val history = History(1..40)
        history.state = history.state.copy(savedCopyAt = null)
        show(history, readUpTo = 150.0)
        runOnIdle { history.shortcuts.fire(Shortcut.ScrollTop) }
        waitForIdle()
        runOnIdle {
            history.readUpTo = 250.0
            history.visit = "second-visit"
        }
        waitForIdle()

        onNodeWithText("New messages").assertIsDisplayed()
        onNodeWithText("Reply 26").assertIsDisplayed()
        runOnIdle { history.shortcuts.fire(Shortcut.ScrollTop) }
        onNode(hasScrollToIndexAction()).performMouseInput { moveTo(center); scroll(-10000f) }
        waitForIdle()
        runOnIdle {
            history.state = history.state.copy(messages = rows(1..40) + ChatMessage.User("remote", "Stored prompt", timestamp = 410.0))
        }
        waitForIdle()
        onNodeWithText("Reply 1").assertIsDisplayed()
    }

    @Test
    fun aStoredPromptArrivingWithHistoryDoesNotPullTheReaderDown() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = 150.0)
        runOnIdle { history.shortcuts.fire(Shortcut.ScrollTop) }
        waitForIdle()
        runOnIdle {
            history.state = history.state.copy(
                messages = rows(1..40) + ChatMessage.User("remote", "Stored prompt", timestamp = 410.0),
                savedCopyAt = null,
            )
        }
        waitForIdle()

        onNodeWithText("Reply 1").assertIsDisplayed()
    }

    @Test
    fun aPromptSentHereStillJumpsToTheBottomAfterReadingBack() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = 150.0)
        runOnIdle { history.shortcuts.fire(Shortcut.ScrollTop) }
        waitForIdle()
        runOnIdle {
            history.state = history.state.copy(messages = rows(1..40) + ChatMessage.User("local", "New prompt", pending = true))
        }
        waitForIdle()

        onNodeWithText("New prompt").assertIsDisplayed()
    }

    @Test
    fun aPromptAcknowledgedBeforeDrawingStillTakesPrecedenceOverHistory() = runComposeUiTest {
        val history = History(1..40)
        show(history, readUpTo = 150.0)
        runOnIdle { history.shortcuts.fire(Shortcut.ScrollTop) }
        waitForIdle()
        runOnIdle {
            history.state = history.state.copy(messages = rows(1..40) + ChatMessage.User("local-1", "New prompt", rowId = 41))
        }
        waitForIdle()
        runOnIdle {
            history.state = history.state.copy(messages = rows(1..40) + ChatMessage.User("row-41", "New prompt", timestamp = 410.0), savedCopyAt = null)
        }
        waitForIdle()

        onNodeWithText("New prompt").assertIsDisplayed()
    }

    @androidx.compose.runtime.Composable
    private fun History.Conversation() {
        ChatView(
            title = "Conversation", state = state, conversationKey = owner to state.storedSessionId, picker = ModelPickerState(), connected = connected,
            attachments = emptyList(), attachmentError = null, voiceChat = VoiceChatState(),
            dictation = DictationState(), suggestions = emptyList(), sprite = null,
            placeholder = "Message", notice = null, actions = actions, readUpTo = readUpTo, visit = visit,
            savedViewport = { viewport }, onSaveViewport = { viewport = it }, onReadLatest = onReadLatest,
            onOpenSidebar = {}, onNewChat = null, onOpenMenu = null, onOpenModels = {},
            onAttach = {}, onDictate = {}, onVoiceChat = {}, onOpenPets = {}, onViewImage = {}, onNotice = {},
        )
    }
}
