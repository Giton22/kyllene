package dev.hermeskotlin.core.wear

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.custom.PhoneReplyOutput
import dev.hermeskotlin.core.custom.WatchDelivery
import dev.hermeskotlin.core.custom.WatchOutputState
import dev.hermeskotlin.wearlink.WatchOutput
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which device reads a watch ask's reply aloud, through the real [WatchRelay] over a fake gateway, with the phone's side
 * faked: once, on one device; earphones on one device only take it; a busy phone, lost earphones, the watch's Stop and a
 * new ask. Then a phone reply read on the watch: the relay's side, the watch's answers as messages.
 */
class WatchReplyOutputTest {
    private class Outbox : WatchOutbox {
        val messages = mutableListOf<Pair<String, JsonObject>>()
        val clips = mutableListOf<String>()
        /** Paths whose messages don't go (the watch not connected, say). */
        val failing = mutableSetOf<String>()
        var failStreams = false
        /** The watch's side of each message sent to it: it takes a phone reply, refuses it, or says nothing. */
        var watch: (path: String, message: JsonObject) -> Unit = { _, _ -> }
        override suspend fun send(node: String, path: String, data: ByteArray): Boolean {
            if (path in failing) return false
            val message = WearJson.decode<JsonObject>(data)!!
            messages += path to message
            watch(path, message)
            return true
        }

        override suspend fun stream(node: String, path: String, data: ByteArray): Boolean {
            clips += path
            return !failStreams
        }
    }

    /** The phone's side: what it would read aloud, clip by clip, with its earphones and media as set. */
    private class Phone : PhoneReplyOutput {
        var earphones = false
        var free = true
        /** Set: each clip "plays" until it's completed (or the reading is cancelled). */
        var holdPlay: CompletableDeferred<Unit>? = null
        /** The earphones go away after this many clips: what plays stops, and nothing more is made. */
        var loseAfter: Int? = null
        val played = mutableListOf<Int>()
        var readings = 0
        var cancelled = 0
        /** Readings holding the phone's media now: none once each ends, however. */
        var holding = 0
        val earphonesOnly = mutableListOf<Boolean>()
        override fun earphones() = earphones
        override fun free() = free && holding == 0
        override suspend fun play(earphonesOnly: Boolean, next: suspend (Int) -> SpokenAudio?): Boolean {
            readings++
            this.earphonesOnly += earphonesOnly
            holding++
            try {
                var index = 0
                while (true) {
                    if (loseAfter == index) return true
                    next(index) ?: break
                    played += index
                    holdPlay?.await()
                    index++
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled++
                throw e
            } finally {
                holding--
            }
            return true
        }
    }

    private class Setup(val relay: WatchRelay, val gateway: FakeGateway, val outbox: Outbox, val phone: Phone) {
        val speakRequests = mutableListOf<String>()
        /** Set: each clip waits for it, so the test can act while the reply is being voiced. */
        var holdClips: CompletableDeferred<Unit>? = null
        val clipAsked = CompletableDeferred<Unit>()
        /** Runs between the prompt going out and Hermes's reply. */
        var beforeReply: suspend () -> Unit = {}
        var replyText = "Done."
        val speakBodies = mutableListOf<String>()
        var refuseSynthesis = false
        var submit: ((FakeGateway.Call) -> String?)? = null
    }

