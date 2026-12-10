package dev.hermeskotlin.wear

import dev.hermeskotlin.wearlink.ReplyPhase
import dev.hermeskotlin.wearlink.ReplySpeech
import dev.hermeskotlin.wearlink.ReplyUpdate
import dev.hermeskotlin.wearlink.WearPaths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A reply that came later in the watch's chat, sent by the phone unasked ([ReplyUpdate.unasked]), and the watch's own ask. */
class WatchLaterReplyTest {
    private val asked = WatchTurn("ask1", "Remind me in 15 minutes", ReplyUpdate("ask1", ReplyPhase.Done, seq = 4, text = "Set."))
    private val later = ReplyUpdate("later-1", ReplyPhase.Done, seq = 1, text = "15 minutes have passed.", speech = ReplySpeech.Coming, unasked = true)

    @Test
    fun onceTheAskIsOverAReplyThatCameLaterTakesItsPlace() {
        val next = nextTurn(asked, later)!!
        assertEquals("later-1", next.askId)
        assertNull(next.said)
        assertEquals("15 minutes have passed.", next.update.text)
        // Nothing asked yet on this watch: it shows all the same.
        assertEquals("later-1", nextTurn(null, later)?.askId)
        // Its voice couldn't be made: the same reply says so, and the watch reads it itself.
        val unavailable = later.copy(seq = 2, speech = ReplySpeech.Unavailable)
        assertEquals(ReplySpeech.Unavailable, nextTurn(next, unavailable)?.update?.speech)
        // An older frame of it doesn't undo the newer.
        assertNull(nextTurn(next.copy(update = unavailable), later))
    }

    @Test
    fun whileTheWatchsOwnAskRunsAReplyThatCameLaterIsntShown() {
        val running = WatchTurn("ask2", "What's the weather?", ReplyUpdate("ask2", ReplyPhase.Working, seq = 2))
        assertNull(nextTurn(running, later))
        // The ask's own updates still are.
        assertEquals(ReplyPhase.Done, nextTurn(running, ReplyUpdate("ask2", ReplyPhase.Done, seq = 3, text = "Sunny."))?.update?.phase)
    }

    @Test
    fun aReplyThatCameLaterWaitsWhileTheVoiceOfTheOneOnScreenIsStillComing() {
        // The watch's own ask is answered and its voice is coming, but no clip of it has come yet.
        val voiced = asked.copy(update = asked.update.copy(speech = ReplySpeech.Coming))
        assertTrue(laterWaits(voiced, later, waiting = false, speaking = false, voiceDue = true))
        // Heard out, silenced or not read aloud (voiceDue false), or a reply with no voice: it goes on screen at once.
        assertFalse(laterWaits(voiced, later, waiting = false, speaking = false, voiceDue = false))
        assertFalse(laterWaits(asked, later, waiting = false, speaking = false, voiceDue = true))
        // Still speaking, or one of it already waiting: it waits.
        assertTrue(laterWaits(asked, later, waiting = false, speaking = true, voiceDue = false))
        assertTrue(laterWaits(asked, later, waiting = true, speaking = false, voiceDue = false))
        // The same reply on screen, and an asked reply, never wait.
        assertFalse(laterWaits(WatchTurn("later-1", null, later), later.copy(seq = 2), waiting = false, speaking = true, voiceDue = true))
        assertFalse(laterWaits(voiced, ReplyUpdate("ask1", ReplyPhase.Done, seq = 5, text = "Set."), waiting = false, speaking = true, voiceDue = true))
    }

    @Test
    fun aClipOfALaterReplyThatHasntComeYetIsKeptForIt() {
        assertTrue(clipComesEarly("later-2", onScreen = "ask1"))
        assertTrue(clipComesEarly("later-2", onScreen = null))
        assertFalse(clipComesEarly("later-2", onScreen = "later-2"))
        // A clip of an ask is the ask's own, as before.
        assertFalse(clipComesEarly("ask2", onScreen = "ask1"))
    }

    @Test
    fun aHushReachesTheLaterRepliesUpToItsNumberFromThatPhoneAppStartOnly() {
        val hushed = mapOf(1_700L to 3L)
        assertTrue(isLaterHushed(WearPaths.laterId(1_700, 2), hushed))
        assertTrue(isLaterHushed(WearPaths.laterId(1_700, 3), hushed))
        // Sent after the text: not hushed.
        assertFalse(isLaterHushed(WearPaths.laterId(1_700, 4), hushed))
        // Another start of the phone app, an asked reply, a call: not hushed by it.
        assertFalse(isLaterHushed(WearPaths.laterId(1_800, 1), hushed))
        assertFalse(isLaterHushed("ask1", hushed))
        assertTrue(isLaterHushed(("call-" + WearPaths.laterId(1_700, 1)).removePrefix(WearPaths.LATER_CALL_ID_PREFIX), hushed))
        assertEquals(1_700L to 2L, WearPaths.parseLaterId(WearPaths.laterId(1_700, 2)))
        assertNull(WearPaths.parseLaterId("later-call-5"))
    }

    @Test
    fun anUpdateForAnotherAskThatIsntUnaskedIsStillDropped() {
        assertNull(nextTurn(asked, ReplyUpdate("old", ReplyPhase.Done, seq = 9, text = "Stale.")))
        assertNull(nextTurn(null, ReplyUpdate("old", ReplyPhase.Done, seq = 9, text = "Stale.")))
    }
}
