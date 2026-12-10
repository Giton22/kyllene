package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.SpeechStreams
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.ui.JvmOnly
import dev.hermeskotlin.ui.voice.WakeFixtures.Gateway
import dev.hermeskotlin.ui.voice.WakeFixtures.KeepAlive
import dev.hermeskotlin.ui.voice.WakeFixtures.Player
import dev.hermeskotlin.ui.voice.WakeFixtures.Recorder
import dev.hermeskotlin.ui.voice.WakeFixtures.Socket
import dev.hermeskotlin.wearlink.WAKE_IDLE_MS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The phone's wake phrase on the real [VoiceController], through [WakeTarget.wake] as the app calls it. A chat the
 * wake phrase starts is one request: recorded until its own quiet spell, answered aloud, and over, with the microphone
 * opened for nothing else. Anything else that comes up ends it too. A chat started by hand goes on as ever.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WakeChatTest {
    @BeforeTest fun clean() = WakeTarget.reset()
    @AfterTest fun cleanUp() = WakeTarget.reset()

    private fun wakeActivity(ms: Long) = VoiceActivity(silenceMs = ms, idleMs = WAKE_IDLE_MS, maxMs = Long.MAX_VALUE)

    private class Chat(
        val voice: VoiceController,
        val recorder: Recorder,
        val socket: Socket,
        val gateway: Gateway,
        val player: Player,
        val keepAlive: KeepAlive,
        val session: ChatSession,
        val connection: GatewayConnection,
    )

    private suspend fun TestScope.chat(
        recorder: Recorder = Recorder(),
        gateway: Gateway = Gateway(backgroundScope),
        ownsKeepAlive: Boolean = false,
        beforeWakeCapture: (() -> Boolean)? = null,
        beforeWakePrompt: (() -> Boolean)? = null,
        onWakePromptSent: () -> Unit = {},
        deviceLock: DeviceLock = DeviceLock.None,
        liveCalls: LiveCalls = LiveCalls { null },
        authority: Boolean = false,
        speechStreams: SpeechStreams = SpeechStreams { _, _ -> null },
    ): Chat {
        val socket = Socket(authority)
        lateinit var connection: GatewayConnection
        val session = wakeSession(gateway, socket) { connection = it }
        val player = Player()
        val keepAlive = KeepAlive()
        val voice = VoiceController(
            gateway.audio, recorder, player, backgroundScope, backgroundScope,
            keepAlive = keepAlive, speechStreams = speechStreams, deviceLock = deviceLock, liveCalls = liveCalls,
            ownsKeepAlive = ownsKeepAlive, beforeWakeCapture = beforeWakeCapture, beforeWakePrompt = beforeWakePrompt,
            onWakePromptSent = onWakePromptSent,
        )
        return Chat(voice, recorder, socket, gateway, player, keepAlive, session, connection)
    }

    private fun Chat.start(wakeEndMs: Int? = null) = voice.startChat(session, WakeFixtures.gateway, "rin", wakeEndMs = wakeEndMs)

    private suspend fun Chat.off() = voice.chat.first { it.phase == VoicePhase.Off }

    /** A wake chat that has recorded its request and sent it. */
    private suspend fun Chat.sent(wakeEndMs: Int = 2_000) {
        start(wakeEndMs)
        recorder.recordings.first { it == 1 }
        recorder.finish()
        socket.submits.first { it.size == 1 }
    }

    private fun TestScope.later() {
        testScheduler.advanceTimeBy(60_000)
        testScheduler.runCurrent()
    }

    @Test
    fun aWakeStartIsOneRequestAnsweredAloudAndOver() = runTest(timeout = 10.seconds) {
        val c = chat()
        WakeTarget.bind(this, c.voice) { ms -> c.start(ms) }
        // No chat in front: nothing takes the wake phrase.
        assertFalse(WakeTarget.wake(1_500))
        assertFalse(WakeTarget.canWake)
        WakeTarget.resumed(this, true)
        assertTrue(WakeTarget.canWake)
        assertFalse(VoiceMedia.busyNow())

        // Heard with no voice on: the chat starts, and its recording ends on 1.5 s of quiet and no sooner.
        assertTrue(WakeTarget.wake(1_500))
        c.recorder.recordings.first { it == 1 }
        assertEquals(wakeActivity(1_500), c.recorder.activities.last())
        c.voice.chat.first { it.phase == VoicePhase.Listening }
        assertTrue(VoiceMedia.busyNow(), "recording holds the microphone")
        // While it records, the wake phrase has nothing to take.
        assertFalse(WakeTarget.wake(2_000))

        // The quiet spell ends it: sent, answered aloud, and the chat is over. Nothing records after, over the reply either.
        c.recorder.finish()
        c.socket.submits.first { it.size == 1 }
        c.socket.reply("Done.")
        c.off()
        later()
        assertEquals(listOf("Done."), c.gateway.speakBodies.value)
        assertEquals(1, c.player.played.value, "the reply was played")
        assertEquals(1, c.recorder.recordings.value)
        assertEquals(0, c.recorder.listensOver.value, "nothing listens over the reply")
        assertTrue(c.player.routes.isEmpty(), "and so no call audio is taken for it")
        assertNull(c.voice.chat.value.error)
        assertEquals(1, c.keepAlive.releases)
        assertFalse(VoiceMedia.busyNow(), "the microphone and the speaker are free again")

        // The wake phrase again: the next request, a chat of its own, on the setting's quiet spell.
        assertTrue(WakeTarget.wake(3_000))
        c.recorder.recordings.first { it == 2 }
        assertEquals(wakeActivity(3_000), c.recorder.activities.last())
        c.voice.stopChat()
        c.off()
        assertEquals(1, c.socket.submits.value.size)
    }

    @Test
    fun withNothingSaidNothingIsSentAndTheChatIsOver() = runTest(timeout = 10.seconds) {
        val c = chat(Recorder(hears = { false }, keeps = false))
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        // The recorder gives up, as it does when nobody speaks.
        c.recorder.finish()
        c.off()
        later()
        assertTrue(c.socket.submits.value.isEmpty())
        assertEquals(1, c.recorder.recordings.value)
        assertNull(c.voice.chat.value.error)
        assertFalse("/api/audio/transcribe" in c.gateway.paths)
    }

    @Test
    fun aQuestionItsTurnAsksIsLeftInTheChatAndNotAskedAloud() = runTest(timeout = 10.seconds) {
        val c = chat()
        c.sent()
        c.socket.event("message.start")
        c.socket.event("clarify.request", """{"prompt_id":"prm-1","question":"Which room?"}""")
        // A by-hand chat asks it aloud and listens; this one can't take the answer, so it doesn't ask for one.
        c.off()
        later()
        assertTrue(c.gateway.speakBodies.value.isEmpty())
        assertEquals(1, c.recorder.recordings.value)
        assertEquals(listOf("prm-1"), c.session.state.value.inputRequests.map { it.id })
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun sentIntoATurnAlreadyRunningItsReplyIsNotRead() = runTest(timeout = 10.seconds) {
        val c = chat()
        // The agent is at work on a typed prompt: what comes next can't be told from that turn's.
        assertTrue(c.session.send("Typed first"))
        c.socket.event("message.start")
        c.session.state.first { it.running }
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        c.recorder.finish()
        c.socket.submits.first { it.size == 2 }
        c.off()
        c.socket.reply("For the typed one.")
        later()
        assertTrue(c.gateway.speakBodies.value.isEmpty())
        assertEquals(1, c.recorder.recordings.value)
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun onTheSessionAuthorityItsOwnTurnsReplyIsReadAloud() = runTest(timeout = 10.seconds) {
        val c = chat(authority = true)
        c.sent()
        c.socket.reply("Done.", admission = "adm-1")
        c.off()
        later()
        assertEquals(listOf("Done."), c.gateway.speakBodies.value)
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun aTurnStartingWhileItsOwnReplyPlaysDoesntCutItOff() = runTest(timeout = 10.seconds) {
        val c = chat(authority = true)
        c.player.hold = CompletableDeferred()
        c.sent()
        c.socket.reply("Mine.", admission = "adm-1")
        c.player.played.first { it == 1 }
        // Another client's prompt starts its turn while this reply plays: that turn comes after this one's.
        c.socket.event("message.start", admission = "adm-other")
        testScheduler.runCurrent()
        c.player.hold?.complete(Unit)
        c.off()
        later()
        assertEquals(listOf("Mine."), c.gateway.speakBodies.value)
        assertEquals(1, c.player.completed.value, "its own reply played to its end")
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun itsOwnReplyOverBeforeALaterTurnStartsIsStillReadAloud() = runTest(timeout = 10.seconds) {
        val opening = CompletableDeferred<Unit>()
        // The speech socket is still opening while its own turn ends and another client's starts after it.
        val c = chat(authority = true, speechStreams = { _, _ -> opening.await(); null })
        c.sent()
        c.socket.reply("Mine.", admission = "adm-1")
        testScheduler.runCurrent()
        c.socket.reply("Theirs.", admission = "adm-other")
        testScheduler.runCurrent()
        opening.complete(Unit)
        c.off()
        later()
        assertEquals(listOf("Mine."), c.gateway.speakBodies.value, "its own whole reply is read, not the later turn's, nor nothing")
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun anotherTurnStartingAfterItWentOutIsNotReadAsItsReply() = runTest(timeout = 10.seconds) {
        val c = chat(authority = true)
        c.sent()
        // Another client's prompt reached the gateway first: that turn starts after this one went out, and its words
        // come below this request. They aren't this request's reply, so nothing is read and the chat is over.
        c.socket.reply("Theirs.", admission = "adm-other")
        c.off()
        c.socket.reply("Mine.", admission = "adm-1")
        later()
        assertTrue(c.gateway.speakBodies.value.isEmpty())
        assertEquals(0, c.player.played.value)
        assertEquals(1, c.recorder.recordings.value)
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    @JvmOnly // The line that points at the chat comes from the catalogue, which the Android host tests don't have.
    fun somethingToTypeIsPointedAtAndTheChatIsOver() = runTest(timeout = 10.seconds) {
        val c = chat()
        c.sent()
        c.socket.event("message.start")
        c.socket.push("""{"jsonrpc":"2.0","id":"srq-1","method":"sudo","params":{"session_id":"rt9","command":"apt upgrade"}}""")
        // A by-hand chat would wait here until it's typed; this one says where it went and ends.
        c.off()
        later()
        assertEquals(listOf("Hermes needs something typed in the chat to go on."), c.gateway.speakBodies.value)
        assertEquals(1, c.recorder.recordings.value)
        assertEquals(listOf("srq-1"), c.session.state.value.inputRequests.map { it.id })
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun withAQuestionAlreadyWaitingItStartsNothing() = runTest(timeout = 10.seconds) {
        val c = chat()
        // The chat waits on an answer from a turn before: the wake phrase's recording must never be taken for it.
        assertTrue(c.session.send("Typed before"))
        c.socket.event("message.start")
        c.socket.event("approval.request", """{"prompt_id":"apr-1","command":"rm -r build","description":"Remove the build folder"}""")
        c.session.state.first { it.inputRequests.isNotEmpty() }
        c.start(2_000)
        c.off()
        later()
        assertEquals(0, c.recorder.recordings.value)
        assertTrue(c.gateway.speakBodies.value.isEmpty())
        assertEquals(1, c.socket.submits.value.size, "only the typed prompt went out")
        assertFalse("approval.respond" in c.socket.methods)
        assertEquals(listOf("apr-1"), c.session.state.value.inputRequests.map { it.id })
    }

    @Test
    fun muteWhileItRecordsEndsItWithNothingSent() = runTest(timeout = 10.seconds) {
        val c = chat()
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        c.voice.chat.first { it.phase == VoicePhase.Listening }
        c.voice.toggleMute()
        // A by-hand chat would wait for Unmute and listen afresh; this one doesn't open the microphone again.
        c.off()
        later()
        assertEquals(1, c.recorder.dropped.value)
        assertEquals(1, c.recorder.recordings.value)
        assertTrue(c.socket.submits.value.isEmpty())
        assertFalse("/api/audio/transcribe" in c.gateway.paths)
    }

    @Test
    fun aRecordingThatCannotBeWrittenDownEndsItWithItsError() = runTest(timeout = 10.seconds) {
        val c = chat(gateway = Gateway(backgroundScope, transcribes = false))
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        c.recorder.finish()
        c.off()
        later()
        assertNotNull(c.voice.chat.value.error)
        assertTrue(c.socket.submits.value.isEmpty())
        assertEquals(1, c.recorder.recordings.value)
    }

    @Test
    fun aPromptTheGatewayTurnsDownEndsItWithItsError() = runTest(timeout = 10.seconds) {
        val c = chat()
        c.socket.refusePrompts = true
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        c.recorder.finish()
        c.off()
        later()
        assertNotNull(c.voice.chat.value.error)
        assertEquals(1, c.recorder.recordings.value)
        assertTrue(c.gateway.speakBodies.value.isEmpty())
    }

    @Test
    fun theLinkItWentOutOnGoneEndsItUnread() = runTest(timeout = 10.seconds) {
        val c = chat()
        // The gateway has the request but hasn't answered when the socket goes: the link is the one noted as the
        // request went out, so nothing that comes back on another is read as its reply.
        c.socket.holdPrompts = true
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        c.recorder.finish()
        c.socket.submits.first { it.size == 1 }
        c.connection.stop()
        c.off()
        later()
        assertTrue(c.gateway.speakBodies.value.isEmpty())
        assertEquals(0, c.player.played.value)
        assertEquals(1, c.recorder.recordings.value)
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun withAnotherPromptStillGoingOutItIsNotSentBehindIt() = runTest(timeout = 10.seconds) {
        val c = chat()
        // A typed prompt the gateway hasn't answered yet: queued behind it, that prompt's reply would be read as this one's.
        c.socket.holdPrompts = true
        val typed = async { c.session.send("Typed first") }
        c.socket.submits.first { it.size == 1 }
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        c.recorder.finish()
        c.off()
        testScheduler.runCurrent()
        assertEquals(1, c.socket.submits.value.size, "only the typed prompt went out")
        assertEquals(listOf("Typed first"), c.session.state.value.messages.filterIsInstance<ChatMessage.User>().map { it.text })
        // Answered before the RPC client's own 30 s would give up on it, the typed prompt is sent as ever.
        c.socket.answerHeld()
        assertTrue(typed.await())
        later()
        assertEquals(1, c.socket.submits.value.size)
        assertTrue(c.gateway.speakBodies.value.isEmpty())
        assertEquals(1, c.recorder.recordings.value)
    }

    @Test
    fun anApprovalAskedOfALockedPhoneIsLeftInTheChat() = runTest(timeout = 10.seconds) {
        var locked = false
        val c = chat(deviceLock = DeviceLock { locked })
        c.sent()
        locked = true
        c.socket.event("message.start")
        c.socket.event("approval.request", """{"prompt_id":"apr-1","command":"rm -r build","description":"Remove the build folder"}""")
        // A by-hand chat says to unlock the phone and waits to ask; this one is over, so it promises nothing.
        c.off()
        later()
        assertTrue(c.gateway.speakBodies.value.isEmpty())
        assertEquals(1, c.recorder.recordings.value)
        assertFalse("approval.respond" in c.socket.methods)
        assertEquals(listOf("apr-1"), c.session.state.value.inputRequests.map { it.id })
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun aLiveProfileWhoseCallCannotBeMadeRecordsOneRequest() = runTest(timeout = 10.seconds) {
        // The profile's voice is a live call, but this device can't make one: the chat's own voice, for one request.
        var asked = 0
        val c = chat(gateway = Gateway(backgroundScope, live = true), liveCalls = LiveCalls { asked++; null })
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        assertEquals(1, asked, "the call was tried first")
        assertEquals(wakeActivity(2_000), c.recorder.activities.single())
        assertFalse(c.voice.chat.value.live)
        c.recorder.finish()
        c.socket.submits.first { it.size == 1 }
        c.socket.reply("Done.")
        c.off()
        assertEquals(1, c.recorder.recordings.value)
    }

    @Test
    fun anOutOfRangeSettingIsUsedInRangeAndNothingCarriesOver() = runTest(timeout = 10.seconds) {
        val c = chat()
        c.start(60_000)
        c.recorder.recordings.first { it == 1 }
        assertEquals(wakeActivity(10_000), c.recorder.activities.single())
        // Ended by hand, and a chat started by hand right behind it, while the first still winds down: as ever.
        c.voice.stopChat()
        c.start()
        c.recorder.recordings.first { it == 2 }
        assertEquals(VoiceActivity(), c.recorder.activities.last())
        c.recorder.finish()
        c.socket.submits.first { it.size == 1 }
        c.socket.reply("Done.")
        c.recorder.recordings.first { it == 3 }
        assertEquals(VoiceActivity(), c.recorder.activities.last())
        c.voice.stopChat()
        c.off()
    }

    @Test
    fun aChatStartedByHandGoesOnAsEver() = runTest(timeout = 10.seconds) {
        val c = chat()
        WakeTarget.bind(this, c.voice) { ms -> c.start(ms) }
        WakeTarget.resumed(this, true)
        c.start()
        c.recorder.recordings.first { it == 1 }
        assertEquals(VoiceActivity(), c.recorder.activities.last())
        // The wake phrase starts nothing over it.
        assertFalse(WakeTarget.wake(2_000))
        c.recorder.finish()
        c.socket.submits.first { it.size == 1 }
        c.socket.reply("Done.")
        // It listens again after the reply, and again after the next.
        c.recorder.recordings.first { it == 2 }
        assertEquals(VoiceActivity(), c.recorder.activities.last())
        assertEquals(listOf(true), c.player.routes, "talk-over has its call audio, as the gateway has it on")
        assertTrue(c.recorder.listensOver.value > 0, "and listened over the reply")
        c.recorder.finish()
        c.socket.submits.first { it.size == 2 }
        c.socket.reply("And done.")
        c.recorder.recordings.first { it == 3 }
        assertEquals(VoicePhase.Listening, c.voice.chat.value.phase)
        c.voice.stopChat()
        c.off()
        // Over, the wake phrase is taken again, for one request.
        assertTrue(WakeTarget.wake(2_000))
        c.recorder.recordings.first { it == 4 }
        assertEquals(wakeActivity(2_000), c.recorder.activities.last())
        c.voice.stopChat()
        c.off()
    }

    @Test
    fun aCaptureRefusedBeforeItOpensRecordsNothing() = runTest(timeout = 10.seconds) {
        val c = chat(beforeWakeCapture = { false })
        c.start(2_000)
        c.voice.chat.first { it.phase != VoicePhase.Off }
        c.off()
        assertEquals(0, c.recorder.recordings.value)
        assertTrue(c.socket.submits.value.isEmpty())
    }

    @Test
    fun aCaptureRevokedWhileItRecordsIsNeitherWrittenDownNorSent() = runTest(timeout = 10.seconds) {
        var allowed = true
        val c = chat(beforeWakeCapture = { allowed })
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        allowed = false
        c.recorder.finish()
        c.off()
        assertFalse("/api/audio/transcribe" in c.gateway.paths)
        assertTrue(c.socket.submits.value.isEmpty())
        assertEquals(1, c.recorder.recordings.value)
    }

    @Test
    fun aRequestRevokedAsItWouldGoOutIsNotSentAndLeavesNoBubble() = runTest(timeout = 10.seconds) {
        var asked = 0
        var gone = 0
        val c = chat(ownsKeepAlive = true, beforeWakePrompt = { asked++; false }, onWakePromptSent = { gone++ })
        c.start(2_000)
        c.recorder.recordings.first { it == 1 }
        c.recorder.finish()
        c.off()
        assertEquals(1, asked)
        assertEquals(0, gone)
        assertTrue("/api/audio/transcribe" in c.gateway.paths)
        assertTrue(c.socket.submits.value.isEmpty())
        assertTrue(c.session.state.value.messages.none { it is ChatMessage.User })
        assertTrue(c.gateway.speakBodies.value.isEmpty())
        assertEquals(1, c.keepAlive.releases)
    }

    @Test
    fun aRequestAllowedAsItGoesOutIsAnsweredAloudAndItsHoldLetGo() = runTest(timeout = 10.seconds) {
        // As the app's owner runs it out of view: the capture checked around the recording, the request as it goes
        // out, and the hold its own to let go.
        var captures = 0
        var prompts = 0
        var gone = 0
        val c = chat(ownsKeepAlive = true, beforeWakeCapture = { captures++; true }, beforeWakePrompt = { prompts++; true }, onWakePromptSent = { gone++ })
        c.sent()
        assertEquals(2, captures, "before the recording opened and after it ended")
        assertEquals(1, prompts)
        assertEquals(1, gone)
        assertEquals(1, c.keepAlive.holds)
        assertEquals(0, c.keepAlive.releases)
        c.socket.reply("Done.")
        c.off()
        assertEquals(listOf("Done."), c.gateway.speakBodies.value)
        assertEquals(1, c.player.played.value)
        assertEquals(1, c.recorder.recordings.value)
        assertEquals(1, c.keepAlive.releases)
        assertEquals(1, prompts)
    }

    @Test
    fun theComposersDictationKeepsTheWakePhraseFromStartingVoice() = runTest(timeout = 10.seconds) {
        val listening = kotlinx.coroutines.CompletableDeferred<Unit>()
        val dictation = object : dev.hermeskotlin.core.voice.DeviceDictation {
            override fun available() = true
            override suspend fun listen(onPartial: (String) -> Unit, onLevel: (Float) -> Unit): String {
                onLevel(0.3f)
                listening.await()
                return "type this"
            }
            override fun finish() { listening.complete(Unit) }
        }
        val recorder = Recorder()
        val gateway = Gateway(backgroundScope)
        wakeSession(gateway, Socket())
        val voice = VoiceController(gateway.audio, recorder, Player(), backgroundScope, backgroundScope, deviceDictation = dictation, keepAlive = KeepAlive(), speechStreams = { _, _ -> null }, liveCalls = LiveCalls { null })
        var wakeStarts = 0
        WakeTarget.bind(this, voice) { wakeStarts++ }
        WakeTarget.resumed(this, true)
        voice.startDictation(WakeFixtures.gateway, null, dev.hermeskotlin.core.settings.DictationEngine.Device) {}
        voice.dictation.first { it.active }
        // The chat's own voice is Off while the composer dictates, but the microphone is taken.
        assertEquals(VoicePhase.Off, voice.chat.value.phase)
        assertTrue(VoiceMedia.busyNow())
        assertFalse(WakeTarget.wake(2_000))
        assertEquals(0, wakeStarts)
        assertEquals(0, recorder.recordings.value)
        voice.finishDictation()
        voice.dictation.first { !it.active }
        assertFalse(VoiceMedia.busyNow())
        assertTrue(WakeTarget.wake(2_000))
        assertEquals(1, wakeStarts)
    }
}
