package dev.hermeskotlin.ui.voice

import android.app.Application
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
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.wear.WatchCallLine
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.wearlink.CallEnd
import dev.hermeskotlin.wearlink.CallEvents
import dev.hermeskotlin.wearlink.CallPhase
import dev.hermeskotlin.wearlink.CallPicture
import dev.hermeskotlin.wearlink.CallStart
import dev.hermeskotlin.wearlink.CallUpdate
import dev.hermeskotlin.wearlink.WakeClaim
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalAtomicApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WatchCallsTest {

    private val gatewayUrl = GatewayUrl.parse("https://hermes.example.ts.net")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val rosterJson =
        """{"profiles":[{"name":"assistant","display_name":"Assistant","has_avatar":true,"canonical_session":{"id":"root","resolved_id":"tip"}}]}"""

    private class RecordingOutbox(
        private val onSend: suspend (String, ByteArray) -> Unit = { _, _ -> },
    ) : WatchOutbox {
        private val sent = AtomicReference(emptyList<Pair<String, ByteArray>>())

        val messages: List<Pair<String, ByteArray>> get() = sent.load()

        override suspend fun send(node: String, path: String, data: ByteArray): Boolean {
            onSend(path, data)
            while (true) {
                val now = sent.load()
                if (sent.compareAndSet(now, now + (path to data))) return true
            }
        }

        override suspend fun stream(node: String, path: String, data: ByteArray): Boolean = true

        fun callUpdates(): List<CallUpdate> = messages
            .filter { it.first == WearPaths.CALL_UPDATE }
            .mapNotNull { WearJson.decode<CallUpdate>(it.second) }

        fun callPictures(): List<CallPicture> = messages
            .filter { it.first == WearPaths.CALL_PICTURE }
            .mapNotNull { WearJson.decode<CallPicture>(it.second) }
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

    private data class Harness(
        val calls: WatchCalls,
        val outbox: RecordingOutbox,
        val relay: WatchRelay,
        val liveRequested: CompletableDeferred<Unit>,
        val connection: GatewayConnection,
        val bg: CoroutineScope,
    ) {
        fun close() {
            connection.stop()
            bg.cancel()
        }
    }

    private suspend fun harness(
        outbox: RecordingOutbox = RecordingOutbox(),
        thumbnail: (ByteArray) -> ByteArray? = { byteArrayOf(7, 8, 9) },
        onAvatar: suspend () -> String = { """{"found":true,"data":"AQID"}""" },
        chatExists: () -> Boolean = { true },
        onLiveStatus: () -> Unit = {},
        liveSdp: String = "v=0",
        onLiveRequest: suspend () -> Unit = {},
    ): Harness {
        val bg = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val liveRequested = CompletableDeferred<Unit>()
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
                    "/api/audio/voice-live/status" -> {
                        onLiveStatus()
                        respond("""{"mode":"gpt-live","available":true}""", HttpStatusCode.OK, jsonHeaders)
                    }
                    "/api/audio/voice-live/session" -> {
                        liveRequested.complete(Unit)
                        onLiveRequest()
                        respond("""{"transport":{"sdp":"$liveSdp"}}""", HttpStatusCode.OK, jsonHeaders)
                    }
                    "/api/sessions/tip" -> respond("""{"session_id":"tip","messages":[]}""", HttpStatusCode.OK, jsonHeaders)
                    "/api/sessions/tip/messages" -> if (chatExists()) {
                        respond("""{"session_id":"tip","messages":[]}""", HttpStatusCode.OK, jsonHeaders)
                    } else {
                        respond("""{"detail":"Session not found"}""", HttpStatusCode.NotFound, jsonHeaders)
                    }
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
        val relay = WatchRelay(
            gateways,
            auth,
            ProfileStore(store),
            connection,
            sessions,
            audio,
            ChatHost(connection, sessions, bg),
            bg,
            outbox,
            bots,
            BotChats(bots),
            SettingsStore(store, bg),
            ProfilesApi(client),
        )
        val calls = WatchCalls(relay, audio, outbox, bg, thumbnail = thumbnail)
        return Harness(calls, outbox, relay, liveRequested, connection, bg)
    }

    private suspend fun waitUntil(condition: () -> Boolean) {
        withTimeout(5_000) {
            while (!condition()) delay(10)
        }
    }

    private suspend fun Harness.grantedWakeCall(): CallStart {
        val scope = WatchScope(gatewayUrl.value)
        val claim = WakeClaim("watch-1", chatId = "tip", scope = scope)
        relay.wakeClaim("watch", claim)
        waitUntil { outbox.messages.any { it.first == WearPaths.WAKE_CLAIM } }
        val answer = outbox.messages.single { it.first == WearPaths.WAKE_CLAIM }.second
        assertEquals(true, WearJson.decode<WakeClaim>(answer)?.granted)
        return CallStart("wake-call", "tip", "offer", scope = scope, wakeClaim = claim.id)
    }

    @Test
    fun wakeCallForAChatDeletedAfterTheGrantDoesNotStartLive() = runBlocking {
        val deleted = CompletableDeferred<Unit>()
        val h = harness(chatExists = { !deleted.isCompleted })
        try {
            val start = h.grantedWakeCall()
            deleted.complete(Unit)

            h.calls.start("watch", start)
            waitUntil { h.outbox.callUpdates().any { it.phase == CallPhase.Ended } }

            assertNull(h.relay.session.value)
            assertFalse(h.liveRequested.isCompleted)
            assertFalse(h.outbox.callUpdates().any { it.phase == CallPhase.Live })
        } finally {
            h.close()
        }
    }

    @Test
    fun aFailedWakeCallReleasesItsGrantAfterTheDedupTime() = runBlocking {
        val h = harness(liveSdp = "")
        try {
            h.calls.start("watch", h.grantedWakeCall())
            waitUntil { !h.relay.onCall && h.outbox.callUpdates().any { it.phase == CallPhase.Ended } }

            assertTrue(h.liveRequested.isCompleted)
            assertFalse(h.relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1", at = 0L))
            assertTrue(h.relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2", at = Long.MAX_VALUE))
        } finally {
            h.close()
        }
    }

    @Test
    fun aDuplicateWakeCallWhileTheFirstIsStartingSendsNoUpdate() = runBlocking {
        val connecting = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val outbox = RecordingOutbox { path, data ->
            if (path == WearPaths.CALL_UPDATE) {
                val update = WearJson.decode<CallUpdate>(data)
                if (update?.phase == CallPhase.Connecting && update.scope == null) {
                    connecting.complete(Unit)
                    proceed.await()
                }
            }
        }
        val h = harness(outbox = outbox)
        try {
            val start = h.grantedWakeCall()
            h.calls.start("watch", start)
            withTimeout(5_000) { connecting.await() }
            h.calls.start("watch", start)
            h.calls.start("watch", start.copy(backgroundWake = true, wakeClaim = null))
            // An unrelated event gets a reply after the duplicates have reached the call dispatcher.
            h.calls.events("watch", CallEvents("after-duplicates", 1, emptyList()))
            waitUntil { outbox.callUpdates().any { it.callId == "after-duplicates" } }
            assertTrue(outbox.callUpdates().none { it.callId == start.id })

            proceed.complete(Unit)
            waitUntil { outbox.callUpdates().any { it.phase == CallPhase.Live } }
            assertTrue(outbox.callUpdates().none { it.callId == start.id && it.phase == CallPhase.Ended })
        } finally {
            h.close()
        }
    }

    @Test
    fun aSecondCallIdCannotConsumeTheFirstCallsWakeClaim() = runBlocking {
        assertAnotherStartWithTheClaimIsRefused("watch")
    }

    @Test
    fun anotherNodeCannotConsumeTheFirstCallsWakeClaim() = runBlocking {
        assertAnotherStartWithTheClaimIsRefused("other-watch")
    }

    private suspend fun assertAnotherStartWithTheClaimIsRefused(node: String) {
        val connecting = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val outbox = RecordingOutbox { path, data ->
            if (path == WearPaths.CALL_UPDATE) {
                val update = WearJson.decode<CallUpdate>(data)
                if (update?.phase == CallPhase.Connecting && update.scope == null) {
                    connecting.complete(Unit)
                    proceed.await()
                }
            }
        }
        val h = harness(outbox = outbox)
        try {
            val start = h.grantedWakeCall()
            val other = start.copy(id = "other-call")
            h.calls.start("watch", start)
            withTimeout(5_000) { connecting.await() }

            h.calls.start(node, other)
            waitUntil { outbox.callUpdates().any { it.callId == other.id } }
            // The reply to this event arrives after the refusal's cleanup on the call dispatcher.
            h.calls.events("watch", CallEvents("after-refusal", 1, emptyList()))
            waitUntil { outbox.callUpdates().any { it.callId == "after-refusal" } }
            assertEquals(CallPhase.Ended, outbox.callUpdates().single { it.callId == other.id }.phase)

            proceed.complete(Unit)
            waitUntil { outbox.callUpdates().any { it.callId == start.id && it.phase != CallPhase.Connecting } }
            assertEquals(CallPhase.Live, outbox.callUpdates().first { it.callId == start.id && it.phase != CallPhase.Connecting }.phase)
            assertEquals(start.chatId, h.relay.session.value?.state?.value?.storedSessionId)
        } finally {
            h.close()
        }
    }

    @Test
    fun hangingUpBeforeSetupClosesTheUnusedWakeGrant() = runBlocking {
        val startAndHangUp = CompletableDeferred<() -> Unit>()
        val outbox = RecordingOutbox { path, data ->
            if (path == WearPaths.CALL_UPDATE && WearJson.decode<CallUpdate>(data)?.callId == "before-start") {
                // Queue both messages on the call dispatcher before it can launch the setup job.
                startAndHangUp.await().invoke()
            }
        }
        val h = harness(outbox = outbox)
        try {
            val start = h.grantedWakeCall()
            startAndHangUp.complete {
                h.calls.start("watch", start)
                h.calls.end(CallEnd(start.id))
            }
            h.calls.events("watch", CallEvents("before-start", 1, emptyList()))
            waitUntil { outbox.callUpdates().any { it.callId == "before-start" } && !h.relay.onCall }

            assertTrue(outbox.callUpdates().none { it.callId == start.id })
            assertNull(h.relay.session.value)
            assertFalse(h.relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "1", at = 0L))
            assertTrue(h.relay.wakeClaims.claim(WatchRelay.PHONE_CLAIM_PREFIX + "2", at = Long.MAX_VALUE))
        } finally {
            h.close()
        }
    }

    @Test
    fun wakeCallForAChatDeletedDuringLiveStatusDoesNotStartLive() = runBlocking {
        val deleted = CompletableDeferred<Unit>()
        val h = harness(chatExists = { !deleted.isCompleted }, onLiveStatus = { deleted.complete(Unit) })
        try {
            h.calls.start("watch", h.grantedWakeCall())
            waitUntil { h.outbox.callUpdates().any { it.phase == CallPhase.Ended } }

            assertTrue(deleted.isCompleted)
            assertFalse(h.liveRequested.isCompleted)
            assertFalse(h.outbox.callUpdates().any { it.phase == CallPhase.Live })
        } finally {
            h.close()
        }
    }

    @Test
    fun wakeCallForAChatDeletedWhileTheLiveAnswerIsInFlightNeverGoesLive() = runBlocking {
        val deleted = CompletableDeferred<Unit>()
        val h = harness(chatExists = { !deleted.isCompleted }, onLiveRequest = { deleted.await() })
        try {
            h.calls.start("watch", h.grantedWakeCall())
            withTimeout(5_000) { h.liveRequested.await() }
            deleted.complete(Unit)
            waitUntil { h.outbox.callUpdates().any { it.phase == CallPhase.Ended } }

            val updates = h.outbox.callUpdates()
            assertFalse(updates.any { it.phase == CallPhase.Live })
            assertEquals(CatalogueWatchCallWords.say(WatchCallLine.ConversationChanged),
                updates.single { it.phase == CallPhase.Ended }.error)
        } finally {
            h.close()
        }
    }

    @Test
    fun wakeCallGoesLiveWhenTheWatchDropsOutWhileTheLiveAnswerIsInFlight() = runBlocking {
        val finishLive = CompletableDeferred<Unit>()
        val h = harness(onLiveRequest = { finishLive.await() })
        try {
            val start = h.grantedWakeCall()
            h.calls.start("watch", start)
            withTimeout(5_000) { h.liveRequested.await() }
            h.relay.watchGone("watch")
            finishLive.complete(Unit)

            waitUntil { h.outbox.callUpdates().any { it.callId == start.id && it.phase == CallPhase.Live } }
        } finally {
            h.close()
        }
    }

    @Test
    fun callPictureIsSentOnceWithEarlyScopeAndMatchingCallId() = runBlocking {
        val seenRaw = AtomicReference<ByteArray?>(null)
        val h = harness(thumbnail = { raw ->
            seenRaw.store(raw)
            byteArrayOf(7, 8, 9)
        })
        val expectedScope = WatchScope(gatewayUrl.value, "assistant")
        try {
            h.calls.start("watch", CallStart("call-1", null, "offer", botProfile = "assistant"))
            waitUntil {
                h.outbox.callUpdates().any { it.phase == CallPhase.Live } &&
                    h.outbox.callPictures().isNotEmpty()
            }

            val updates = h.outbox.callUpdates()
            assertTrue(updates.any { it.phase == CallPhase.Connecting && it.scope == expectedScope })
            val live = assertNotNull(updates.firstOrNull { it.phase == CallPhase.Live })
            assertEquals(expectedScope, live.scope)

            val pictures = h.outbox.callPictures()
            assertEquals(1, pictures.size)
            val picture = pictures.single()
            assertEquals("call-1", picture.callId)
            assertEquals(expectedScope, picture.scope)
            assertContentEquals(byteArrayOf(1, 2, 3), seenRaw.load())
            assertContentEquals(byteArrayOf(7, 8, 9), picture.bytesFor("call-1", expectedScope))
        } finally {
            h.calls.end(CallEnd("call-1"))
            h.close()
        }
    }

    @Test
    fun hangingUpBeforeArtworkFinishesSkipsCallPicture() = runBlocking {
        val avatarRequested = CompletableDeferred<Unit>()
        val releaseAvatar = CompletableDeferred<Unit>()
        val h = harness(onAvatar = {
            avatarRequested.complete(Unit)
            releaseAvatar.await()
            """{"found":true,"data":"AQID"}"""
        })
        try {
            h.calls.start("watch", CallStart("call-2", null, "offer", botProfile = "assistant"))
            waitUntil {
                h.outbox.callUpdates().any { it.phase == CallPhase.Live } && avatarRequested.isCompleted
            }

            h.calls.end(CallEnd("call-2"))
            delay(100)
            releaseAvatar.complete(Unit)
            delay(100)

            assertEquals(emptyList(), h.outbox.callPictures())
        } finally {
            h.close()
        }
    }

    @Test
    fun slowEarlyScopeUpdateDoesNotBlockLiveAndKeepsScope() = runBlocking {
        val expectedScope = WatchScope(gatewayUrl.value, "assistant")
        val outbox = RecordingOutbox { path, data ->
            if (path == WearPaths.CALL_UPDATE) {
                val update = WearJson.decode<CallUpdate>(data)
                if (update?.phase == CallPhase.Connecting && update.scope != null) {
                    awaitCancellation()
                }
            }
        }
        val h = harness(outbox = outbox)
        try {
            h.calls.start("watch", CallStart("call-3", null, "offer", botProfile = "assistant"))
            waitUntil { h.outbox.callUpdates().any { it.phase == CallPhase.Live } }

            val live = assertNotNull(h.outbox.callUpdates().firstOrNull { it.phase == CallPhase.Live })
            assertEquals(expectedScope, live.scope)
        } finally {
            h.calls.end(CallEnd("call-3"))
            h.close()
        }
    }
}
