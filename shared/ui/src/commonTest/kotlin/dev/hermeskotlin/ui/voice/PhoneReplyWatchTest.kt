package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.custom.WatchDelivery
import dev.hermeskotlin.core.custom.WatchOutputState
import dev.hermeskotlin.core.custom.WatchReplyOutput
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.ui.voice.TalkFixtures.Gateway
import dev.hermeskotlin.ui.voice.TalkFixtures.KeepAlive
import dev.hermeskotlin.ui.voice.TalkFixtures.Recorder
import dev.hermeskotlin.ui.voice.TalkFixtures.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A Talk reply on the phone read on the watch when [dev.hermeskotlin.core.custom.ReplyOutput] picks it, through the
 * real [VoiceController] on a real chat, with the watch's side faked ([WatchReplyOutput], as the relay is): earphones on
 * the watch only; read once, on one device; Skip, End and an old or missing watch.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PhoneReplyWatchTest {
    private class Player : SpeechPlayer {
        var earphones = false
        val played = MutableStateFlow(0)
        override fun earphonesConnected() = earphones
        override suspend fun play(audio: SpokenAudio) {
            played.update { it + 1 }
        }
        override fun chainedChatAudio(talkOver: Boolean, onHeadsetLost: () -> Unit): () -> Unit = {}
    }

    /** The watch as the relay presents it: what it said it can play through, and each reply read there. */
    private class Watch : WatchReplyOutput {
        /** What it says, by how many times it was asked (the last one after that). */
        var says: List<WatchOutputState?> = listOf(WatchOutputState(earphones = false, canPlay = true))
        var asked = 0
        var notConnected = false
        var hold: CompletableDeferred<Unit>? = null
        val readings = mutableListOf<Boolean>()
        val clips = MutableStateFlow(0)
        var cancelled = 0
        override fun watchOutput(): WatchOutputState? = says[minOf(asked++, says.size - 1)]
        override suspend fun play(gateway: String, count: Int, earphonesOnly: Boolean, next: suspend (Int) -> SpokenAudio?): WatchDelivery {
            readings += earphonesOnly
            if (notConnected) return WatchDelivery.NotStarted
            try {
                var index = 0
                while (true) {
                    next(index) ?: break
                    clips.update { it + 1 }
                    hold?.await()
                    index++
                }
            } catch (e: CancellationException) {
                cancelled++
                throw e
            }
            return WatchDelivery.Started
        }
    }

    private class Rig(val voice: VoiceController, val socket: Socket, val player: Player, val watch: Watch)

    private suspend fun TestScope.rig(watch: Watch? = Watch(), player: Player = Player()): Rig {
        val gateway = Gateway()
        val socket = Socket()
        val session = talkSession(gateway, socket)
        val voice = VoiceController(
            gateway.audio, Recorder(), player, backgroundScope, backgroundScope, keepAlive = KeepAlive(),
            speechStreams = { _, _ -> null }, liveCalls = LiveCalls { null }, watchOutput = { watch },
        )
        voice.startChat(session, TalkFixtures.gateway, "rin", mode = VoiceMode.Manual)
        return Rig(voice, socket, player, watch ?: Watch())
    }

    /** One Talk request, sent; [beforeReply] runs before Hermes answers. */
    private suspend fun Rig.send(reply: String = "Dimming the lights now.", beforeReply: suspend () -> Unit = {}) {
        val before = socket.submits.value.size
        // At Ready, Talk records only on a press.
        if (voice.chat.value.phase == VoicePhase.Ready) voice.talk()
        voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        voice.sendNow()
        socket.submits.first { it.size == before + 1 }
        beforeReply()
        socket.reply(reply)
    }

    private suspend fun Rig.ready() = voice.chat.first { it.phase == VoicePhase.Ready }

    private val long = (1..30).joinToString(" ") { "Sentence number $it is here." }

    @Test
    fun earphonesOnlyOnTheWatchReadItThereNotHere() = runTest {
        val r = rig()
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = true))
        r.send()
        r.ready()
        assertEquals(listOf(true), r.watch.readings, "read on the watch, only through its earphones")
        assertTrue(r.watch.clips.value >= 1)
        assertEquals(0, r.player.played.value, "not on the phone too")
        r.voice.end()
    }

    @Test
    fun earphonesOnThePhoneOrOnBothKeepItHere() = runTest {
        val player = Player().apply { earphones = true }
        val r = rig(player = player)
        r.send()
        r.ready()
        assertTrue(r.watch.readings.isEmpty())
        assertTrue(r.player.played.value >= 1)
        // Both: no order agreed, so where it was asked, as before.
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = true))
        r.watch.asked = 0
        r.send()
        r.ready()
        assertTrue(r.watch.readings.isEmpty())
        r.voice.end()
    }

    @Test
    fun noEarphonesAnywhereKeepItHere() = runTest {
        val r = rig()
        r.send()
        r.ready()
        assertTrue(r.watch.readings.isEmpty())
        assertTrue(r.player.played.value >= 1)
        r.voice.end()
    }

    @Test
    fun aWatchThatSaidNothingNeverReadsIt() = runTest {
        val r = rig(watch = Watch().apply { says = listOf(null) })
        r.send()
        r.ready()
        assertTrue(r.watch.readings.isEmpty())
        assertTrue(r.player.played.value >= 1, "an older or absent watch: the phone reads, as before")
        r.voice.end()
    }

    @Test
    fun noWatchCompanionAtAllReadsHere() = runTest {
        val r = rig(watch = null)
        r.send()
        r.ready()
        assertTrue(r.player.played.value >= 1)
        r.voice.end()
    }

    @Test
    fun aWatchNotReachedForItsEarphonesIsntReadOnThePhonesSpeakerInstead() = runTest {
        val r = rig()
        r.watch.notConnected = true
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = true))
        r.send()
        r.ready()
        assertEquals(listOf(true), r.watch.readings)
        assertEquals(0, r.player.played.value)
        r.voice.end()
    }

    @Test
    fun aWatchThatCantPlayLeavesItHere() = runTest {
        val r = rig()
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = false))
        r.send()
        r.ready()
        assertTrue(r.watch.readings.isEmpty())
        assertTrue(r.player.played.value >= 1)
        r.voice.end()
    }

    @Test
    fun theWatchsEarphonesGoneBeforeItsReadMeanItIsntReadAnywhere() = runTest {
        val r = rig()
        // Picked for its earphones when the reply's voice became due; gone by the time it's read.
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = true), WatchOutputState(earphones = false, canPlay = true))
        r.send()
        r.ready()
        assertTrue(r.watch.readings.isEmpty())
        assertEquals(0, r.player.played.value, "never on the phone's speaker instead")
        r.voice.end()
    }

    @Test
    fun theWatchsEarphonesGoneButThePhonesOnNowReadItHere() = runTest {
        val player = Player()
        val r = rig(player = player)
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = true), WatchOutputState(earphones = false, canPlay = true))
        // Earphones on the phone before the reply's read: private here, so read here.
        r.send { player.earphones = true }
        r.ready()
        assertTrue(r.watch.readings.isEmpty())
        assertTrue(r.player.played.value >= 1)
        r.voice.end()
    }

    @Test
    fun skipMidClipStopsItOnTheWatchAndNothingIsReadAfter() = runTest {
        val r = rig()
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = true))
        r.watch.hold = CompletableDeferred()
        r.send(long)
        r.watch.clips.first { it == 1 }
        r.voice.skipSpeech()
        r.ready()
        assertEquals(1, r.watch.cancelled)
        r.watch.hold!!.complete(Unit)
        assertEquals(1, r.watch.clips.value)
        assertEquals(0, r.player.played.value, "skipped there: never read here instead")
        r.voice.end()
    }

    @Test
    fun anOlderReadingsEndLeavesTheNewerOnesSkip() = runTest {
        val r = rig()
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = true))
        r.send()
        r.ready()
        // The first reply's reading is over; the next one's Skip still reaches its own.
        r.watch.hold = CompletableDeferred()
        r.send(long)
        r.watch.clips.first { it >= 2 }
        r.voice.skipSpeech()
        r.ready()
        assertEquals(1, r.watch.cancelled)
        r.watch.hold!!.complete(Unit)
        assertEquals(0, r.player.played.value)
        r.voice.end()
    }

    @Test
    fun endMidReadingStopsItOnTheWatch() = runTest {
        val r = rig()
        r.watch.says = listOf(WatchOutputState(earphones = true, canPlay = true))
        r.watch.hold = CompletableDeferred()
        r.send(long)
        r.watch.clips.first { it == 1 }
        r.voice.end()
        r.ready()
        assertEquals(1, r.watch.cancelled)
        assertEquals(0, r.player.played.value)
        r.voice.end()
    }
}
