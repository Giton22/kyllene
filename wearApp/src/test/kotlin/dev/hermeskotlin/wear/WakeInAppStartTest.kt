package dev.hermeskotlin.wear

import android.Manifest
import android.os.Looper
import dev.hermeskotlin.wearlink.RecordedAsk
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WearPaths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The wake phrase's start in the app ([MainActivity], as [WatchWake.inApp]): what it says about whether it started,
 * which decides whether the watch's claim at the phone is over (it started) or withdrawn (nothing started). No phone
 * answers here, so the phone's confirmation of the profile is set on [WatchLink] through reflection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HeraldWatch::class)
class WakeInAppStartTest {
    private val app = RuntimeEnvironment.getApplication() as HeraldWatch

    @Before
    fun allow() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        setField(app.link, "grantedClaim", "watch-granted")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun setField(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    /** The phone has confirmed the watch's profile: the check the app's start makes first passes. */
    private fun profileConfirmed() = profileConfirmation(CompletableDeferred(true))

    /** The phone's confirmation of the watch's profile, as [answer] gives it: until then the app's start waits on it. */
    private fun profileConfirmation(answer: CompletableDeferred<Boolean>) {
        setField(app.link, "statusRequest", "confirmed" to answer)
    }

    @Test
    fun anInAppWakeRecordingCarriesItsGrantAndAByHandRecordingDoesNot() {
        profileConfirmed()
        val screen = Robolectric.buildActivity(MainActivity::class.java).create().start()
        setField(app.link, "profileChecked", true)
        setField(app.link, "profileSync", true)
        app.store.setChat("chat-a", "A", scope = WatchScope("https://hermes.example"))
        val recording = CompletableDeferred<ByteArray>()
        val record: suspend ((Float) -> Unit, Long?) -> ByteArray? = { _, _ -> recording.await() }
        setField(screen.get(), "takeRecording", record)
        val sent = mutableListOf<WatchAsk>()
        val stream: suspend (String, ByteArray, () -> Boolean, () -> Unit) -> String? = { path, data, current, committing ->
            assertTrue(WearPaths.isRecording(path))
            assertTrue(current())
            committing()
            sent += assertNotNull(RecordedAsk.read(data)).first
            null
        }
        setField(app.link, "streamRecording", stream)

        val wake = assertNotNull(app.wake.inApp)
        val setup = assertNotNull(wake(2_500, app.store.chat.value))
        idle()
        assertTrue(setup.isCompleted)
        assertEquals(true, runBlocking { setup.await() })
        assertTrue(sent.isEmpty())
        setField(app.link, "grantedClaim", "watch-other")
        recording.complete(byteArrayOf(1))
        idle()
        assertEquals("watch-granted", sent.single().wakeClaim)
        assertFalse(sent.single().backgroundWake)

        MainActivity::class.java.getDeclaredMethod("record", Long::class.javaObjectType, WatchChatChoice::class.java,
            CompletableDeferred::class.java, String::class.java).apply { isAccessible = true }
            .invoke(screen.get(), null, null, null, null)
        idle()
        assertEquals(listOf("watch-granted", null), sent.map { it.wakeClaim })

        screen.stop().destroy()
        idle()
    }

    @Test
    fun theAppsStartSaysItStartedOnlyOnceItsRequestHasTheMicrophone() {
        val screen = Robolectric.buildActivity(MainActivity::class.java).create().start()
        profileConfirmed()
        val start = assertNotNull(app.wake.inApp, "the app's start, while it shows")

        // Something else has the microphone: the request can't record, so nothing started.
        var held: AutoCloseable? = null
        CoroutineScope(Dispatchers.Main.immediate).launch { held = app.wake.acquireForegroundMic() }
        idle()
        val other = assertNotNull(held)
        val refused = assertNotNull(start(2_500, app.store.chat.value))
        idle()
        assertTrue(refused.isCompleted)
        assertEquals(false, runBlocking { refused.await() }, "no microphone, no request: the claim is withdrawn")

        // The microphone free: the request records, so it started.
        other.close()
        val started = assertNotNull(start(2_500, app.store.chat.value))
        idle()
        assertTrue(started.isCompleted)
        assertEquals(true, runBlocking { started.await() })

        screen.stop().destroy()
        idle()
    }

    @Test
    fun theAppsStartIsOnlyInTheChatThePhraseWasHeardIn() {
        val screen = Robolectric.buildActivity(MainActivity::class.java).create().start()
        val start = assertNotNull(app.wake.inApp)
        val scope = WatchScope("https://hermes.example")
        app.store.setChat("chat-a", "A", scope = scope)
        val heardIn = app.store.chat.value

        // Another chat chosen while the claim was out: nothing starts.
        app.store.setChat("chat-b", "B", scope = scope)
        profileConfirmed()
        assertNull(start(2_500, heardIn))

        // Chosen while the phone confirms the profile, before the microphone opens: it doesn't record.
        app.store.setChat("chat-a", "A", scope = scope)
        val confirming = CompletableDeferred<Boolean>()
        profileConfirmation(confirming)
        val setup = assertNotNull(start(2_500, heardIn))
        idle()
        assertFalse(setup.isCompleted, "still waiting on the phone")
        app.store.setChat("chat-b", "B", scope = scope)
        confirming.complete(true)
        idle()
        assertTrue(setup.isCompleted)
        assertEquals(false, runBlocking { setup.await() }, "another chat selected: nothing records")

        // Still the chat it was heard in: it records.
        app.store.setChat("chat-a", "A", scope = scope)
        profileConfirmed()
        val started = assertNotNull(start(2_500, heardIn))
        idle()
        assertTrue(started.isCompleted)
        assertEquals(true, runBlocking { started.await() })

        screen.stop().destroy()
        idle()
    }
}
