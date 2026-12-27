package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.chat.OutgoingAttachment
import dev.hermeskotlin.core.chat.SessionRefusal
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.journey.JourneyApi
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.pet.PetApi
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.InMemoryBlobFile
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.WallpaperStore
import dev.hermeskotlin.core.slash.SlashApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.NoDeviceDictation
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.PlatformBackHandler
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Chat composer actions that need the real Android screen, including the refusal banner and Back (#560). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
class EditBackTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val models = ViewModelStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gateway = SavedGateway("https://fixture.example")
    private lateinit var viewModel: ChatViewModel

    private lateinit var host: ChatHost
    private lateinit var focusManager: FocusManager
    private val socket = FixtureSocket()
    private var hides = 0
    private val keyboard = object : SoftwareKeyboardController {
        override fun show() = Unit
        override fun hide() { hides++ }
    }

    @Test
    fun sendAgainHidesOnlyAfterAcceptance() = retry(expectedHides = 1)

    @Test
    fun sendAgainRespectsOff() = retry(enabled = false)

    @Test
    fun sendAgainCanBeRefusedAgain() = retry(refused = true)

    @Test
    fun sendAgainLeavesNewTextAlone() = retry {
        viewModel.composer.edit { append("next") }
    }

    @Test
    fun sendAgainLeavesNewFilesAlone() = retry {
        viewModel.addAttachments(listOf(OutgoingAttachment("file", "next.txt", "text/plain", byteArrayOf(1))))
    }

    @Test
    fun sendAgainLeavesNewCommentsAlone() = retry {
        viewModel.addComment(CommentSource("reply", LAST_REPLY), SelectionAnchor(listOf("Hi"), 0, 0, 0, 2))
    }

    @Test
    fun sendAgainLeavesAnotherChatAlone() = retry {
        val original = host.session.value
        viewModel.open(ChatTarget(gateway, "other", "Other"))
        assertFalse(original === host.session.value)
    }

    @Test
    fun sendAgainLeavesAnUnfocusedComposerAlone() = retry {
        focusManager.clearFocus()
    }

    @Test
    fun ordinarySendStillHidesOnlyAfterAcceptance() {
        showChat {}
        composeRule.onNode(hasSetTextAction()).performClick().performTextInput("ordinary")
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.waitUntil(5_000) { socket.pending != null }
        assertEquals(0, hides)
        socket.answer(refused = false)
        composeRule.waitUntil(5_000) { viewModel.state.value.running }
        composeRule.waitForIdle()
        assertEquals(1, hides)
    }

    private fun retry(
        enabled: Boolean = true,
        refused: Boolean = false,
        expectedHides: Int = 0,
        beforeAnswer: () -> Unit = {},
    ) {
        showChat(enabled) {}
        val field = composeRule.onNode(hasSetTextAction())
        field.performClick().performTextInput("retry me")
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.waitUntil(5_000) { socket.pending != null }
        socket.answer(refused = true)
        composeRule.waitUntil(5_000) { viewModel.state.value.refused == SessionRefusal.TooManyChats }
        field.assertIsFocused()
        assertEquals("retry me", viewModel.composer.text.toString())
        assertEquals(0, hides)
        composeRule.onNodeWithText("Send again").performClick()
        composeRule.waitUntil(5_000) { socket.pending != null }
        field.assertIsFocused()
        assertEquals("", viewModel.composer.text.toString())
        assertEquals(0, hides)
        val sending = assertNotNull(host.session.value)
        assertNull(sending.state.value.refused)
        composeRule.runOnIdle(beforeAnswer)
        composeRule.waitForIdle()
        val before = hides
        socket.answer(refused)
        composeRule.waitUntil(5_000) {
            val state = sending.state.value
            if (refused) state.refused == SessionRefusal.TooManyChats else state.running
        }
        composeRule.waitForIdle()
        assertEquals(expectedHides, hides - before)
        if (refused) assertEquals("retry me", viewModel.composer.text.toString())
    }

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

    @After
    fun tearDown() {
        composeRule.runOnIdle { models.clear() }
        scope.cancel()
        stopKoin()
    }

    @Test
    fun backLeavesAnEditBeforeTheChatList() {
        var listOpened by mutableStateOf(false)
        showChat { PlatformBackHandler(enabled = !listOpened) { listOpened = true } }
        composeRule.runOnIdle { viewModel.composer.edit { append("half typed") } }
        val prompt = composeRule.runOnIdle {
            assertNotNull(viewModel.state.value.messages.firstOrNull { it is ChatMessage.User }).key
        }
        composeRule.runOnIdle { viewModel.startEdit(prompt) }
        composeRule.waitForIdle()
        assertEquals(prompt, viewModel.editing.value)

        back()

        assertNull(viewModel.editing.value)
        assertEquals("half typed", viewModel.composer.text.toString())
        assertFalse(listOpened)

        back()

        assertEquals(true, listOpened)
    }

    private fun back() {
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
    }

    /** The chat, with [behind] composed before it as Home's chat-list Back is. */
    private fun showChat(enabled: Boolean = true, behind: @androidx.compose.runtime.Composable () -> Unit) {
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val client = createHttpClient(MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/auth/ws-ticket" -> """{"ticket":"fixture","ttl_seconds":30}"""
                "/api/sessions/stored/messages" -> """{"session_id":"stored","messages":[
                    {"id":1,"role":"user","content":"Say hi"},
                    {"id":2,"role":"assistant","content":"Hi"}]}"""
                else -> "{}"
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }, cookies)
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> socket }, scope)
        val sessions = SessionsApi(client)
        host = ChatHost(connection, sessions, scope)
        val settings = SettingsStore(store, scope)
        if (!enabled) settings.update { it.copy(hideKeyboardAfterSend = false) }
        startKoin {
            modules(module {
                single { settings }
                single { GatewayRepository(InMemoryKeyValueStore()) }
                single { ProjectsApi(connection, client) }
                single { WallpaperStore(InMemoryBlobFile(), scope) }
            })
        }
        composeRule.runOnIdle {
            viewModel = ChatViewModel(
                connection, host, LastChatStore(store), DraftStore(store), ModelsApi(connection), MediaApi(client),
                SlashApi(connection), sessions, ProfilesApi(client), settings, PetApi(connection),
                JourneyApi(client), AudioApi(client),
                object : VoiceRecorder {
                    override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit) =
                        error("No recording in this test")
                    override fun finish() = Unit
                },
                object : SpeechPlayer { override suspend fun play(audio: SpokenAudio) = Unit },
                scope, BotsApi(connection), { null },
                object : VoiceKeepAlive {
                    override fun hold(onEnd: () -> Unit, onLost: () -> Unit) = false
                    override fun release() = Unit
                },
                NoDeviceDictation, { _, _ -> null },
            )
            models.put("chat", viewModel)
            connection.start(gateway.gatewayUrl)
        }
        val target = ChatTarget(gateway, "stored", "Edit test")
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                behind()
                focusManager = LocalFocusManager.current
                CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) {
                    ChatScreen(target, {}, {}, null, { _, _ -> }, {}, viewModel)
                }
            }
        }
        composeRule.waitUntil(5_000) {
            viewModel.state.value.let { it.model == "fixture-model" && it.historyLoaded && it.messages.isNotEmpty() }
        }
    }

    private class FixtureSocket : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        override val incoming = inbound.receiveAsFlow()

        @Volatile var pending: String? = null

        fun answer(refused: Boolean) {
            val id = checkNotNull(pending)
            pending = null
            val body = if (refused) {
                """"error":{"code":4090,"message":"busy","data":{"reason":"MAX_CONCURRENT_SESSIONS"}}"""
            } else {
                """"result":{"status":"started"}"""
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,$body}""").getOrThrow()
        }

        override suspend fun send(text: String) {
            val call = Json.parseToJsonElement(text).jsonObject
            val method = call["method"]?.jsonPrimitive?.content ?: return
            val id = call["id"] ?: return
            if (method == "prompt.submit") {
                pending = id.toString()
                return
            }
            val result = when (method) {
                "session.resume" -> """{"session_id":"runtime","running":false,"info":{"model":"fixture-model"}}"""
                else -> "{}"
            }
            inbound.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }
}
