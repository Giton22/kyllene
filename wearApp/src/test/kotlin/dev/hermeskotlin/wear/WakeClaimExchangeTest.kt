package dev.hermeskotlin.wear

import dev.hermeskotlin.wearlink.WAKE_CLAIM_TIMEOUT_MS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [exchangeClaim]: the watch's side of one wake claim, with the send and the phone's answer timed apart. */
class WakeClaimExchangeTest {

    @Test
    fun aGrantThatArrivesBeforeTheSendReturnsCounts() = runTest {
        val answer = CompletableDeferred<Boolean>()
        launch { delay(1_000); answer.complete(true) }
        var sendDone = false
        val started = testScheduler.currentTime
        // The phone grants at one second; the send call itself returns only at three.
        assertTrue(exchangeClaim(WAKE_CLAIM_TIMEOUT_MS, { delay(3_000); sendDone = true; null }, answer))
        assertEquals(1_000, testScheduler.currentTime - started, "granted as soon as the answer came")
        assertFalse(sendDone)
    }

    @Test
    fun aRefusalOrAFailedSendOrNoAnswerStartsNothingAndOnlyGivingUpIsToldThePhone() = runTest {
        var gaveUp = 0
        assertFalse(exchangeClaim(WAKE_CLAIM_TIMEOUT_MS, { null }, CompletableDeferred(false)) { gaveUp++ }, "refused")
        assertEquals(0, gaveUp, "a refusal needs no withdrawal")
        assertTrue(exchangeClaim(WAKE_CLAIM_TIMEOUT_MS, { null }, CompletableDeferred(true)) { gaveUp++ })
        assertEquals(0, gaveUp)
        assertFalse(exchangeClaim(WAKE_CLAIM_TIMEOUT_MS, { "not connected" }, CompletableDeferred()) { gaveUp++ }, "the send failed")
        assertEquals(1, gaveUp)
        val started = testScheduler.currentTime
        assertFalse(exchangeClaim(WAKE_CLAIM_TIMEOUT_MS, { null }, CompletableDeferred()) { gaveUp++ }, "no answer")
        assertEquals(WAKE_CLAIM_TIMEOUT_MS, testScheduler.currentTime - started)
        assertEquals(2, gaveUp, "no answer in time: the phone is told the watch gave up")
    }

    @Test
    fun aClaimThatTakesLongerThanTheWaitToGoOutDoesntStart() = runTest {
        val answer = CompletableDeferred<Boolean>()
        // The send outlasts the wait and the answer would come after it: too late.
        launch { delay(WAKE_CLAIM_TIMEOUT_MS + 500); answer.complete(true) }
        assertFalse(exchangeClaim(WAKE_CLAIM_TIMEOUT_MS, { delay(WAKE_CLAIM_TIMEOUT_MS + 200); null }, answer))
    }

    @Test
    fun aClaimCancelledWhileItWaitsIsWithdrawnToo() = runTest {
        var gaveUp = 0
        val waiting = launch { exchangeClaim(WAKE_CLAIM_TIMEOUT_MS, { null }, CompletableDeferred()) { gaveUp++ } }
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        waiting.cancel()
        testScheduler.runCurrent()
        assertEquals(1, gaveUp, "the watch's wake gave way meanwhile: the phone is told")
    }

    @Test
    fun aGrantThatComesJustAsTheWaitIsCancelledIsWithdrawnToo() = runTest {
        var gaveUp = 0
        val answer = CompletableDeferred<Boolean>()
        val waiting = launch { exchangeClaim(WAKE_CLAIM_TIMEOUT_MS, { null }, answer) { gaveUp++ } }
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()
        // The grant is here, but the wait is cancelled before it takes it up: the watch doesn't start on it.
        answer.complete(true)
        waiting.cancel()
        testScheduler.runCurrent()
        assertEquals(1, gaveUp, "the phone isn't left holding the utterance")
    }
}
