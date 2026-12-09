package dev.hermeskotlin.wear

import android.Manifest
import android.os.Looper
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
import kotlin.test.assertNotNull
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
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The phone has confirmed the watch's profile: the check the app's start makes first passes. */
    private fun profileConfirmed() {
        WatchLink::class.java.getDeclaredField("statusRequest").apply { isAccessible = true }
            .set(app.link, "confirmed" to CompletableDeferred(true))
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
        val refused = assertNotNull(start(2_500))
        idle()
        assertTrue(refused.isCompleted)
        assertEquals(false, runBlocking { refused.await() }, "no microphone, no request: the claim is withdrawn")

        // The microphone free: the request records, so it started.
        other.close()
        val started = assertNotNull(start(2_500))
        idle()
        assertTrue(started.isCompleted)
        assertEquals(true, runBlocking { started.await() })

        screen.stop().destroy()
        idle()
    }
}
