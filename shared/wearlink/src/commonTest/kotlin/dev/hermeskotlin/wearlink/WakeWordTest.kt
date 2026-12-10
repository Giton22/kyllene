package dev.hermeskotlin.wearlink

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wake word's shared rules, and its listening loop over a fake recognizer, on test time. */
@OptIn(ExperimentalCoroutinesApi::class)
class WakeWordTest {
    private val defaults = WakePhrases.parse("헤르메스 헤르메스야 nova")

    @Test
    fun typedPhrasesAreKeptInOrder() {
        assertEquals(listOf("헤르메스", "헤르메스야", "nova"), defaults)
        assertEquals("헤르메스 nova", WakePhrases.normalize("  헤르메스   nova "))
        assertEquals("", WakePhrases.normalize("  "))
    }

    @Test
    fun aWildcardAloneIsNoPhrase() {
        // `*` matches inside a word: alone it would take any first word, so it isn't kept, and with nothing else nothing listens.
        assertEquals(emptyList(), WakePhrases.parse("*"))
        assertEquals("", WakePhrases.normalize("** *"))
        assertEquals(listOf("nova", "herm*"), WakePhrases.parse("* nova \"*\" herm*"))
        assertFalse(WakePhrases.matches("what a day", WakePhrases.parse("* nova")))
        assertTrue(WakePhrases.matches("hermes, what's the time", WakePhrases.parse("* herm*")))
        // Judged once cut to 40 characters: forty `*` then a letter is forty `*`, so no phrase, saved or restored as typed.
        val long = "*".repeat(40) + "n"
        assertEquals(emptyList(), WakePhrases.parse(long))
        assertEquals("", WakePhrases.normalize(long))
        assertFalse(WakePhrases.matches("what a day", WakePhrases.parse(long)))
    }

    @Test
    fun phrasesKeepTheirLimits() {
        // Repeats once, case aside.
        assertEquals(listOf("Nova", "hermes"), WakePhrases.parse("Nova nova hermes NOVA"))
        // Each cut to 40 characters.
        assertEquals(40, WakePhrases.parse("a".repeat(55)).single().length)
        // At most 24.
        assertEquals(24, WakePhrases.parse((1..30).joinToString(" ") { "w$it" }).size)
        // At most 240 characters in all: seven of 40 would be 280.
        val long = (1..7).joinToString(" ") { n -> n.toString().repeat(40) }
        val kept = WakePhrases.parse(long)
        assertEquals(6, kept.size)
        assertTrue(kept.sumOf { it.length } <= WakePhrases.MAX_TOTAL_CHARS)
    }

    @Test
    fun onlyAtTheStartOrAfterOneGreeting() {
        assertTrue(WakePhrases.matches("헤르메스 오늘 날씨 어때", defaults))
        assertTrue(WakePhrases.matches("헤르메스야", defaults))
        assertTrue(WakePhrases.matches("안녕, 헤르메스!", defaults))
        assertTrue(WakePhrases.matches("hey nova", defaults))
        assertTrue(WakePhrases.matches("OK 헤르메스야", defaults))
        assertFalse(WakePhrases.matches("오늘 헤르메스랑 얘기했어", defaults), "mid-sentence")
        assertFalse(WakePhrases.matches("hey hey 헤르메스", defaults), "only one greeting")
        assertFalse(WakePhrases.matches("", defaults))
        assertFalse(WakePhrases.matches("헤르메스님은", defaults), "a longer word isn't the phrase")
        // `*` stands for characters inside one word.
        val custom = WakePhrases.parse("Herm*")
        assertTrue(WakePhrases.matches("hermes, what's up", custom))
        assertTrue(WakePhrases.matches("Herm.", custom))
        assertFalse(WakePhrases.matches("her mes", custom))
        assertTrue(WakePhrases.korean(defaults))
        assertFalse(WakePhrases.korean(custom))
    }