    private suspend fun TestScope.setup(canonical: Boolean = false, initiallyRunning: Boolean = false): Setup {
        val store = InMemoryKeyValueStore()
        val gateway = FakeGateway(backgroundScope)
        lateinit var s: Setup
        gateway.apply {
            ready = { FakeGateway.QUIET_READY.replace("\"payload\":{}", "\"payload\":{\"session_authority\":$canonical}") }
            http = { request ->
                if (request.url.encodedPath == "/api/audio/speak") {
                    s.speakBodies += Json.parseToJsonElement((request.body as TextContent).text).jsonObject.getValue("text").jsonPrimitive.content
                    s.speakRequests += request.url.encodedPath
                    s.clipAsked.complete(Unit)
                    s.holdClips?.await()
                    if (s.refuseSynthesis) json("{}", HttpStatusCode.BadRequest) else json("""{"data_url":"data:audio/mpeg;base64,AAAA","mime_type":"audio/mpeg"}""")
                } else if (request.url.encodedPath == "/api/audio/transcribe") json("""{"transcript":"recorded question"}""")
                else json("""{"session_id":"tip","messages":[]}""")
            }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"runtime","running":$initiallyRunning,"execution_generation":1}"""
                    "prompt.submit" -> if (s.submit != null) s.submit!!.invoke(call) else {
                        backgroundScope.launch {
                            s.beforeReply()
                            call.socket.push(event("message.start", "runtime"))
                            call.socket.push(event("message.complete", "runtime", """{"text":"${s.replyText}","status":"complete"}"""))
                        }
                        """{"status":"streaming"}"""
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
        val phone = Phone()
        val bots = BotsApi(gateway.connection)
        val relay = WatchRelay(gateways, auth, ProfileStore(store), gateway.connection, sessions,
            AudioApi(gateway.client), ChatHost(gateway.connection, sessions, backgroundScope), backgroundScope, outbox, bots, BotChats(bots), SettingsStore(store, backgroundScope),
            ProfilesApi(gateway.client), phoneOutput = phone)
        s = Setup(relay, gateway, outbox, phone)
        return s
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(10) }

    private fun Setup.updates(askId: String) =
        outbox.messages.filter { it.first == WearPaths.REPLY && it.second["askId"]?.jsonPrimitive?.content == askId }.map { it.second }

    private fun JsonObject.speech() = this["speech"]?.jsonPrimitive?.content ?: "Off"
    private fun JsonObject.phase() = this["phase"]?.jsonPrimitive?.content
    private fun JsonObject.earphonesOnly() = this["earphonesOnly"]?.jsonPrimitive?.content == "true"

    private fun ask(id: String, earphones: Boolean? = false) =
        WatchAsk(id, "remind me", "ordinary", speak = true, scope = WatchScope(FakeGateway.URL.value), earphones = earphones)

    private suspend fun Setup.done(id: String) = until { updates(id).any { it.phase() == "Done" } }

    @Test
    fun earphonesOnThePhoneOnlyReadTheWatchsReplyThereOnceAndNotOnTheWatch() = runTest {
        val s = setup()
        s.phone.earphones = true
        s.relay.ask("watch", ask("p1"))
        s.done("p1")
        until { s.phone.played.isNotEmpty() }
        assertEquals("Off", s.updates("p1").last().speech(), "the watch doesn't voice it")
        assertTrue(s.outbox.clips.isEmpty(), "no clip went to the watch")
        assertEquals(1, s.phone.readings)
        assertEquals(listOf(0), s.phone.played)
        assertEquals(1, s.speakRequests.size)
    }

    @Test
    fun earphonesOnTheWatchKeepItThere() = runTest {
        val s = setup()
        s.relay.ask("watch", ask("w1", earphones = true))
        s.done("w1")
        until { s.outbox.clips.isNotEmpty() }
        assertEquals("Coming", s.updates("w1").last { it.phase() == "Done" }.speech())
        assertEquals(0, s.phone.readings)
    }

    @Test
    fun earphonesOnBothKeepItWhereItWasAskedAsBefore() = runTest {
        val s = setup()
        s.phone.earphones = true
        s.relay.ask("watch", ask("b1", earphones = true))
        s.done("b1")
        until { s.outbox.clips.isNotEmpty() }
        assertEquals(0, s.phone.readings)
    }

    @Test
    fun anOlderWatchThatDoesntSayKeepsItsVoice() = runTest {
        val s = setup()
        s.phone.earphones = true
        s.relay.ask("watch", ask("old", earphones = null))
        s.done("old")
        until { s.outbox.clips.isNotEmpty() }
        assertEquals(0, s.phone.readings)
    }

    @Test
    fun aPhoneWhoseVoiceIsTakenLeavesItOnTheWatch() = runTest {
        val s = setup()
        s.phone.earphones = true
        s.phone.free = false
        s.relay.ask("watch", ask("busy"))
        s.done("busy")
        until { s.outbox.clips.isNotEmpty() }
        assertEquals(0, s.phone.readings)
    }

    @Test
    fun earphonesGoneOnThePhoneStopItThereAndNothingGoesToTheWatch() = runTest {
        val s = setup()
        s.phone.earphones = true
        s.phone.loseAfter = 1
        s.replyText = (1..40).joinToString(" ") { "Sentence number $it is here." }
        s.relay.ask("watch", ask("lost"))
        s.done("lost")
        until { s.phone.readings == 1 && s.phone.played.size == 1 }
        delay(200)
        assertEquals(listOf(0), s.phone.played)
        assertTrue(s.outbox.clips.isEmpty(), "never moved on to the watch")
        assertTrue(s.updates("lost").none { it.speech() == "Unavailable" })
        assertEquals(1, s.speakRequests.size)
    }

    // The phone's reading is the turn's: a new ask and Stop end it.

    private val long = (1..40).joinToString(" ") { "Sentence number $it is here." }

    @Test
    fun aNewWatchAskMidReadingStopsTheOldOneAndOnlyTheNewIsRead() = runTest {
        val s = setup()
        s.phone.earphones = true
        s.replyText = long
        s.phone.holdPlay = CompletableDeferred()
        s.relay.ask("watch", ask("first"))
        until { s.phone.played.isNotEmpty() }
        // A new spoken ask while the first reply is read: the reading stops at once, mid-clip, and lets the media go.
        s.replyText = "New."
        s.relay.ask("watch", ask("second"))
        until { s.phone.cancelled == 1 }
        s.phone.holdPlay!!.complete(Unit)
        s.done("second")
        // Read on the phone again: the old reading let the media go (a reading still holding it would send this
        // reply to the watch instead).
        until { s.phone.readings == 2 && s.phone.holding == 0 }
        // The old reply's first clip only, then the new reply's own; nothing ever to the watch.
        assertEquals(listOf(0, 0), s.phone.played)
        assertTrue(s.outbox.clips.isEmpty())
        assertEquals(0, s.phone.holding)
    }

    @Test
    fun theWatchsStopMidReadingStopsItAndNothingMoreIsHeard() = runTest {
        val s = setup()
        s.phone.earphones = true
        s.replyText = long
        s.phone.holdPlay = CompletableDeferred()
        s.relay.ask("watch", ask("st"))
        until { s.phone.played.isNotEmpty() }
        s.relay.stop("st")
        until { s.phone.cancelled == 1 }
        assertEquals(0, s.phone.holding, "the media is let go")
        s.phone.holdPlay!!.complete(Unit)
        delay(200)
        assertEquals(listOf(0), s.phone.played, "no clip after Stop")
        assertEquals(1, s.phone.cancelled)
        assertEquals(listOf(0), s.phone.played)
        assertTrue(s.outbox.clips.isEmpty())
    }

    // A device picked for its earphones plays only through earphones still there.

    @Test
    fun thePhonePickedForItsEarphonesSaysSoWhenItReads() = runTest {
        val s = setup()
        s.phone.earphones = true
        s.relay.ask("watch", ask("pe"))
        s.done("pe")
        until { s.phone.readings == 1 }
        assertEquals(listOf(true), s.phone.earphonesOnly)
    }

    @Test
    fun theWatchPickedForItsEarphonesIsToldSo() = runTest {
        val s = setup()
        s.relay.ask("watch", ask("we", earphones = true))
        s.done("we")
        assertTrue(s.updates("we").last { it.phase() == "Done" }.earphonesOnly())
        // None anywhere, or on both: not for earphones, as before.
        s.relay.ask("watch", ask("wn", earphones = false))
        s.done("wn")
        assertFalse(s.updates("wn").last { it.phase() == "Done" }.earphonesOnly())
        s.phone.earphones = true
        s.relay.ask("watch", ask("wb", earphones = true))
        s.done("wb")
        assertFalse(s.updates("wb").last { it.phase() == "Done" }.earphonesOnly())
        // A reply read on the phone doesn't tell the watch to need anything.
        s.relay.ask("watch", ask("wp", earphones = false))
        s.done("wp")
        assertFalse(s.updates("wp").last { it.phase() == "Done" }.earphonesOnly())
    }

    // Phone-origin replies read on the watch: the relay's side, the watch's answers as messages.

    private fun Setup.sent(path: String) = outbox.messages.filter { it.first == path }.map { it.second }
    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content
    private fun clip() = SpokenAudio(ByteArray(2), "audio/mpeg")

    /** A watch that reported it can play, and takes each phone reply ([takes]), refuses it, or doesn't answer. */
    private fun Setup.watchThat(takes: Boolean? = true) {
        relay.output("watch", WatchOutput(earphones = true, canPlay = true))
        outbox.watch = { path, message ->
            if (path == WearPaths.PHONE_REPLY) {
                val id = message.str("replyId")!!
                when (takes) {
                    true -> relay.phoneReplyAccepted(id)
                    false -> relay.phoneReplyStopped(id)
                    null -> Unit
                }
            }
        }
    }

    private fun Setup.replyId(n: Int = 0) = sent(WearPaths.PHONE_REPLY)[n].str("replyId")!!

    private fun TestScope.reading(s: Setup, count: Int = 1, next: suspend (Int) -> SpokenAudio? = { clip() }) =
        backgroundScope.async { s.relay.play(FakeGateway.URL.value, count, earphonesOnly = true, next) }

    @Test
    fun aWatchThatNeverSaidWhatItCanPlayGetsNothing() = runTest {
        val s = setup()
        assertEquals(null, s.relay.watchOutput())
        assertEquals(WatchDelivery.NotStarted, s.relay.play(FakeGateway.URL.value, 1, earphonesOnly = false) { clip() })
        assertTrue(s.outbox.messages.isEmpty())
        assertTrue(s.outbox.clips.isEmpty())
    }

    @Test
    fun clipsGoOnlyOnceTheWatchTookItThenItWaitsForTheWatchToFinish() = runTest {
        val s = setup()
        s.watchThat(takes = true)
        assertEquals(WatchOutputState(earphones = true, canPlay = true), s.relay.watchOutput())
        val r = reading(s, count = 2)
        until { s.outbox.clips.size == 2 }
        val start = s.sent(WearPaths.PHONE_REPLY).single()
        assertEquals("true", start.str("earphonesOnly"))
        assertEquals(FakeGateway.URL.value, start.str("gateway"))
        assertTrue(s.outbox.clips.all { "/${s.replyId()}/" in it })
        // Every clip sent, the watch still playing: the reply is still this one's.
        delay(5_000)
        assertFalse(r.isCompleted, "sent isn't played")
        s.relay.phoneReplyStopped(s.replyId(), finished = true)
        assertEquals(WatchDelivery.Started, r.await())
        assertTrue(s.sent(WearPaths.PHONE_REPLY_STOP).isEmpty(), "played to its end: nothing to stop")
    }

    @Test
    fun aSingleClipSentAndPlayingIsStillStoppedWhenTheReadingIsCancelled() = runTest {
        val s = setup()
        s.watchThat(takes = true)
        val r = reading(s, count = 1)
        until { s.outbox.clips.size == 1 }
        delay(2_000)
        // End, Skip, a newer request: the caller cancels the reading while the watch plays its one clip.
        r.cancel()
        until { s.sent(WearPaths.PHONE_REPLY_STOP).isNotEmpty() }
        assertEquals(s.replyId(), s.sent(WearPaths.PHONE_REPLY_STOP).single().str("replyId"))
    }

    @Test
    fun noFinishFromTheWatchEndsItWithinItsBound() = runTest {
        val s = setup()
        s.watchThat(takes = true)
        val r = reading(s, count = 1)
        // The watch gone silent after its clips: bounded, then told to stop.
        assertEquals(WatchDelivery.Started, r.await())
        assertEquals(1, s.sent(WearPaths.PHONE_REPLY_STOP).size)
    }

    @Test
    fun aStartThatDoesntGoSendsNoClipAndForgetsWhatTheWatchSaid() = runTest {
        val s = setup()
        s.watchThat()
        s.outbox.failing += WearPaths.PHONE_REPLY
        assertEquals(WatchDelivery.NotStarted, s.relay.play(FakeGateway.URL.value, 2, earphonesOnly = false) { clip() })
        assertTrue(s.outbox.clips.isEmpty())
        // The next reply doesn't count on it until the watch says again.
        assertEquals(null, s.relay.watchOutput())
    }

    @Test
    fun aRefusalSendsNoClipNoStopAndForgetsWhatTheWatchSaid() = runTest {
        val s = setup()
        s.watchThat(takes = false)
        assertEquals(WatchDelivery.NotStarted, s.relay.play(FakeGateway.URL.value, 2, earphonesOnly = true) { clip() })
        assertTrue(s.outbox.clips.isEmpty())
        assertTrue(s.sent(WearPaths.PHONE_REPLY_STOP).isEmpty(), "the watch said so itself")
        assertEquals(null, s.relay.watchOutput())
    }

    @Test
    fun noAnswerFromTheWatchSendsNoClipStopsItThereAndForgetsIt() = runTest {
        val s = setup()
        s.watchThat(takes = null)
        assertEquals(WatchDelivery.NotStarted, s.relay.play(FakeGateway.URL.value, 2, earphonesOnly = true) { clip() })
        assertTrue(s.outbox.clips.isEmpty())
        assertEquals(1, s.sent(WearPaths.PHONE_REPLY_STOP).size, "a late take there is undone")
        assertEquals(null, s.relay.watchOutput())
    }

    @Test
    fun aClipThatMayNotHaveGoneEndsItWithoutRetrying() = runTest {
        val s = setup()
        s.watchThat()
        s.outbox.failStreams = true
        assertEquals(WatchDelivery.Started, s.relay.play(FakeGateway.URL.value, 3, earphonesOnly = false) { clip() })
        assertEquals(1, s.outbox.clips.size, "one attempt, no retry, nothing after it")
        assertEquals(1, s.sent(WearPaths.PHONE_REPLY_STOP).size)
    }

    @Test
    fun aReplyWhoseNextClipCantBeMadeEndsAndTheWatchDropsTheRest() = runTest {
        val s = setup()
        s.watchThat()
        // The second clip can't be made (the gateway's voice failed): none is sent after the first.
        assertEquals(WatchDelivery.Started, s.relay.play(FakeGateway.URL.value, 3, earphonesOnly = false) { i -> if (i == 0) clip() else null })
        assertEquals(1, s.outbox.clips.size)
        assertEquals(s.replyId(), s.sent(WearPaths.PHONE_REPLY_STOP).single().str("replyId"))
    }

    @Test
    fun aNewWatchAskOrItsStopEndsAPhoneReplyStillPlayingThere() = runTest {
        val s = setup()
        s.watchThat()
        val first = reading(s)
        until { s.outbox.clips.size == 1 }
        s.relay.ask("watch", ask("w"))
        until { first.isCompleted }
        assertEquals(1, s.sent(WearPaths.PHONE_REPLY_STOP).count { it.str("replyId") == s.replyId(0) })
        val second = reading(s)
        until { s.outbox.clips.count { "/phone-" in it } == 2 }
        s.relay.stop("any")
        until { second.isCompleted }
    }

    @Test
    fun staleAcksAndStopsChangeNothingAndANewerReplyEndsTheOlder() = runTest {
        val s = setup()
        s.watchThat()
        val first = reading(s)
        until { s.outbox.clips.size == 1 }
        val second = reading(s)
        until { first.isCompleted && s.outbox.clips.size == 2 }
        val (old, new) = s.replyId(0) to s.replyId(1)
        assertTrue(old != new)
        assertEquals(listOf(old), s.sent(WearPaths.PHONE_REPLY_STOP).map { it.str("replyId") })
        // The older one's late ack, stop or finish: the newer reading goes on.
        s.relay.phoneReplyAccepted(old)
        s.relay.phoneReplyStopped(old)
        s.relay.phoneReplyStopped(old, finished = true)
        delay(1_000)
        assertFalse(second.isCompleted)
        s.relay.phoneReplyStopped(new, finished = true)
        assertEquals(WatchDelivery.Started, second.await())
        assertEquals(listOf(old), s.sent(WearPaths.PHONE_REPLY_STOP).map { it.str("replyId") })
    }
}
