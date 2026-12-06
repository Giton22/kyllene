package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.auth.VerifiedAccounts
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.cache.Sealer
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.LiveTranscriptDao
import dev.hermeskotlin.core.voice.LiveTranscriptPiece
import dev.hermeskotlin.core.voice.LiveTranscripts
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.JvmOnly
import dev.hermeskotlin.wearlink.CallPhase
import dev.hermeskotlin.wearlink.CallStart
import dev.hermeskotlin.wearlink.CallUpdate
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Account A's earlier live call is never sent with account B's sign-in. A call looks up its chat's earlier calls (and
 * the account they are for) before it opens; the person may sign out and in as B while it does. The sign-in here
 * is the real one ([AuthApi.signIn], session cookies), made at the exact point between the call's account lookup
 * and its `voice-live/session` request, on the phone's own call and on a watch's. Synthetic accounts and a fake
 * gateway only.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LiveTranscriptsSignInTest {
    private val gateway = GatewayUrl.parse("https://hermes.example.ts.net")

    /** Account A as `/api/auth/me` names it (provider, user id). */
    private val accountA = "password\u0000u-a"
    private val aSaid = listOf("Remind me at six", "Done.")

    private object PlainSealer : Sealer {
        override suspend fun seal(plain: String): ByteArray = plain.encodeToByteArray()
        override suspend fun open(sealed: ByteArray): String? = sealed.decodeToString()
    }

    private class MemoryDao : LiveTranscriptDao {
        val rows = mutableListOf<LiveTranscriptPiece>()
        override suspend fun insert(piece: LiveTranscriptPiece): Long {
            if (rows.any { it.owner == piece.owner && it.gateway == piece.gateway && it.callId == piece.callId && it.seq == piece.seq }) return -1
            rows += piece
            return rows.size.toLong()
        }

        override suspend fun assign(owner: String, gateway: String, callId: String, sessionId: String) {
            rows.replaceAll { if (it.owner == owner && it.gateway == gateway && it.callId == callId && it.sessionId == "") it.withSession(sessionId) else it }
        }

        override suspend fun session(owner: String, gateway: String, sessionId: String) =
            rows.filter { it.owner == owner && it.gateway == gateway && it.sessionId == sessionId }.sortedWith(compareBy({ it.callStartedAt }, { it.callId }, { it.seq }))

        override suspend fun call(callId: String) = rows.filter { it.callId == callId }.sortedBy { it.seq }

        private fun LiveTranscriptPiece.withSession(id: String) =
            LiveTranscriptPiece(owner, gateway, id, callId, seq, device, speaker, startMs, endMs, callStartedAt, receivedAt, sealed)
    }

    /** A's earlier call in chat s1, as kept on the phone. */
    private fun MemoryDao.withAsEarlierCall() = apply {
        aSaid.forEachIndexed { i, text ->
            rows += LiveTranscriptPiece(accountA, gateway.value, "s1", "a-call", i, "phone", if (i == 0) "user" else "assistant", 0, 0, 1_000, 1_000, text.encodeToByteArray())
        }
    }

    private class Socket : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        override val incoming: Flow<String> = inbound.receiveAsFlow()
        override suspend fun send(text: String) {
            val message = Json.parseToJsonElement(text).jsonObject
            val id = message["id"] ?: return
            val result = when (message["method"]?.jsonPrimitive?.contentOrNull) {
                "session.resume" -> """{"session_id":"runtime","running":false}"""
                else -> "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) = Unit
    }

    /**
     * The gateway: who `/api/auth/me` says the session cookie is, a password sign-in that gives account B's cookie,
     * and every `voice-live/session` request with the session cookie it actually carried and its history's texts.
     */
    private class Gateway(cookies: PersistentCookiesStorage) {
        val sessions = MutableStateFlow<List<Pair<String?, List<String>>>>(emptyList())
        val client = createHttpClient(
            MockEngine { request ->
                val session = request.headers[HttpHeaders.Cookie]?.split(";")?.map { it.trim() }
                    ?.firstOrNull { it.startsWith("hermes_session=") }?.removePrefix("hermes_session=")
                when (request.url.encodedPath) {
                    "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                    "/api/auth/me" -> when (session) {
                        "A" -> respond("""{"user_id":"u-a","provider":"password"}""", HttpStatusCode.OK, json)
                        "B" -> respond("""{"user_id":"u-b","provider":"password"}""", HttpStatusCode.OK, json)
                        else -> respond("""{"detail":"no session"}""", HttpStatusCode.Unauthorized, json)
                    }
                    "/auth/password-login" -> respond(
                        """{"ok":true}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.SetCookie to listOf("hermes_session=B; Path=/")),
                    )
                    "/api/audio/voice-live/status" -> respond("""{"ok":true,"mode":"gpt-live","available":true}""", HttpStatusCode.OK, json)
                    "/api/audio/voice-live/session" -> {
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val texts = body["history"]?.jsonArray.orEmpty().map { m ->
                            m.jsonObject["content"]!!.jsonArray.joinToString("") { it.jsonObject["text"]!!.jsonPrimitive.content }
                        }
                        sessions.update { it + (session to texts) }
                        respond("""{"ok":true,"session":{"id":"live"},"transport":{"type":"webrtc","sdp":"v=0 answer\r\n"}}""", HttpStatusCode.OK, json)
                    }
                    else -> if (request.url.encodedPath.endsWith("/messages")) respond("""{"session_id":"x","messages":[]}""", HttpStatusCode.OK, json)
                    else respond("""{"ok":true}""", HttpStatusCode.OK, json)
                }
            },
            cookies,
        )

        companion object {
            private val json = headersOf(HttpHeaders.ContentType, "application/json")
        }
    }

    private class Call : LiveCall {
        private val incoming = Channel<String>(Channel.UNLIMITED)
        override val events: ReceiveChannel<String> = incoming
        override suspend fun connect(answer: suspend (offerSdp: String) -> String) {
            answer("v=0 offer\r\n")
        }

        override fun send(event: String) = true
        override fun speaking() = false
        override fun micLevel() = 0f
        override fun setMuted(muted: Boolean) = Unit
        override fun close() {
            incoming.close()
        }
    }

    private class SilentRecorder : VoiceRecorder {
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit) =
            Recording(byteArrayOf(), "audio/wav", false)

        override fun finish() = Unit
    }

    private class SilentPlayer : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    /** The phone signed in as A (its session cookie), connected, with its accounts read from the gateway. */
    private class Phone(val keys: InMemoryKeyValueStore, val cookies: PersistentCookiesStorage, val g: Gateway, val auth: AuthApi, val connection: GatewayConnection, val accounts: VerifiedAccounts)

    private suspend fun TestScope.signedInAsA(): Phone {
        val keys = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(keys)
        cookies.addCookie(Url(gateway.value), Cookie("hermes_session", "A", path = "/"))
        val g = Gateway(cookies)
        val auth = AuthApi(g.client, cookies)
        val connection = GatewayConnection(auth, { _, _ -> Socket() }, backgroundScope)
        connection.start(gateway)
        connection.state.first { it is ConnectionState.Connected }
        return Phone(keys, cookies, g, auth, connection, VerifiedAccounts(connection) { auth.me(it) })
    }

    /**
     * The store, reading the account from the gateway; right after its [signInAfter]-th account lookup (0: never)
     * the person signs in as B, for real, before the call goes on.
     */
    private fun Phone.store(dao: LiveTranscriptDao, signInAfter: Int): LiveTranscripts {
        var lookups = 0
        return LiveTranscripts(dao, PlainSealer, { url ->
            val account = accountOf(accounts, url)
            if (++lookups == signInAfter) assertTrue(auth.signIn(url, "password", "b", "synthetic") is ApiResult.Success)
            account
        }, { 2_000L })
    }

    /** A phone live call in chat s1, until it opens or ends. */
    private suspend fun TestScope.phoneCall(phone: Phone, store: LiveTranscripts): VoiceController {
        val session = ChatSession(gateway, "s1", null, phone.connection, SessionsApi(phone.g.client), backgroundScope).also { it.start() }
        val voice = VoiceController(AudioApi(phone.g.client), SilentRecorder(), SilentPlayer(), backgroundScope, backgroundScope, liveCalls = LiveCalls { Call() }, liveTranscripts = store)
        voice.startChat(session, gateway, null)
        voice.chat.first { (it.live && it.phase == VoicePhase.Listening) || it.phase == VoicePhase.Off }
        return voice
    }

    private fun Phone.assertNothingOfAWentWithB() {
        val leaked = g.sessions.value.filter { (cookie, texts) -> cookie != "A" && texts.any { it in aSaid } }
        assertEquals(emptyList(), leaked, "A's earlier call went out on another sign-in")
    }

    @Test
    fun signingInAsBBetweenTheCallsAccountLookupAndItsRequestSendsNoneOfAsCall() = runTest {
        val phone = signedInAsA()
        val dao = MemoryDao().withAsEarlierCall()
        // The 2nd lookup is the call's own recording, the last before its request.
        val voice = phoneCall(phone, phone.store(dao, signInAfter = 2))
        phone.assertNothingOfAWentWithB()
        assertTrue(dao.rows.all { it.callId == "a-call" }, "nothing of a call on B's sign-in is kept under A")
        voice.stopChat()
    }

    @Test
    fun signingInAsBBetweenReadingTheEarlierCallsAndKeepingTheNewOneSendsNoneOfAsCall() = runTest {
        val phone = signedInAsA()
        val dao = MemoryDao().withAsEarlierCall()
        val voice = phoneCall(phone, phone.store(dao, signInAfter = 1))
        phone.assertNothingOfAWentWithB()
        voice.stopChat()
    }

    @Test
    fun withTheSameSignInTheCallOpensWithAsEarlierCall() = runTest {
        val phone = signedInAsA()
        val dao = MemoryDao().withAsEarlierCall()
        val voice = phoneCall(phone, phone.store(dao, signInAfter = 0))
        assertEquals(listOf("A" to aSaid), phone.g.sessions.value)
        voice.stopChat()
    }

    /** The same on a watch's call, which the phone opens for it. JVM only: the watch's call runs on its own threads. */
    @Test
    @JvmOnly
    fun aWatchCallWithASignInAsBBeforeItsRequestSendsNoneOfAsCall() = runTest {
        val phone = signedInAsA()
        val dao = MemoryDao().withAsEarlierCall()
        val updates = MutableStateFlow<List<CallUpdate>>(emptyList())
        val outbox = object : WatchOutbox {
            override suspend fun send(node: String, path: String, data: ByteArray): Boolean {
                if (path == WearPaths.CALL_UPDATE) WearJson.decode<CallUpdate>(data)?.let { u -> updates.update { it + u } }
                return true
            }

            override suspend fun stream(node: String, path: String, data: ByteArray) = true
        }
        val gateways = GatewayRepository(phone.keys).apply { save(SavedGateway(gateway.value)) }
        val sessions = SessionsApi(phone.g.client)
        val bots = BotsApi(phone.connection)
        val settings = SettingsStore(phone.keys, backgroundScope)
        settings.settings.filterNotNull().first()
        val relay = WatchRelay(
            gateways, phone.auth, ProfileStore(phone.keys), phone.connection, sessions, AudioApi(phone.g.client),
            ChatHost(phone.connection, sessions, backgroundScope), backgroundScope, outbox, bots, BotChats(bots), settings,
            ProfilesApi(phone.g.client),
        )
        val calls = WatchCalls(relay, AudioApi(phone.g.client), outbox, backgroundScope, transcripts = phone.store(dao, signInAfter = 2))

        calls.start("watch", CallStart("w1", "s1", "v=0 offer\r\n"))
        withContext(Dispatchers.Default) {
            withTimeout(10_000) {
                while (phone.g.sessions.value.isEmpty() && updates.value.none { it.phase == CallPhase.Ended || it.answerSdp != null }) delay(10)
            }
        }
        phone.assertNothingOfAWentWithB()
    }
}

/** The account the store keeps a call under, as the gateway says it now. */
private suspend fun accountOf(accounts: VerifiedAccounts, url: GatewayUrl) = accounts.verified(url)
