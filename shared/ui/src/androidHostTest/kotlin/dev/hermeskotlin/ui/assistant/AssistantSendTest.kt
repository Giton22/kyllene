package dev.hermeskotlin.ui.assistant

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.DictationEngine
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
class AssistantSendTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app.packageName, ComponentActivity::class.java.name),
                )
                base.evaluate()
            }
        }
    }).around(composeRule)

    private lateinit var model: AssistantPanelModel
    private lateinit var focus: FocusManager
    private val microphoneAllowed = mutableStateOf(true)
    private val speech = PanelSpeech()
    private val socket = PanelSocket()
    private var hides = 0
    private val keyboard = object : SoftwareKeyboardController {
        override fun show() = Unit
        override fun hide() { hides++ }
    }

    @After
    fun tearDown() {
        try {
            if (::model.isInitialized) composeRule.runOnIdle { model.close() }
        } finally {
            scope.cancel()
            stopKoin()
        }
    }

    @Test
    fun automaticListeningHidesOnlyAfterAcceptance() {
        show()
        field().performClick().performTextInput("typed")
        speech.result.complete("spoken")
        checkSubmission("typed spoken", 1)
    }

    @Test
    fun permissionResumeStartsOnceAndHidesOnAcceptance() {
        microphoneAllowed.value = false
        show()
        assertEquals(0, speech.starts)
        composeRule.runOnIdle {
            microphoneAllowed.value = true
            model.resume()
        }
        until { speech.starts == 1 }
        field().performClick()
        speech.result.complete("spoken")
        checkSubmission("spoken", 1)
        assertEquals(1, speech.starts)
    }

    @Test
    fun microphoneFinishHidesOnlyAfterAcceptance() {
        show()
        endInitialListening()
        field().performClick().performTextInput("typed")
        button("Dictate").performClick()
        until { speech.starts == 2 }
        button("Finish dictating").performClick()
        checkSubmission("typed spoken", 1)
        assertEquals(1, speech.finishes)
    }

    @Test
    fun typedSendHidesOnlyAfterAcceptance() {
        show()
        endInitialListening()
        field().performClick().performTextInput("typed")
        button("Send").performClick()
        checkSubmission("typed", 1)
    }

    @Test
    fun offLeavesFocusedDictationAlone() = dictated(enabled = false)

    @Test
    fun voiceOnlyDoesNotRequestDismissal() = dictated(focused = false)

    @Test
    fun refusedTranscriptReturnsToTheComposer() = dictated(refused = true)

    @Test
    fun newTextSurvivesLateAcceptance() = dictated(draft = "next") {
        field().performTextInput("next")
    }

    @Test
    fun focusLossPreventsDismissal() = dictated {
        composeRule.runOnIdle { focus.clearFocus() }
        field().assertIsNotFocused()
    }

    @Test
    fun resumedShowIgnoresEarlierAcceptance() = dictated {
        composeRule.runOnIdle { model.resume() }
        field().assertIsFocused()
    }

    @Test
    fun circlingReplacesTheComposerWithoutRestartingListening() = dictated {
        circleAndReturn()
        field().performClick().assertIsFocused()
    }

    @Test
    fun circlingCancelsListeningAndPreservesTyping() {
        show()
        field().performClick().performTextInput("keep")
        circleAndReturn()
        speech.result.complete("discard")
        until { !model.voice.dictation.value.active }
        assertEquals("keep", model.composer.text.toString())
        assertEquals(0, socket.submissions)
        assertEquals(0, hides)
    }

    private fun circleAndReturn() {
        composeRule.runOnIdle {
            model.onScreenshot(model.callUp, byteArrayOf(1))
            model.startCircling()
        }
        until { model.circling.value }
        field().assertDoesNotExist()
        composeRule.runOnIdle { model.cancelCircling() }
        until { !model.circling.value }
        field().assertExists()
        assertEquals(1, speech.starts)
    }

    private fun until(ready: () -> Boolean) {
        composeRule.waitUntil(5_000) {
            composeRule.mainClock.advanceTimeByFrame()
            ready()
        }
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.waitForIdle()
    }

    private fun field() = composeRule.onNode(hasSetTextAction())
    private fun button(label: String) = composeRule.onNodeWithContentDescription(label)

    private fun endInitialListening() {
        speech.result.complete("")
        until { !model.voice.dictation.value.active }
        assertEquals(0, socket.submissions)
        assertEquals(0, hides)
    }

    private fun dictated(
        enabled: Boolean = true,
        focused: Boolean = true,
        refused: Boolean = false,
        draft: String = "",
        beforeAnswer: () -> Unit = {},
    ) {
        show(enabled)
        if (focused) field().performClick().assertIsFocused() else field().assertIsNotFocused()
        speech.result.complete("spoken")
        checkSubmission("spoken", 0, refused, draft, beforeAnswer)
    }

    private fun checkSubmission(
        prompt: String,
        expectedHides: Int,
        refused: Boolean = false,
        draft: String = "",
        beforeAnswer: () -> Unit = {},
    ) {
        until { socket.pending != null }
        if (expectedHides == 1) field().assertIsFocused()
        assertEquals(prompt, socket.prompt)
        assertEquals("", model.composer.text.toString())
        assertEquals(0, hides)
        beforeAnswer()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        // Losing focus or removing the field can itself dismiss the IME.
        val before = hides
        socket.answer(refused)
        until {
            val state = checkNotNull(model.session.value).state.value
            if (refused) state.refused != null else state.running
        }
        assertEquals(1, socket.submissions)
        assertEquals(if (refused) prompt else draft, model.composer.text.toString())
        assertEquals(expectedHides, hides - before)
    }

    private fun show(enabled: Boolean = true) {
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val gateways = GatewayRepository(store)
        val gateway = SavedGateway("https://fixture.example")
        runBlocking {
            gateways.save(gateway)
            cookies.addCookie(Url(gateway.url + "/"), Cookie("hermes_session_at", "fixture", path = "/"))
        }
        val client = createHttpClient(MockEngine {
            respond("""{"ticket":"fixture","ttl_seconds":30}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }, cookies)
        val auth = AuthApi(client, cookies)
        val connection = GatewayConnection(auth, { _, _ -> socket }, scope)
        val settings = SettingsStore(store, scope)
        settings.update { it.copy(dictationEngine = DictationEngine.Device, hideKeyboardAfterSend = enabled) }
        startKoin { modules(module { single { settings } }) }
        composeRule.runOnIdle {
            model = AssistantPanelModel(
                gateways, auth, ProfileStore(store), connection, SessionsApi(client), AudioApi(client),
                speech, speech, scope, settings, speech,
            )
            model.begin(expectText = false, expectScreenshot = false)
        }
        // MessengerEdge animates forever. Drive frames explicitly so the rule can settle.
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            focus = LocalFocusManager.current
            CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) {
                AssistantPanel(model, microphoneAllowed.value, {}, {}, {}, {})
            }
        }
        until { connection.state.value is ConnectionState.Connected && model.phase.value == AssistantPhase.Ready }
        if (microphoneAllowed.value) until { speech.starts == 1 }
    }
}
