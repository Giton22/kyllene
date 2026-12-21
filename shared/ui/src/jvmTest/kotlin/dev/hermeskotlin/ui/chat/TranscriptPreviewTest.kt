package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.TranscriptEvent
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.preview.PreviewChatActions
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.VoiceChatState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TranscriptPreviewTest {
    @Test
    fun shortReasoningExpandsInTheChat() = runComposeUiTest {
        setContent { TranscriptPreviewFixture(true, listOf(ChatMessage.Assistant("reply", reasoning = "Short reasoning output."))) }
        onNodeWithText("Reasoning").performClick()
        onNodeWithText("Short reasoning output.").assertIsDisplayed()
        onNodeWithContentDescription("Close").assertDoesNotExist()
    }

    @Test
    fun longReasoningOpensInTheDesktopRail() = runComposeUiTest {
        val pane = mutableStateOf(850.dp)
        val messages = listOf(ChatMessage.Assistant("reply", reasoning = longOutput))
        setContent { TranscriptPreviewFixture(true, messages, pane.value) }
        onNodeWithText("Reasoning").performClick()
        val divider = onNodeWithContentDescription("Details panel width")
        divider.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(410f)) }
        fun width() = divider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertEquals(410f, width())
        runOnIdle { pane.value = 620.dp }
        assertEquals(260f, width())
        runOnIdle { pane.value = 850.dp }
        assertEquals(410f, width())
        onNodeWithContentDescription("Close").assertIsDisplayed().performClick()
        onNodeWithText("Transcript preview fixture").assertIsDisplayed()
    }

    @Test
    fun longRoutineStaysCollapsedUntilTheDesktopPreviewOpens() = runComposeUiTest {
        val routine = ChatMessage.Event("routine", TranscriptEvent.Routine(null, longOutput, result = true))
        setContent { TranscriptPreviewFixture(true, listOf(routine)) }
        onNodeWithText("A routine ran").performClick()
        onNodeWithContentDescription("Close").assertIsDisplayed().performClick()
        onNodeWithText("A routine ran").assertIsDisplayed()
    }

    @Test
    fun gatewayFileLinksStillOpenFromTheDesktopPreview() = runComposeUiTest {
        val body = "[Open report](file:///workspace/report.md#L12)\n\n$longOutput"
        val routine = ChatMessage.Event("routine", TranscriptEvent.Routine(null, body, result = true))
        var opened: GatewayFile? = null
        setContent { TranscriptPreviewFixture(true, listOf(routine), onOpenFile = { opened = it }) }
        onNodeWithText("A routine ran").performClick()
        val reports = onAllNodesWithText("Open report", useUnmergedTree = true)
        val railLink = reports.fetchSemanticsNodes().withIndex().maxBy { it.value.boundsInRoot.left }.index
        reports[railLink].assertIsDisplayed().performMouseInput {
            click(Offset(8f, center.y))
        }
        runOnIdle { assertEquals(GatewayFile("/workspace/report.md", 12), opened) }
    }

    @Test
    fun manySystemMessagesOpenInTheDesktopRail() = runComposeUiTest {
        val events = List(18) { TranscriptEvent.Process("Process ${it + 1}", "", failed = false) }
        val system = ChatMessage.Event("system", TranscriptEvent.SystemMessages(events, "process-1"))
        setContent { TranscriptPreviewFixture(true, listOf(system)) }
        onNodeWithText("System messages", substring = true).performClick()
        onNodeWithContentDescription("Close").assertIsDisplayed().performClick()
        onNodeWithText("System messages", substring = true).assertIsDisplayed()
    }

    @Test
    fun theCutoffUsesMeasuredBodyHeightAndIncludesTheBoundary() {
        for ((bodyHeight, expectedPreview) in listOf(168.dp to false, 169.dp to true)) runComposeUiTest {
            var previewOpened = false
            setContent {
                HermesTheme(ColorScheme.Dark) {
                    CompositionLocalProvider(
                        LocalOpenTranscriptPreview provides { previewOpened = true },
                        LocalTranscriptInlineBudget provides transcriptInlineBudget(500.dp),
                    ) {
                        Box(Modifier.size(360.dp, 500.dp)) {
                            AdaptiveTranscriptDisclosure(icon = {}, label = "Measured details") {
                                Box(Modifier.size(50.dp, bodyHeight))
                            }
                        }
                    }
                }
            }
            onNodeWithText("Measured details").performClick()
            runOnIdle { kotlin.test.assertEquals(expectedPreview, previewOpened) }
        }
    }

    @Test
    fun obviouslyExceedsInlineBudgetStaysConservativeOnMarkdownEdgeCases() {
        val density = Density(density = 2f, fontScale = 1f)
        val budget = transcriptInlineBudget(700.dp)
        val contentWidth = 328.dp
        val lineHeight = 19.5.sp
        val fontSize = 13.5.sp

        val multiLineDollarMath = buildString {
            appendLine("$$")
            appendLine("S = a_1")
            for (i in 2..25) appendLine("+ a_$i")
            append("$$")
        }
        val multiLineBracketMath = buildString {
            appendLine("\\[")
            appendLine("S = b_1")
            for (i in 2..25) appendLine("+ b_$i")
            append("\\]")
        }
        val singleLineBracketMath = "\\[ " + (1..120).joinToString(" + ") { "\\mathrm{term}_{$it}" } + " \\]"
        val inlineTripleBacktick = "```foo```\n" + (1..25).joinToString("\n") { "w$it" }
        val nestedFourBacktickFence = buildString {
            appendLine("````markdown")
            appendLine("```")
            appendLine("short")
            appendLine("```")
            appendLine("````")
            for (i in 1..25) appendLine("w$i")
        }
        val hashTags = (1..25).joinToString("\n") { "#$it" }
        val nonOneOrderedInParagraph = "Years:\n" + (1990..2015).joinToString("\n") { "$it. x" }
        val nestedParenUrl = "See [Wiki](https://en.wikipedia.org/wiki/Foo_(bar)_" + "segment/".repeat(400) + "end) now."
        val htmlDetails = buildString {
            appendLine("<details>")
            for (i in 1..25) appendLine("Hidden line $i")
            append("</details>")
        }

        val mustNotTrigger = listOf(
            "multi-line dollar math" to multiLineDollarMath,
            "multi-line bracket math" to multiLineBracketMath,
            "single-line bracket math" to singleLineBracketMath,
            "inline triple-backtick span" to inlineTripleBacktick,
            "nested 4-backtick fence" to nestedFourBacktickFence,
            "hash tags" to hashTags,
            "non-1 ordered lines in paragraph" to nonOneOrderedInParagraph,
            "nested-paren link URL" to nestedParenUrl,
            "HTML details block" to htmlDetails,
        )
        for ((name, markdown) in mustNotTrigger) {
            assertFalse(
                obviouslyExceedsInlineBudget(markdown, budget, contentWidth, lineHeight, fontSize, density),
                "Expected '$name' to defer to exact measurement instead of forcing preview",
            )
        }

        // Em TextUnits must return false safely rather than throwing in Density.toDp().
        assertFalse(
            obviouslyExceedsInlineBudget(longOutput, budget, contentWidth, 1.4.em, fontSize, density),
            "Expected em lineHeight to return false safely",
        )
        assertFalse(
            obviouslyExceedsInlineBudget(longOutput, budget, contentWidth, lineHeight, 1.0.em, density),
            "Expected em fontSize to return false safely",
        )

        // Large reasoning still takes the fast path.
        val hugeReasoning = (1..36).joinToString("\n\n") { "Step $it: Check layout invariants across scroll frames." }
        assertTrue(
            obviouslyExceedsInlineBudget(hugeReasoning, budget, contentWidth, lineHeight, fontSize, density),
            "Expected huge reasoning to take the collapsed fast path",
        )
    }

    @Test
    fun multiLineDisplayMathReasoningExpandsInlineWhenTypesetFitsBudget() = runComposeUiTest {
        val multiLineMath = buildString {
            appendLine("$$")
            appendLine("S = a_1")
            for (i in 2..25) appendLine("+ a_$i")
            append("$$")
        }
        var previewOpened = false
        setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(
                    LocalOpenTranscriptPreview provides { previewOpened = true },
                    LocalTranscriptInlineBudget provides transcriptInlineBudget(700.dp),
                    LocalTranscriptContentWidth provides 328.dp,
                ) {
                    Box(Modifier.size(360.dp, 700.dp)) {
                        Reasoning(text = multiLineMath, streaming = false, messageKey = "math-inline")
                    }
                }
            }
        }
        onNodeWithText("Reasoning").performClick()
        runOnIdle { assertFalse(previewOpened, "Typeset single-row multi-line math should open inline") }
        onNodeWithContentDescription("Collapse", useUnmergedTree = true).assertIsDisplayed()
    }

    private val longOutput = (1..20).joinToString("\n\n") { "Detail $it. The report includes a comparison and a validation result." }
}

@Composable
private fun TranscriptPreviewFixture(
    desktop: Boolean,
    messages: List<ChatMessage>,
    width: Dp = if (desktop) 850.dp else 360.dp,
    onOpenFile: (GatewayFile) -> Unit = {},
) {
    HermesTheme(ColorScheme.Dark) {
        CompositionLocalProvider(LocalDesktopLayout provides desktop) {
            Box(Modifier.size(width, 600.dp)) {
                ChatView(
                    title = "Transcript preview fixture",
                    state = ChatState(storedSessionId = "chat", historyLoaded = true, messages = messages),
                    picker = ModelPickerState(), connected = true, attachments = emptyList(), attachmentError = null,
                    voiceChat = VoiceChatState(), dictation = DictationState(), suggestions = emptyList(), sprite = null,
                    placeholder = "Message", notice = null, actions = PreviewChatActions(), readUpTo = null, onReadLatest = null,
                    onOpenSidebar = {}, onNewChat = null, onOpenMenu = null, onOpenModels = {},
                    onAttach = {}, onDictate = {}, onVoiceChat = {}, onOpenPets = {}, onViewImage = {}, onOpenFile = onOpenFile, onNotice = {},
                )
            }
        }
    }
}
