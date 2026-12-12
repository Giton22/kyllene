package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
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

/** A long prompt folds at [PROMPT_FOLD_LINES]; Show all or Find on words below the fold opens it, and Show less folds it again. */
@OptIn(ExperimentalTestApi::class)
class PromptFoldTest {

    private val prompt = (1..20).joinToString("\n") { if (it == 18) "Line 18 needle" else "Line $it" }

    @Test
    fun findOnWordsBelowTheFoldOpensThePromptAndShowLessFoldsIt() = runComposeUiTest {
        val shortcuts = ShortcutBus()
        setContent { Chat(desktop = true, shortcuts, listOf(ChatMessage.User("prompt", prompt), reply)) }
        waitForIdle()
        val promptText = onNode(hasText("Line 18 needle", substring = true))
        assertEquals(PROMPT_FOLD_LINES, promptText.lineCount())
        onNodeWithText("Show all").assertExists()

        // Find on a word on line 18: the prompt opens in full.
        runOnIdle { shortcuts.fire(Shortcut.FindInChat) }
        waitForIdle()
        onNode(isFocused()).performTextInput("needle")
        waitForIdle()
        assertEquals(20, promptText.lineCount())

        // Show less folds it again, with the bar still on the match.
        onNodeWithText("Show less").performClick()
        waitForIdle()
        assertEquals(PROMPT_FOLD_LINES, promptText.lineCount())
        onNodeWithText("Show all").assertExists()
    }

    /** More hard lines than the fold: Show all is there in the first frame, so the row doesn't grow a frame later. */
    @Test
    fun aPromptWithManyLinesHasShowAllInItsFirstFrame() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent { Chat(desktop = false, ShortcutBus(), listOf(ChatMessage.User("prompt", prompt), reply)) }
        onNodeWithText("Show all").assertExists()
    }

    private val reply = ChatMessage.Assistant("reply", text = "Read it", timestamp = 10.0)

    @Composable
    private fun Chat(desktop: Boolean, shortcuts: ShortcutBus, messages: List<ChatMessage>) {
        hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
            CompositionLocalProvider(LocalDesktopLayout provides desktop, LocalShortcuts provides shortcuts) {
                Box(Modifier.size(480.dp, 760.dp)) {
                    ChatView(
                        title = "Conversation",
                        state = ChatState(storedSessionId = "chat", historyLoaded = true, messages = messages),
                        picker = ModelPickerState(), connected = true,
                        attachments = emptyList(), attachmentError = null, voiceChat = VoiceChatState(),
                        dictation = DictationState(), suggestions = emptyList(), sprite = null,
                        placeholder = "Message", notice = null, actions = PreviewChatActions(),
                        onOpenSidebar = {}, onNewChat = null, onOpenMenu = null, onOpenModels = {},
                        onAttach = {}, onDictate = {}, onVoiceChat = {}, onOpenPets = {}, onViewImage = {}, onNotice = {},
                    )
                }
            }
        }
    }

    private fun SemanticsNodeInteraction.lineCount(): Int {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().lineCount
    }
}
