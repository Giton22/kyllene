package dev.hermeskotlin.ui.chat

import android.app.Activity
import android.os.SystemClock
import android.view.View
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BoardPortTest {
    @Test fun oneVisibleTapDraftsOnceWithoutADialog() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val view = View(activity.get())
        activity.get().setContentView(view)
        activity.windowFocusChanged(true)
        val drafts = mutableListOf<String>()
        val replies = mutableListOf<String>()
        val bridge = BoardPort { prompt -> drafts.add(prompt.text); "drafted" }
        fun request() = bridge.receive(view, "draft\nThe full prompt", replies::add)
        request()
        bridge.tap(SystemClock.uptimeMillis())
        bridge.receive(view, "send\nNot allowed", replies::add)
        bridge.tap(SystemClock.uptimeMillis())
        request()
        request()
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        view.visibility = View.INVISIBLE
        bridge.tap(SystemClock.uptimeMillis())
        request()
        view.visibility = View.VISIBLE
        bridge.close()
        bridge.tap(SystemClock.uptimeMillis())
        request()
        assertEquals(listOf("The full prompt"), drafts)
        assertEquals(listOf("failed", "failed", "drafted", "failed", "failed"), replies)
        activity.pause().stop().destroy()
    }
}
