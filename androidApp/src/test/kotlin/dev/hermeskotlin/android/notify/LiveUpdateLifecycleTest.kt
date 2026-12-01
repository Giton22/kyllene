package dev.hermeskotlin.android.notify

import dev.hermeskotlin.android.notify.LiveAction.End
import dev.hermeskotlin.android.notify.LiveAction.Hide
import dev.hermeskotlin.android.notify.LiveAction.Post
import dev.hermeskotlin.android.notify.LivePhase.Idle
import dev.hermeskotlin.android.notify.LivePhase.Working
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveUpdateLifecycleTest {
    private val lifecycle = LiveUpdateLifecycle()

    private fun step(phase: LivePhase?, visible: Boolean = false, gateway: String? = "https://a.test", permitted: Boolean = true) =
        lifecycle.step(phase, gateway?.takeIf { phase != null }, visible, permitted)

    @Test
    fun theIdleCardIsNotPostedAgainOnceTheAppWasOpened() {
        assertEquals(LiveStep(Post), step(Working))
        assertEquals(LiveStep(Post), step(Idle))
        // The user opens Kyllene and reads the reply.
        assertEquals(LiveStep(End), step(Idle, visible = true))
        // Back to the home screen: the old Idle card stays gone.
        assertEquals(LiveStep(End), step(Idle))
        // The next turn shows again, as a new run.
        assertEquals(LiveStep(Post, resetDismissal = true), step(Working))
        assertEquals(LiveStep(Post), step(Idle))
    }

    @Test
    fun aRunFinishedWhileOpenLeavesNoIdleCard() {
        assertEquals(LiveStep(Hide), step(Working, visible = true))
        assertEquals(LiveStep(End), step(Idle, visible = true))
        assertEquals(LiveStep(End), step(Idle))
    }

    @Test
    fun aReconnectDuringTheRunKeepsASwipeAway() {
        assertEquals(LiveStep(Post), step(Working))
        // The link drops, and the new socket hasn't answered yet: hidden, not ended.
        assertEquals(LiveStep(Hide), step(null))
        // Its first answer still says Working: the same run, so a swipe-away holds.
        assertEquals(LiveStep(Post, resetDismissal = false), step(Working))
    }

    @Test
    fun anotherGatewayStartsAfresh() {
        assertEquals(LiveStep(Post), step(Working))
        assertEquals(LiveStep(Hide), step(null))
        assertEquals(LiveStep(Post, resetDismissal = true), step(Working, gateway = "https://b.test"))
    }

    @Test
    fun withoutPermissionNothingIsPosted() {
        assertEquals(LiveStep(Hide), step(Working, permitted = false))
        assertEquals(LiveStep(Hide), step(Idle, permitted = false))
    }
}
