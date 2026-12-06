package dev.hermeskotlin.wear

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Looper
import android.speech.RecognizerIntent
import dev.hermeskotlin.wear.assist.HeraldWearAssistSession
import dev.hermeskotlin.wearlink.PhoneReplyStart
import dev.hermeskotlin.wearlink.PhoneReplyStop
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A reply asked for on the phone and handed to the watch ([WearPaths.PHONE_REPLY]) while the watch's own mic is
 * listening: the talk screen's real listen (the step after its phone check), the real [WatchLink] taking or
 * refusing the hand-off, and the real [SpeechOut] on Robolectric's MediaPlayer. While the recognizer, the
 * microphone question or the recording is on (or the assistant's own), the hand-off is refused, so nothing plays
 * over the mic; once that input ends, the next hand-off is taken again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneReplyWhileListeningTest {
    private val home = "https://hermes.example.ts.net"
    private val context = RuntimeEnvironment.getApplication()
    private val app get() = HeraldWatch.of(context)
    private lateinit var screen: ActivityController<MainActivity>

    @Before fun setUp() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(10_000, 100) }
        // Paired through this gateway, replies read aloud (the default).
        app.store.phoneScope = WatchScope(home)
        // The notifications question the screen asks once isn't left open: a second permission request while one
        // is open is answered at once, empty, by the platform, which would end the microphone's question unasked.
        app.store.askedToRing = true
        // Created, started and resumed, but its window isn't shown: the screen's orb animates for ever, and a paused
        // looper's idle never gets past an endless animation. Nothing here looks at the screen.
        screen = Robolectric.buildActivity(MainActivity::class.java).create().start().postCreate(null).resume().postResume()
        advance(10)
    }

    @After fun tearDown() = ShadowMediaPlayer.resetStaticState()

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /** The watch has its speech recognizer, as most do. */
    private fun withRecognizer() {
        val recognizer = ComponentName("test.recognizer", "test.recognizer.Listen")
        val packages = shadowOf(context.packageManager)
        packages.addActivityIfNotPresent(recognizer)
        packages.addIntentFilterForActivity(recognizer, IntentFilter(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply { addCategory(Intent.CATEGORY_DEFAULT) })
    }

    /** The mic's listen, as the talk screen runs it once the phone answered its check. */
    private fun listen() {
        MainActivity::class.java.getDeclaredMethod("listen").apply { isAccessible = true }.invoke(screen.get())
    }

    /** The phone hands [replyId] here, then sends clip [index] of [count] as if taken: whether the watch plays it. */
    private fun handOff(replyId: String, count: Int = 1): Boolean {
        app.link.onMessage(WearPaths.PHONE_REPLY, WearJson.encode(PhoneReplyStart(replyId, count, home)))
        return clip(replyId, 0, count)
    }

    private fun clip(replyId: String, index: Int, count: Int): Boolean {
        app.link.onSpeech(WearPaths.speechPath(replyId, index, count, "audio/mpeg"), ByteArray(32))
        advance(200)
        return app.speech.speaking.value
    }

    private fun recognizerRequest(): Intent {
        val shadow = shadowOf(screen.get())
        while (true) {
            val started = assertNotNull(shadow.nextStartedActivityForResult, "the recognizer was started")
            if (started.intent.action == RecognizerIntent.ACTION_RECOGNIZE_SPEECH) return started.intent
        }
    }

    private fun recognizerCancelled(request: Intent) {
        shadowOf(screen.get()).receiveResult(request, Activity.RESULT_CANCELED, null)
        advance(10)
    }

    @Test
    fun aFreeWatchTakesTheHandOff() {
        assertTrue(handOff("phone-free"))
    }

    @Test
    fun whileTheRecognizerListensTheHandOffIsRefusedAndAfterItsCancelTheNextIsTaken() {
        withRecognizer()
        listen()
        val request = recognizerRequest()
        assertFalse(handOff("phone-over-recognizer"), "nothing plays over the recognizer's mic")
        recognizerCancelled(request)
        assertTrue(handOff("phone-after-cancel"))
    }

    @Test
    fun leavingTheScreenForTheRecognizerKeepsItsGuardUntilItAnswers() {
        withRecognizer()
        listen()
        val request = recognizerRequest()
        // The recognizer covers the screen: the screen stops, which ends only a recording of its own.
        screen.pause().stop()
        advance(10)
        assertFalse(handOff("phone-under-recognizer"))
        // The recognizer answers as the screen comes back: the platform restarts it, then delivers the result.
        screen.restart()
        recognizerCancelled(request)
        assertTrue(handOff("phone-after-recognizer"))
    }

    @Suppress("DEPRECATION") // The permission's answer as the platform delivers it.
    @Test
    fun whileTheMicrophoneIsAskedForTheHandOffIsRefusedAndAfterADenialTheNextIsTaken() {
        // No recognizer here: the app records itself, and first asks for the microphone.
        listen()
        val asked = shadowOf(screen.get()).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), asked.requestedPermissions.toList())
        assertFalse(handOff("phone-over-question"))
        screen.get().onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        advance(10)
        assertTrue(handOff("phone-after-denial"))
    }

    @Test
    fun whileTheAppRecordsTheHandOffIsRefusedAndOnceTheRecordingStopsTheNextIsTaken() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        // Offered at once, on the main thread: the recording can't have ended before it.
        listen()
        app.link.onMessage(WearPaths.PHONE_REPLY, WearJson.encode(PhoneReplyStart("phone-over-recording", 1, home)))
        val overRecording = clip("phone-over-recording", 0, 1)
        // Out of sight the recording stops; then the watch is free again. Stopped before any check, so a failed
        // check leaves no recording running into the next test.
        screen.pause().stop()
        repeat(200) {
            advance(10)
            Thread.sleep(5)
        }
        assertFalse(overRecording, "nothing plays over the recording")
        assertTrue(handOff("phone-after-recording"))
    }

    @Test
    fun whileTheAssistantListensTheHandOffIsRefusedAndOnceItStopsTheNextIsTaken() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val session = HeraldWearAssistSession(context)
        fun call(name: String) = HeraldWearAssistSession::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(session)
        // The assistant's listen: the phone is checked, then it records. Offered while it waits on that check.
        call("listen")
        app.link.onMessage(WearPaths.PHONE_REPLY, WearJson.encode(PhoneReplyStart("phone-over-assistant", 1, home)))
        val overAssistant = clip("phone-over-assistant", 0, 1)
        // Never mind (or the session hidden): its recording ends, and the watch is free again. Stopped before any
        // check, so a failed check leaves no recording running into the next test.
        call("stopRecording")
        advance(10)
        assertFalse(overAssistant, "nothing plays over the assistant's mic")
        assertTrue(handOff("phone-after-assistant"))
    }

    @Test
    fun listeningStopsAHandOffAlreadyPlayingAndItsLaterClipsStaySilent() {
        withRecognizer()
        assertTrue(handOff("phone-playing", count = 2))
        listen()
        advance(10)
        assertFalse(app.speech.speaking.value, "stopped as the mic opens")
        // Its next clip, already on its way, is dropped: not read here again, and not on any speaker.
        assertFalse(clip("phone-playing", 1, 2))
        recognizerCancelled(recognizerRequest())
    }

    @Test
    fun aStopForItsOwnReplyEndsItAndAnotherReplysStopChangesNothing() {
        assertTrue(handOff("phone-own"))
        app.link.onMessage(WearPaths.PHONE_REPLY_STOP, WearJson.encode(PhoneReplyStop("phone-other")))
        advance(10)
        assertTrue(app.speech.speaking.value, "another reply's stop is inert")
        app.link.onMessage(WearPaths.PHONE_REPLY_STOP, WearJson.encode(PhoneReplyStop("phone-own")))
        advance(10)
        assertFalse(app.speech.speaking.value)
    }
}
