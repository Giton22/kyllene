package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.voice.isVoiceStopCommand
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import dev.hermeskotlin.wearlink.WakeRecognizer
import dev.hermeskotlin.wearlink.WakeSessionEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Background wake window behavior on [PhoneWakeRunner]:
 * - Hidden windows require admitted standby ([standbyArmed]), [AppSettings.phoneWake] + [AppSettings.phoneWakeBackground],
 *   and a genuine screen OFF -> ON edge; they run strictly on [backgroundRecognizer] and dispatch to [backgroundWake]
 *   without requiring a screen ViewModel ([chatInFront]).
 * - Duplicate ON, hidden entry, resume, setting churn, un-admitted standby, default OFF, busy voice, revoked policy,
 *   and counterpart claim denial never start a background command.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBackgroundWakeRunnerRedTest {

    private class FakeRecognizer(
        private val script: suspend (onReady: () -> Unit, onText: (String) -> Unit) -> WakeSessionEnd,
    ) : WakeRecognizer {
        var sessions = 0
        var open = 0
        var cancelled = 0

        override suspend fun session(onReady: () -> Unit, onText: (String) -> Unit): WakeSessionEnd {
            sessions++
            open++
            try {
                return script(onReady, onText)
            } catch (e: CancellationException) {
                cancelled++
                throw e
            } finally {
                open--
            }
        }
    }

    private fun TestScope.step(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun admittedStandbyAllowsFiveSecondScreenOnWindowWhileHiddenUsingBackgroundRecognizerOnly() = runTest {
        val settings = MutableStateFlow<AppSettings?>(
            AppSettings(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova", wakeEndSilenceMs = 3_500),
        )
        val visible = MutableStateFlow(true)
        val screenOn = MutableStateFlow(true)
        val busy = MutableStateFlow(false)
        val standbyArmed = MutableStateFlow(false)
        var claims = 0
        val foregroundWakes = mutableListOf<Int>()
        val backgroundWakes = mutableListOf<Int>()
        val openAtWake = mutableListOf<Int>()

        val foregroundRecognizer = FakeRecognizer { _, _ -> awaitCancellation() }
        val backgroundRecognizer = FakeRecognizer { onReady, onText ->
            onReady()
            delay(1_000)
            onText("nova check status")
            awaitCancellation()
        }
        val runner = PhoneWakeRunner(
            recognizer = foregroundRecognizer,
            settings = settings,
            visible = visible,
            screenOn = screenOn,
            busy = busy,
            now = { testScheduler.currentTime },
            allowed = { true },
            chatInFront = { false },
            claim = { claims++; true },
            wake = { foregroundWakes += it; true },
            backgroundRecognizer = backgroundRecognizer,
            standbyArmed = standbyArmed,
            backgroundWake = { ms ->
                backgroundWakes += ms
                openAtWake += backgroundRecognizer.open
                true
            },
        )
        runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        // Leave foreground while standby is NOT yet admitted: hidden OFF -> ON must not open any recognizer.
        visible.value = false
        runCurrent()
        screenOn.value = false
        step(200)
        screenOn.value = true
        step(2_000)
        assertEquals(0, backgroundRecognizer.sessions, "unadmitted standby must never listen in background")
        assertEquals(0, foregroundRecognizer.sessions)
        assertTrue(backgroundWakes.isEmpty())

        // Admit standby: setting churn or staying screen-on must not mint a window without an OFF -> ON edge.
        standbyArmed.value = true
        step(1_000)
        settings.value = settings.value?.copy(phoneWakeBackground = false)
        runCurrent()
        settings.value = settings.value?.copy(phoneWakeBackground = true)
        step(1_000)
        assertEquals(0, backgroundRecognizer.sessions, "standby admission or setting churn without OFF->ON must not listen")

        // Genuine screen OFF -> ON while hidden opens one bounded window on backgroundRecognizer only.
        screenOn.value = false
        step(200)
        screenOn.value = true
        step(2_500)

        assertEquals(0, foregroundRecognizer.sessions, "hidden background wake must not use the foreground recognizer")
        assertEquals(1, backgroundRecognizer.sessions, "genuine hidden OFF->ON must open one background window")
        assertEquals(1, claims, "matched hidden wake must arbitrate mutual paired WakeClaim")
        assertTrue(foregroundWakes.isEmpty())
        assertEquals(listOf(3_500), backgroundWakes, "missing Activity/ViewModel must dispatch through backgroundWake")
        assertEquals(listOf(0), openAtWake, "background recognizer must release mic before handing off to Talk/Live")

        // Staying on / duplicate ON must not mint a fresh budget.
        screenOn.value = true
        step(60_000)
        assertEquals(1, backgroundRecognizer.sessions)
        assertEquals(1, backgroundWakes.size)
    }

    @Test
    fun defaultOffBackgroundWakeNeverListensAfterVisibleToHiddenScreenOffToOn() = runTest {
        val recognizer = FakeRecognizer { onReady, onText ->
            onReady()
            delay(500)
            onText("nova")
            awaitCancellation()
        }
        val settings = MutableStateFlow<AppSettings?>(AppSettings(phoneWake = true, wakePhrases = "nova"))
        val visible = MutableStateFlow(true)
        val screenOn = MutableStateFlow(true)
        val busy = MutableStateFlow(false)
        val standbyArmed = MutableStateFlow(true)
        var claims = 0
        var wakes = 0
        val runner = PhoneWakeRunner(
            recognizer = recognizer,
            settings = settings,
            visible = visible,
            screenOn = screenOn,
            busy = busy,
            now = { testScheduler.currentTime },
            allowed = { true },
            chatInFront = { false },
            claim = { claims++; true },
            wake = { wakes++; true },
            backgroundRecognizer = recognizer,
            standbyArmed = standbyArmed,
            backgroundWake = { wakes++; true },
        )
        runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        visible.value = false
        runCurrent()
        screenOn.value = false
        step(200)
        screenOn.value = true
        step(6_000)

        assertEquals(0, recognizer.sessions, "with background wake default OFF, hidden mode must not listen")
        assertEquals(0, claims)
        assertEquals(0, wakes)
    }

    @Test
    fun standbyStopPolicyRevocationAndCounterpartClaimDenialCancelHiddenWakeImmediately() = runTest {
        val settings = MutableStateFlow<AppSettings?>(
            AppSettings(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova"),
        )
        val visible = MutableStateFlow(false)
        val screenOn = MutableStateFlow(false)
        val busy = MutableStateFlow(false)
        val standbyArmed = MutableStateFlow(true)
        var policyAllowed = true
        var claimResult = true
        var backgroundWakes = 0

        val backgroundRecognizer = FakeRecognizer { onReady, onText ->
            onReady()
            delay(1_500)
            onText("nova")
            awaitCancellation()
        }
        val runner = PhoneWakeRunner(
            recognizer = FakeRecognizer { _, _ -> awaitCancellation() },
            settings = settings,
            visible = visible,
            screenOn = screenOn,
            busy = busy,
            now = { testScheduler.currentTime },
            allowed = { true },
            chatInFront = { false },
            claim = { claimResult },
            wake = { error("foreground wake must not run while hidden") },
            backgroundRecognizer = backgroundRecognizer,
            standbyArmed = standbyArmed,
            backgroundWake = { backgroundWakes++; true },
            backgroundAllowed = { policyAllowed },
        )
        runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        // Start a hidden window, then simulate Stop disarming standby before the match lands.
        screenOn.value = true
        step(500)
        assertEquals(1, backgroundRecognizer.open)

        var handoffCompleted = false
        val waiter = backgroundScope.launch {
            VoiceMedia.wakeReleased()
            handoffCompleted = true
        }
        runCurrent()
        assertFalse(handoffCompleted)

        standbyArmed.value = false
        runCurrent()
        assertEquals(0, backgroundRecognizer.open, "Stop/disarm must cancel active hidden recognizer immediately")
        assertTrue(handoffCompleted, "mic handoff must complete on disarm")
        waiter.cancel()
        step(3_000)
        assertEquals(0, backgroundWakes)

        // Re-arm, trigger hidden match, but deny counterpart WakeClaim: nothing starts.
        standbyArmed.value = true
        claimResult = false
        screenOn.value = false
        step(200)
        screenOn.value = true
        step(3_000)
        assertEquals(2, backgroundRecognizer.sessions)
        assertEquals(0, backgroundWakes, "paired watch claiming first must block phone background wake")

        // Policy revoked (e.g. mic muted or device locked): hidden OFF -> ON opens no recognizer.
        claimResult = true
        policyAllowed = false
        screenOn.value = false
        step(200)
        screenOn.value = true
        step(3_000)
        assertEquals(2, backgroundRecognizer.sessions, "revoked privacy/lock policy must deny hidden window")
        assertEquals(0, backgroundWakes)
    }

    @Test
    fun cooldownEmptyPhrasesBusyClaimDenialMicHandoffAndStopControlsHold() = runTest {
        assertTrue(isVoiceStopCommand("Stop."))
        assertTrue(isVoiceStopCommand("stop"))
        assertFalse(isVoiceStopCommand("stop by the store later"))

        val recognizer = FakeRecognizer { onReady, _ ->
            onReady()
            awaitCancellation()
        }
        val settings = MutableStateFlow<AppSettings?>(AppSettings(phoneWake = true, wakePhrases = "nova"))
        val visible = MutableStateFlow(false)
        val screenOn = MutableStateFlow(true)
        val busy = MutableStateFlow(false)
        val runner = PhoneWakeRunner(
            recognizer = recognizer,
            settings = settings,
            visible = visible,
            screenOn = screenOn,
            busy = busy,
            now = { testScheduler.currentTime },
            allowed = { true },
            chatInFront = { true },
            claim = { false },
            wake = { error("must not wake when claim is denied or busy") },
        )
        runner.start(backgroundScope)

        // Cooldown: becoming idle starts a 4 s playback cooldown during which no window opens.
        busy.value = true
        runCurrent()
        busy.value = false
        runCurrent()
        visible.value = true
        step(1_500)
        assertEquals(0, recognizer.sessions, "must respect playback cooldown after voice goes idle")

        // After cooldown, visible window opens and holds VoiceMedia until cancelled by busy/opt-out.
        visible.value = false
        step(WAKE_PLAYBACK_COOLDOWN_MS)
        visible.value = true
        step(1_000)
        assertEquals(1, recognizer.open)

        var handoffCompleted = false
        val waiter = backgroundScope.launch {
            VoiceMedia.wakeReleased()
            handoffCompleted = true
        }
        runCurrent()
        assertFalse(handoffCompleted, "Talk/Live handoff must wait until wake recognizer releases mic")

        // Capture/Live taking mic cancels wake immediately and completes handoff.
        busy.value = true
        runCurrent()
        assertEquals(0, recognizer.open)
        assertTrue(handoffCompleted, "mic handoff must complete once wake recognizer cancels")
        waiter.cancel()

        // Empty phrases never open a session.
        busy.value = false
        settings.value = AppSettings(phoneWake = true, wakePhrases = "")
        visible.value = false
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        visible.value = true
        step(2_000)
        assertEquals(1, recognizer.sessions, "empty phrases must not open a recognizer session")
    }
}
