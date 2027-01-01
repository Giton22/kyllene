package dev.hermeskotlin.ui.sessions

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import dev.hermeskotlin.core.chat.AppLink
import dev.hermeskotlin.core.sessions.SessionSummary
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatShortcutTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun theShortcutIsNamedAfterItsChatAndOpensThatChat() {
        val session = SessionSummary(id = "20260105_101500_ab12", title = "Trip planning")

        val info = chatShortcutInfo(context, session)

        assertEquals("chat:20260105_101500_ab12", info.id)
        assertEquals("Trip planning", info.shortLabel.toString())
        assertEquals("Trip planning", info.longLabel.toString())
        val intent = assertNotNull(info.intent)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(ComponentName(context.packageName, "dev.hermeskotlin.android.HeraldActivity"), intent.component)
        assertEquals(AppLink.Session("20260105_101500_ab12"), AppLink.parse(intent.data.toString()))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }

    @Test
    fun anIdWithSpacesAndSlashesStillOpensTheSameChat() {
        val id = "my chat/café"

        val info = chatShortcutInfo(context, SessionSummary(id = id, title = "A chat"))
        val intent = assertNotNull(info.intent)

        assertEquals("chat:$id", info.id)
        assertEquals(AppLink.Session(id), AppLink.parse(intent.data.toString()))
    }

    @Test
    fun theLabelFitsOneLine() {
        assertEquals("First line", chatShortcutLabel(SessionSummary("s1", title = "First line\nsecond line")))
        assertEquals("Untitled session", chatShortcutLabel(SessionSummary("s2")))
    }
}
