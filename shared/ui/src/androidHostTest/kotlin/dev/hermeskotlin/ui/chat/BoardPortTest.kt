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
    @Test fun sourceOpensOnceAfterTapAndOnlyFromTheBoundDocument() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val view = View(activity.get())
        activity.get().setContentView(view)
        activity.windowFocusChanged(true)
        val opened = mutableListOf<String>()
        val bridge = BoardPort(open = { opened.add(it) }) { error("Not a draft") }
        val link = "https://github.com/newtonsart/kyllene/commit/5db7cad9"
        val doc = """<script id="hb-standalone-data" type="application/json">{"blocks":[
            {"type":"section","collapsed":true,"children":[{"type":"source","text":"Cambios","url":"$link"}]},
            {"type":"source","items":[{"label":"Docs","url":"https://example.com/doc"},
            {"label":"Duplicate","url":"https://one.example"},{"label":"Duplicate","url":"https://two.example"},
            {"label":"Local","url":"https://127.0.0.1"},{"label":"APK","url":"https://example.com/a.apk"},
            {"label":"User","url":"https://example.com@evil.example/"},{"label":"Intent","url":"intent://other"}]}
        ]}</script>"""
        assertEquals(setOf("Cambios", "Docs"), boardSources(doc).keys)
        assertEquals(emptyMap(), boardSources(doc.replace("hb-standalone-data", "other")))
        bridge.prepareSources(doc)
        fun request(label: String, expect: String) {
            var actual: String? = null
            bridge.receive(view, "source\n$label") { actual = it }
            assertEquals(expect, actual)
        }
        request("Cambios", "failed")
        bridge.tap(SystemClock.uptimeMillis())
        request("https://other.example", "failed")
        bridge.tap(SystemClock.uptimeMillis())
        request("Cambios", "opened")
        request("Cambios", "failed")
        assertEquals(listOf(link), opened)
        bridge.close()
        activity.pause().stop().destroy()
    }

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
