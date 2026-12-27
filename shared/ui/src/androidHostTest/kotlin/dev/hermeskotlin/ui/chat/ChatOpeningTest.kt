package dev.hermeskotlin.ui.chat

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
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
import kotlin.test.assertNull

/** A chat opens on the copy saved on the device while the gateway is still asked for the transcript and the read position. */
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

    /** Opens a stored chat that has a saved copy, on a gateway that answers for it only after [answers]. */
    private fun openChat(answers: CompletableDeferred<Unit>) {
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val client = createHttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            if (path.startsWith("/api/sessions/stored")) answers.await()
            val body = when (path) {
                "/api/auth/ws-ticket" -> """{"ticket":"fixture","ttl_seconds":30}"""
                "/api/sessions/stored" -> """{"id":"stored","last_read_at":100}"""
                "/api/sessions/stored/messages" -> """{"session_id":"stored","messages":[
                    {"id":1,"role":"user","content":"Say hi","timestamp":10},
                    {"id":2,"role":"assistant","content":"Reply from the gateway","timestamp":20}]}"""
                else -> "{}"
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }, cookies)
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 1_000L }
        runBlocking {
            cache.saveTranscript(
                gateway.gatewayUrl, null, "stored",
                listOf(
                    SessionMessage(id = 1, role = "user", content = JsonPrimitive("Say hi"), timestamp = 10.0),
                    SessionMessage(id = 2, role = "assistant", content = JsonPrimitive("Saved reply"), timestamp = 20.0),
                ),
                "stored",
            )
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
