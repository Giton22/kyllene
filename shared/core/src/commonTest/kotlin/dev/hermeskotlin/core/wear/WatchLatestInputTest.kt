package dev.hermeskotlin.core.wear

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.LatestInput
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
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
import dev.hermeskotlin.wearlink.LaterHush
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The watch's part in reading a spoken request's chat aloud: each ask it sends is told as the latest input, spoken or
 * typed ([LatestInput]), and a reply that comes later in its chat goes to it unasked ([WatchRelay.tellLater]).
 */
class WatchLatestInputTest {
    private class Outbox : WatchOutbox {
        val messages = mutableListOf<Pair<String, JsonObject>>()
        val streams = mutableListOf<String>()
        /** The watch is in reach: off, nothing sent gets there. */
        var reachable = true
        /** While set, a voice clip takes until it's completed to get to the watch. */
        var streamGate: CompletableDeferred<Unit>? = null

        override suspend fun send(node: String, path: String, data: ByteArray): Boolean {
            if (!reachable) return false
            messages += path to WearJson.decode<JsonObject>(data)!!
            return true
        }

        override suspend fun stream(node: String, path: String, data: ByteArray): Boolean {
            streamGate?.await()
            streams += path
            return true
        }
    }

    /** What the relay tells of each ask, in order. */
    private class Inputs : LatestInput {
        val told = mutableListOf<String>()
        private var next = 0L

        override fun voiceInput(): Long = (++next).also { told += "voice $it" }

        override fun voiceSent(order: Long, chat: ChatSession, gateway: GatewayUrl, profile: String?, watch: String?) {
            told += "sent $order from $watch"
        }

        override fun textInput(): Long {
            told += "text"
            return 0L
        }

        override fun textRefused(order: Long) {
            told += "refused"
        }
    }

    private data class Setup(val relay: WatchRelay, val gateway: FakeGateway, val outbox: Outbox, val inputs: Inputs)

    private val spoken = mutableListOf<String>()

    /** While set, the gateway's other answers (the chat's history among them) wait for it. */
    private var historyGate: CompletableDeferred<Unit>? = null

