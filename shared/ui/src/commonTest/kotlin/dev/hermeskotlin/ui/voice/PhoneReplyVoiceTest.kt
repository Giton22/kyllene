package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The phone reading a watch ask's reply ([PhoneReplyVoice]) over a fake player and the real [VoiceChats]: through the
 * chat's route, stopped for good when the earphones go, never over a voice chat or Talk.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PhoneReplyVoiceTest {
    private val other = Any()
    private val chat = Job()

    @AfterTest
    fun cleanUp() {
        VoiceChats.ended(chat)
        chat.cancel()
    }

    /** A voice chat or Talk starts on the phone, as [VoiceController.startChat] starts one. */
    private fun aChatStarts() {
        VoiceChats.started(chat, other) {}
        VoiceChats.endOthers(other, chat)
    }

    private class Player : SpeechPlayer {
        var earphones = false
        var lost: (() -> Unit)? = null
        var routes = 0
        var closed = 0
        val played = mutableListOf<String>()
        /** Each clip plays until this completes; cancelling stops it. */
        var playing = CompletableDeferred<Unit>()
        override fun earphonesConnected() = earphones
        override fun chainedChatAudio(talkOver: Boolean, onHeadsetLost: () -> Unit): () -> Unit {
            routes++
            lost = onHeadsetLost
            return { closed++ }
        }
        override suspend fun play(audio: SpokenAudio) {
            played += audio.mimeType
            playing.await()
        }
    }

    private fun clip(i: Int) = SpokenAudio(ByteArray(1), "clip-$i")

    @Test
    fun itReadsEveryClipThroughTheChatsRouteAndLetsTheMediaGo() = runTest {
        val player = Player().apply { earphones = true; playing.complete(Unit) }
        val voice = PhoneReplyVoice(player)
        assertTrue(voice.earphones())
        assertTrue(voice.free())
        assertTrue(voice.play(earphonesOnly = true) { i -> if (i < 3) clip(i) else null })
        assertEquals(listOf("clip-0", "clip-1", "clip-2"), player.played)
        assertEquals(1, player.routes)
        assertEquals(1, player.closed)
    }

    @Test
    fun earphonesGoneStopItAndNothingMorePlays() = runTest {
        val player = Player()
        val voice = PhoneReplyVoice(player)
        var asked = 0
        val reading = async { voice.play(earphonesOnly = false) { i -> asked++; clip(i) } }
        runCurrent()
        assertEquals(listOf("clip-0"), player.played)
        player.lost!!()
        runCurrent()
        assertTrue(reading.await())
        assertEquals(1, asked, "no further clip made")
        assertEquals(1, player.closed)
    }

    @Test
    fun aVoiceChatOnKeepsItOff() = runTest {
        val player = Player().apply { playing.complete(Unit) }
        val voice = PhoneReplyVoice(player)
        VoiceChats.started(chat, other) {}
        assertFalse(voice.free())
        assertFalse(voice.play(earphonesOnly = false) { clip(it) })
        assertTrue(player.played.isEmpty())
        assertEquals(0, player.routes)
    }

    @Test
    fun aVoiceChatStartingStopsIt() = runTest {
        val player = Player()
        val voice = PhoneReplyVoice(player)
        val reading = async { voice.play(earphonesOnly = false) { i -> clip(i) } }
        runCurrent()
        assertEquals(1, player.played.size)
        aChatStarts()
        runCurrent()
        assertTrue(reading.await())
        assertEquals(1, player.played.size)
        assertEquals(1, player.closed)
    }

    // Picked for its earphones, the phone checks they're still there once the route is open.

    @Test
    fun earphonesGoneBeforeTheRouteOpensPlayNothingAnywhere() = runTest {
        // Picked while they were connected; gone by the time the reading opens the route.
        val player = Player().apply { earphones = false; playing.complete(Unit) }
        val voice = PhoneReplyVoice(player)
        var asked = 0
        assertFalse(voice.play(earphonesOnly = true) { i -> asked++; clip(i) })
        assertTrue(player.played.isEmpty(), "never on the phone's speaker")
        assertEquals(0, asked, "no clip made")
        assertEquals(1, player.closed, "the route let go")
    }

    @Test
    fun pickedWithNoEarphonesAnywhereItsSpeakerReadsIt() = runTest {
        val player = Player().apply { earphones = false; playing.complete(Unit) }
        assertTrue(PhoneReplyVoice(player).play(earphonesOnly = false) { i -> if (i < 1) clip(i) else null })
        assertEquals(listOf("clip-0"), player.played)
    }

    // Cancelled as its turn is (a new watch ask, the watch's Stop), it lets everything go.

    @Test
    fun cancelledMidClipItLetsTheRouteGo() = runTest {
        val player = Player().apply { earphones = true }
        val voice = PhoneReplyVoice(player)
        var asked = 0
        val reading = async { voice.play(earphonesOnly = true) { i -> asked++; clip(i) } }
        runCurrent()
        reading.cancel()
        runCurrent()
        assertEquals(1, asked)
        assertEquals(1, player.closed)
        assertTrue(voice.free(), "the next reply may be read here")
    }
}