    @Test
    fun theRequestsQuietSpellIsHalfSecondsFromHalfToTen() {
        assertEquals(2_000, WakeEndSilence.DEFAULT_MS)
        assertEquals(500, WakeEndSilence.clamp(0))
        assertEquals(10_000, WakeEndSilence.clamp(60_000))
        assertEquals(1_500, WakeEndSilence.clamp(1_400))
        assertEquals(20, WakeEndSilence.choices.size)
        assertEquals(500, WakeEndSilence.choices.first())
        assertEquals(10_000, WakeEndSilence.choices.last())
    }

    @Test
    fun theWindowIsFiveSecondsAndTheWatchsSettingsStartOff() {
        assertEquals(5_000L, WAKE_SCREEN_WINDOW_MS)
        assertEquals(WatchWakeSettings(enabled = false, phrases = "", endSilenceMs = WakeEndSilence.DEFAULT_MS), WatchWakeSettings())
    }

    @Test
    fun oneUtteranceStartsOnce() {
        var time = 0L
        val claims = WakeClaims { time }
        assertTrue(claims.claim("watch-1"))
        assertTrue(claims.claim("watch-1"), "the same claim again: the same answer")
        assertFalse(claims.claim("phone-1"))
        time += WAKE_CLAIM_TTL_MS
        assertTrue(claims.claim("phone-2"))
    }

    @Test
    fun aClaimHoldsWhileWhatItStartedGoesOnAndOneWithdrawnDoesnt() {
        var t = 0L
        var phoneGoing = true
        val claims = WakeClaims(stillGoing = { id -> id.startsWith("phone-") && phoneGoing }, now = { t })
        assertTrue(claims.claim("phone-1"))
        // Past the claim's time, but the phone's start still going: the watch doesn't start beside it.
        t = WAKE_CLAIM_TTL_MS + 500
        assertFalse(claims.claim("watch-1"))
        phoneGoing = false
        assertTrue(claims.claim("watch-2"))
        // The watch gave up on its claim (no answer in time) and didn't start: the phone's claim of the same words wins.
        claims.withdraw("watch-2")
        assertTrue(claims.claim("phone-2"))
        // Withdrawing a claim that isn't held changes nothing held now...
        claims.withdraw("watch-9")
        assertFalse(claims.claim("watch-3"))
        // ...but one withdrawn before it came (messages passing each other) isn't granted when it does.
        t += 2 * WAKE_CLAIM_TTL_MS
        assertFalse(claims.claim("watch-9"), "withdrawn first: not granted")
        assertTrue(claims.claim("phone-3"), "and not held either")
    }

    @Test
    fun theWireKeepsOlderPeersReading() {
        val status = WearJson.decode<PhoneStatus>(WearJson.encode(PhoneStatus(true, true, wake = WatchWakeSettings(enabled = true, endSilenceMs = 3_500))))!!
        assertEquals(3_500, status.wake?.endSilenceMs)
        assertTrue(status.wake!!.enabled)
        // An older phone, or a status that says nothing of it: null, and the watch keeps its own.
        assertNull(WearJson.decode<PhoneStatus>("""{"signedIn":true,"connected":true}""".encodeToByteArray())!!.wake)
        assertEquals(WakeClaim("w", true), WearJson.decode<WakeClaim>(WearJson.encode(WakeClaim("w", true))))
        assertNull(WearJson.decode<WakeClaim>("""{"id":"w"}""".encodeToByteArray())!!.granted)
        assertEquals(WakeClaim("w", withdrawn = true), WearJson.decode<WakeClaim>(WearJson.encode(WakeClaim("w", withdrawn = true))))
        assertFalse(WearJson.decode<WakeClaim>("""{"id":"w","ageMs":5}""".encodeToByteArray())!!.withdrawn)
        // The watch's claim names the chat it was heard in.
        val target = WakeClaim("w", chatId = "chat-1", scope = WatchScope("https://hermes.example", "work"))
        assertEquals(target, WearJson.decode<WakeClaim>(WearJson.encode(target)))
    }

