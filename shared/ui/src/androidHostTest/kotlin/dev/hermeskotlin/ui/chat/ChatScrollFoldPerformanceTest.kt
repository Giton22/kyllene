package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.LocalAppSettings
import dev.hermeskotlin.ui.preview.PreviewChatActions
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.VoiceChatState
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards against Bug #757:
 * 1. Scrolling through the 160 dp bottom composer-fold zone must not trigger per-frame backwards writes
 *    or recompositions of ChatView.
 * 2. Collapsed transcript disclosures must not double-measure on mount, and collapsed large reasoning
 *    blocks must bypass SubcomposeLayout / MarkdownText composition until tapped while borderline or
 *    short reasoning blocks still measure accurately and open inline.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatScrollFoldPerformanceTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(RegisterHostActivity()).around(composeRule)

    @Test
    fun scrollingThroughComposerFoldZoneDoesNotRecomposeChatView() {
        var chatViewRecompositions = 0
        val backing = buildDeepSeekConversation()
        val messages = object : AbstractList<ChatMessage>() {
            override val size: Int get() = backing.size
            override fun get(index: Int): ChatMessage = backing[index]
            override fun iterator(): Iterator<ChatMessage> {
                // ScreenViews.calls(state.messages) runs directly inside ChatView's Column on every recomposition,
                // whereas RewindKt/QueuedEditKt iterate when LazyColumn mounts newly scrolled-in rows.
                val inChatView = Throwable().stackTrace.any {
                    it.className.contains("ScreenViews") || it.methodName.startsWith("ChatView")
                }
                if (inChatView) chatViewRecompositions++
                return backing.iterator()
            }
        }

        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                CompositionLocalProvider(LocalAppSettings provides AppSettings(showReasoning = true, showPet = false)) {
                    ChatView(
                        title = "Fold test",
                        state = ChatState(storedSessionId = "fold-test", historyLoaded = true, messages = messages),
                        conversationKey = "fold-test",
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
                        actions = PreviewChatActions(),
                        readUpTo = null,
                        onReadLatest = null,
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

        // At the bottom of the transcript, the composer starts open (folded "Write a message" line is not displayed).
        composeRule.onNodeWithContentDescription("Write a message").assertIsNotDisplayed()
        assertTrue(chatViewRecompositions > 0, "Sanity check: initial ChatView composition must be observed")

        chatViewRecompositions = 0
        val list = composeRule.onNode(hasScrollToIndexAction())

        // Drag up through the 160 dp (480 px at xxhdpi) composer-fold zone, then back down to the end.
        list.performTouchInput {
            val startY = centerY
            down(Offset(centerX, startY))
            var y = startY
            repeat(18) {
                y += 35f
                moveTo(Offset(centerX, y))
                advanceEventTime(16)
            }
            up()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Write a message").assertIsDisplayed()

        list.performTouchInput {
            val startY = centerY + 300f
            down(Offset(centerX, startY))
            var y = startY
            repeat(18) {
                y -= 35f
                moveTo(Offset(centerX, y))
                advanceEventTime(16)
            }
            up()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Write a message").assertIsNotDisplayed()

        assertEquals(
            0,
            chatViewRecompositions,
            "Expected zero ChatView recompositions during composer fold/unfold drag, got $chatViewRecompositions",
        )
    }

    @Test
    fun collapsedDisclosureSubcomposesBodyOnlyOnceOnMount() {
        var bodySubcompositions = 0
        var previewOpened = false

        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalOpenTranscriptPreview provides { previewOpened = true },
                    LocalTranscriptInlineBudget provides transcriptInlineBudget(600.dp),
                ) {
                    Box(Modifier.size(360.dp, 600.dp)) {
                        AdaptiveTranscriptDisclosure(
                            icon = {},
                            label = "Short details",
                            disclosureKey = "short-key",
                            initiallyOpen = false,
                        ) {
                            CountSubcomposition { bodySubcompositions++ }
                            Box(Modifier.size(120.dp, 80.dp))
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        assertEquals(
            1,
            bodySubcompositions,
            "Collapsed AdaptiveTranscriptDisclosure should subcompose body once on mount without a null->false second pass, got $bodySubcompositions",
        )
        composeRule.onNodeWithText("Short details").performClick()
        composeRule.waitForIdle()
        assertEquals(false, previewOpened, "Short disclosure should expand inline instead of opening preview")
    }

    @Test
    fun collapsedLargeReasoningBypassesMarkdownBodyUntilOpened() {
        var openedPreview: TranscriptPreview? = null
        val sentinel = "DeepSeekReasoningSentinelToken"
        val largeReasoning = buildDeepSeekReasoning(sentinel)

        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalOpenTranscriptPreview provides { openedPreview = it },
                    LocalTranscriptInlineBudget provides transcriptInlineBudget(700.dp),
                ) {
                    Box(Modifier.size(360.dp, 700.dp)) {
                        Reasoning(text = largeReasoning, streaming = false, messageKey = "deepseek-1")
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Show details", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodes(hasText(sentinel, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size,
            "Collapsed large reasoning block should not compose MarkdownText body before being tapped",
        )

        composeRule.onNodeWithText("Reasoning").performClick()
        composeRule.waitForIdle()
        assertTrue(openedPreview != null, "Tapping large reasoning disclosure should open transcript preview")
    }

    @Test
    fun collapsedLargeSingleParagraphReasoningAlsoUsesFastPath() {
        var openedPreview: TranscriptPreview? = null
        val sentinel = "SingleParagraphSentinel"
        val wallOfText = "$sentinel " + "Checking constraint propagation across scroll frames and insets. ".repeat(80)

        composeRule.setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalOpenTranscriptPreview provides { openedPreview = it },
                    LocalTranscriptInlineBudget provides transcriptInlineBudget(700.dp),
                    LocalTranscriptContentWidth provides 328.dp,
                ) {
                    Box(Modifier.size(360.dp, 700.dp)) {
                        Reasoning(text = wallOfText, streaming = false, messageKey = "deepseek-wall")
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Show details", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodes(hasText(sentinel, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size,
            "Collapsed large single-paragraph reasoning should bypass MarkdownText composition until tapped",
        )
        composeRule.onNodeWithText("Reasoning").performClick()
        composeRule.waitForIdle()
        assertTrue(openedPreview != null)
    }

    @Test
    fun shortAndSpecialReasoningBlocksStillOpenInline() {
        val cases = listOf(
            "short" to "Quick check: both branches return the same value.",
            "wide-code-line" to "```json\n{\"payload\":\"${"x".repeat(4000)}\"}\n```",
            "long-link-url" to "See [brief note](https://example.org/${"segment/".repeat(400)}end) for context.",
            "nested-paren-url" to "See [Wiki](https://en.wikipedia.org/wiki/Foo_(bar)_${"segment/".repeat(400)}end) for context.",
            "bracket-display-math" to "\\[ " + (1..120).joinToString(" + ") { "\\mathrm{term}_{$it}" } + " \\]",
            "inline-triple-backtick" to "```foo```\n" + (1..25).joinToString("\n") { "w$it" },
            "borderline-inline" to (1..5).joinToString("\n\n") { "Short step $it fits comfortably inside the budget." },
        )
        val activeCase = androidx.compose.runtime.mutableStateOf(cases.first())
        var previewOpened = false

        composeRule.setContent {
            val (key, text) = activeCase.value
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalOpenTranscriptPreview provides { previewOpened = true },
                    LocalTranscriptInlineBudget provides transcriptInlineBudget(700.dp),
                    LocalTranscriptContentWidth provides 328.dp,
                ) {
                    Box(Modifier.size(360.dp, 700.dp)) {
                        androidx.compose.runtime.key(key) {
                            Reasoning(text = text, streaming = false, messageKey = key)
                        }
                    }
                }
            }
        }

        for (case in cases) {
            previewOpened = false
            composeRule.runOnIdle { activeCase.value = case }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Reasoning").performClick()
            composeRule.waitForIdle()
            assertEquals(false, previewOpened, "Case '${case.first}' should open inline instead of routing to preview")
            composeRule.onNodeWithContentDescription("Collapse", useUnmergedTree = true).assertIsDisplayed()
        }
    }

    private fun buildDeepSeekReasoning(sentinel: String): String = buildString {
        appendLine("Step 1: Analyze the constraints and verify edge cases ($sentinel).")
        appendLine()
        for (i in 2..36) {
            appendLine("Step $i: Check invariant $i across scroll states, viewport insets, and layout passes.")
            appendLine()
        }
        appendLine("```kotlin")
        for (i in 1..12) {
            appendLine("val check$i = computeInvariant($i)")
        }
        appendLine("```")
    }

    private fun buildDeepSeekConversation(): List<ChatMessage> = (1..20).map { i ->
        if (i % 2 == 1) {
            ChatMessage.User("u$i", "Explain step $i and verify the layout invariants.", timestamp = i * 10.0)
        } else {
            ChatMessage.Assistant(
                key = "a$i",
                text = """
                    ### Summary $i

                    The scroll offset stays stable when the bottom inset is derived from the open dock height.

                    - Preserves composer fold animation across the 160 dp zone
                    - Avoids `staticCompositionLocalOf` invalidation of visible replies
                    - Keeps `JumpToLatest` aligned above the composer

                    ```kotlin
                    val openHeight = dockHeight + composerShrink
                    ```
                """.trimIndent(),
                reasoning = buildDeepSeekReasoning("turn-$i"),
                timestamp = i * 10.0,
            )
        }
    }

    @NonRestartableComposable
    @androidx.compose.runtime.Composable
    private fun CountSubcomposition(onCompose: () -> Unit) {
        onCompose()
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
