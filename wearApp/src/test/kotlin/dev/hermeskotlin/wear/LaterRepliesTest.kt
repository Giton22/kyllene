package dev.hermeskotlin.wear

import dev.hermeskotlin.wearlink.ReplyPhase
import dev.hermeskotlin.wearlink.ReplySpeech
import dev.hermeskotlin.wearlink.ReplyUpdate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A reply that came later while the watch still spoke the one before waits, with its voice, for that one to end. */
class LaterRepliesTest {
    private fun later(id: String, seq: Int = 1, text: String = "Later.") =
        ReplyUpdate(id, ReplyPhase.Done, seq = seq, text = text, speech = ReplySpeech.Coming, unasked = true)

    @Test
    fun eachWaitsInTurnWithTheVoiceThatCameMeanwhile() {
        val waiting = LaterReplies()
        assertTrue(waiting.hold(later("later-2", text = "The backup finished.")))
        assertTrue(waiting.clip("later-2", LaterReplies.Clip(0, 2, "audio/mpeg", byteArrayOf(1))))
        assertTrue(waiting.clip("later-2", LaterReplies.Clip(1, 2, "audio/mpeg", byteArrayOf(2))))
        assertTrue(waiting.hold(later("later-3", text = "Tests passed.")))
        // A clip of a reply that isn't waiting (the one on screen) isn't kept here.
        assertFalse(waiting.clip("later-1", LaterReplies.Clip(0, 1, "audio/mpeg", byteArrayOf(3))))

        // The first in line stays until it's taken, so a clip of it that comes meanwhile is still kept with it.
        val first = waiting.first()!!
        assertEquals("The backup finished.", first.update.text)
        assertTrue(waiting.clip("later-2", LaterReplies.Clip(2, 3, "audio/mpeg", byteArrayOf(4))))
        assertEquals(listOf(0, 1, 2), waiting.take("later-2").map { it.index })
        assertFalse(waiting.holds("later-2"))
        assertEquals("Tests passed.", waiting.first()!!.update.text)
        assertTrue(waiting.take("later-3").isEmpty())
        assertNull(waiting.first())
    }

    @Test
    fun aNewerFrameOfOneWaitingTakesItsPlaceAndAnOlderOneDoesnt() {
        val waiting = LaterReplies()
        waiting.hold(later("later-2"))
        assertTrue(waiting.hold(later("later-2", seq = 2).copy(speech = ReplySpeech.Unavailable)))
        assertFalse(waiting.hold(later("later-2", seq = 1)))
        assertTrue(waiting.holds("later-2"))
        assertEquals(ReplySpeech.Unavailable, waiting.first()!!.update.speech)
        waiting.take("later-2")
        assertFalse(waiting.holds("later-2"))
    }

    @Test
    fun clipsThatCameBeforeTheirReplyGoWithIt() {
        val waiting = LaterReplies(kept = 2)
        waiting.early("later-2", LaterReplies.Clip(0, 2, "audio/mpeg", byteArrayOf(1)))
        // It comes while another speaks: it waits with them.
        assertTrue(waiting.hold(later("later-2")))
        assertTrue(waiting.clip("later-2", LaterReplies.Clip(1, 2, "audio/mpeg", byteArrayOf(2))))
        assertEquals(listOf(0, 1), waiting.take("later-2").map { it.index })
        assertTrue(waiting.takeEarly("later-2").isEmpty())
        // It goes on screen at once: they're taken then, once.
        waiting.early("later-3", LaterReplies.Clip(0, 1, "audio/mpeg", byteArrayOf(3)))
        assertEquals(listOf(0), waiting.takeEarly("later-3").map { it.index })
        assertTrue(waiting.takeEarly("later-3").isEmpty())
        // Kept for a few replies only, and none once silenced.
        waiting.early("later-4", LaterReplies.Clip(0, 1, "audio/mpeg", byteArrayOf(4)))
        waiting.early("later-5", LaterReplies.Clip(0, 1, "audio/mpeg", byteArrayOf(5)))
        waiting.early("later-6", LaterReplies.Clip(0, 1, "audio/mpeg", byteArrayOf(6)))
        assertTrue(waiting.takeEarly("later-4").isEmpty())
        waiting.clear()
        assertTrue(waiting.takeEarly("later-5").isEmpty())
        // It came to wait while its clip was on the way in: the clip goes with it.
        waiting.hold(later("later-7"))
        waiting.early("later-7", LaterReplies.Clip(0, 1, "audio/mpeg", byteArrayOf(7)))
        assertEquals(listOf(0), waiting.take("later-7").map { it.index })
        assertTrue(waiting.takeEarly("later-7").isEmpty())
    }

    @Test
    fun hushedRepliesGoWhereverTheyWaitAndOthersStay() {
        val waiting = LaterReplies()
        waiting.hold(later("later-1-1"))
        waiting.hold(later("later-1-2"))
        waiting.early("later-1-3", LaterReplies.Clip(0, 1, "audio/mpeg", byteArrayOf(1)))
        waiting.drop { it == "later-1-1" || it == "later-1-3" }
        assertFalse(waiting.holds("later-1-1"))
        assertTrue(waiting.holds("later-1-2"))
        assertTrue(waiting.takeEarly("later-1-3").isEmpty())
    }

    @Test
    fun silencedOrAskedAgainNothingWaitsAndTooManyLetTheOldestGo() {
        val waiting = LaterReplies(kept = 2)
        waiting.hold(later("later-1"))
        waiting.hold(later("later-2"))
        waiting.hold(later("later-3"))
        assertFalse(waiting.holds("later-1"))
        assertEquals("later-2", waiting.first()!!.update.askId)
        waiting.clear()
        assertNull(waiting.first())
    }
}
