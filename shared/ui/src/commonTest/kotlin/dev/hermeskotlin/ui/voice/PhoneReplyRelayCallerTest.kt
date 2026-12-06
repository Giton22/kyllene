package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.voice.TalkFixtures.Gateway
import dev.hermeskotlin.ui.voice.TalkFixtures.KeepAlive
import dev.hermeskotlin.ui.voice.TalkFixtures.Recorder
import dev.hermeskotlin.ui.voice.TalkFixtures.Socket
import dev.hermeskotlin.wearlink.WatchOutput
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A Talk reply on the phone read on the watch, through the real [VoiceController] and the real [WatchRelay] together,
 * the watch's side as the messages it sends back. Sent isn't played: the phone's End and Skip still stop a reply the
 * watch plays after its last clip went, and only its own; a refused or unanswered start leaves the next reply to the
 * phone, and never moves one picked for the watch's earphones to the phone's speaker.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PhoneReplyRelayCallerTest {
    private class Player : SpeechPlayer {
        val played = MutableStateFlow(0)
        override suspend fun play(audio: SpokenAudio) {
            played.update { it + 1 }
        }
        override fun chainedChatAudio(talkOver: Boolean, onHeadsetLost: () -> Unit): () -> Unit = {}
    }

    /** What reaches the watch, and how it answers a phone reply: takes it, refuses it, or says nothing. */
    private class Watch : WatchOutbox {
        var answer: Boolean? = true
        lateinit var relay: WatchRelay
        val messages = MutableStateFlow<List<Pair<String, JsonObject>>>(emptyList())
        val clips = MutableStateFlow(0)
        override suspend fun send(node: String, path: String, data: ByteArray): Boolean {
            val message = WearJson.decode<JsonObject>(data)!!
            messages.update { it + (path to message) }
            if (path == WearPaths.PHONE_REPLY) {
                val id = message["replyId"]!!.jsonPrimitive.content
                when (answer) {
                    true -> relay.phoneReplyAccepted(id)
                    false -> relay.phoneReplyStopped(id)
                    null -> Unit
                }
            }
            return true
        }

        override suspend fun stream(node: String, path: String, data: ByteArray): Boolean {
            clips.update { it + 1 }
            return true
        }

        fun sent(path: String) = messages.value.filter { it.first == path }.map { it.second["replyId"]?.jsonPrimitive?.content }
    }

    private class Rig(val voice: VoiceController, val socket: Socket, val player: Player, val watch: Watch, val relay: WatchRelay)

    private suspend fun TestScope.rig(): Rig {
        val gateway = Gateway()
        val socket = Socket()
        val session = talkSession(gateway, socket)
        val store = InMemoryKeyValueStore()
        val auth = AuthApi(gateway.client, PersistentCookiesStorage(store))
        val connection = GatewayConnection(auth, { _, _ -> Socket() }, backgroundScope)
        val sessions = SessionsApi(gateway.client)
        val bots = BotsApi(connection)
        val watch = Watch()
        val relay = WatchRelay(
            GatewayRepository(store), auth, ProfileStore(store), connection, sessions, gateway.audio,
            ChatHost(connection, sessions, backgroundScope), backgroundScope, watch, bots, BotChats(bots), SettingsStore(store, backgroundScope),
            ProfilesApi(gateway.client),
        )
        watch.relay = relay
        val player = Player()
        val voice = VoiceController(
            gateway.audio, Recorder(), player, backgroundScope, backgroundScope, keepAlive = KeepAlive(),
            speechStreams = { _, _ -> null }, liveCalls = LiveCalls { null }, watchOutput = { relay },
        )
        voice.startChat(session, TalkFixtures.gateway, "rin", mode = VoiceMode.Manual)
        return Rig(voice, socket, player, watch, relay)
    }

    private suspend fun Rig.send(reply: String = "Dimming the lights now.", beforeReply: suspend () -> Unit = {}) {
        val before = socket.submits.value.size
        if (voice.chat.value.phase == VoicePhase.Ready) voice.talk()
        voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        voice.sendNow()
        socket.submits.first { it.size == before + 1 }
        beforeReply()
        socket.reply(reply)
    }

    private fun Rig.watchHasEarphones() = relay.output("watch", WatchOutput(earphones = true, canPlay = true))

    /** One clip, all of it sent, the watch still playing it. */
    private suspend fun TestScope.playingOnTheWatch(r: Rig) {
        r.watchHasEarphones()
        r.send()
        r.watch.clips.first { it == 1 }
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(VoicePhase.Speaking, r.voice.chat.value.phase, "the watch still plays it: the reply is still this turn's")
        assertTrue(r.watch.sent(WearPaths.PHONE_REPLY_STOP).isEmpty())
    }

    @Test
    fun skipAfterTheLastClipWentStopsItOnTheWatch() = runTest {
        val r = rig()
        playingOnTheWatch(r)
        r.voice.skipSpeech()
        r.voice.chat.first { it.phase == VoicePhase.Ready }
        r.watch.messages.first { it.any { (p, _) -> p == WearPaths.PHONE_REPLY_STOP } }
        assertEquals(r.watch.sent(WearPaths.PHONE_REPLY), r.watch.sent(WearPaths.PHONE_REPLY_STOP))
        assertEquals(0, r.player.played.value, "skipped on the watch: never read here instead")
        r.voice.end()
    }

    @Test
    fun endAfterTheLastClipWentStopsItOnTheWatch() = runTest {
        val r = rig()
        playingOnTheWatch(r)
        r.voice.end()
        r.watch.messages.first { it.any { (p, _) -> p == WearPaths.PHONE_REPLY_STOP } }
        assertEquals(0, r.player.played.value)
        r.voice.end()
    }

    @Test
    fun theWatchFinishingItEndsTheTurnWithNothingToStop() = runTest {
        val r = rig()
        playingOnTheWatch(r)
        r.relay.phoneReplyStopped(r.watch.sent(WearPaths.PHONE_REPLY).single()!!, finished = true)
        r.voice.chat.first { it.phase == VoicePhase.Ready }
        runCurrent()
        assertTrue(r.watch.sent(WearPaths.PHONE_REPLY_STOP).isEmpty())
        assertEquals(0, r.player.played.value)
        r.voice.end()
    }

    @Test
    fun aRefusalOfOnePickedForTheWatchsEarphonesIsntHeardHereAndTheNextIsReadHere() = runTest {
        val r = rig()
        r.watch.answer = false
        r.watchHasEarphones()
        r.send()
        r.voice.chat.first { it.phase == VoicePhase.Ready }
        assertEquals(0, r.watch.clips.value)
        assertEquals(0, r.player.played.value, "not on the phone's speaker instead")
        // What the watch said is forgotten; the next reply is the phone's own until it says again.
        r.send()
        r.voice.chat.first { it.phase == VoicePhase.Ready }
        assertTrue(r.player.played.value >= 1)
        assertEquals(1, r.watch.sent(WearPaths.PHONE_REPLY).size)
        r.voice.end()
    }

    @Test
    fun noAnswerFromTheWatchUndoesItThereAndTheNextIsReadHere() = runTest {
        val r = rig()
        r.watch.answer = null
        r.watchHasEarphones()
        r.send()
        r.voice.chat.first { it.phase == VoicePhase.Ready }
        assertEquals(0, r.watch.clips.value)
        assertEquals(r.watch.sent(WearPaths.PHONE_REPLY), r.watch.sent(WearPaths.PHONE_REPLY_STOP))
        assertEquals(0, r.player.played.value)
        r.send()
        r.voice.chat.first { it.phase == VoicePhase.Ready }
        assertTrue(r.player.played.value >= 1)
        r.voice.end()
    }

    @Test
    fun anOldOrStrangeReplysStopOrAckLeavesThePlayingOneAlone() = runTest {
        val r = rig()
        playingOnTheWatch(r)
        // Another reply's word, an older one's say: not this one's.
        r.relay.phoneReplyStopped("phone-old")
        r.relay.phoneReplyStopped("phone-old", finished = true)
        r.relay.phoneReplyAccepted("phone-old")
        runCurrent()
        assertEquals(VoicePhase.Speaking, r.voice.chat.value.phase, "still this turn's, still stoppable")
        assertTrue(r.watch.sent(WearPaths.PHONE_REPLY_STOP).isEmpty())
        r.voice.skipSpeech()
        r.voice.chat.first { it.phase == VoicePhase.Ready }
        r.watch.messages.first { it.any { (p, _) -> p == WearPaths.PHONE_REPLY_STOP } }
        assertEquals(r.watch.sent(WearPaths.PHONE_REPLY), r.watch.sent(WearPaths.PHONE_REPLY_STOP))
        r.voice.end()
    }

    @Test
    fun theWatchStoppingItThereEndsItHereWithNothingToTellBack() = runTest {
        val r = rig()
        playingOnTheWatch(r)
        // The watch's own Stop (or its earbuds gone): the phone makes no more of it and doesn't read it itself.
        r.relay.phoneReplyStopped(r.watch.sent(WearPaths.PHONE_REPLY).single()!!)
        r.voice.chat.first { it.phase == VoicePhase.Ready }
        runCurrent()
        assertTrue(r.watch.sent(WearPaths.PHONE_REPLY_STOP).isEmpty())
        assertEquals(0, r.player.played.value)
        r.voice.end()
    }
}
