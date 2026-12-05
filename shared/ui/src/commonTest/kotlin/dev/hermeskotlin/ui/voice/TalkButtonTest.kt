package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.ui.voice.TalkFixtures.Gateway
import dev.hermeskotlin.ui.voice.TalkFixtures.KeepAlive
import dev.hermeskotlin.ui.voice.TalkFixtures.Player
import dev.hermeskotlin.ui.voice.TalkFixtures.Recorder
import dev.hermeskotlin.ui.voice.TalkFixtures.Socket
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The earphones' button in Talk ([VoiceButton]), on the real [VoiceController] and a real chat: on the chat in front a
 * press starts Talk, sends the recording or records the next request, once per press; anything else keeps the key.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TalkButtonTest {
    @BeforeTest fun clean() = VoiceButton.reset()
    @AfterTest fun cleanUp() = VoiceButton.reset()

    private class Talk(val voice: VoiceController, val socket: Socket, val gateway: Gateway, val recorder: Recorder, val session: ChatSession) {
        var starts = 0
    }

    /** A chat bound to the button and in front. [startsTalk] is what the chat's Voice button would start. */
    private suspend fun TestScope.talk(
        recorder: Recorder = Recorder(),
        startsTalk: Boolean = true,
        mode: VoiceMode = VoiceMode.Manual,
    ): Talk {
        val gateway = Gateway()
        val socket = Socket()
        val session = talkSession(gateway, socket)
        val voice = VoiceController(gateway.audio, recorder, Player(), backgroundScope, backgroundScope, keepAlive = KeepAlive(), speechStreams = { _, _ -> null }, liveCalls = LiveCalls { null })
        val talk = Talk(voice, socket, gateway, recorder, session)
        VoiceButton.bind(this, voice, canStart = { startsTalk }) {
            talk.starts++
            voice.startChat(session, TalkFixtures.gateway, "rin", mode = mode)
        }
        VoiceButton.resumed(this, true)
        return talk
    }

    @Test
    fun aPressStartsTalkSendsItRecordsTheNextAndSendsAQuietOne() = runTest {
        // The second recording never trips the speech detector (a quiet voice, a low headset microphone).
        val talk = talk(Recorder(hears = { it != 2 }))
        var at = 100L
        fun press() = VoiceButton.press(down = true, repeat = 0, downTime = at++, device = 7)

        // Voice off, the chat in front: the press starts Talk, which records at once.
        assertTrue(press())
        talk.recorder.recordings.first { it == 1 }
        talk.voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        assertEquals(1, talk.starts)
        // Recording: the press sends it.
        assertTrue(press())
        talk.socket.submits.first { it.size == 1 }
        talk.socket.reply("Dimming.")
        talk.voice.chat.first { it.phase == VoicePhase.Ready }
        // Ready: the press records the next request.
        assertTrue(press())
        talk.recorder.recordings.first { it == 2 }
        talk.voice.chat.first { it.phase == VoicePhase.Listening }
        // Not heard: the press sends it all the same, once; only End drops a recording.
        assertFalse(talk.voice.chat.value.hearing)
        assertTrue(press())
        talk.socket.submits.first { it.size == 2 }
        assertEquals(0, talk.recorder.dropped.value)
        talk.socket.reply("Done.")
        talk.voice.chat.first { it.phase == VoicePhase.Ready }
        assertEquals(2, talk.socket.submits.value.size)
        assertEquals(2, talk.gateway.paths.count { it == "/api/audio/transcribe" })
        assertEquals(1, talk.starts)
        talk.voice.stopChat()
    }

    @Test
    fun oneDownItsRepeatsAndItsUpAreOnePress() = runTest {
        val talk = talk()
        // The down, the same down told again, a repeat while held, then the up.
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 500, device = 7))
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 500, device = 7))
        assertTrue(VoiceButton.press(down = true, repeat = 1, downTime = 500, device = 7))
        assertTrue(VoiceButton.press(down = false, repeat = 0, downTime = 500, device = 7))
        talk.recorder.recordings.first { it == 1 }
        talk.voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        advanceTimeBy(5_000L)
        testScheduler.runCurrent()
        // Started once and not sent: a second action would have been Send.
        assertEquals(1, talk.starts)
        assertEquals(1, talk.recorder.recordings.value)
        assertEquals(0, talk.recorder.finishes.value)
        assertTrue(talk.socket.submits.value.isEmpty())
        // The next press, which went down later, is its own: it sends.
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 900, device = 7))
        talk.socket.submits.first { it.size == 1 }
        assertEquals(1, talk.recorder.finishes.value)
        talk.voice.stopChat()
    }

    @Test
    fun whileTalkIsBusyAPressIsTakenAndChangesNothing() = runTest {
        val talk = talk()
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 100, device = 7))
        talk.voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 200, device = 7))
        talk.socket.submits.first { it.size == 1 }
        talk.voice.chat.first { it.phase == VoicePhase.Thinking }
        // The reply is on its way: the press is Talk's, so music doesn't start over it, and it neither ends nor records.
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 300, device = 7))
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Thinking, talk.voice.chat.value.phase)
        assertEquals(1, talk.recorder.recordings.value)
        assertEquals(1, talk.socket.submits.value.size)
        talk.socket.reply("Dimming.")
        talk.voice.chat.first { it.phase == VoicePhase.Ready }
        assertEquals(1, talk.starts)
        talk.voice.stopChat()
    }

    @Test
    fun aChatNotInFrontLetsThePressGo() = runTest {
        val talk = talk()
        VoiceButton.resumed(this, false)
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 100, device = 7))
        assertFalse(VoiceButton.press(down = false, repeat = 0, downTime = 100, device = 7))
        advanceTimeBy(5_000L)
        testScheduler.runCurrent()
        assertEquals(0, talk.starts)
        assertEquals(0, talk.recorder.recordings.value)
        assertEquals(VoicePhase.Off, talk.voice.chat.value.phase)

        // In front again, Talk at Ready; then paused (a dialog over it, another window): the press isn't Talk's.
        VoiceButton.resumed(this, true)
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 200, device = 7))
        talk.voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        assertTrue(VoiceButton.press(down = true, repeat = 0, downTime = 300, device = 7))
        talk.socket.submits.first { it.size == 1 }
        talk.socket.reply("Dimming.")
        talk.voice.chat.first { it.phase == VoicePhase.Ready }
        VoiceButton.resumed(this, false)
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 400, device = 7))
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Ready, talk.voice.chat.value.phase)
        assertEquals(1, talk.recorder.recordings.value)

        // Unbound (the chat screen left): nothing is Talk's.
        VoiceButton.resumed(this, true)
        VoiceButton.unbind(this)
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 500, device = 7))
        assertEquals(1, talk.recorder.recordings.value)
        talk.voice.stopChat()
    }

    @Test
    fun withPhoneLiveOnThePressStartsNothing() = runTest {
        // The chat's Voice button would open a live call, not Talk: the button keeps doing what it did.
        val talk = talk(startsTalk = false)
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 100, device = 7))
        advanceTimeBy(5_000L)
        testScheduler.runCurrent()
        assertEquals(0, talk.starts)
        assertEquals(VoicePhase.Off, talk.voice.chat.value.phase)
        assertTrue(talk.gateway.paths.none { it.startsWith("/api/audio/") })
    }

    @Test
    fun aChainedVoiceChatKeepsTheButton() = runTest {
        // A voice chat that isn't Talk (Call Hermes, the desktop's): the press isn't Talk's to send or end.
        val talk = talk(mode = VoiceMode.Stock)
        talk.voice.startChat(talk.session, TalkFixtures.gateway, "rin", mode = VoiceMode.Stock)
        talk.voice.chat.first { it.phase == VoicePhase.Listening }
        assertFalse(talk.voice.chat.value.manual)
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 100, device = 7))
        testScheduler.runCurrent()
        assertEquals(0, talk.recorder.finishes.value)
        assertEquals(VoicePhase.Listening, talk.voice.chat.value.phase)
        assertEquals(0, talk.starts)
        talk.voice.stopChat()
    }

    @Test
    fun dictationKeepsTheButton() = runTest {
        val talk = talk()
        talk.voice.startDictation(TalkFixtures.gateway, "rin") {}
        talk.voice.dictation.first { it.recording }
        assertFalse(VoiceButton.press(down = true, repeat = 0, downTime = 100, device = 7))
        testScheduler.runCurrent()
        assertEquals(0, talk.starts)
        assertEquals(VoicePhase.Off, talk.voice.chat.value.phase)
        assertTrue(talk.voice.dictation.value.recording)
        talk.voice.cancelDictation()
    }

    @Test
    fun aPressTable() {
        val talk = VoiceChatState(manual = true)
        assertEquals(VoicePress.Start, voicePress(VoiceChatState(), canStart = true))
        assertEquals(VoicePress.None, voicePress(VoiceChatState(), canStart = false))
        assertEquals(VoicePress.Record, voicePress(talk.copy(phase = VoicePhase.Ready), canStart = true))
        assertEquals(VoicePress.Send, voicePress(talk.copy(phase = VoicePhase.Listening, hearing = true), canStart = true))
        // Recording, heard or not: the press sends.
        assertEquals(VoicePress.Send, voicePress(talk.copy(phase = VoicePhase.Listening), canStart = true))
        assertEquals(VoicePress.Wait, voicePress(talk.copy(phase = VoicePhase.Connecting), canStart = true))
        assertEquals(VoicePress.Wait, voicePress(talk.copy(phase = VoicePhase.Transcribing), canStart = true))
        assertEquals(VoicePress.Wait, voicePress(talk.copy(phase = VoicePhase.Thinking), canStart = true))
        assertEquals(VoicePress.Wait, voicePress(talk.copy(phase = VoicePhase.Speaking), canStart = true))
        // Not Talk: a live call and the chained chat keep their keys.
        assertEquals(VoicePress.None, voicePress(VoiceChatState(VoicePhase.Listening, live = true), canStart = true))
        assertEquals(VoicePress.None, voicePress(VoiceChatState(VoicePhase.Speaking, live = true), canStart = true))
        assertEquals(VoicePress.None, voicePress(VoiceChatState(VoicePhase.Listening, hearing = true), canStart = true))
        assertEquals(VoicePress.None, voicePress(VoiceChatState(VoicePhase.Thinking), canStart = true))
    }
}
