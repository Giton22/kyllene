package dev.hermeskotlin.ui.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.voice.AndroidSpeechPlayer
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.ui.voice.TalkFixtures.Gateway
import dev.hermeskotlin.ui.voice.TalkFixtures.KeepAlive
import dev.hermeskotlin.ui.voice.TalkFixtures.Player
import dev.hermeskotlin.ui.voice.TalkFixtures.Recorder
import dev.hermeskotlin.ui.voice.TalkFixtures.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowMediaPlayer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * [LatestVoiceReplies] on the real [AndroidSpeechPlayer] (Robolectric's MediaPlayer, which gets ready only when the test
 * says): where its clip would first make sound. Handed to the player is not started: the clip is written out and made
 * ready on its own time ("prepared" callback), and a hold keeps a ready clip waiting. Text sent in either gap starts
 * no automatic reading afterwards; a clip already sounding plays on. The stock player is unchanged: its clip starts
 * when ready, and when a hold is let go. Robolectric's player, not a device: nothing here is audible.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidLateReadStartTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
    private val clips = CopyOnWriteArrayList<ShadowMediaPlayer>()
    private val outcomes = MutableStateFlow<List<LatestVoiceReplies.Outcome>>(emptyList())

    @Before fun setUp() {
        shadowOf(manager).setOutputDevices(listOf(speaker))
        shadowOf(manager).setAvailableCommunicationDevices(listOf(speaker))
        // Every clip gets ready only when the test says so, and lasts long enough not to finish by itself.
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(600_000, -1) }
        ShadowMediaPlayer.setCreateListener { _, shadow -> clips += shadow }
    }

    @After fun tearDown() = ShadowMediaPlayer.resetStaticState()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private class Rig(val session: ChatSession, val voice: VoiceController, val socket: Socket, val reader: LatestVoiceReplies, val player: AndroidSpeechPlayer)

    /** Talk (its own replies on a fake player) and the reader on the real Android player, as the app has them. */
    private suspend fun TestScope.rig(): Rig {
        val gateway = Gateway()
        val socket = Socket()
        val session = talkSession(gateway, socket)
        val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        backgroundScope.coroutineContext[Job]!!.invokeOnCompletion { readerScope.cancel() }
        val player = AndroidSpeechPlayer(context)
        val reader = LatestVoiceReplies(gateway.audio, player, readerScope, enabled = { true }, account = { "acct-A" },
            onOutcome = { outcomes.value = outcomes.value + it })
        val voice = VoiceController(
            gateway.audio, Recorder(), Player(), backgroundScope, backgroundScope, keepAlive = KeepAlive(),
            speechStreams = { _, _ -> null }, liveCalls = LiveCalls { null }, latestVoiceReplies = reader,
        )
        voice.startChat(session, TalkFixtures.gateway, "rin", mode = VoiceMode.Manual)
        return Rig(session, voice, socket, reader, player)
    }

    /** A Talk request and its own final; then the person leaves the app. */
    private suspend fun Rig.speakAndLeave() {
        voice.chat.first { it.phase == VoicePhase.Listening && it.hearing }
        val before = socket.submits.value.size
        voice.sendNow()
        socket.submits.first { it.size == before + 1 }
        socket.event("message.start")
        socket.complete("Set.")
        voice.chat.first { it.phase == VoicePhase.Ready }
        voice.onBackground()
        voice.chat.first { it.phase == VoicePhase.Off }
    }

    private suspend fun Rig.talkAgain() {
        voice.onForeground()
        voice.startChat(session, TalkFixtures.gateway, "rin", mode = VoiceMode.Manual)
        speakAndLeave()
    }

    private fun Rig.wake(text: String) {
        socket.event("message.start", """{"display_kind":"process_complete","display_text":"Process finished","text":"x"}""")
        socket.event("message.complete", """{"text":${JsonPrimitive(text)},"status":"complete"}""")
    }

    /** Waits in real time (the reader and player run on real threads), idling the main looper meanwhile. */
    private suspend fun until(what: String, condition: () -> Boolean) {
        repeat(1_000) {
            idle()
            if (condition()) return
            withContext(Dispatchers.Default) { delay(10) }
        }
        error("Timed out waiting for $what")
    }

    /** The reader's clip handed to the player: made, and getting ready, not yet sounding. */
    private suspend fun preparing(made: Int): ShadowMediaPlayer {
        until("a clip handed to the player") { clips.size > made && clips.last().state == ShadowMediaPlayer.State.PREPARING }
        return clips.last()
    }

    private suspend fun quiet() {
        repeat(30) {
            idle()
            withContext(Dispatchers.Default) { delay(10) }
        }
    }

    @Test
    fun textSentWhileALateReadsClipGetsReadyNeverStartsItAndAFreshVoiceRequestStartsAgain() = runTest {
        val r = rig()
        r.speakAndLeave()
        assertTrue(clips.isEmpty())
        r.wake("15 minutes have passed.")
        // Handed to the player (entered play), and not sounding yet.
        val clip = preparing(0)

        r.reader.textInput()
        clip.invokePreparedListener()
        idle()
        quiet()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state, "a late reading started after the text")
        assertTrue(LatestVoiceReplies.Outcome.Phone !in outcomes.value, "outcomes: ${outcomes.value}")

        // A later voice request: its later final starts as soon as it's ready.
        r.talkAgain()
        val made = clips.size
        r.wake("The build finished.")
        val next = preparing(made)
        next.invokePreparedListener()
        idle()
        assertEquals(ShadowMediaPlayer.State.STARTED, next.state)
    }

    @Test
    fun textSentWhileALateReadsReadyClipIsHeldNeverStartsItWhenLetGo() = runTest {
        val r = rig()
        r.speakAndLeave()
        // Another voice holds the player (talk-over): a clip that gets ready waits.
        r.player.hold(true)
        r.wake("15 minutes have passed.")
        val clip = preparing(0)
        clip.invokePreparedListener()
        idle()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state, "held: ready but waiting")

        r.reader.textInput()
        r.player.hold(false)
        idle()
        quiet()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state, "let go after the text, a late reading started")
        assertTrue(LatestVoiceReplies.Outcome.Phone !in outcomes.value, "outcomes: ${outcomes.value}")
    }

    @Test
    fun aLateReadingAlreadySoundingPlaysOnAfterTextAndAHoldLetGoResumesIt() = runTest {
        val r = rig()
        r.speakAndLeave()
        r.wake("15 minutes have passed.")
        val clip = preparing(0)
        clip.invokePreparedListener()
        idle()
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state)

        // Text doesn't stop what's already sounding.
        r.reader.textInput()
        quiet()
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state)
        // Held and let go: it goes on from where it was.
        r.player.hold(true)
        assertEquals(ShadowMediaPlayer.State.PAUSED, clip.state)
        r.player.hold(false)
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state)
    }

    @Test
    fun theStockPlayerStillStartsItsClipWhenReadyAndWhenLetGoWhateverTextWasSent() = runTest {
        val r = rig()
        r.speakAndLeave()
        val wav = SpokenAudio(ByteArray(64), "audio/wav")
        // Read aloud, Talk and Live play through play(): text taken for sending changes nothing there.
        val first = backgroundScope.launch(Dispatchers.Default) { r.player.play(wav) }
        val ready = preparing(0)
        r.reader.textInput()
        ready.invokePreparedListener()
        idle()
        assertEquals(ShadowMediaPlayer.State.STARTED, ready.state)
        first.cancel()

        r.player.hold(true)
        val made = clips.size
        val second = backgroundScope.launch(Dispatchers.Default) { r.player.play(wav) }
        val held = preparing(made)
        held.invokePreparedListener()
        idle()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, held.state)
        r.reader.textInput()
        r.player.hold(false)
        assertEquals(ShadowMediaPlayer.State.STARTED, held.state)
        second.cancel()
    }
}
