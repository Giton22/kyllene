package dev.hermeskotlin.ui.chat

import android.app.Activity
import android.content.DialogInterface
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BoardPortTest {
    @Test fun onlyAConfirmedVisibleTapCanSend() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val view = View(activity.get())
        activity.get().setContentView(view)
        activity.windowFocusChanged(true)
        val sent = mutableListOf<String>()
        val replies = mutableListOf<String>()
        val bridge = BoardPort({ prompt, reply -> sent.add(prompt.text); reply("sent") }, "Send", "Edit")
        fun request() = bridge.receive(view, "send\nThe full prompt", replies::add)
        request()
        assertEquals(listOf("failed"), replies)
        fun dialog() = ShadowAlertDialog.getLatestAlertDialog()
        fun tap() {
            activity.windowFocusChanged(true)
            bridge.tap(SystemClock.uptimeMillis())
            request()
            assertTrue(dialog().isShowing)
        }
        tap()
        assertEquals("The full prompt", dialog().findViewById<TextView>(android.R.id.message).text.toString())
        dialog().getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(sent.isEmpty())
        tap()
        request()
        dialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("The full prompt"), sent)
        assertEquals(listOf("failed", "failed", "sent"), replies)
        tap()
        bridge.close()
        assertFalse(dialog().isShowing)
        activity.pause().stop().destroy()
    }
}
