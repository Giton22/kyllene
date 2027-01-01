package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.LiveConversationTest.FakeCall
import dev.hermeskotlin.ui.voice.VoicePhase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class FoldedLiveChatTest {
    @Test fun phoneComposerDuringLiveCall() = exerciseCall(desktop = false)
    @Test fun desktopComposerDuringLiveCall() = exerciseCall(desktop = true)

    private fun exerciseCall(desktop: Boolean) = runComposeUiTest {
        val fixture = ChatViewModelTest()
        fixture.setUp()
        try {
            exerciseCall(fixture, desktop)
        } finally {
            fixture.tearDown()
        }
    }

    private fun ComposeUiTest.exerciseCall(fixture: ChatViewModelTest, desktop: Boolean) {
        val events = mutableListOf<String>()
        val call = FakeCall(events, "live")
        val vm = fixture.connectedCall { call }
        val requests = mutableStateOf<List<InputRequest>>(emptyList())
        val height = mutableStateOf(640.dp)
        val chained = mutableStateOf(false)
        fun checkCall() {
            fixture.flush()
            assertEquals(listOf("live connect"), events)
            assertEquals("answer", call.answer)
            assertTrue(vm.voice.chat.value.live)
            assertEquals(VoicePhase.Listening, vm.voice.chat.value.phase)
        }
        checkCall()
        setContent {
            HermesTheme(if (desktop) ColorScheme.Light else ColorScheme.Dark) {
                CompositionLocalProvider(LocalDesktopLayout provides desktop) {
                    Box(Modifier.size(360.dp, height.value)) {
                        val voice = vm.voice.chat.collectAsState().value
                        ChatView(
                            title = "Chat", state = vm.state.collectAsState().value.copy(inputRequests = requests.value),
                            picker = ModelPickerState(), connected = true, attachments = emptyList(), attachmentError = null,
                            voiceChat = if (chained.value) voice.copy(live = false) else voice,
                            dictation = DictationState(), sprite = null, suggestions = emptyList(),
                            placeholder = "Message", notice = null, actions = vm,
                            onOpenSidebar = {}, onNewChat = null, onOpenMenu = null, onOpenModels = {},
                            onAttach = {}, onDictate = {}, onVoiceChat = {}, onOpenPets = {}, onViewImage = {}, onNotice = {},
                        )
                    }
                }
            }
        }
        val field = onNode(hasSetTextAction())
        val fold = onNodeWithContentDescription("Show the chat")
        val end = onNodeWithContentDescription("End voice chat")
        field.assertDoesNotExist()
        fold.performClick()
        end.assertIsDisplayed()
        field.assertIsDisplayed()
        assertTrue(end.fetchSemanticsNode().boundsInRoot.bottom <= field.fetchSemanticsNode().boundsInRoot.top)
        checkCall()
        runOnIdle { chained.value = true }
        field.assertDoesNotExist()
        end.assertIsDisplayed()
        runOnIdle {
            chained.value = false
            requests.value = listOf(InputRequest.VaultSaveLogin("q", site = "example.com", origin = "https://example.com"))
        }
        end.assertDoesNotExist()
        onNodeWithContentDescription("Email or username").assertIsDisplayed()
        onNodeWithContentDescription("Send").assertDoesNotExist()
        runOnIdle { requests.value = emptyList() }
        val before = call.sent.value
        val text = "Hermes only 82b9"
        runOnIdle { height.value = 340.dp }
        field.assertIsDisplayed().performTextInput(text)
        onNodeWithContentDescription("Send").assertIsDisplayed()
        end.assertIsDisplayed()
        runOnIdle { height.value = 640.dp }
        val expand = onNodeWithContentDescription("Voice chat")
        expand.performClick()
        field.assertDoesNotExist()
        fold.performClick()
        field.assertTextContains(text)
        onNodeWithContentDescription("Send").performClick()
        checkCall()
        assertTrue(vm.composer.text.isEmpty())
        expand.performClick()
        fold.assertIsDisplayed()
        checkCall()
        call.receive("""{"type":"session.output_transcript.delta","delta":"Still here"}""")
        fixture.flush()
        assertEquals("Still here", vm.voice.chat.value.caption)
        val frames = fixture.sent.map { Json.parseToJsonElement(it).jsonObject }
        val resume = frames.single { it["method"]?.jsonPrimitive?.content == "session.resume" }
        assertEquals("s1", resume["params"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        val prompt = frames.single { it["method"]?.jsonPrimitive?.content == "prompt.submit" }
        assertEquals("rt1", prompt["params"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        assertEquals(text, prompt["params"]!!.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals(listOf(prompt), frames.filter { text in it.toString() })
        assertEquals(before, call.sent.value)
        onNodeWithText("End").performClick()
        fixture.flush()
        assertEquals(listOf("live connect", "live close"), events)
        field.assertIsDisplayed()
    }
}