    @Test
    fun claimsAreJudgedByWhenThePhoneGotThem() {
        var t = 0L
        val claims = WakeClaims { t }
        assertTrue(claims.claim("phone-1"))
        // The watch heard the same utterance, its claim 1.5 s on its way: the phone has that utterance.
        t = 1_500
        assertFalse(claims.claim("watch-1"))
        // Past the claim's time, a new utterance is its own.
        t = WAKE_CLAIM_TTL_MS
        assertTrue(claims.claim("watch-2"))
        assertTrue(claims.claim("watch-2"), "the same claim asked again gets the same answer")
        // A claim checked a while before it's asked counts from when it came: one that came before the one held is
        // turned down, and one that came after holds from then.
        t = WAKE_CLAIM_TTL_MS + 3_000
        assertFalse(claims.claim("phone-old", at = WAKE_CLAIM_TTL_MS - 500))
        t = 3 * WAKE_CLAIM_TTL_MS
        assertTrue(claims.claim("watch-3", at = 2 * WAKE_CLAIM_TTL_MS + 5_000))
        t = 3 * WAKE_CLAIM_TTL_MS + 4_000
        assertFalse(claims.claim("phone-2"), "within the claim's time of when the watch's came")
    }

    /** A recognizer that plays [script]: each session gets the next step. */
    private class Fake(val script: List<suspend (onReady: () -> Unit, onText: (String) -> Unit) -> WakeSessionEnd>) : WakeRecognizer {
        var sessions = 0
        override suspend fun session(onReady: () -> Unit, onText: (String) -> Unit): WakeSessionEnd {
            val step = script.getOrElse(sessions) { script.last() }
            sessions++
            return step(onReady, onText)
        }
    }

    private fun TestScope.loop(fake: Fake) = WakeLoop(fake, { defaults }) { testScheduler.currentTime }

    @Test
    fun aPartialWithThePhraseEndsTheWindowAtOnceAndReadyIsOnlyTheRealOne() = runTest {
        var ready = 0
        var cancelled = false
        // The recognizer would go on listening: hearing the phrase in a partial cancels it there.
        val fake = Fake(listOf({ onReady, onText ->
            delay(300)
            onReady()
            onReady()
            delay(700)
            onText("헤르메스")
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }))
        val started = testScheduler.currentTime
        assertEquals(WakeWindowEnd.Matched, loop(fake).window(5_000) { ready++ })
        assertEquals(1_000, testScheduler.currentTime - started, "ended when heard, not at the window's end")
        assertTrue(cancelled, "the session was let go")
        assertEquals(1, ready)
        // A recognizer that never says it's ready, nor hears a phrase: the window simply ends, with no "ready".
        var notReady = 0
        val silent = Fake(listOf({ _, _ -> awaitCancellation() }))
        assertEquals(WakeWindowEnd.TimedOut, loop(silent).window(5_000) { notReady++ })
        assertEquals(0, notReady)
    }

    @Test
    fun sessionsAreRenewedWithinTheWindowButNeverSpin() = runTest {
        // A recognizer that gives up at once every time: the loop waits between, never a tight loop.
        val failing = Fake(listOf({ _, _ -> WakeSessionEnd.Failed(8) }))
        assertEquals(WakeWindowEnd.TimedOut, loop(failing).window(60_000))
        // 1 s, 2 s, 4 s … up to a minute between tries: a handful in a minute, not thousands.
        assertTrue(failing.sessions in 2..8, "${failing.sessions} sessions in a minute")
        // Quiet sessions of a normal length follow one another directly.
        val quiet = Fake(listOf({ _, _ -> delay(5_000); WakeSessionEnd.Quiet }))
        assertEquals(WakeWindowEnd.TimedOut, loop(quiet).window(30_000))
        assertEquals(6, quiet.sessions)
    }

    @Test
    fun failuresInEarlierWindowsNeverKeepALaterOneFromTrying() = runTest {
        var failing = true
        val flaky = Fake(listOf({ _, onText ->
            if (failing) {
                WakeSessionEnd.Failed(8)
            } else {
                onText("헤르메스")
                WakeSessionEnd.Quiet
            }
        }))
        val loop = loop(flaky)
        repeat(4) { assertEquals(WakeWindowEnd.TimedOut, loop.window(5_000)) }
        // Recognition is back: the next short window still tries, and hears it.
        failing = false
        assertEquals(WakeWindowEnd.Matched, loop.window(5_000))
    }

