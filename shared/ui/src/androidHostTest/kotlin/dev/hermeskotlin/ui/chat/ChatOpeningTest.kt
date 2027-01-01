package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.ViewModelStore
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.journey.JourneyApi
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.pet.PetApi
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionMessage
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
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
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
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a chat shows and asks the gateway for as it opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
class ChatOpeningTest {
    private val composeRule = createAndroidComposeRule<ComponentActivity>()
    private val models = ViewModelStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gateway = SavedGateway("https://fixture.example")
    private lateinit var viewModel: ChatViewModel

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
    fun theSavedCopyShowsBeforeTheGatewayAnswers() {
        val answers = CompletableDeferred<Unit>()
        openChat(answers)

        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("Saved reply").fetchSemanticsNodes().isNotEmpty() }
        composeRule.runOnIdle { assertNull(viewModel.readPosition.value) }

        composeRule.runOnIdle { answers.complete(Unit) }
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("Reply from the gateway").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("Saved reply").assertDoesNotExist()
    }

    /** A turn of [size] stored rows from row [first] on: its prompt, calls with their results, and [answer]. */
    private fun turn(number: Int, first: Int, size: Int = 30, answer: String = "Answer $number"): List<String> {
        val last = first + size - 1
        return listOf("""{"id":$first,"role":"user","content":"Question $number","timestamp":$first}""") +
            (first + 1 until last step 2).flatMap { id ->
                listOf(
                    """{"id":$id,"role":"assistant","content":"","timestamp":$id,"tool_calls":[{"id":"c$id","function":{"name":"terminal","arguments":"{}"}}]}""",
                    """{"id":${id + 1},"role":"tool","content":"ok","timestamp":$id,"tool_call_id":"c$id","tool_name":"terminal"}""",
                )
            } + """{"id":$last,"role":"assistant","content":"$answer","timestamp":$last}"""
    }

    /** Six turns, nearly all of them tool calls and results, so a page of sixty rows shows few messages. */
    private fun toolHeavyRows(): List<String> = (0 until 6).flatMap { turn(it + 1, first = it * 30 + 1) }

    @Test
    fun openingAToolHeavyChatLoadsOnePageAndOneToFillTheScreen() {
        val offsets = mutableListOf<Int>()
        openChat(CompletableDeferred(Unit), toolHeavyRows(), onPage = { offsets += it })

        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("Answer 6").fetchSemanticsNodes().isNotEmpty() }
        composeRule.waitForIdle()

        assertEquals(listOf(0, 60), offsets.toList())
    }

    @Test
    fun aSavedTurnThatGrewPastTheScreenLoadsOnePage() {
        val answers = CompletableDeferred<Unit>()
        val offsets = mutableListOf<Int>()
        // Saved with only its prompt and first call, the turn has gone on to a long answer, in the same two bubbles.
        val turn = turn(5, first = 121, size = 60, answer = "Line of the answer.  \\n".repeat(80) + "Done")
        val saved = turn.take(3).map { HermesJson.decodeFromString<SessionMessage>(it) }
        openChat(answers, toolHeavyRows().take(120) + turn, saved, onPage = { offsets += it })
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("Question 5").fetchSemanticsNodes().isNotEmpty() }
        composeRule.waitForIdle()

        composeRule.runOnIdle { answers.complete(Unit) }
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("Done", substring = true).fetchSemanticsNodes().isNotEmpty() }
        composeRule.waitForIdle()
        assertEquals(listOf(0), offsets.toList())
    }

    @Test
    fun aTurnLongerThanWhatIsLoadedSaysItRanMoreToolsUntilItsStartIsLoaded() {
        val answers = CompletableDeferred<Unit>()
        val offsets = mutableListOf<Int>()
        // 300 calls. The saved copy holds the newest page of them.
        val rows = turn(1, first = 1, size = 602)
        openChat(answers, rows, rows.takeLast(60).map { HermesJson.decodeFromString<SessionMessage>(it) }, onPage = { offsets += it })
        fun ran() = composeRule.onAllNodes(hasText("Ran ", substring = true)).fetchSemanticsNodes().singleOrNull()
            ?.config?.get(SemanticsProperties.Text)?.first()?.text
        composeRule.waitUntil(5_000) { ran() == "Ran 29+ tools" }

        composeRule.runOnIdle { answers.complete(Unit) }
        composeRule.waitUntil(5_000) { ran() == "Ran 59+ tools" }
        composeRule.waitForIdle()
        assertEquals(listOf(0, 60), offsets.toList())

        // An answer this quick can land during the swipe that asked for it, which then asks for another page.
        val shown = mutableListOf(ran())
        while (shown.last()!!.endsWith("+ tools")) {
            composeRule.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
            composeRule.waitUntil(5_000) { ran().let { it != null && it != shown.last() } }
            shown += ran()
        }
        assertEquals("Ran 300 tools", shown.last())
        composeRule.onNodeWithText("Question 1").assertExists()
    }

    /** A background turn the bot kept silent about, in rows [first] and the next. */
    private fun silentTurn(first: Int) = listOf(
        """{"id":$first,"role":"user","content":"A job ended","display_kind":"hidden","display_metadata":{"submission_id":"job-$first"},"timestamp":$first}""",
        """{"id":${first + 1},"role":"assistant","content":"NO_REPLY","timestamp":$first}""",
    )

    @Test
    fun aChatThatEndsInSilentTurnsOpensOnTheMessagesBeforeThem() {
        val offsets = mutableListOf<Int>()
        // More of them than a page holds.
        val rows = turn(1, first = 1, size = 60) + (0 until 35).flatMap { silentTurn(first = 61 + it * 2) }
        openChat(CompletableDeferred(Unit), rows, onPage = { offsets += it })

        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("Answer 1").fetchSemanticsNodes().isNotEmpty() }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Answer 1").assertIsDisplayed()
        // The read past them already brings the whole chat, so filling the screen takes no other.
        assertEquals(listOf(0, 60), offsets.toList())
    }

    /** Opens a stored chat that has a saved copy, on a gateway that answers for it only after [answers]. */
    private fun openChat(
        answers: CompletableDeferred<Unit>,
        rows: List<String> = listOf(
            """{"id":1,"role":"user","content":"Say hi","timestamp":10}""",
            """{"id":2,"role":"assistant","content":"Reply from the gateway","timestamp":20}""",
        ),
        saved: List<SessionMessage> = listOf(
            SessionMessage(id = 1, role = "user", content = JsonPrimitive("Say hi"), timestamp = 10.0),
            SessionMessage(id = 2, role = "assistant", content = JsonPrimitive("Saved reply"), timestamp = 20.0),
        ),
        onPage: (offset: Int) -> Unit = {},
    ) {
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val client = createHttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            if (path.startsWith("/api/sessions/stored")) answers.await()
            val body = when (path) {
                "/api/auth/ws-ticket" -> """{"ticket":"fixture","ttl_seconds":30}"""
                "/api/sessions/stored" -> """{"id":"stored","last_read_at":100}"""
                "/api/sessions/stored/messages" -> {
                    val offset = request.url.parameters["offset"]?.toInt() ?: 0
                    onPage(offset)
                    // The newest rows first, counted back from the end.
                    val page = rows.dropLast(offset).takeLast(request.url.parameters["limit"]!!.toInt())
                    """{"session_id":"stored","messages":[${page.joinToString(",")}]}"""
                }
                else -> "{}"
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }, cookies)
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 1_000L }
        runBlocking {
            cache.saveTranscript(gateway.gatewayUrl, null, "stored", saved, "stored")
        }
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> FixtureSocket() }, scope)
        val sessions = SessionsApi(client)
        val host = ChatHost(connection, sessions, scope, cache = cache)
        val settings = SettingsStore(store, scope)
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
        val target = ChatTarget(gateway, "stored", "Saved copy")
        composeRule.setContent {
            HermesTheme(ColorScheme.Light) {
                ChatScreen(target, {}, {}, null, { _, _ -> }, {}, viewModel)
            }
        }
    }

    private class FixtureSocket : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        override val incoming = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val call = Json.parseToJsonElement(text).jsonObject
            val method = call["method"]?.jsonPrimitive?.content ?: return
            val id = call["id"] ?: return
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
