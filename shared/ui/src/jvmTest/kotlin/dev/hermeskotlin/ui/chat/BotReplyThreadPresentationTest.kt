package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.AgentScreen
import dev.hermeskotlin.core.chat.SHOW_UI_TOOL
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.BotReplyThreads
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.DelegatedTask
import dev.hermeskotlin.core.chat.ReplyReaction
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.SubagentStatus
import dev.hermeskotlin.core.chat.SubagentTranscriptPage
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.hermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.LocalAppSettings
import dev.hermeskotlin.ui.LocalShortcuts
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutBus
import dev.hermeskotlin.ui.preview.PreviewChatActions
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.VoiceChatState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class BotReplyThreadPresentationTest {
    @Test
    fun threadHtmlOpensOnlyOnTapAndUsesTheCurrentOwner() = runComposeUiTest {
        val opened = mutableListOf<String>()
        var active by mutableStateOf(true)
        val chat = state.copy(messages = state.messages.dropLast(1) +
            ChatMessage.Assistant("row-6", "MEDIA:/shared/guide.html", reactionRowId = 6))
        setContent {
            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    Conversation(chat, remember { PreviewChatActions() }, rail = null,
                        onOpenHtml = if (active) ({ path -> opened.add(path) }) else null,
                        threadOverlay = { ThreadPane(chat, docked = false) })
                }
            }
        }
        waitForIdle()
        assertTrue(opened.isEmpty())
        onNodeWithText("guide.html").performClick()
        runOnIdle {
            assertEquals(listOf("/shared/guide.html"), opened)
            active = false
        }
        waitForIdle()
        onNodeWithText("guide.html").performClick()
        waitForIdle()
        assertEquals(1, opened.size)
    }

    @Test
    fun threadInspectorResumesFromItsCursorOnWake() = runComposeUiTest {
        val idle = MutableStateFlow(false)
        val reads = mutableListOf<String?>()
        val task = DelegatedTask("Audit", SubagentStatus.Done, transcriptId = "child")
        val tool = ToolActivity("call", "delegate_task", tasks = listOf(task))
        val reply = ChatMessage.Assistant("reply", "Audit result", tools = listOf(tool), reactionRowId = 1)
        val chat = ChatState(historyLoaded = true, attachment = Attachment.Attached("runtime"), messages = listOf(reply))
        setContent {
            DesktopChat {
                BotReplyThreadPane(chat, 1, remember { TextFieldState() }, true, remember { PreviewChatActions() },
                    onClose = {}, onSend = { _, _, _ -> }, onRetrySync = {},
                    connectionIdle = idle,
                    loadSubagentTranscript = { _, cursor ->
                        reads += cursor
                        if (cursor == null) idle.value = true
                        SubagentTranscriptPage(
                            emptyList(), "next", reset = false, available = true, running = cursor == null, hasRows = cursor == null,
                        )
                    })
            }
        }
        onNodeWithText("1 subagent").performClick()
        onNodeWithText("Done").performClick()
        mainClock.advanceTimeBy(4_100)
        runOnIdle {
            assertEquals(listOf<String?>(null), reads)
            idle.value = false
        }
        mainClock.advanceTimeBy(100)
        runOnIdle { assertEquals(listOf(null, "next"), reads) }
    }

    @Test
    fun lateThreadLinkClearsTheDotWhileTheSameReplyIsStillVisible() = runComposeUiTest {
        val reply = ChatMessage.Assistant("live", "Just finished", reactionRowId = 8, replyThreadRoot = 1)
        var shown by mutableStateOf(state.copy(messages = state.messages + reply))
        val seen = mutableListOf<Long>()
        setContent {
            DesktopChat {
                val answer = shown.replyThreads?.unreadAnswer(1)
                BotReplyThreadPane(shown, 1L, remember { TextFieldState() }, true, remember { PreviewChatActions() },
                    onClose = {}, onSend = { _, _, _ -> }, onRetrySync = {}, docked = true,
                    onReadLatest = { answer?.let { seen.add(it) } })
            }
        }
        onNodeWithText("Just finished").assertIsDisplayed()
        runOnIdle {
            assertTrue(6L in seen)
            shown = shown.copy(replyThreads = state.replyThreads!!.withTurn(1, 7, 8))
        }
        runOnIdle { assertTrue(8L in seen) }
    }

    private val screen = AgentScreen(listOf("""{"createSurface":{"surfaceId":"pick"}}"""), setOf("pick"), wait = true)
    private val choice = ToolActivity("choose", SHOW_UI_TOOL, agentScreen = screen)

    @Test
    fun movingACardToAnotherThreadInvalidatesItsOldTap() {
        val answer = ChatMessage.Assistant("pick", "Choose", tools = listOf(choice), replyThreadRoot = 1)
        val before = state.copy(messages = state.messages + answer)
        val after = state.copy(messages = state.messages + answer.copy(replyThreadRoot = 2))
        assertTrue(before.cardAnswerBoundary() != after.cardAnswerBoundary())
    }

    @Test
    fun threadReceivesTheSameInteractiveScreenAsTheTranscript() = runComposeUiTest {
        val answer = ChatMessage.Assistant("pick", "Choose", tools = listOf(choice), replyThreadRoot = 1)
        val shown = state.copy(storedSessionId = "bot", messages = state.messages + answer)
        setContent {
            DesktopChat {
                Conversation(shown, remember { PreviewChatActions() }, onCloseReplyThread = {}, rail = {
                    assertEquals("bot", LocalAgentScreenChat.current)
                    assertEquals(screen, LocalScreenViews.current.byCall["choose"]?.screen)
                })
            }
        }
        waitForIdle()
    }

    @Test
    fun coveredThreadWaitsForWindowFocusBeforeReportingTheLatestReply() = runComposeUiTest {
        var focused by mutableStateOf(false)
        var read = false
        setContent {
            DesktopChat {
                val window = LocalWindowInfo.current
                val info = remember(window) {
                    object : WindowInfo by window {
                        override val isWindowFocused get() = focused
                    }
                }
                CompositionLocalProvider(LocalWindowInfo provides info) {
                    BotReplyThreadPane(state, 1L, remember { TextFieldState() }, true, remember { PreviewChatActions() },
                        onClose = {}, onSend = { _, _, _ -> }, onRetrySync = {}, docked = true, onReadLatest = { read = true })
                }
            }
        }
        onNodeWithText("The newest threaded answer.").assertIsDisplayed()
        runOnIdle {
            assertEquals(false, read)
            focused = true
        }
        waitUntil { read }
    }

    @Test
    fun newAnswerMovesAnOlderThreadAboveThePreviousLeader() = runComposeUiTest {
        var shown by mutableStateOf(state.copy(messages = state.messages +
            ChatMessage.Assistant("other", "Other topic", replyThreadRoot = 2)))
        setContent { DesktopChat { BotThreadList(shown, {}, {}, {}) } }
        fun top(text: String) = onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
        assertTrue(top("Other topic") < top("The newest threaded answer."))
        runOnIdle {
            shown = shown.copy(messages = shown.messages +
                ChatMessage.Assistant("new", "Fresh answer", replyThreadRoot = 1))
        }
        assertTrue(top("Fresh answer") < top("Other topic"))
    }

    @Test
    fun runningThreadOffersSteerOnlyForItsOwnTurn() = runComposeUiTest {
        val live = ChatMessage.Assistant("live", "Working", streaming = true, replyThreadRoot = 1)
        var shown by mutableStateOf(state.copy(running = true, messages = state.messages + live))
        val draft = TextFieldState("Try tabs")
        val keys = mutableListOf<String?>()
        setContent {
            DesktopChat {
                BotReplyThreadPane(shown, 1L, draft, true, remember { PreviewChatActions() },
                    onClose = {}, onSend = { _, key, result -> keys.add(key); result(SendOutcome.NotSent) }, onRetrySync = {}, docked = true)
            }
        }
        val steer = hasContentDescription("Steer:", substring = true)
        onNode(steer).assertIsDisplayed().performClick()
        onNode(hasContentDescription("Queue:", substring = true)).assertIsDisplayed().performClick()
        onNode(hasSetTextAction()).performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
        runOnIdle {
            assertEquals(listOf("live", null, null), keys)
            assertEquals("Try tabs", draft.text.toString())
            shown = shown.copy(messages = state.messages + live.copy(replyThreadRoot = 2))
        }
        onNode(steer).assertDoesNotExist()
        onNode(hasContentDescription("Sends it once the reply ends")).assertIsDisplayed()
    }

    @Test
    fun threadListEllipsizesLongPreviewsInOneLine() = runComposeUiTest {
        val preview = "A long reply with details about the keyboard, its layout, and the switches we tried."
        val last = (state.messages.last() as ChatMessage.Assistant).copy(text = preview, timestamp = 1.0)
        val shown = state.copy(messages = state.messages.dropLast(1) + last)
        setContent {
            DesktopChat { Box(Modifier.width(360.dp)) { BotThreadList(shown, {}, {}, {}) } }
        }
        val layout = mutableListOf<TextLayoutResult>()
        onNodeWithText(preview, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertEquals(1, layout.single().lineCount)
        assertTrue(layout.single().isLineEllipsized(0))
    }

    @Test
    fun threadListOpensTheOriginalDiscussionAndShowsAnEmptyState() = runComposeUiTest {
        var opened by mutableStateOf<Long?>(null)
        var shown by mutableStateOf(state)
        setContent {
            DesktopChat {
                BotThreadList(shown, onOpen = { opened = it }, onClose = {}, onOlder = {})
            }
        }
        onNodeWithText("The newest threaded answer.").performClick()
        runOnIdle {
            assertEquals(1L, opened)
            shown = state.copy(messages = emptyList(), replyThreads = BotReplyThreads.fromMetadata(null))
        }
        onNodeWithText("No threads yet. Reply to a message to start one.").assertIsDisplayed()
    }

    @Test
    fun onlyTheNewestReplyInTheFullTranscriptShowsActionsWithoutHover() = runComposeUiTest {
        setContent {
            DesktopChat { Conversation(state, remember { PreviewChatActions() }, rail = { ThreadPane() }) }
        }

        onNodeWithText("An older inline answer.").assertExists()
        onNodeWithText("An older threaded answer.").assertExists()
        onNodeWithText("The newest threaded answer.").assertExists()
        val copy = hasContentDescription("Copy")
        val inThread = hasAnyAncestor(hasTestTag("thread-pane"))
        onAllNodes(copy and inThread).assertCountEquals(1)
        onAllNodes(copy and !inThread).assertCountEquals(0)
    }

    @Test
    fun desktopKeepsChatShortcutsAndEscapeClosesTheThreadBeforeInterrupting() = runComposeUiTest {
        val shortcuts = ShortcutBus()
        var pickerOpens = 0
        var interrupts = 0
        var threadOpen by mutableStateOf(true)
        val actions = object : ChatActions by PreviewChatActions() {
            override fun interrupt() { interrupts++ }
        }
        setContent {
            CompositionLocalProvider(LocalShortcuts provides shortcuts) {
                DesktopChat {
                    Conversation(
                        state.copy(running = true), actions,
                        onOpenModels = { pickerOpens++ },
                        onCloseReplyThread = if (threadOpen) ({ threadOpen = false }) else null,
                        rail = if (threadOpen) ({ ThreadPane() }) else null,
                    )
                }
            }
        }

        runOnIdle {
            assertTrue(shortcuts.fire(Shortcut.FocusComposer))
            assertTrue(shortcuts.fire(Shortcut.ModelPicker))
            assertEquals(1, pickerOpens)
            assertTrue(shortcuts.fire(Shortcut.Escape))
            assertEquals(0, interrupts)
        }
        onNode(hasTestTag("thread-pane")).assertDoesNotExist()
        runOnIdle {
            assertTrue(shortcuts.fire(Shortcut.Escape))
            assertEquals(1, interrupts)
        }
    }

    @Test
    fun aThreadReplacesReplyOnTheParentWithoutASecondButton() = runComposeUiTest {
        var opened: Long? = null
        var shown by mutableStateOf(state.copy(replyThreads = BotReplyThreads.fromMetadata(null)))
        setContent {
            DesktopChat { Conversation(shown, remember { PreviewChatActions() }, onOpenReplyThread = { opened = it }, rail = null) }
        }
        runOnIdle { shown = shown.copy(replyThreads = shown.replyThreads!!.withTurn(2, 5, 6)) }
        onNodeWithText("View thread", substring = true).assertDoesNotExist()
        onNode(hasContentDescription("View thread (2)")).performClick()
        runOnIdle { assertEquals(2L, opened) }
    }

    @Test
    fun onlyMainChatShowsTheLiveToolTimelineAndTheThreadKeepsTheTurn() = runComposeUiTest {
        val tool = ToolActivity("turn-tool", "terminal", detail = "Checking the fixture keyboard", running = true)
        val live = ChatMessage.Assistant(
            "live-turn", text = "The new thread reply.", commentary = listOf("Thread progress note."),
            tools = listOf(tool), streaming = true, replyThreadRoot = 1,
        )
        val parent = ChatMessage.User("row-1", "Thread parent", rowId = 1)
        var shown by mutableStateOf(state.copy(running = true, messages = listOf(parent) + state.messages.drop(1) + live))
        var openedRoot by mutableStateOf<Long?>(null)
        var interrupts = 0
        val actions = object : ChatActions by PreviewChatActions() {
            override fun interrupt() { interrupts++ }
        }
        val inThread = hasAnyAncestor(hasTestTag("thread-pane"))
        setContent {
            DesktopChat {
                Conversation(
                    shown, actions,
                    onOpenReplyThread = { openedRoot = it },
                    rail = if (openedRoot == 1L) ({ ThreadPane(shown, actions) }) else null,
                )
            }
        }
        val liveTool = hasText("Checking the fixture keyboard") and
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Still running…")
        onNode(liveTool and !inThread).assertExists()
        onNodeWithText("The new thread reply.").assertDoesNotExist()
        onNodeWithText("Thread progress note.").assertDoesNotExist()
        onNodeWithText("Running in thread").assertDoesNotExist()
        onNodeWithText("Thread parent").performMouseInput { rightClick(center) }
        onNodeWithText("View (5)").performClick()
        runOnIdle { assertEquals(1L, openedRoot) }
        onNode(liveTool and !inThread).assertExists()
        onNode(liveTool and inThread).assertDoesNotExist()
        onNode(hasText("Thread progress note.") and inThread).assertExists()
        onNode(hasText("The new thread reply.") and inThread).assertExists()
        onNode(hasContentDescription("Stop the task") and inThread).performClick()
        runOnIdle { assertEquals(1, interrupts) }

        runOnIdle {
            val complete = live.copy(streaming = false, tools = listOf(tool.copy(running = false)))
            shown = shown.copy(running = false, messages = shown.messages.dropLast(1) + complete)
        }
        onNodeWithText("Running in thread").assertDoesNotExist()
        onNode(hasText("The new thread reply.") and !inThread).assertDoesNotExist()
        onNode(hasText("The new thread reply.") and inThread).assertExists()
        onNode(hasText("Ran 1 tool") and inThread).assertExists()
    }

    @Test
    fun desktopThreadEnterSendsAndShiftEnterKeepsWriting() = runComposeUiTest {
        val draft = TextFieldState()
        val sent = mutableListOf<String>()
        setContent {
            DesktopChat {
                BotReplyThreadPane(
                    state = state, root = 1L, draft = draft, connected = true,
                    actions = remember { PreviewChatActions() }, onClose = {},
                    onSend = { text, _, result ->
                        sent += text
                        result(SendOutcome.Sent)
                    },
                    onRetrySync = {}, docked = true,
                )
            }
        }

        val field = onNode(hasSetTextAction())
        field.performTextInput("First line")
        field.performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Enter) } }
        field.performTextInput("Second line")
        runOnIdle { assertTrue(sent.isEmpty()) }

        field.performKeyInput { pressKey(Key.Enter) }
        runOnIdle {
            assertEquals(listOf("First line\nSecond line"), sent)
            assertEquals("", draft.text.toString())
        }
        field.performKeyInput { pressKey(Key.Enter) }
        field.performTextInput("Numpad")
        field.performKeyInput { pressKey(Key.NumPadEnter) }
        runOnIdle { assertEquals(listOf("First line\nSecond line", "Numpad"), sent) }
    }

    @Test
    fun threadedRepliesOfferMoreWithoutOfferingNestedThreads() = runComposeUiTest {
        val reactions = mutableListOf<Pair<String, ReplyReaction>>()
        val actions = object : ChatActions by PreviewChatActions() {
            override fun reactToReply(key: String, reaction: ReplyReaction) {
                reactions += key to reaction
            }
        }
        setContent { DesktopChat { ThreadPane(actions = actions) } }

        onNode(hasSetTextAction()).performTextInput("An unsent draft")
        onNode(hasContentDescription("More")).performClick()
        onNodeWithText("Reply in thread").assertDoesNotExist()
        onNodeWithText("Got it").performClick()
        runOnIdle { assertEquals(listOf("row-6" to ReplyReaction.Acknowledge), reactions) }
    }

    @Test
    fun aStreamingReplyFollowsTheBottomAsTheSameRowGrows() = runComposeUiTest {
        val reply = ChatMessage.Assistant("growing", text = "Starting the thread reply.", streaming = true, replyThreadRoot = 1)
        var shown by mutableStateOf(state.copy(messages = state.messages + reply, running = true))
        setContent { DesktopChat { ThreadPane(shown) } }

        onNodeWithText(reply.text).assertIsDisplayed()
        runOnIdle {
            val paragraphs = (1..65).joinToString("\n\n") { "Paragraph $it of the thread reply." }
            shown = shown.copy(messages = state.messages + reply.copy(text = "$paragraphs\n\nTail of the thread reply."))
        }
        val tail = hasText("Tail of the thread reply.")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(tail).fetchSemanticsNodes().isNotEmpty() }
        onNode(tail).assertIsDisplayed()
    }

    @Test
    fun openingADockedThreadToolReplacesTheTranscriptAndClosingReturnsToIt() = assertThreadToolNavigation(docked = true)

    @Test
    fun openingAFullPageThreadToolReplacesTheTranscriptAndBackReturnsToIt() = assertThreadToolNavigation(docked = false)

    private fun assertThreadToolNavigation(docked: Boolean) = runComposeUiTest {
        val tool = ToolActivity("fixture-tool", "terminal", detail = "Check fixture", output = "Fixture result")
        val replies = state.messages.dropLast(1) + (state.messages.last() as ChatMessage.Assistant).copy(tools = listOf(tool))
        setContent {
            DesktopChat {
                CompositionLocalProvider(LocalDesktopLayout provides docked) {
                    ThreadPane(state.copy(messages = replies), docked = docked)
                }
            }
        }

        onNodeWithText("Ran 1 tool").performClick()
        onNodeWithText("Check fixture").performClick()
        onNodeWithText("Tool details").assertIsDisplayed()
        onNodeWithText("Fixture result").assertIsDisplayed()
        onNodeWithText("The newest threaded answer.").assertDoesNotExist()
        onNode(hasContentDescription(if (docked) "Close" else "Back")).performClick()
        onNodeWithText("The newest threaded answer.").assertIsDisplayed()
    }

    @Test
    fun reasoningOpensInTheThreadSpaceAndReturnsToTheDraft() = runComposeUiTest {
        val reply = (state.messages.last() as ChatMessage.Assistant).copy(reasoning = "Reasoning from the fixture.")
        setContent {
            DesktopChat {
                CompositionLocalProvider(LocalAppSettings provides AppSettings(showReasoning = true)) {
                    ThreadPane(state.copy(messages = state.messages.dropLast(1) + reply))
                }
            }
        }

        onNode(hasSetTextAction()).performTextInput("A draft for later")
        onNodeWithText("Reasoning").performClick()
        onNodeWithText("Reasoning from the fixture.").assertIsDisplayed()
        onNode(hasSetTextAction()).assertDoesNotExist()
        onNode(hasContentDescription("Close")).performClick()
        onNodeWithText("A draft for later").assertIsDisplayed()
        onNodeWithText("The newest threaded answer.").assertIsDisplayed()
    }

    @Test
    fun regeneratingATurnFromTheThreadReturnsToTheMainChat() = runComposeUiTest {
        val prompt = (state.messages[4] as ChatMessage.User).copy(text = "Follow up", sentText = "Follow up")
        val shown = state.copy(storedSessionId = "stored", messages = state.messages.toMutableList().apply { this[4] = prompt })
        var regenerated: String? = null
        var opened by mutableStateOf(true)
        val actions = object : ChatActions by PreviewChatActions() {
            override fun regenerate(key: String) { regenerated = key }
        }
        setContent {
            DesktopChat {
                if (opened) {
                    BotReplyThreadPane(
                        state = shown, root = 1L, draft = remember { TextFieldState() }, connected = true,
                        actions = actions, onClose = { opened = false }, onSend = { _, _, _ -> }, onRetrySync = {},
                    )
                } else {
                    Conversation(shown, actions, rail = null)
                }
            }
        }

        onNode(hasContentDescription("More")).performClick()
        onNodeWithText("Regenerate").performClick()
        runOnIdle { assertEquals("row-6", regenerated) }
        onNodeWithText("Thread").assertDoesNotExist()
        onNodeWithText("Bot Chat").assertIsDisplayed()
    }

    @Test
    fun fullPageThreadShowsTheChatTaskEvenWhenItStartedOutsideTheThread() = runComposeUiTest {
        var shown by mutableStateOf(state.copy(running = true, status = "Checking the keyboard"))
        var interrupts = 0
        val actions = object : ChatActions by PreviewChatActions() {
            override fun interrupt() { interrupts++ }
        }
        setContent { DesktopChat { ThreadPane(shown, actions, docked = false) } }

        val stop = hasContentDescription("Stop the task") and hasAnyAncestor(isDialog())
        onNodeWithText("Checking the keyboard").assertIsDisplayed()
        onNode(stop).assertIsDisplayed().performClick()
        runOnIdle {
            assertEquals(1, interrupts)
            shown = shown.copy(running = false)
        }
        onNode(stop).assertDoesNotExist()
        onNodeWithText("Checking the keyboard").assertDoesNotExist()
    }

    @Test
    fun queuedThreadReplyAppearsInTheMobileThreadAndDesktopMainChat() = runComposeUiTest {
        val queued = ChatMessage.User("local-queue", "Waiting for compaction", queued = true, replyThreadRoot = 1)
        val shown = state.copy(messages = state.messages + queued, running = true)
        var docked by mutableStateOf(false)
        val inThread = hasAnyAncestor(hasTestTag("thread-pane"))
        setContent {
            DesktopChat {
                CompositionLocalProvider(LocalDesktopLayout provides docked) {
                    Conversation(
                        shown, remember { PreviewChatActions() },
                        rail = if (docked) ({ ThreadPane(shown) }) else null,
                    )
                    if (!docked) ThreadPane(shown, docked = false)
                }
            }
        }

        val inDialog = hasAnyAncestor(isDialog())
        onNode(hasText(queued.text) and inDialog).assertIsDisplayed()
        onNode(hasText("Queued", substring = true) and inDialog).assertIsDisplayed()
        runOnIdle { docked = true }
        onNode(hasText(queued.text) and !inThread).assertIsDisplayed()
        onNode(hasText(queued.text) and inThread).assertDoesNotExist()
    }

    @Composable
    private fun ThreadPane(
        state: ChatState = this.state,
        actions: ChatActions = remember { PreviewChatActions() },
        docked: Boolean = true,
    ) {
        Box(Modifier.testTag("thread-pane")) {
            BotReplyThreadPane(
                state = state, root = 1L, draft = remember { TextFieldState() },
                connected = true, actions = actions,
                onClose = {}, onSend = { _, _, _ -> }, onRetrySync = {}, docked = docked,
            )
        }
    }

    @Composable
    private fun DesktopChat(content: @Composable () -> Unit) {
        hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
            CompositionLocalProvider(LocalDesktopLayout provides true, content = content)
        }
    }

    @Composable
    private fun Conversation(
        state: ChatState,
        actions: ChatActions,
        onOpenModels: () -> Unit = {},
        onCloseReplyThread: (() -> Unit)? = null,
        onOpenReplyThread: (Long) -> Unit = {},
        onOpenHtml: ((String) -> Unit)? = null,
        threadOverlay: (@Composable () -> Unit)? = null,
        rail: (@Composable () -> Unit)?,
    ) {
        ChatView(
            title = "Bot Chat", state = state, picker = ModelPickerState(), connected = true,
            attachments = emptyList(), attachmentError = null, voiceChat = VoiceChatState(),
            dictation = DictationState(), suggestions = emptyList(), sprite = null, placeholder = "Message",
            notice = null, actions = actions, onOpenReplyThread = onOpenReplyThread, onOpenSidebar = {},
            onNewChat = null, onOpenMenu = null, onOpenModels = onOpenModels, onAttach = {}, onDictate = {},
            onVoiceChat = {}, onOpenPets = {}, onViewImage = {}, onNotice = {}, rail = rail,
            onCloseReplyThread = onCloseReplyThread, onOpenHtml = onOpenHtml, threadOverlay = threadOverlay,
        )
    }

    private val state = ChatState(
        historyLoaded = true,
        messages = listOf(
            ChatMessage.User("row-1", "", rowId = 1),
            ChatMessage.Assistant("row-2", text = "An older inline answer.", reactionRowId = 2),
            ChatMessage.User("row-3", "", rowId = 3),
            ChatMessage.Assistant("row-4", text = "An older threaded answer.", reactionRowId = 4),
            ChatMessage.User("row-5", "", rowId = 5),
            ChatMessage.Assistant("row-6", text = "The newest threaded answer.", reactionRowId = 6),
        ),
        replyThreads = BotReplyThreads.fromMetadata(null)
            .withTurn(root = 1, user = 3, answer = 4)
            .withTurn(root = 1, user = 5, answer = 6),
    )
}
