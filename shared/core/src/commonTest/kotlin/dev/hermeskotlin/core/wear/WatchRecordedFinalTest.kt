package dev.hermeskotlin.core.wear

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.rpc.param
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A recorded watch ask (a recording the gateway transcribes) is told and voiced with its own final only, through the
 * real [WatchRelay] and [dev.hermeskotlin.core.chat.ChatSession] over a fake gateway: never another request's reply
 * that made the chat idle first, never twice when the terminal is told again, nothing after the watch's Stop
 * (including a Stop that lands before its recording does), and nothing told on a link other than the one it was sent on.
 */
class WatchRecordedFinalTest {
    private class Outbox : WatchOutbox {
        val messages = mutableListOf<Pair<String, JsonObject>>()
        val clips = mutableListOf<String>()
        override suspend fun send(node: String, path: String, data: ByteArray): Boolean {
            messages += path to WearJson.decode<JsonObject>(data)!!
            return true
        }

        override suspend fun stream(node: String, path: String, data: ByteArray): Boolean {
            clips += path
            return true
        }
    }

    private class Setup(val relay: WatchRelay, val gateway: FakeGateway, val outbox: Outbox) {
        val transcribed = mutableListOf<Int>()
        val spoken = mutableListOf<String>()
        lateinit var socket: FakeTransport
    }

