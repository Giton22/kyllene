package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.media.LinkPreview
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.LocalAppSettings
import dev.hermeskotlin.ui.preview.PreviewChatActions
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.VoiceChatState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Waking the phone can rebuild the screen while the chat stays open, as turning it does. The transcript stays where
 * the reader scrolled rather than following the end again or jumping back to the "New messages" line (#424). The
 * view model, which outlives the rebuild, keeps where that was; [saved] stands in for it here.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatScrollRestorationTest {

    private val motionScale = object : MotionDurationScale {
        override var scaleFactor by mutableFloatStateOf(1f)
    }
    private val composeRule = createAndroidComposeRule<ComponentActivity>(
        config = ComposeUiTestConfig(effectContext = motionScale),
    )

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    private fun longMessages(): List<ChatMessage> = (1..60).map { i ->
        if (i % 2 == 1) {
            ChatMessage.User("m$i", "Message $i: prompt line to fill vertical space cleanly", timestamp = i * 10.0)
        } else {
            ChatMessage.Assistant(
                "m$i",
                "Message $i: reply line.\n\nSecond paragraph of message $i to ensure multi-screen height.",
                timestamp = i * 10.0,
            )
        }
    }

    private var saved: TranscriptViewport? = null

    private fun showRestorableChat(
        restoration: StateRestorationTester,
        readUpTo: Double?,
        state: State<ChatState> = mutableStateOf(ChatState(messages = longMessages(), historyLoaded = true)),
        previews: ChatActions? = null,
    ) {
        restoration.setContent {
            HermesTheme(ColorScheme.Light) {
                CompositionLocalProvider(LocalAppSettings provides AppSettings(showLinkPreviews = previews != null)) {
                    ChatView(
                        title = "Chat",
                        state = state.value,
                        conversationKey = "test-chat",
                        savedViewport = { saved },
                        onSaveViewport = { saved = it },
                        picker = ModelPickerState(),
                        connected = true,
                        attachments = emptyList(),
                        attachmentError = null,
                        voiceChat = VoiceChatState(),
                        dictation = DictationState(),
                        suggestions = emptyList(),
                        sprite = null,
                        placeholder = "Message",
                        notice = null,
                        actions = previews ?: PreviewChatActions(),
                        readUpTo = readUpTo,
                        onOpenSidebar = {},
                        onNewChat = {},
                        onOpenMenu = {},
                        onOpenModels = {},
                        onAttach = {},
                        onDictate = {},
                        onVoiceChat = {},
                        onOpenPets = {},
                        onViewImage = {},
                        onNotice = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun isDisplayed(index: Int): Boolean =
        try {
            composeRule.onNode(hasText("Message $index:", substring = true)).assertIsDisplayed()
            true
        } catch (_: AssertionError) {
            false
        }

    private fun findVisibleMiddleMessage(range: IntRange): Int? {
        val visible = range.filter(::isDisplayed)
        return visible.getOrNull(visible.size / 2)
    }

    @Test
    fun linkPreviewOpensAtTheBottomAndKeepsItsSpaceOnScrollBack() = checkPreview(history = false)

    @Test
    fun linkPreviewOpensAboveTheNextPromptInHistory() = checkPreview(history = true)

    @Test
    fun linkPreviewOpensUpWithoutAFollowingPrompt() = checkPreview(history = true, last = true)

    private fun checkPreview(history: Boolean, last: Boolean = false) {
        val result = CompletableDeferred<LinkPreview>()
        var requests = 0
        val actions = object : ChatActions by PreviewChatActions() {
            override suspend fun loadLinkPreview(url: String): LinkPreview? {
                requests++
                return when {
                    requests == 1 -> result.await()
                    history -> LinkPreview(url, "Changed title ".repeat(10), "New details ".repeat(20), null)
                    else -> null
                }
            }
        }
        val url = "https://example.org/"
        val reply = ChatMessage.Assistant("link", "Read [this page]($url)")
        val prompt = ChatMessage.User("later", "What happened next?")
        val after = if (last) emptyList() else listOf(prompt) + if (history) longMessages().takeLast(20) else emptyList()
        val messages = longMessages().take(40) + reply + after
        if (history) saved = TranscriptViewport("test-chat", "m39", 0, false, null, false, true, true, true, true, null)
        val state = mutableStateOf(ChatState(messages = messages, historyLoaded = true))
        val restoration = StateRestorationTester(composeRule)
        showRestorableChat(restoration, null, state, actions)
        composeRule.waitUntil(5000) { requests == 1 }
        fun top(text: String) = composeRule.onNode(hasText(text, substring = true)).fetchSemanticsNode().positionInRoot.y
        val start = top("Read ")
        val anchor = if (last) null else top(prompt.text)
        composeRule.mainClock.autoAdvance = false
        result.complete(LinkPreview(url, "Page title", "Details", null))
        repeat(10) {
            composeRule.mainClock.advanceTimeByFrame()
            if (anchor != null) assertTrue(kotlin.math.abs(top(prompt.text) - anchor) <= 1f)
        }
        val during = top("Read ")
        val domain = composeRule.onNodeWithText("example.org", useUnmergedTree = true)
        val domainTop = domain.fetchSemanticsNode().positionInRoot.y
        composeRule.mainClock.advanceTimeBy(600)
        val end = top("Read ")
        assertTrue(end < during && during < start, "The preview should open over several frames")
        // In history the bottom of the card stays put. At the end its top follows the reply text.
        val distance = domainTop - domain.fetchSemanticsNode().positionInRoot.y
        assertTrue(kotlin.math.abs(distance - (if (history) 0f else during - end)) <= 1f)
        if (anchor == null) return
        assertTrue(kotlin.math.abs(top(prompt.text) - anchor) <= 1f)
        composeRule.mainClock.autoAdvance = true

        if (!history) {
            val edited = reply.copy(text = reply.text + " again")
            composeRule.runOnIdle { state.value = state.value.copy(messages = messages.dropLast(2) + edited + prompt) }
            composeRule.mainClock.advanceTimeBy(600)
            composeRule.waitForIdle()
            composeRule.waitUntil(5000) { requests >= 2 }
            composeRule.waitForIdle()
            composeRule.onNode(hasText("again", substring = true)).assertIsDisplayed()
        }
        val list = composeRule.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(0)
        composeRule.waitForIdle()
        list.performScrollToIndex(40)
        composeRule.waitForIdle()
        composeRule.waitUntil(5000) { requests > if (history) 1 else 2 }
        composeRule.onNodeWithText("Page title").assertIsDisplayed()
        val gap = top(prompt.text) - top("Read ")
        assertTrue(kotlin.math.abs(gap - (anchor - end)) <= 1f, "The preview space should survive disposal")
        if (history) {
            restoration.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Page title").assertIsDisplayed()
            assertTrue(kotlin.math.abs(top(prompt.text) - top("Read ") - gap) <= 1f)
        } else {
            // Removing the reply must forget its cards even if a later row reuses the key.
            composeRule.runOnIdle { state.value = state.value.copy(messages = messages.dropLast(2) + prompt) }
            composeRule.waitForIdle()
            composeRule.runOnIdle { state.value = state.value.copy(messages = messages.dropLast(2) + reply.copy(text = reply.text + " again") + prompt) }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Page title").assertDoesNotExist()
        }
    }

    @Test
    fun movingAnExistingReplyDoesNotReplayItsEntrance() {
        val before = longMessages().take(40)
        val reply = ChatMessage.Assistant("existing", "Already displayed")
        val prompt = ChatMessage.User("follow", "Which route?")
        val state = mutableStateOf(ChatState(messages = before + prompt + reply, historyLoaded = true))
        showRestorableChat(StateRestorationTester(composeRule), null, state)
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnIdle {
            state.value = state.value.copy(messages = before + reply + prompt + ChatMessage.User("tail", "Thanks"))
        }
        repeat(5) { composeRule.mainClock.advanceTimeByFrame(); composeRule.waitForIdle() }
        val top = composeRule.onNodeWithText(reply.text).fetchSemanticsNode().positionInRoot.y
        composeRule.mainClock.advanceTimeBy(500)
        val settled = composeRule.onNodeWithText(reply.text).fetchSemanticsNode().positionInRoot.y
        assertTrue(kotlin.math.abs(top - settled) <= 1f, "Existing reply moved from $top to $settled")
        composeRule.mainClock.autoAdvance = true
    }

    @Test
    fun lateParagraphOpensAboveTheFollowingPromptWhileReadingHistory() = checkLateReply(history = true)

    @Test
    fun insertedReplyOpensAboveTheFollowingPrompt() = checkLateReply(insert = true)

    @Test
    fun insertedReplyKeepsTheFollowingPromptInHistory() = checkLateReply(history = true, insert = true)

    @Test
    fun lastReplyRevealsLateTextGradually() = checkLateReply(last = true)

    @Test
    fun firstCaptionKeepsTheFollowingPromptInHistory() = checkLateReply(history = true, caption = true)

    private fun checkLateReply(history: Boolean = false, insert: Boolean = false, last: Boolean = false, caption: Boolean = false) {
        val reply = ChatMessage.Assistant("routes", if (caption) "MEDIA:/lake.jpg" else "Here are the routes.")
        val prompt = ChatMessage.User("later", "Which is closest?")
        val before = longMessages().take(40)
        val after = when {
            last -> emptyList()
            history -> listOf(prompt) + longMessages().takeLast(20)
            else -> listOf(prompt)
        }
        val state = mutableStateOf(ChatState(messages = before + reply + after, historyLoaded = true))
        if (history) {
            saved = TranscriptViewport("test-chat", "m39", 0, false, null, false, true, true, true, true, null)
        }
        showRestorableChat(StateRestorationTester(composeRule), null, state)
        fun top(text: String) = composeRule.onNode(hasText(text, substring = true)).fetchSemanticsNode().positionInRoot.y
        val tracked = if (caption) "Message 40:" else reply.text
        val start = top(tracked)
        val anchor = if (last) null else top(prompt.text)
        var previousTop = start
        var largestStep = 0f
        val update = "Trail update. The bridge is closed until Friday. Take the path around the north shore."
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnIdle {
            val changed = if (insert) listOf(reply, ChatMessage.Assistant("extra", update))
                else listOf(reply.copy(text = reply.text + "\n\n" + update))
            state.value = state.value.copy(messages = before + changed + after)
        }
        repeat(12) { frame ->
            if (frame == 5 && insert) composeRule.runOnIdle {
                val rows = state.value.messages
                // Exercise both orders while the first reply is still opening.
                val at = if (history) before.size + 1 else rows.lastIndex
                val next = rows.take(at) + ChatMessage.Assistant("another", "Second update") + rows.drop(at)
                state.value = state.value.copy(messages = next)
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            if (anchor != null) assertTrue(kotlin.math.abs(top(prompt.text) - anchor) <= 1f)
            val current = top(tracked)
            largestStep = maxOf(largestStep, kotlin.math.abs(previousTop - current))
            previousTop = current
        }
        val during = top(tracked)
        composeRule.mainClock.advanceTimeBy(500)
        val end = top(tracked)
        assertTrue(end < during && during < start, "Expected a gradual reveal")
        assertTrue(largestStep < (start - end) / 3, "Jumped $largestStep in one frame")
        if (anchor != null) assertTrue(kotlin.math.abs(top(prompt.text) - anchor) <= 1f)
        composeRule.mainClock.autoAdvance = true
    }

    @Test
    fun lateGalleryRevealsGraduallyWithoutMovingTheFollowingPrompt() {
        val reply = ChatMessage.Assistant("photo", "Here are the routes.")
        val prompt = ChatMessage.User("later", "Which is closest?")
        val state = mutableStateOf(ChatState(messages = longMessages() + reply + prompt, historyLoaded = true))
        showRestorableChat(StateRestorationTester(composeRule), null, state)
        fun top(text: String) = composeRule.onNode(hasText(text, substring = true)).fetchSemanticsNode().positionInRoot.y
        val anchor = top("Which is closest?")
        composeRule.mainClock.autoAdvance = false
        fun addImages(lines: String) {
            val start = top(reply.text)
            composeRule.runOnIdle {
                val updated = reply.copy(text = reply.text + "\n\n" + lines)
                state.value = state.value.copy(messages = longMessages() + updated + prompt)
            }
            repeat(12) {
                composeRule.mainClock.advanceTimeByFrame()
                assertTrue(kotlin.math.abs(top("Which is closest?") - anchor) <= 1f)
            }
            val during = top(reply.text)
            composeRule.mainClock.advanceTimeBy(500)
            assertTrue(top(reply.text) < during && during < start, "The gallery should open over several frames")
            assertTrue(kotlin.math.abs(top("Which is closest?") - anchor) <= 1f)
        }
        addImages("MEDIA:/lake.jpg")
        addImages("MEDIA:/lake.jpg\nMEDIA:/coast.jpg")
        composeRule.mainClock.autoAdvance = true
    }

    @Test
    fun midChatPositionSurvivesStateRestorationWithoutReadUpTo() {
        val restoration = StateRestorationTester(composeRule)
        showRestorableChat(restoration, readUpTo = null)

        composeRule.onNode(hasText("Message 60:", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput { repeat(2) { swipeDown() } }
        composeRule.waitForIdle()

        val anchor = findVisibleMiddleMessage(10..50)
        assertNotNull(anchor, "expected a mid-chat message to be displayed after scrolling up")
        composeRule.onNode(hasText("Message $anchor:", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasText("Message 60:", substring = true)).assertIsNotDisplayed()
        composeRule.onNode(hasText("Message 1:", substring = true)).assertIsNotDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        val afterRestore = (1..60).filter(::isDisplayed)
        assertTrue(anchor in afterRestore, "expected anchor=$anchor after restore, got displayed=$afterRestore")
        composeRule.onNode(hasText("Message $anchor:", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasText("Message 60:", substring = true)).assertIsNotDisplayed()
        composeRule.onNode(hasText("Message 1:", substring = true)).assertIsNotDisplayed()
    }

    @Test
    fun postUnreadPositionSurvivesStateRestorationWithReadUpTo() {
        val restoration = StateRestorationTester(composeRule)
        showRestorableChat(restoration, readUpTo = 10.0)

        composeRule.onNodeWithText("New messages").assertIsDisplayed()
        composeRule.onNode(hasText("Message 2:", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput { repeat(2) { swipeUp() } }
        composeRule.waitForIdle()

        val anchor = findVisibleMiddleMessage(10..50)
        assertNotNull(anchor, "expected a mid-chat message to be displayed after scrolling past unread start")
        composeRule.onNode(hasText("Message $anchor:", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasText("Message 2:", substring = true)).assertIsNotDisplayed()
        composeRule.onNode(hasText("Message 1:", substring = true)).assertIsNotDisplayed()
        composeRule.onNode(hasText("Message 60:", substring = true)).assertIsNotDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        val afterRestore = (1..60).filter(::isDisplayed)
        assertTrue(anchor in afterRestore, "expected anchor=$anchor after restore, got displayed=$afterRestore")
        composeRule.onNode(hasText("Message $anchor:", substring = true)).assertIsDisplayed()
        composeRule.onNode(hasText("Message 2:", substring = true)).assertIsNotDisplayed()
        composeRule.onNode(hasText("Message 60:", substring = true)).assertIsNotDisplayed()
    }

    @Test
    fun bothJumpControlsReachTheEndWithAnimationsOff() {
        motionScale.scaleFactor = 0f
        val state = mutableStateOf(ChatState(messages = longMessages(), historyLoaded = true))
        showRestorableChat(StateRestorationTester(composeRule), readUpTo = null, state = state)
        val transcript = composeRule.onNode(hasScrollToIndexAction())
        val lastSavedReply = composeRule.onNode(hasText("Message 60:", substring = true))

        transcript.performTouchInput { repeat(2) { swipeDown() } }
        lastSavedReply.assertIsNotDisplayed()
        composeRule.onNodeWithContentDescription("Jump to latest").performTouchInput { click() }
        lastSavedReply.assertIsDisplayed()

        transcript.performTouchInput { repeat(2) { swipeDown() } }
        val reply = (1..30).joinToString("\n\n") { "Paragraph $it of the live reply." }
        composeRule.runOnIdle {
            state.value = state.value.copy(
                messages = state.value.messages + ChatMessage.Assistant("live", text = reply, streaming = true),
            )
        }
        composeRule.onNodeWithText("New reply").performTouchInput { click() }
        composeRule.onNodeWithText("Paragraph 30 of the live reply.").assertIsDisplayed()
        composeRule.onNodeWithText("New reply").assertDoesNotExist()
    }

    private class RegisterHostActivity : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                base.evaluate()
            }
        }
    }
}
