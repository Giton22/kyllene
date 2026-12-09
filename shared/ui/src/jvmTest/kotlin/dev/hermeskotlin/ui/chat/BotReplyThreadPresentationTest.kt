package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.BotReplyThreads
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.hermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.LocalShortcuts
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutBus
import dev.hermeskotlin.ui.preview.PreviewChatActions
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.VoiceChatState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class BotReplyThreadPresentationTest {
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

    @Composable
    private fun ThreadPane() {
        Box(Modifier.testTag("thread-pane")) {
            BotReplyThreadPane(
                state = state, root = 1L, draft = remember { TextFieldState() },
                connected = true, actions = remember { PreviewChatActions() },
                onClose = {}, onSend = { _, _ -> }, onRetrySync = {}, docked = true,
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
        rail: (@Composable () -> Unit)?,
    ) {
        ChatView(
            title = "Bot Chat", state = state, picker = ModelPickerState(), connected = true,
            attachments = emptyList(), attachmentError = null, voiceChat = VoiceChatState(),
            dictation = DictationState(), suggestions = emptyList(), sprite = null, placeholder = "Message",
            notice = null, actions = actions, onOpenReplyThread = {}, onOpenSidebar = {},
            onNewChat = null, onOpenMenu = null, onOpenModels = onOpenModels, onAttach = {}, onDictate = {},
            onVoiceChat = {}, onOpenPets = {}, onViewImage = {}, onNotice = {}, rail = rail,
            onCloseReplyThread = onCloseReplyThread,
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
