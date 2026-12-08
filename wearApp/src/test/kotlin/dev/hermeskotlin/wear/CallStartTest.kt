package dev.hermeskotlin.wear

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a call still starting does after one of its waits ([callStartGoesOn]). */
class CallStartTest {

    @Test
    fun aCallAskedForOnScreenGoesOnToItsSendWithTheProfileUnconfirmed() {
        // The phone said its profile changed while the offer was made and hasn't answered the check yet: the send,
        // which can't go either, is what says so.
        assertTrue(callStartGoesOn(hidden = false, same = true) { false })
    }

    @Test
    fun aCallAskedForOnScreenStopsOnceItIsAnotherCallOrProfile() {
        assertFalse(callStartGoesOn(hidden = false, same = false) { true })
    }

    @Test
    fun aHiddenWakeGoesOnOnlyWhileItMayBeSent() {
        assertTrue(callStartGoesOn(hidden = true, same = true) { true })
        assertFalse(callStartGoesOn(hidden = true, same = true) { false })
    }
}