    private suspend fun TestScope.setup(): Setup {
        val store = InMemoryKeyValueStore()
        val gateway = FakeGateway(backgroundScope).apply {
            ready = { FakeGateway.QUIET_READY }
            http = { request ->
                when (request.url.encodedPath) {
                    "/api/audio/transcribe" -> json("""{"transcript":"Remind me in 15 minutes"}""")
                    "/api/audio/speak" -> {
                        spoken += request.url.encodedPath
                        json("""{"data_url":"data:audio/mpeg;base64,AQID","mime_type":"audio/mpeg"}""")
                    }
                    else -> {
                        historyGate?.await()
                        json("""{"session_id":"stored","messages":[]}""")
                    }
                }
            }
            answer = { call ->
                when (call.method) {
                    "session.resume" -> """{"session_id":"runtime","running":false}"""
                    "prompt.submit" -> {
                        // Answered at once, so the relay's turn is over and the next ask goes.
                        backgroundScope.launch {
                            delay(50)
                            call.socket.push(event("message.start", "runtime"))
                            call.socket.push(event("message.complete", "runtime", """{"text":"Set.","status":"complete"}"""))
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
        val bots = BotsApi(gateway.connection)
        val inputs = Inputs()
        val relay = WatchRelay(
            gateways, auth, ProfileStore(store), gateway.connection, sessions, AudioApi(gateway.client),
            ChatHost(gateway.connection, sessions, backgroundScope), backgroundScope, outbox, bots, BotChats(bots),
            SettingsStore(store, backgroundScope), ProfilesApi(gateway.client), latestInput = inputs,
        )
        return Setup(relay, gateway, outbox, inputs)
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(10) }

    private fun Setup.done(askId: String) = outbox.messages.any {
        it.first == WearPaths.REPLY && it.second["askId"]?.jsonPrimitive?.content == askId && it.second["phase"]?.jsonPrimitive?.content == "Done"
    }

    @Test
    fun anAskTheWatchHeardOrRecordedIsSpokenInputAndATypedOneIsText() = runTest {
        val s = setup()
        val owner = WatchScope(FakeGateway.URL.value)
        // What the watch's speech recognizer heard: text without a recording, not typed.
        s.relay.ask("watch", WatchAsk("heard", "Remind me in 15 minutes", "stored", speak = false, scope = owner))
        until { s.done("heard") }
        assertEquals(listOf("voice 1", "sent 1 from watch"), s.inputs.told)

        // Typed (the debug build's ask from adb): text.
        s.relay.ask("watch", WatchAsk("typed", "Remind me in 15 minutes", "stored", speak = false, scope = owner, typed = true))
        until { s.done("typed") }
        assertEquals(listOf("voice 1", "sent 1 from watch", "text"), s.inputs.told)

        // A recording, transcribed by the gateway: spoken.
        s.relay.ask("watch", WatchAsk("recorded", chatId = "stored", speak = false, scope = owner), ByteArray(32))
        until { s.done("recorded") }
        assertEquals(listOf("voice 1", "sent 1 from watch", "text", "voice 2", "sent 2 from watch"), s.inputs.told)
    }

    @Test
    fun withLiveVoiceTheWatchIsAskedToOpenACallInTheChat() = runTest {
        val s = setup()
        assertTrue(s.relay.callForLater("watch", "stored", "Plans", FakeGateway.URL, "work"))
        val (path, call) = s.outbox.messages.last()
        assertEquals(WearPaths.LATER_CALL, path)
        assertEquals("stored", call["chatId"]?.jsonPrimitive?.content)
        assertEquals("Plans", call["title"]?.jsonPrimitive?.content)
        assertEquals("work", (call["scope"] as JsonObject)["profile"]?.jsonPrimitive?.content)
        // Asked, not answered: no input, no ask.
        assertTrue(s.inputs.told.isEmpty())
        assertTrue(s.relay.callForLater("watch", "stored", null, FakeGateway.URL, null))
        assertEquals("Hermes", s.outbox.messages.last().second["title"]?.jsonPrimitive?.content)
    }

    @Test
    fun aWatchThatHasOnlyCalledIsVoicedAReplyThatCameLater() = runTest {
        val s = setup()
        // No ask from it yet (its request was said in a call): voiced, for the watch to play if it reads aloud.
        assertTrue(s.relay.tellLater("watch", "stored", "15 minutes have passed.", FakeGateway.URL, null))
        val later = s.outbox.messages.last { it.first == WearPaths.REPLY }.second
        assertEquals("Coming", later["speech"]?.jsonPrimitive?.content)
        until { s.outbox.streams.isNotEmpty() }
    }

    @Test
    fun textHushesOnTheWatchWhatItWasToldAndHasntBegunToSay() = runTest {
        val s = setup()
        // Nothing told to any watch yet: nothing to hush.
        s.relay.hushLater()
        delay(100)
        assertTrue(s.outbox.messages.none { it.first == WearPaths.LATER_HUSH })

        assertTrue(s.relay.tellLater("watch", "stored", "15 minutes have passed.", FakeGateway.URL, null))
        val told = s.outbox.messages.last { it.first == WearPaths.REPLY }.second["askId"]!!.jsonPrimitive.content
        val (base, n) = WearPaths.parseLaterId(told)!!
        s.relay.hushLater()
        until { s.outbox.messages.any { it.first == WearPaths.LATER_HUSH } }
        val sent = s.outbox.messages.last { it.first == WearPaths.LATER_HUSH }.second
        val hush = LaterHush(sent["base"]!!.jsonPrimitive.content.toLong(), sent["upTo"]!!.jsonPrimitive.content.toLong())
        assertEquals(base, hush.base)
        assertTrue(hush.upTo >= n)

        // A reply no longer wanted when it's about to go isn't sent, and the next one's number is past the hush.
        val repliesBefore = s.outbox.messages.count { it.first == WearPaths.REPLY }
        assertFalse(s.relay.tellLater("watch", "stored", "The build finished.", FakeGateway.URL, null) { false })
        assertEquals(repliesBefore, s.outbox.messages.count { it.first == WearPaths.REPLY })
        assertTrue(s.relay.tellLater("watch", "stored", "Tests passed.", FakeGateway.URL, null))
        val next = WearPaths.parseLaterId(s.outbox.messages.last { it.first == WearPaths.REPLY }.second["askId"]!!.jsonPrimitive.content)!!
        assertTrue(next.second > hush.upTo)
    }

    @Test
    fun whatTheWatchSaysOfReadingAloudIsWhatALaterReplyFollows() = runTest {
        val s = setup()
        val owner = WatchScope(FakeGateway.URL.value)
        // Its last ask said it reads aloud; since then it was turned off on the watch.
        s.relay.ask("watch", WatchAsk("heard", "Remind me in 15 minutes", "stored", speak = true, scope = owner))
        until { s.done("heard") }
        s.relay.speaks("watch", false)
        val streams = s.outbox.streams.size
        assertTrue(s.relay.tellLater("watch", "stored", "15 minutes have passed.", FakeGateway.URL, null))
        assertEquals("Off", s.outbox.messages.last { it.first == WearPaths.REPLY }.second["speech"]?.jsonPrimitive?.content ?: "Off")
        assertEquals(streams, s.outbox.streams.size)
        // An ask that says otherwise doesn't outrank what the watch said on its own.
        s.relay.ask("watch", WatchAsk("heard-2", "And tomorrow?", "stored", speak = true, scope = owner))
        until { s.done("heard-2") }
        assertTrue(s.relay.tellLater("watch", "stored", "Still quiet.", FakeGateway.URL, null))
        assertEquals("Off", s.outbox.messages.last { it.first == WearPaths.REPLY }.second["speech"]?.jsonPrimitive?.content ?: "Off")
        // Turned on again: voiced.
        s.relay.speaks("watch", true)
        assertTrue(s.relay.tellLater("watch", "stored", "The build finished.", FakeGateway.URL, null))
        assertEquals("Coming", s.outbox.messages.last { it.first == WearPaths.REPLY }.second["speech"]?.jsonPrimitive?.content)
        // An older word overtaken on the way by a newer one doesn't undo it.
        s.relay.speaks("watch", false, at = 20)
        s.relay.speaks("watch", true, at = 10)
        assertTrue(s.relay.tellLater("watch", "stored", "Tests passed.", FakeGateway.URL, null))
        assertEquals("Off", s.outbox.messages.last { it.first == WearPaths.REPLY }.second["speech"]?.jsonPrimitive?.content ?: "Off")
    }

    @Test
    fun aCallStartingIsNotInputUntilSomethingIsSaidInIt() = runTest {
        val s = setup()
        s.relay.callStarted()
        s.relay.callEnded()
        assertTrue(s.inputs.told.isEmpty())
    }

    @Test
    fun aReplyThatCameLaterGoesToTheWatchUnaskedAndIsVoicedWhenItReadsAloud() = runTest {
        val s = setup()
        val owner = WatchScope(FakeGateway.URL.value)
        s.relay.ask("watch", WatchAsk("heard", "Remind me in 15 minutes", "stored", speak = true, scope = owner))
        until { s.done("heard") }
        val voicedBefore = s.outbox.streams.size

        assertTrue(s.relay.tellLater("watch", "stored", "15 minutes have passed.", FakeGateway.URL, null))
        val later = s.outbox.messages.last { it.first == WearPaths.REPLY }.second
        val laterId = later["askId"]!!.jsonPrimitive.content
        assertTrue(laterId.startsWith(WearPaths.LATER_ID_PREFIX) && laterId.endsWith("-1"), laterId)
        assertEquals("true", later["unasked"]?.jsonPrimitive?.content)
        assertEquals("Done", later["phase"]?.jsonPrimitive?.content)
        assertEquals("15 minutes have passed.", later["text"]?.jsonPrimitive?.content)
        assertEquals("Coming", later["speech"]?.jsonPrimitive?.content)
        // In the gateway's voice, clip by clip, for that reply.
        until { s.outbox.streams.size > voicedBefore }
        val clips = s.outbox.streams.drop(voicedBefore)
        assertTrue(clips.isNotEmpty() && clips.all { WearPaths.parseSpeech(it)?.askId == laterId }, "clips: $clips")

        // A watch whose last ask said it doesn't read aloud is shown the reply, and nothing is voiced.
        s.relay.ask("watch", WatchAsk("quiet", "And tomorrow?", "stored", speak = false, scope = owner))
        until { s.done("quiet") }
        val spokenBefore = spoken.size
        val streamsBefore = s.outbox.streams.size
        assertTrue(s.relay.tellLater("watch", "stored", "The build finished.", FakeGateway.URL, null))
        val shown = s.outbox.messages.last { it.first == WearPaths.REPLY }.second
        assertEquals(laterId.removeSuffix("1") + "2", shown["askId"]?.jsonPrimitive?.content)
        assertEquals("Off", shown["speech"]?.jsonPrimitive?.content ?: "Off")
        assertEquals(spokenBefore, spoken.size)
        assertEquals(streamsBefore, s.outbox.streams.size)
    }

    @Test
    fun aSpokenAskTakesItsPlaceAsItReachesThePhoneSoTextSentWhileItsChatLoadsComesAfter() = runTest {
        val s = setup()
        val owner = WatchScope(FakeGateway.URL.value)
        // The watch's chat is still loading its history when text is sent on the phone.
        historyGate = CompletableDeferred()
        s.relay.ask("watch", WatchAsk("heard", "Remind me in 15 minutes", "stored", speak = false, scope = owner))
        until { s.relay.session.value != null }
        assertEquals(listOf("voice 1"), s.inputs.told)
        s.inputs.textInput()
        historyGate!!.complete(Unit)
        historyGate = null
        until { s.done("heard") }
        assertEquals(listOf("voice 1", "text", "sent 1 from watch"), s.inputs.told)
    }

    @Test
    fun aReplysVoiceSlowToReachTheWatchDoesntHoldUpTheNextReply() = runTest {
        val s = setup()
        s.outbox.streamGate = CompletableDeferred()
        assertTrue(s.relay.tellLater("watch", "stored", "15 minutes have passed.", FakeGateway.URL, null))
        // Its voice is still on its way: the next reply is sent all the same.
        assertTrue(s.relay.tellLater("watch", "stored", "Done.", FakeGateway.URL, null))
        val replies = s.outbox.messages.filter { it.first == WearPaths.REPLY }.map { it.second["askId"]!!.jsonPrimitive.content }
        assertEquals(2, replies.size)
        assertTrue(s.outbox.streams.isEmpty())
        // Both voices follow, each reply's after the one before.
        s.outbox.streamGate!!.complete(Unit)
        until { s.outbox.streams.mapNotNull { WearPaths.parseSpeech(it)?.askId }.distinct() == replies }
    }

    @Test
    fun aHushAWatchWasOutOfReachForGoesWhenItNextChecksIn() = runTest {
        val s = setup()
        assertTrue(s.relay.tellLater("watch", "stored", "15 minutes have passed.", FakeGateway.URL, null))
        val told = s.outbox.messages.last { it.first == WearPaths.REPLY }.second["askId"]!!.jsonPrimitive.content
        val (base, n) = WearPaths.parseLaterId(told)!!
        // Text on the phone while the watch is out of reach for longer than the hush is sent again.
        s.outbox.reachable = false
        s.relay.hushLater()
        delay(120_000)
        assertTrue(s.outbox.messages.none { it.first == WearPaths.LATER_HUSH })
        // Back in reach, it checks in: the hush goes then, before what it holds can play.
        s.outbox.reachable = true
        s.relay.status("watch")
        until { s.outbox.messages.any { it.first == WearPaths.LATER_HUSH } }
        val sent = s.outbox.messages.first { it.first == WearPaths.LATER_HUSH }.second
        assertEquals(base, sent["base"]!!.jsonPrimitive.content.toLong())
        assertTrue(sent["upTo"]!!.jsonPrimitive.content.toLong() >= n)
        // Sent once: the next check-in has none to send.
        s.relay.status("watch")
        delay(1_000)
        assertEquals(1, s.outbox.messages.count { it.first == WearPaths.LATER_HUSH })
    }
}