    @Test
    fun aRecognizerThatKeepsFailingIsSaidToAndOneListeningAgainClearsIt() = runTest {
        var failing = true
        var failings = 0
        var readies = 0
        val flaky = Fake(listOf({ onReady, _ ->
            if (failing) {
                WakeSessionEnd.Failed(8)
            } else {
                onReady()
                awaitCancellation()
            }
        }))
        val window = launch { loop(flaky).window(Long.MAX_VALUE, onFailing = { failings++ }, onSessionReady = { readies++ }) }
        // Failures at 0, 1 s and 3 s: the third in a row says it isn't listening, once.
        advanceTimeBy(3_100)
        assertEquals(1, failings)
        assertEquals(0, readies)
        failing = false
        // The next try (4 s on) listens, and after a run of failures it's said to only once it keeps listening (2 s).
        advanceTimeBy(4_000)
        assertEquals(0, readies)
        advanceTimeBy(2_000)
        assertEquals(1, readies)
        assertEquals(1, failings)
        window.cancel()
    }

    @Test
    fun aRecognizerThatSaysReadyAndFailsAtOnceStillCountsAsFailingAndAShortListenIsFollowedAtOnce() = runTest {
        var failings = 0
        var readies = 0
        // Ready, then busy at once, over and over: ready alone doesn't clear it.
        val busy = Fake(listOf({ onReady, _ -> onReady(); WakeSessionEnd.Failed(8) }))
        val window = launch { loop(busy).window(Long.MAX_VALUE, onFailing = { failings++ }, onSessionReady = { readies++ }) }
        advanceTimeBy(3_100)
        assertEquals(1, failings, "three in a row, ready or not, and it isn't listening")
        window.cancel()
        // A session that listens and gets a short final result at once is followed directly, not after a second's wait.
        val quick = Fake(listOf({ onReady, _ -> onReady(); delay(300); WakeSessionEnd.Quiet }))
        assertEquals(WakeWindowEnd.TimedOut, loop(quick).window(3_000))
        assertTrue(quick.sessions >= 10, "${quick.sessions} sessions in 3 s")
    }

    @Test
    fun hearingThePhraseRightAfterARunOfFailuresSaysItListensAgain() = runTest {
        var failing = true
        var failings = 0
        var readies = 0
        // Failing, then back: ready, and the phrase heard within a second (before the health timer would say so).
        val flaky = Fake(listOf({ onReady, onText ->
            if (failing) {
                WakeSessionEnd.Failed(8)
            } else {
                onReady()
                delay(500)
                onText("nova what's the time")
                awaitCancellation()
            }
        }))
        val end = async { loop(flaky).window(Long.MAX_VALUE, onFailing = { failings++ }, onSessionReady = { readies++ }) }
        advanceTimeBy(3_100)
        assertEquals(1, failings)
        failing = false
        assertEquals(WakeWindowEnd.Matched, end.await())
        assertEquals(1, readies, "heard: it listens, and says so")
    }

    @Test
    fun noRecognizerStopsAndSaysWhy() = runTest {
        val none = Fake(listOf({ _, _ -> WakeSessionEnd.Unavailable("no_on_device_recognizer") }))
        val loop = loop(none)
        assertEquals(WakeWindowEnd.Unavailable, loop.window(Long.MAX_VALUE))
        assertEquals("no_on_device_recognizer", loop.unavailable)
        assertEquals(1, none.sessions)
    }

    @Test
    fun wordsThatArentTheStartOfAnUtteranceDontWake() = runTest {
        val chatter = Fake(listOf({ _, onText -> delay(2_000); onText("오늘 헤르메스한테 물어봤어"); WakeSessionEnd.Quiet }))
        assertEquals(WakeWindowEnd.TimedOut, loop(chatter).window(5_000))
    }

    @Test
    fun withNoPhraseSetThereIsNoPhrase() {
        // Nothing typed is no phrase at all: no name is built in.
        assertEquals(emptyList<String>(), WakePhrases.parse(""))
        assertEquals(emptyList<String>(), WakePhrases.parse("   "))
        assertFalse(WakePhrases.matches("hello there", WakePhrases.parse("")))
    }
}