    /** [canonical]: a session-authority gateway that answers each prompt with an admission; else the legacy one. */
    private suspend fun TestScope.setup(canonical: Boolean, legacyReply: Boolean = true, reconnects: Boolean = false): Setup {
        val store = InMemoryKeyValueStore()
        val gateway = FakeGateway(backgroundScope, reconnects = reconnects)
        lateinit var s: Setup
        var submits = 0
        gateway.apply {
            ready = {
                if (canonical) """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
                else FakeGateway.QUIET_READY
            }
            http = { request ->
                when (request.url.encodedPath) {
                    "/api/audio/transcribe" -> {
                        s.transcribed += 1
                        json("""{"transcript":"recorded question"}""")
                    }
                    "/api/audio/speak" -> {
                        s.spoken += request.url.encodedPath
                        json("""{"data_url":"data:audio/mpeg;base64,AAAA","mime_type":"audio/mpeg"}""")
                    }
                    else -> json("""{"session_id":"watch-chat","messages":[]}""")
                }
            }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"runtime","running":false,"execution_generation":1}"""
                    "prompt.submit" -> when {
                        // Each request its own admission: the first "own", then "own-2", and so on.
                        canonical -> (if (++submits == 1) "own" else "own-$submits").let { admission ->
                            """{"admission_id":"$admission","status":"queued","authority_epoch":1,"execution_generation":2}"""
                        }
                        legacyReply -> {
                            call.socket.push(event("message.start", "runtime"))
                            call.socket.push(event("message.complete", "runtime", """{"text":"Answered.","status":"complete"}"""))
                            """{"status":"streaming"}"""
                        }
                        else -> """{"status":"streaming"}"""
                    }
                    else -> "{}"
                }
            }
        }
        gateway.start()
        val tokens = NativeTokens(store).apply { set(FakeGateway.URL, NativeSession("test-access", "test-refresh")) }
        val auth = AuthApi(gateway.client, PersistentCookiesStorage(store), tokens)
        val gateways = GatewayRepository(store).apply { save(SavedGateway(FakeGateway.URL.value)) }
        val sessions = SessionsApi(gateway.client)
        val outbox = Outbox()
        val bots = BotsApi(gateway.connection)
        val relay = WatchRelay(
            gateways, auth, ProfileStore(store), gateway.connection, sessions,
            AudioApi(gateway.client), ChatHost(gateway.connection, sessions, backgroundScope), backgroundScope, outbox, bots, BotChats(bots),
            SettingsStore(store, backgroundScope), ProfilesApi(gateway.client),
        )
        s = Setup(relay, gateway, outbox)
        return s
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(10) }

    private fun recordedAsk(id: String) =
        WatchAsk(id, "", "watch-chat", speak = true, audioType = "audio/wav", scope = WatchScope(FakeGateway.URL.value))

    private fun Setup.updates(askId: String) =
        outbox.messages.filter { it.first == WearPaths.REPLY && it.second["askId"]?.jsonPrimitive?.content == askId }.map { it.second }

    private fun Setup.done(askId: String) = updates(askId).filter { it["phase"]?.jsonPrimitive?.content == "Done" }

    private fun Setup.clipsFor(askId: String) = outbox.clips.filter { WearPaths.parseSpeech(it)?.askId == askId }

    /** A canonical turn event: the claim's stamp beside the payload, as the session authority sends it. */
    private fun stamped(type: String, admission: String, generation: Long, payload: String = "{}") =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"runtime","admission_id":"$admission",""" +
            """"authority_epoch":1,"execution_generation":$generation,"payload":$payload}}"""

    private fun terminal(admission: String, generation: Long, text: String) =
        stamped("message.complete", admission, generation, """{"admission_id":"$admission","text":"$text","status":"complete"}""")

    @Test
    fun aStopThatArrivesBeforeItsRecordingSendsNothingAndVoicesNothing() = runTest {
        val s = setup(canonical = false)
        s.relay.expect()
        s.relay.stop("stopped-early")
        runCurrent()
        s.relay.ask("watch", recordedAsk("stopped-early"), byteArrayOf(5, 6, 7))
        delay(2_000)
        assertTrue(s.transcribed.isEmpty(), "a stopped recording is never transcribed")
        assertTrue(s.gateway.sent("prompt.submit").isEmpty(), "a stopped ask is never sent")
        assertTrue(s.updates("stopped-early").isEmpty())
        assertTrue(s.outbox.clips.isEmpty())
        assertFalse(s.relay.busy.value)

        // The next ask is sent once and answered on its own.
        s.relay.expect()
        s.relay.ask("watch", recordedAsk("next"), byteArrayOf(8, 9))
        until { s.done("next").isNotEmpty() }
        assertEquals(listOf("recorded question"), s.gateway.sent("prompt.submit").map { it.param("text") })
        assertEquals("Answered.", s.done("next").single()["text"]?.jsonPrimitive?.content)
        until { s.clipsFor("next").isNotEmpty() }
        assertEquals(1, s.clipsFor("next").size)
    }

    @Test
    fun aStoppedRecordingThatArrivesDuringAnotherAskLeavesThatAskToFinishAndVoiceItsOwnFinal() = runTest {
        val s = setup(canonical = false, legacyReply = false)
        s.relay.expect()
        s.relay.stop("stopped-early")
        runCurrent()
        // Another ask is sent and running when the stopped one's recording finally arrives.
        s.relay.ask("watch", recordedAsk("current"), byteArrayOf(1))
        until { s.gateway.sent("prompt.submit").isNotEmpty() }
        val socket = s.gateway.socket
        socket.push(event("message.start", "runtime"))
        delay(1_000)
        s.relay.ask("watch", recordedAsk("stopped-early"), byteArrayOf(5, 6, 7))
        delay(1_000)
        assertTrue(s.relay.busy.value, "the running ask still holds the connection")
        assertEquals(1, s.transcribed.size, "the stopped recording is never transcribed")
        assertEquals(1, s.gateway.sent("prompt.submit").size, "the stopped ask is never sent")
        assertTrue(s.updates("stopped-early").isEmpty())

        // The running ask ends once, told and voiced with its own final only.
        socket.push(event("message.complete", "runtime", """{"text":"Current final.","status":"complete"}"""))
        until { s.done("current").isNotEmpty() }
        until { s.clipsFor("current").isNotEmpty() }
        until { !s.relay.busy.value }
        assertEquals(listOf("Current final."), s.done("current").map { it["text"]?.jsonPrimitive?.content })
        assertEquals(1, s.clipsFor("current").size)
        assertEquals(1, s.spoken.size)
        assertTrue(s.updates("stopped-early").isEmpty())
        assertTrue(s.clipsFor("stopped-early").isEmpty())
    }

    @Test
    fun aStoppedRecordingThatArrivesDuringAnotherAskLeavesItsStopToThatAsk() = runTest {
        val s = setup(canonical = true)
        s.relay.expect()
        s.relay.stop("stopped-early")
        runCurrent()
        s.relay.ask("watch", recordedAsk("current"), byteArrayOf(1))
        until { s.gateway.sent("prompt.submit").isNotEmpty() }
        until { s.updates("current").any { it["phase"]?.jsonPrimitive?.content != "Transcribing" } }
        delay(200)
        s.relay.ask("watch", recordedAsk("stopped-early"), byteArrayOf(5, 6, 7))
        delay(1_000)

        // The running ask is still the one a Stop reaches: only its own admission is cancelled.
        s.relay.stop("current")
        delay(1_000)
        assertEquals(listOf("own"), s.gateway.sent("prompt.cancel").map { it.param("admission_id") })
        assertTrue(s.gateway.sent("session.interrupt").isEmpty(), "no broader stop")
        s.gateway.socket.push(stamped("message.start", "own", 2))
        s.gateway.socket.push(terminal("own", 2, "Late final."))
        delay(2_000)
        assertTrue(s.done("current").isEmpty())
        assertTrue(s.outbox.clips.isEmpty())
        assertTrue(s.spoken.isEmpty())
        assertEquals(1, s.transcribed.size)
        assertFalse(s.relay.busy.value)
    }

    @Test
    fun aCanonicalQueuedAskWaitsPastAnotherRequestsIdleAndTellsOnlyItsOwnFinalOnce() = runTest {
        val s = setup(canonical = true)
        s.relay.ask("watch", recordedAsk("queued"), byteArrayOf(1))
        until { s.gateway.sent("prompt.submit").isNotEmpty() }
        val socket = s.gateway.socket
        // Another client's turn runs and ends first, leaving the shared chat idle.
        socket.push(stamped("message.start", "other", 2))
        socket.push(stamped("message.delta", "other", 2, """{"text":"Someone else's answer."}"""))
        socket.push(terminal("other", 2, "Someone else's answer."))
        delay(1_000)
        assertTrue(s.done("queued").isEmpty(), "another request's end isn't this ask's")
        assertTrue(s.clipsFor("queued").isEmpty())

        // This ask's own turn, told twice (a replay): its final is told and voiced once.
        socket.push(stamped("message.start", "own", 3))
        socket.push(terminal("own", 3, "Owned final."))
        socket.push(terminal("own", 3, "Owned final."))
        until { s.done("queued").isNotEmpty() }
        until { s.clipsFor("queued").isNotEmpty() }
        delay(1_000)
        assertEquals(listOf("Owned final."), s.done("queued").map { it["text"]?.jsonPrimitive?.content })
        assertEquals(1, s.clipsFor("queued").size, "voiced once")
        assertEquals(1, s.spoken.size)
    }

    @Test
    fun aStopWhileQueuedCancelsOnlyItsOwnAdmissionAndALateFinalIsNeverVoiced() = runTest {
        val s = setup(canonical = true)
        s.relay.ask("watch", recordedAsk("stop-me"), byteArrayOf(1))
        until { s.gateway.sent("prompt.submit").isNotEmpty() }
        until { s.updates("stop-me").any { it["phase"]?.jsonPrimitive?.content != "Transcribing" } }
        delay(200)
        s.relay.stop("stop-me")
        until { s.gateway.sent("prompt.cancel").isNotEmpty() }
        val cancel = s.gateway.sent("prompt.cancel").single()
        assertEquals("own", cancel.param("admission_id"))
        assertEquals("runtime", cancel.param("session_id"))
        assertTrue(s.gateway.sent("session.interrupt").isEmpty(), "no broader stop")

        // The gateway had already run it: its late final is not told or voiced.
        s.gateway.socket.push(stamped("message.start", "own", 2))
        s.gateway.socket.push(terminal("own", 2, "Late final."))
        delay(2_000)
        assertTrue(s.done("stop-me").isEmpty())
        assertTrue(s.clipsFor("stop-me").isEmpty())
        assertTrue(s.spoken.isEmpty())
        assertFalse(s.relay.busy.value)
    }

    @Test
    fun aLegacyAskVoicesItsOwnTerminalNotAnEarlierRowsText() = runTest {
        val s = setup(canonical = false, legacyReply = false)
        s.relay.ask("watch", recordedAsk("legacy"), byteArrayOf(1))
        until { s.gateway.sent("prompt.submit").isNotEmpty() }
        val socket = s.gateway.socket
        socket.push(event("message.start", "runtime"))
        socket.push(event("message.delta", "runtime", """{"text":"Draft shown while working."}"""))
        socket.push(event("message.complete", "runtime", """{"text":"The final answer.","status":"complete"}"""))
        until { s.done("legacy").isNotEmpty() }
        until { s.clipsFor("legacy").isNotEmpty() }
        assertEquals("The final answer.", s.done("legacy").single()["text"]?.jsonPrimitive?.content)
        assertEquals(1, s.clipsFor("legacy").size)
    }

    @Test
    fun aLegacyStopAfterItsTurnStartedInterruptsOnlyThatTurnAndTheNextAskIsAnsweredOnItsOwn() = runTest {
        val s = setup(canonical = false, legacyReply = false)
        s.relay.ask("watch", recordedAsk("legacy-stop"), byteArrayOf(1))
        until { s.gateway.sent("prompt.submit").isNotEmpty() }
        val socket = s.gateway.socket
        socket.push(event("message.start", "runtime"))
        socket.push(event("message.delta", "runtime", """{"text":"Half an answer"}"""))
        delay(1_000)
        s.relay.stop("legacy-stop")
        until { s.gateway.sent("session.interrupt").isNotEmpty() }
        assertEquals("runtime", s.gateway.sent("session.interrupt").single().param("session_id"))
        assertTrue(s.gateway.sent("prompt.cancel").isEmpty())

        // Its final, told after the Stop, is neither told nor voiced.
        socket.push(event("message.complete", "runtime", """{"text":"Late final.","status":"complete"}"""))
        delay(2_000)
        assertTrue(s.done("legacy-stop").isEmpty())
        assertTrue(s.clipsFor("legacy-stop").isEmpty())
        assertTrue(s.spoken.isEmpty())
        assertFalse(s.relay.busy.value)

        // The next ask is sent once more and answered with its own final, voiced once.
        s.relay.ask("watch", recordedAsk("after-stop"), byteArrayOf(2))
        until { s.gateway.sent("prompt.submit").size == 2 }
        socket.push(event("message.start", "runtime"))
        delay(1_000)
        socket.push(event("message.complete", "runtime", """{"text":"Next answer.","status":"complete"}"""))
        until { s.done("after-stop").isNotEmpty() }
        until { s.clipsFor("after-stop").isNotEmpty() }
        delay(1_000)
        assertEquals(listOf("Next answer."), s.done("after-stop").map { it["text"]?.jsonPrimitive?.content })
        assertEquals(1, s.clipsFor("after-stop").size)
        assertEquals(1, s.spoken.size)
    }

    @Test
    fun aCanonicalAskWhoseLinkDropsVoicesNothingToldOnTheNewLinkAndTheNextAskIsAnsweredOnItsOwn() = runTest {
        val s = setup(canonical = true, reconnects = true)
        s.relay.ask("watch", recordedAsk("dropped"), byteArrayOf(1))
        until { s.gateway.sent("prompt.submit").isNotEmpty() }
        delay(200)
        s.gateway.socket.serverClose(1006)
        until { s.gateway.sockets.size == 2 }
        delay(1_000)

        // Its admission's final, told only on the new link: no longer this ask's receipt to hand over.
        val next = s.gateway.socket
        next.push(stamped("message.start", "own", 3))
        next.push(terminal("own", 3, "Told on another link."))
        delay(2_000)
        assertTrue(s.done("dropped").none { it["text"]?.jsonPrimitive?.content == "Told on another link." })
        assertTrue(s.clipsFor("dropped").isEmpty())
        assertTrue(s.spoken.isEmpty())
        assertFalse(s.relay.busy.value)

        // A new ask on the new link is answered with its own final, voiced once.
        s.relay.ask("watch", recordedAsk("after-drop"), byteArrayOf(2))
        until { s.gateway.sent("prompt.submit").size == 2 }
        delay(200)
        next.push(stamped("message.start", "own-2", 4))
        delay(1_000)
        next.push(terminal("own-2", 4, "Next answer."))
        until { s.done("after-drop").isNotEmpty() }
        until { s.clipsFor("after-drop").isNotEmpty() }
        delay(1_000)
        assertEquals(listOf("Next answer."), s.done("after-drop").map { it["text"]?.jsonPrimitive?.content })
        assertEquals(1, s.clipsFor("after-drop").size)
        assertEquals(1, s.spoken.size)
    }
}
