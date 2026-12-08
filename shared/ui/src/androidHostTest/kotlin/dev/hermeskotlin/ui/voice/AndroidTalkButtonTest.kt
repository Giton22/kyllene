package dev.hermeskotlin.ui.voice

import android.view.KeyEvent
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.ui.voice.TalkFixtures.Gateway
import dev.hermeskotlin.ui.voice.TalkFixtures.KeepAlive
import dev.hermeskotlin.ui.voice.TalkFixtures.Player
import dev.hermeskotlin.ui.voice.TalkFixtures.Recorder
import dev.hermeskotlin.ui.voice.TalkFixtures.Socket
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The earphones' button as the activity in front hands it over ([voiceKeyEvent] from onKeyDown and onKeyUp), with
 * Android's own key events, driving the real [VoiceController].
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidTalkButtonTest {
    @Before fun clean() = VoiceButton.reset()
    @After fun cleanUp() = VoiceButton.reset()

    private fun key(code: Int, action: Int, downTime: Long, repeat: Int = 0, eventTime: Long = downTime, device: Int = 3) =
        KeyEvent(downTime, eventTime, action, code, repeat, 0, device, 0)

    @Test
    fun playPauseAndTheHookAreTheButtonAndOtherKeysAreNot() {
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)) {
            assertTrue(isVoiceKey(code), "key $code")
        }
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE)) {
            assertFalse(isVoiceKey(code), "key $code")
        }
    }

    @Test
    fun aKeyEventIsToldAsItsPressDownOrUpRepeatDownTimeAndDevice() {
        val told = mutableListOf<List<Any>>()
        val press = { down: Boolean, repeat: Int, time: Long, device: Int, fromEventTime: Boolean ->
            told += listOf(down, repeat, time, device, fromEventTime)
            true
        }
        assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 100), press))
        assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 100, repeat = 1, eventTime = 600), press))
        assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_UP, 100, eventTime = 700), press))
        // No down time (an injected key): its own time stands in.
        assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, 0, eventTime = 900), press))
        assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP, 0, eventTime = 910), press))
        assertEquals(
            listOf<List<Any>>(
                listOf(true, 0, 100L, 3, false),
                listOf(true, 1, 100L, 3, false),
                listOf(false, 0, 100L, 3, false),
                listOf(true, 0, 900L, 3, true),
                listOf(false, 0, 910L, 3, true),
            ),
            told,
        )
        // Not the button, or not a down or an up: never told.
        assertFalse(voiceKeyEvent(key(KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.ACTION_DOWN, 1_000), press))
        assertFalse(voiceKeyEvent(key(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 1_100), press))
        assertFalse(voiceKeyEvent(key(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_MULTIPLE, 1_200), press))
        assertEquals(5, told.size)
    }

    @Test
    fun theHookStartsTalkOnceAndTheNextPressSendsIt() = runTest {
        val gateway = Gateway()
        val socket = Socket()
        val session = talkSession(gateway, socket)
        val recorder = Recorder(hears = { false })
        val voice = VoiceController(gateway.audio, recorder, Player(), backgroundScope, backgroundScope, keepAlive = KeepAlive(), speechStreams = { _, _ -> null }, liveCalls = LiveCalls { null })
        var starts = 0
        VoiceButton.bind(this, voice, canStart = { true }) {
            starts++
            voice.startChat(session, TalkFixtures.gateway, "rin", mode = VoiceMode.Manual)
        }
        try {
            // Not in front yet: the key goes on.
            assertFalse(voiceKeyEvent(key(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 50)))
            VoiceButton.resumed(this, true)

            // A wired hook's down, a repeat and its up: Talk starts and records once.
            assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 100)))
            assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 100, repeat = 1, eventTime = 600)))
            assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_UP, 100, eventTime = 700)))
            recorder.recordings.first { it == 1 }
            voice.chat.first { it.phase == VoicePhase.Listening }
            assertEquals(1, starts)
            // Stop isn't the button: the recording goes on.
            assertFalse(voiceKeyEvent(key(KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.ACTION_DOWN, 150)))
            assertEquals(0, recorder.finishes.value)

            // A Bluetooth play/pause, pressed later: sends what was recorded, heard or not, once.
            assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, 200)))
            assertTrue(voiceKeyEvent(key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP, 200, eventTime = 260)))
            socket.submits.first { it.size == 1 }
            assertEquals(1, recorder.finishes.value)
            socket.reply("Dimming.")
            voice.chat.first { it.phase == VoicePhase.Ready }
            assertEquals(1, starts)
            assertEquals(1, recorder.recordings.value)
        } finally {
            voice.stopChat()
        }
    }
}
