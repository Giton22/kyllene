package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.settings.AppSettings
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Talk (Phone Live off) on the real [VoiceController] and a real chat on a gateway socket: recorded until it's
 * sent or dropped, sent once, its own final read once (also when it comes long after the person left the app), then
 * Ready with the microphone shut. End, Stop and leaving retire a reply still to come: it's never read later.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ManualTalkTest {
    private class Talk(val voice: VoiceController, val socket: Socket, val gateway: Gateway, val recorder: Recorder, val player: Player, val keepAlive: KeepAlive)

    private suspend fun TestScope.talk(
        recorder: Recorder = Recorder(),
        live: Boolean = false,
        start: VoiceMode = VoiceMode.Manual,
        transcript: String = "Turn the lights down",
    ): Talk {
        val gateway = Gateway(live, transcript)
        val socket = Socket()
        val session = talkSession(gateway, socket)
        val player = Player()
        val keepAlive = KeepAlive()
        val voice = VoiceController(gateway.audio, recorder, player, backgroundScope, backgroundScope, keepAlive = keepAlive, speechStreams = { _, _ -> null }, liveCalls = LiveCalls { null })
        voice.startChat(session, TalkFixtures.gateway, "rin", mode = start)
        return Talk(voice, socket, gateway, recorder, player, keepAlive)
    }

    /** One request: recorded until Send, sent once, its reply read, then Ready. */
    private suspend fun Talk.request(reply: String = "Dimming.") {
        val before = socket.submits.value.size
        voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        voice.sendNow()
        socket.submits.first { it.size == before + 1 }
        socket.reply(reply)
        voice.chat.first { it.phase == VoicePhase.Ready }
    }

    /** Sent, and the gateway's turn has started: Hermes is at work on it. */
    private suspend fun Talk.sentAndWorking() {
        voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        voice.sendNow()
        socket.submits.first { it.size == 1 }
        socket.event("message.start")
        voice.chat.first { it.phase == VoicePhase.Thinking }
    }

    @Test
    fun aRecordingGoesOnUntilSentThenTheReplyIsReadAndItWaitsReady() = runTest {
        val talk = talk()
        talk.recorder.recordings.first { it == 1 }
        // No pause, silence or limit ends it: it's the one recording, still under way, ten minutes on.
        assertEquals(MANUAL_TALK, talk.recorder.activities.single())
        assertEquals(Long.MAX_VALUE, MANUAL_TALK.silenceMs)
        assertEquals(0L, MANUAL_TALK.idleMs)
        assertEquals(Long.MAX_VALUE, MANUAL_TALK.maxMs)
        advanceTimeBy(10 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Listening, talk.voice.chat.value.phase)
        assertTrue(talk.voice.chat.value.manual)
        assertTrue(talk.socket.submits.value.isEmpty(), "sent before Send")

        talk.request()
        assertEquals(1, talk.socket.submits.value.size)
        assertTrue("Turn the lights down" in talk.socket.submits.value.single())
        assertEquals(listOf("Dimming."), talk.gateway.speakBodies.value)
        // Ready: nothing records on its own, however long it waits.
        advanceTimeBy(10 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Ready, talk.voice.chat.value.phase)
        assertEquals(1, talk.recorder.recordings.value)
        // Nothing listened over the reply, talk-over on or not: one recording, the one asked for.
        assertFalse("/api/config" in talk.gateway.paths)
        assertFalse("/api/audio/voice-live/status" in talk.gateway.paths, "Talk asked about a live call")
        talk.voice.end()
    }

    @Test
    fun aFinalThatComesLongAfterLeavingTheAppIsReadOnceThenTheChatEnds() = runTest {
        val talk = talk()
        talk.sentAndWorking()
        // The person leaves; the call service holds the chat up, as it does a call.
        talk.voice.onBackground()
        advanceTimeBy(30 * 60_000L)
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Thinking, talk.voice.chat.value.phase, "the request was dropped on leaving")
        assertTrue(talk.gateway.speakBodies.value.isEmpty())

        // Hermes finishes half an hour later, and the gateway tells the same end twice (a replay).
        talk.socket.event("message.delta", """{"text":"Working on the report"}""")
        talk.socket.complete("The report is ready.")
        talk.socket.complete("The report is ready.")
        talk.voice.chat.first { it.phase == VoicePhase.Off }
        testScheduler.runCurrent()
        assertEquals(listOf("The report is ready."), talk.gateway.speakBodies.value, "read once, its own final only")
        assertEquals(1, talk.keepAlive.releases, "the call service was let go once it was read")
        // A later end of the same turn starts nothing.
        talk.socket.complete("The report is ready.")
        advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertEquals(1, talk.gateway.speakBodies.value.size)
    }

    @Test
    fun endWhileHermesWorksLetsTheTurnGoOnButItsLateFinalIsNeverRead() = runTest {
        val talk = talk()
        talk.sentAndWorking()

        talk.voice.end()
        talk.voice.chat.first { it.phase == VoicePhase.Ready }
        testScheduler.runCurrent()
        assertFalse("session.interrupt" in talk.socket.methods, "End stopped Hermes's turn")
        // The dropped request's final comes later: retired, it isn't read.
        talk.socket.complete("Late reply.")
        advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertTrue(talk.gateway.speakBodies.value.isEmpty(), "a dropped request's final was read")
        assertEquals(VoicePhase.Ready, talk.voice.chat.value.phase)
        // The next press records the next request, and only its own final is read.
        talk.voice.talk()
        talk.recorder.recordings.first { it == 2 }
        talk.request("Next reply.")
        assertEquals(listOf("Next reply."), talk.gateway.speakBodies.value)
        talk.voice.stopChat()
    }

    @Test
    fun stoppingTheChatWhileHermesWorksNeverReadsItsFinalLater() = runTest {
        val talk = talk()
        talk.sentAndWorking()
        talk.voice.stopChat()
        talk.voice.chat.first { it.phase == VoicePhase.Off }
        talk.socket.complete("Late reply.")
        advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertTrue(talk.gateway.speakBodies.value.isEmpty())
        assertEquals(VoicePhase.Off, talk.voice.chat.value.phase)
    }

    @Test
    fun endDropsTheRecordingUnsentAndEndAtReadyClosesTheChat() = runTest {
        val talk = talk()
        talk.request()
        talk.voice.talk()
        talk.recorder.recordings.first { it == 2 }
        talk.voice.chat.first { it.phase == VoicePhase.Listening }

        talk.voice.end()
        talk.voice.chat.first { it.phase == VoicePhase.Ready }
        assertEquals(1, talk.recorder.dropped.value)
        advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertEquals(1, talk.socket.submits.value.size, "a dropped recording was sent")
        assertEquals(2, talk.recorder.recordings.value)

        talk.voice.end()
        talk.voice.chat.first { it.phase == VoicePhase.Off }
        assertEquals(null, talk.voice.chat.value.error)
    }

    @Test
    fun readyOutOfSightEndsTheChatAndLetsTheServiceGo() = runTest {
        val talk = talk()
        talk.request()
        talk.voice.onBackground()
        talk.voice.chat.first { it.phase == VoicePhase.Off }
        assertEquals(1, talk.keepAlive.releases, "the microphone service wasn't let go")
    }

    @Test
    fun backInSightTheChatStaysReady() = runTest {
        val talk = talk()
        talk.voice.chat.first { it.hearing }
        talk.voice.onBackground()
        talk.voice.onForeground()
        talk.request()
        testScheduler.runCurrent()
        assertEquals(VoicePhase.Ready, talk.voice.chat.value.phase)
        talk.voice.stopChat()
    }

    @Test
    fun phoneLiveOnIsALiveCallOrItsReasonNeverTalk() = runTest {
        // The gateway's profile isn't on GPT-Live: no call, and no chained chat in its place.
        val talk = talk(start = VoiceMode.Live)
        talk.voice.chat.first { it.phase == VoicePhase.Off && it.error != null }
        testScheduler.runCurrent()
        assertNotNull(talk.voice.chat.value.error)
        assertEquals(0, talk.recorder.recordings.value)
        assertTrue(talk.socket.submits.value.isEmpty())
        assertTrue("/api/audio/voice-live/status" in talk.gateway.paths)
    }

    @Test
    fun sendIsOfferedFromTheRecordingsStartAndSendsAQuietOneExactlyOnce() = runTest {
        val talk = talk(Recorder(hears = { false }))
        talk.recorder.recordings.first { it == 1 }
        val recording = talk.voice.chat.first { it.phase == VoicePhase.Listening }
        assertFalse(recording.hearing)
        assertTrue(canSendNow(recording))
        assertEquals(VoiceHint.TapSend, hint(recording))
        advanceTimeBy(5 * 60_000L)
        testScheduler.runCurrent()
        assertTrue(talk.socket.submits.value.isEmpty())

        talk.voice.sendNow()
        // A second tap while it's written down sends nothing more.
        talk.voice.sendNow()
        talk.socket.submits.first { it.size == 1 }
        talk.socket.reply("Dimming.")
        talk.voice.chat.first { it.phase == VoicePhase.Ready }
        testScheduler.runCurrent()
        assertEquals(1, talk.socket.submits.value.size)
        assertEquals(1, talk.gateway.paths.count { it == "/api/audio/transcribe" })
        assertEquals(1, talk.recorder.recordings.value)
        assertEquals(0, talk.recorder.dropped.value)
        talk.voice.stopChat()
    }

    @Test
    fun anEmptyTranscriptIsReadyAgainWithNothingSent() = runTest {
        val talk = talk(Recorder(hears = { false }), transcript = "")
        talk.recorder.recordings.first { it == 1 }
        talk.voice.chat.first { it.phase == VoicePhase.Listening }
        talk.voice.sendNow()
        val ready = talk.voice.chat.first { it.phase == VoicePhase.Ready }
        testScheduler.runCurrent()
        assertTrue(talk.socket.submits.value.isEmpty(), "a request was made up from nothing")
        assertNotNull(ready.error, "it didn't say it caught nothing")
        talk.voice.stopChat()
    }

    @Test
    fun endStillDropsAQuietRecordingUnsent() = runTest {
        val talk = talk(Recorder(hears = { false }))
        talk.recorder.recordings.first { it == 1 }
        talk.voice.chat.first { it.phase == VoicePhase.Listening }
        talk.voice.end()
        talk.voice.chat.first { it.phase == VoicePhase.Ready }
        testScheduler.runCurrent()
        assertEquals(1, talk.recorder.dropped.value)
        assertEquals(0, talk.recorder.finishes.value)
        assertFalse("/api/audio/transcribe" in talk.gateway.paths)
        assertTrue(talk.socket.submits.value.isEmpty())
        talk.voice.stopChat()
    }

    @Test
    fun phoneLiveStartsOffAndPicksTheMode() {
        assertFalse(AppSettings().phoneLive)
        assertEquals(VoiceMode.Manual, phoneVoiceMode(phoneLive = false))
        assertEquals(VoiceMode.Live, phoneVoiceMode(phoneLive = true))
    }
}
