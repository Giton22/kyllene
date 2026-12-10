package dev.hermeskotlin.wearlink

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Shared wake-word contract tests in `:shared:wearlink`:
 * mutual paired [WakeClaims], bounded 5-second [WAKE_SCREEN_WINDOW_MS] budget, immediate recognizer cancellation
 * on match, late-callback suppression, empty-phrase denial, and backward-compatible [PhoneStatus.wake] decoding.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundWakeContractTest {

    @Test
    fun aByHandAskKeepsItsWireFormatAndAWakeAskCarriesItsClaim() {
        val ask = WatchAsk("ask", chatId = "stored", audioType = "audio/wav")
        val oldWire = """{"id":"ask","chatId":"stored","audioType":"audio/wav"}"""
        assertEquals(oldWire, WearJson.encode(ask).decodeToString())
        assertEquals(ask, WearJson.decode<WatchAsk>(oldWire.encodeToByteArray()))

        val wake = ask.copy(wakeClaim = "watch-1")
        assertEquals(wake, WearJson.decode<WatchAsk>(WearJson.encode(wake)))
        assertEquals(wake, RecordedAsk.read(RecordedAsk.write(wake, byteArrayOf(1)))?.first)
    }

    @Test
    fun aByHandCallKeepsItsWireFormatAndAWakeCallCarriesItsClaim() {
        val call = CallStart("call", "stored", "offer")
        val oldWire = """{"id":"call","chatId":"stored","offerSdp":"offer"}"""
        assertEquals(oldWire, WearJson.encode(call).decodeToString())
        assertEquals(call, WearJson.decode<CallStart>(oldWire.encodeToByteArray()))

        val wake = call.copy(wakeClaim = "watch-1")
        assertEquals(wake, WearJson.decode<CallStart>(WearJson.encode(wake)))
    }

    @Test
    fun mutualPairedWakeClaimGrantsOnlyFirstDeviceWithinTtlAndAllowsAfterExpiry() {
        var now = 1_000L
        val claims = WakeClaims { now }

        assertTrue(claims.claim("phone-1"))
        assertTrue(claims.claim("phone-1"), "same claim id remains idempotent")
        assertFalse(claims.claim("watch-1"), "paired watch must be denied while phone holds active claim")

        now += WAKE_CLAIM_TTL_MS - 1
        assertFalse(claims.claim("watch-2"), "claim stays exclusive until TTL elapses")

        now += 1
        assertTrue(claims.claim("watch-2"), "after TTL, watch may claim a new utterance")
        assertFalse(claims.claim("phone-2"), "paired phone is denied while watch holds active claim")
    }

    @Test
    fun wakeLoopEnforcesFiveSecondWindowCancelsOnMatchAndIgnoresLateCallbacks() = runTest {
        var cancelled = false
        var deliveredAfterCancel = false
        val recognizer = WakeRecognizer { onReady, onText ->
            onReady()
            delay(800)
            onText("nova open status")
            try {
                awaitCancellation()
            } finally {
                cancelled = true
                // Late callback emitted after match/cancel must not cause a second wake or crash.
                onText("nova again")
                deliveredAfterCancel = true
            }
        }
        val loop = WakeLoop(recognizer, { WakePhrases.parse("nova") }) { testScheduler.currentTime }

        val outcome = loop.window(WAKE_SCREEN_WINDOW_MS)
        assertEquals(WakeWindowEnd.Matched, outcome)
        assertTrue(cancelled, "matched session must cancel and release mic immediately")
        assertTrue(deliveredAfterCancel)
        assertEquals(800L, testScheduler.currentTime)
    }

    @Test
    fun emptyPhrasesAndNonStartUtterancesNeverMatchAndUnavailableStopsWithoutSpinning() = runTest {
        val chatter = WakeRecognizer { onReady, onText ->
            onReady()
            delay(1_500)
            onText("talking about nova mid sentence")
            WakeSessionEnd.Quiet
        }
        val emptyLoop = WakeLoop(chatter, { WakePhrases.parse("   ") }) { testScheduler.currentTime }
        assertEquals(WakeWindowEnd.TimedOut, emptyLoop.window(WAKE_SCREEN_WINDOW_MS))

        var unavailableSessions = 0
        val unavailable = WakeRecognizer { _, _ ->
            unavailableSessions++
            WakeSessionEnd.Unavailable("no_on_device_recognizer")
        }
        val unavailableLoop = WakeLoop(unavailable, { WakePhrases.parse("nova") }) { testScheduler.currentTime }
        assertEquals(WakeWindowEnd.Unavailable, unavailableLoop.window(WAKE_SCREEN_WINDOW_MS))
        assertEquals(1, unavailableSessions, "unavailable recognizer must stop immediately instead of spinning")
        assertEquals("no_on_device_recognizer", unavailableLoop.unavailable)
    }

    @Test
    fun watchWakeSettingsWireDefaultsOffAndIgnoresUnknownFutureFields() {
        assertEquals(5_000L, WAKE_SCREEN_WINDOW_MS)
        assertEquals(4_000L, WAKE_PLAYBACK_COOLDOWN_MS)
        assertEquals(WatchWakeSettings(enabled = false, phrases = "", endSilenceMs = WakeEndSilence.DEFAULT_MS), WatchWakeSettings())

        val olderStatus = WearJson.decode<PhoneStatus>("""{"signedIn":true,"connected":true}""".encodeToByteArray())
        assertNull(olderStatus?.wake)

        val newerStatus = WearJson.decode<PhoneStatus>(
            """{"signedIn":true,"connected":true,"wake":{"enabled":true,"phrases":"nova","endSilenceMs":3000,"futureFlag":true}}""".encodeToByteArray(),
        )
        assertEquals(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 3_000), newerStatus?.wake)
    }
}
