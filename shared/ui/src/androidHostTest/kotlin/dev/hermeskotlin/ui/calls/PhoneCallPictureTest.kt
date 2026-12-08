package dev.hermeskotlin.ui.calls

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.phone.AgentCall
import dev.hermeskotlin.core.phone.CallReason
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.voice.VoicePhase
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalEncodingApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneCallPictureTest {

    private val gatewayUrl = GatewayUrl.parse("https://hermes.example.ts.net")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val rosterJson =
        """{"profiles":[{"name":"assistant","display_name":"Assistant","has_avatar":true}]}"""

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeSocket(
        private val scope: CoroutineScope,
        private val answer: suspend (String) -> String,
    ) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }

        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val method = message["method"]?.jsonPrimitive?.content ?: return
            scope.launch {
                val reply = answer(method)
                inbound.send("""{"jsonrpc":"2.0","id":$id,"result":$reply}""")
            }
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    private object NoOutbox : WatchOutbox {
        override suspend fun send(node: String, path: String, data: ByteArray): Boolean = true
        override suspend fun stream(node: String, path: String, data: ByteArray): Boolean = true
    }

    private object NoKeepAlive : VoiceKeepAlive {
        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean = true
        override fun release() = Unit
    }

    private object SilentPlayer : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private class HoldingRecorder : VoiceRecorder {
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            awaitCancellation()
        }

        override fun finish() = Unit
    }

    private fun samplePngBase64(): String {
        val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }
        val bytes = ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        }
        return Base64.encode(bytes)
    }

    private data class Harness(
        val model: PhoneCallModel,
        val connection: GatewayConnection,
        val bg: CoroutineScope,
    ) {
        fun close() {
            connection.stop()
            bg.cancel()
        }
    }

    private suspend fun harness(
        onAvatar: suspend () -> String,
    ): Harness {
        val bg = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val tokens = NativeTokens(store).apply {
            set(gatewayUrl, NativeSession("test-access", "test-refresh"))
        }
        val gateways = GatewayRepository(store).apply { save(SavedGateway(gatewayUrl.value)) }
        val client = createHttpClient(
            MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, jsonHeaders)
                    "/api/profiles/active" -> respond("""{"current":"assistant"}""", HttpStatusCode.OK, jsonHeaders)
                    "/api/audio/voice-live/status" -> respond("""{"mode":"chained","available":true}""", HttpStatusCode.OK, jsonHeaders)
                    "/api/audio/tts-lease" -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                    "/api/sessions/chat-1" -> respond("""{"session_id":"chat-1","messages":[]}""", HttpStatusCode.OK, jsonHeaders)
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            },
            cookies,
        )
        val auth = AuthApi(client, cookies, tokens)
        val socket = FakeSocket(bg) { method ->
            when (method) {
                "profiles.list" -> rosterJson
                "profiles.get_asset" -> onAvatar()
                "session.resume" -> """{"session_id":"runtime","running":false}"""
                else -> "{}"
            }
        }
        val connection = GatewayConnection(auth, openSocket = { _, _ -> socket }, scope = bg)
        connection.start(gatewayUrl)
        withTimeout(5_000) { connection.state.first { it is ConnectionState.Connected } }
        val sessions = SessionsApi(client)
        val audio = AudioApi(client)
        val bots = BotsApi(connection)
        val settings = SettingsStore(store, bg)
        val relay = WatchRelay(
            gateways,
            auth,
            ProfileStore(store),
            connection,
            sessions,
            audio,
            ChatHost(connection, sessions, bg),
            bg,
            NoOutbox,
            bots,
            BotChats(bots),
            settings,
            ProfilesApi(client),
        )
        val model = PhoneCallModel(
            relay = relay,
            settings = settings,
            audio = audio,
            recorder = HoldingRecorder(),
            player = SilentPlayer,
            appScope = bg,
            keepAlive = NoKeepAlive,
            liveCalls = LiveCalls { null },
            deviceLock = DeviceLock.None,
        )
        return Harness(model, connection, bg)
    }

    @Test
    fun activeCallDecodesAndShowsTheBotPicture() = runBlocking {
        val png = samplePngBase64()
        val h = harness { """{"found":true,"data":"$png"}""" }
        try {
            h.model.pickUp(PickedUpCall("c1", "chat-1", "Assistant", null))
            h.model.start()

            val state = withTimeout(5_000) { h.model.state.first { it?.picture != null } }
            val picture = assertNotNull(state?.picture)
            assertEquals(4, picture.width)
            assertEquals(3, picture.height)

            h.model.hangUp()
            assertTrue(h.model.state.value?.ended == true)
        } finally {
            h.model.hangUp()
            h.close()
        }
    }

    @Test
    fun latePictureAfterHangUpDoesNotUpdateEndedCall() = runBlocking {
        val png = samplePngBase64()
        val avatarRequested = CompletableDeferred<Unit>()
        val releaseAvatar = CompletableDeferred<Unit>()
        val h = harness {
            avatarRequested.complete(Unit)
            releaseAvatar.await()
            """{"found":true,"data":"$png"}"""
        }
        try {
            h.model.pickUp(PickedUpCall("c2", "chat-1", "Assistant", null))
            h.model.start()

            withTimeout(5_000) {
                h.model.state.first { it?.voice?.phase == VoicePhase.Listening }
                avatarRequested.await()
            }

            h.model.hangUp()
            assertTrue(h.model.state.value?.ended == true)
            releaseAvatar.complete(Unit)
            delay(100)

            assertNull(h.model.state.value?.picture)
        } finally {
            h.model.hangUp()
            h.close()
        }
    }

    @Test
    fun expiredAgentCallReportsEndedReasonInsteadOfDismissingSilently() = runBlocking {
        val h = harness { """{"found":false}""" }
        try {
            val agent = AgentCall(CallReason("Check-in"))
            agent.cancel()
            h.model.pickUp(PickedUpCall("c3", "chat-1", "Assistant", null, agent = agent))
            h.model.start()

            val ended = withTimeout(5_000) { h.model.state.first { it?.ended == true } }
            assertNotNull(ended?.error)
            assertTrue(ended!!.error!!.isNotBlank())
        } finally {
            h.model.hangUp()
            h.close()
        }
    }
}
