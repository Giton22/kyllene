package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.voice.isVoiceStopCommand
import dev.hermeskotlin.wearlink.PHONE_SUSTAINED_GAP_MS
import dev.hermeskotlin.wearlink.PHONE_SUSTAINED_WINDOW_MS
import dev.hermeskotlin.wearlink.WAKE_PLAYBACK_COOLDOWN_MS
import dev.hermeskotlin.wearlink.WAKE_SCREEN_WINDOW_MS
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
        assertEquals(listOf(0), openAtWake, "background recognizer must release mic before handing off to the chat's voice")

        // Staying on / duplicate ON must not mint a fresh budget.
        screenOn.value = true
        step(60_000)
        assertEquals(1, backgroundRecognizer.sessions)
        assertEquals(1, backgroundWakes.size)
    }

    @Test
    fun aPhoneThatCantStartTheHiddenWakeNeverClaimsTheUtterance() = runTest {
        val settings = MutableStateFlow<AppSettings?>(AppSettings(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova"))
        val visible = MutableStateFlow(true)
        val screenOn = MutableStateFlow(true)
        var claims = 0
        var ready = false
        val backgroundWakes = mutableListOf<Int>()
        val backgroundRecognizer = FakeRecognizer { onReady, onText ->
            onReady()
            delay(1_000)
            onText("nova")
            awaitCancellation()
        }
        val runner = PhoneWakeRunner(
            recognizer = FakeRecognizer { _, _ -> awaitCancellation() },
            settings = settings,
            visible = visible,
            screenOn = screenOn,
            busy = MutableStateFlow(false),
            now = { testScheduler.currentTime },
            allowed = { true },
            chatInFront = { false },
            claim = { claims++; true },
            wake = { true },
            backgroundRecognizer = backgroundRecognizer,
            standbyArmed = MutableStateFlow(true),
            backgroundWake = { backgroundWakes += it; true },
            backgroundReady = { ready },
        )
        runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        visible.value = false
        runCurrent()

        // Heard, but the phone has no verified chat to start in: it doesn't claim, so the watch may take the utterance.
        screenOn.value = false
        step(200)
        screenOn.value = true
        step(2_500)
        assertEquals(1, backgroundRecognizer.sessions)
        assertEquals(0, claims, "a phone that can't start never takes the utterance from the watch")
        assertTrue(backgroundWakes.isEmpty())

        // Able to start, it claims and starts once.
        ready = true
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)
        screenOn.value = false
        step(200)
        screenOn.value = true
        step(2_500)
        assertEquals(1, claims)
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
        assertFalse(handoffCompleted, "the handoff to the chat's voice must wait until wake recognizer releases mic")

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

    private class Sustained(scope: TestScope, settings: AppSettings, heard: Boolean = false, saver: Boolean = false, sessionMs: Long? = null) {
        val settings = MutableStateFlow<AppSettings?>(settings)
        val visible = MutableStateFlow(false)
        val screenOn = MutableStateFlow(false)
        val busy = MutableStateFlow(false)
        val armed = MutableStateFlow(true)
        val charging = MutableStateFlow(false)
        /** Battery Saver: unplugged, the options keep to the standard standby's windows. */
        val batterySaver = MutableStateFlow(saver)
        var onDevice = true
        /** Sessions fail at once, as a recognizer that is busy or broken does. */
        var failing = false
        var policy = true
        var ready = true
        /** A start made is still on its way to the voice; false: it came to nothing (no stored login, say). */
        var starting = true
        var claims = 0
        val sustainedWakes = mutableListOf<Int>()
        val screenOnWakes = mutableListOf<Int>()
        val foreground = FakeRecognizer { _, _ -> awaitCancellation() }
        val background = FakeRecognizer { onReady, onText ->
            if (!onDevice) return@FakeRecognizer WakeSessionEnd.Unavailable("no on-device recognizer")
            if (failing) return@FakeRecognizer WakeSessionEnd.Failed(8)
            onReady()
            if (sessionMs != null) {
                delay(sessionMs)
                return@FakeRecognizer WakeSessionEnd.Quiet
            }
            if (heard) {
                delay(1_000)
                onText("nova what's the weather")
            }
            awaitCancellation()
        }
        val runner = PhoneWakeRunner(
            recognizer = foreground,
            settings = this.settings,
            visible = visible,
            screenOn = screenOn,
            busy = busy,
            now = { scope.testScheduler.currentTime },
            allowed = { true },
            chatInFront = { false },
            claim = { claims++; true },
            wake = { error("out of sight nothing starts in the chat screen") },
            backgroundRecognizer = background,
            standbyArmed = armed,
            backgroundWake = { screenOnWakes += it; true },
            charging = charging,
            sustainedAllowed = { policy },
            sustainedReady = { ready },
            sustainedWake = { sustainedWakes += it; true },
            sustainedStarting = { starting },
            batterySaver = batterySaver,
            // A device with no on-device recognizer at all is known before trying.
            backgroundUnavailableNow = { !onDevice },
        )
    }

    private val always = AppSettings(phoneWake = true, phoneWakeBackground = true, phoneWakeAlways = true, wakePhrases = "nova")

    @Test
    fun withBatterySaverAlwaysListenKeepsToTheStandardStandbysBoundedWindowsWithAPauseBetween() = runTest {
        // Off by default: screen off and out of sight, nothing listens, however long.
        val off = Sustained(this, AppSettings(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova"))
        off.runner.start(backgroundScope)
        step(10 * 60_000L)
        assertEquals(0, off.background.sessions + off.foreground.sessions, "neither option on: no listening with the screen off")

        // Battery Saver on and unplugged: the phone's standard standby, not continuous.
        val t = Sustained(this, always, saver = true)
        t.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        assertEquals(1, t.background.open, "Always listen: the on-device recognizer listens with the screen off")
        assertEquals(0, t.foreground.sessions, "never the network recognizer out of sight")

        // Bounded: the window closes at 30 s, then nothing listens for the pause.
        step(PHONE_SUSTAINED_WINDOW_MS)
        assertEquals(0, t.background.open, "a sustained window is at most 30 s")
        step(PHONE_SUSTAINED_GAP_MS - 1_000)
        assertEquals(1, t.background.sessions, "a pause follows each window")
        step(2_000)
        assertEquals(2, t.background.sessions)
        assertEquals(1, t.background.open, "then the next window")
        assertTrue(t.sustainedWakes.isEmpty() && t.screenOnWakes.isEmpty() && t.claims == 0, "nothing heard, nothing starts")

        // The screen turning on in a pause cuts it short: a phrase said as it comes on is heard, as without the option.
        step(PHONE_SUSTAINED_WINDOW_MS + 5_000)
        assertEquals(0, t.background.open)
        t.screenOn.value = true
        step(100)
        assertEquals(3, t.background.sessions, "screen-on in a pause opens the next window at once")
        assertEquals(1, t.background.open, "one window, not a screen-on window beside it")
        assertEquals(0, t.foreground.sessions)
        step(PHONE_SUSTAINED_WINDOW_MS)
        t.screenOn.value = false
        runCurrent()

        // Coming into view ends a window, and the pause after it holds when the app goes again.
        step(PHONE_SUSTAINED_GAP_MS + 100)
        assertEquals(1, t.background.open)
        t.visible.value = true
        runCurrent()
        assertEquals(0, t.background.open, "in view, sustained listening stops")
        t.visible.value = false
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        assertEquals(0, t.background.open, "out of view again, the pause still holds")
        step(PHONE_SUSTAINED_GAP_MS)
        assertEquals(1, t.background.open, "then it listens again")

        // The platform's checks (microphone allowed and not muted, the notification posted) end the window at once.
        t.policy = false
        step(300)
        assertEquals(0, t.background.open, "a failed check ends the window")
        step(PHONE_SUSTAINED_GAP_MS * 3)
        assertEquals(0, t.background.open, "and none opens while it fails")
        t.policy = true
        step(PHONE_SUSTAINED_GAP_MS + 100)
        assertEquals(1, t.background.open)

        // Turning the option off ends it; standby stopped ends it.
        t.settings.value = always.copy(phoneWakeAlways = false)
        runCurrent()
        assertEquals(0, t.background.open, "option off: listening stops")
        step(5 * 60_000L)
        assertEquals(0, t.background.open)
        t.settings.value = always
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        assertEquals(1, t.background.open)
        t.armed.value = false
        runCurrent()
        assertEquals(0, t.background.open, "standby stopped: listening stops")
    }

    @Test
    fun withBatterySaverAPhraseHeardClaimsOnceAndStartsAndTheNextWindowWaitsOutThePause() = runTest {
        val t = Sustained(this, always.copy(wakeEndSilenceMs = 3_500), heard = true, saver = true)
        t.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_500)
        assertEquals(1, t.claims, "heard: the utterance is claimed once")
        assertEquals(listOf(3_500), t.sustainedWakes, "started as a sustained wake (it may be locked), the screen off")
        assertTrue(t.screenOnWakes.isEmpty())
        assertEquals(0, t.background.open, "the recognizer has let go before the voice starts")

        // The voice runs, then is idle: listening comes back once the pause after that window is over, not before.
        t.busy.value = true
        step(20_000)
        assertEquals(1, t.background.sessions, "nothing listens while the voice is busy")
        t.busy.value = false
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_000)
        assertEquals(1, t.background.sessions, "the one-minute pause after the window holds past the voice")
        step(PHONE_SUSTAINED_GAP_MS)
        assertEquals(2, t.background.sessions)

        // A start that came to nothing (the voice never became busy) doesn't leave listening stopped.
        step(PHONE_SUSTAINED_GAP_MS + 5_000)
        assertTrue(t.background.sessions >= 3, "a wake that started nothing is followed by listening again")

        // A device that can't start doesn't claim the utterance.
        val claimsBefore = t.claims
        val wakesBefore = t.sustainedWakes.size
        t.ready = false
        step(PHONE_SUSTAINED_GAP_MS + PHONE_SUSTAINED_WINDOW_MS)
        assertEquals(claimsBefore, t.claims, "can't start: no claim")
        assertEquals(wakesBefore, t.sustainedWakes.size)
    }

    @Test
    fun alwaysListenListensContinuouslyScreenOffSessionAfterSessionAndBatterySaverOnlyHoldsItUnplugged() = runTest {
        // Sessions that end by themselves every 8 s, as a recognizer hearing silence does.
        val t = Sustained(this, always, sessionMs = 8_000)
        t.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        assertEquals(1, t.background.open, "Always listen: it listens with the screen off")
        // Every second of the next two minutes, a session is listening: no window running out, no pause.
        repeat(120) {
            step(1_000)
            assertEquals(1, t.background.open, "listening at ${it + 1} s")
        }
        assertTrue(t.background.sessions >= 15, "session after session: ${t.background.sessions}")
        assertEquals(0, t.foreground.sessions, "never the network recognizer out of sight")
        assertFalse(t.runner.backgroundUnavailable.value)

        // Battery Saver on, unplugged: the standard standby's windows instead (a pause after 30 s).
        t.batterySaver.value = true
        step(100)
        assertEquals(1, t.background.open)
        step(PHONE_SUSTAINED_WINDOW_MS + 1_000)
        assertEquals(0, t.background.open, "with Battery Saver, the 30-second window ends and a pause follows")
        // Plugged in, Battery Saver doesn't hold it: continuous again at once.
        t.charging.value = true
        step(100)
        assertEquals(1, t.background.open)
        step(PHONE_SUSTAINED_GAP_MS)
        assertEquals(1, t.background.open, "charging: no pause")
        // Unplugged with Battery Saver off: continuous.
        t.charging.value = false
        t.batterySaver.value = false
        step(100)
        assertEquals(1, t.background.open)
        step(PHONE_SUSTAINED_GAP_MS)
        assertEquals(1, t.background.open)
    }

    @Test
    fun continuousListeningHeardClaimsOnceStartsAndListensAgainOnceIdleWithNoPause() = runTest {
        val t = Sustained(this, always.copy(wakeEndSilenceMs = 3_500), heard = true)
        t.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_500)
        assertEquals(1, t.claims, "heard: the utterance is claimed once")
        assertEquals(listOf(3_500), t.sustainedWakes, "started as a sustained wake, the screen off")
        assertEquals(0, t.background.open, "the recognizer has let go before the voice starts")
        t.busy.value = true
        step(20_000)
        assertEquals(1, t.background.sessions, "nothing listens while the voice is busy")
        t.busy.value = false
        step(WAKE_PLAYBACK_COOLDOWN_MS - 500)
        assertEquals(1, t.background.sessions, "the playback cooldown holds")
        step(1_000)
        assertEquals(2, t.background.sessions, "then it listens again, with no pause")
        // A phone that can't start doesn't claim the utterance.
        t.busy.value = true
        runCurrent()
        val claimsBefore = t.claims
        t.ready = false
        t.busy.value = false
        step(WAKE_PLAYBACK_COOLDOWN_MS + 3_000)
        assertEquals(claimsBefore, t.claims, "can't start: no claim")
    }

    @Test
    fun continuousListeningIsBackAtOnceAfterAShortFinalResultOrAPhraseThatDoesntStart() = runTest {
        // Sessions that listen and end on a short final result 300 ms in: the next follows directly, never a gap.
        val quick = Sustained(this, always, sessionMs = 300)
        quick.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        repeat(30) {
            step(100)
            assertEquals(1, quick.background.open, "listening at ${(it + 1) * 100} ms")
        }
        // A phrase heard that this phone can't start on (not ready, so no claim): listening again at once, not a second on.
        val refused = Sustained(this, always, heard = true)
        refused.ready = false
        refused.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS)
        val before = refused.background.sessions
        step(10_000)
        assertTrue(refused.background.sessions - before >= 9, "a session a second, each hearing the phrase: ${refused.background.sessions - before}")
        assertEquals(0, refused.claims)
    }

    @Test
    fun aStartThatComesToNothingOnItsWayLeavesContinuousListeningBackAtOnce() = runTest {
        // Heard, claimed and started; on its way the start finds it can't (no stored login), and no voice comes.
        val failed = Sustained(this, always, heard = true)
        failed.starting = false
        failed.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_100)
        assertEquals(1, failed.claims)
        assertEquals(1, failed.background.open, "listening again at once, not two seconds on")
        // A start still on its way gets the microphone first.
        val slow = Sustained(this, always, heard = true)
        slow.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_100)
        assertEquals(1, slow.claims)
        assertEquals(0, slow.background.open, "the start on its way takes the microphone first")
    }

    @Test
    fun withBatterySaverAScreenOnSeenWhileInViewStillEndsThePause() = runTest {
        val t = Sustained(this, always, saver = true)
        t.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        step(PHONE_SUSTAINED_WINDOW_MS)
        assertEquals(0, t.background.open, "in the pause")
        // In view meanwhile, the screen goes off and on; out of view again, that screen-on has ended the pause.
        t.visible.value = true
        runCurrent()
        t.screenOn.value = true
        runCurrent()
        t.screenOn.value = false
        runCurrent()
        t.visible.value = false
        step(100)
        assertEquals(1, t.background.open, "the pause is over: the screen turned on since it began")
    }

    @Test
    fun withNoOnDeviceRecognizerOrdinaryStandbySaysItCantListenFromTheStart() = runTest {
        val t = Sustained(this, AppSettings(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova"))
        t.onDevice = false
        t.runner.start(backgroundScope)
        runCurrent()
        assertTrue(t.runner.backgroundUnavailable.value, "said as standby arms, before any window")
        assertEquals(0, t.background.sessions)
        val ok = Sustained(this, AppSettings(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova"))
        ok.runner.start(backgroundScope)
        runCurrent()
        assertFalse(ok.runner.backgroundUnavailable.value)
    }

    @Test
    fun alwaysListenWhileChargingListensOnlyOnTheChargerAndUnpluggedGoesBackToTheScreenOnWindow() = runTest {
        val t = Sustained(this, AppSettings(phoneWake = true, phoneWakeBackground = true, phoneWakeCharging = true, wakePhrases = "nova"))
        t.runner.start(backgroundScope)
        step(5 * 60_000L)
        assertEquals(0, t.background.sessions, "not charging: no listening with the screen off")

        t.charging.value = true
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        assertEquals(1, t.background.open, "charging: it listens with the screen off")
        step(10 * 60_000L)
        assertEquals(1, t.background.open, "all along")

        t.charging.value = false
        runCurrent()
        assertEquals(0, t.background.open, "unplugged: listening stops at once")
        step(5 * 60_000L)
        assertEquals(1, t.background.sessions)

        // Unplugged, the screen-on window is back: a genuine off -> on edge opens one short window.
        t.screenOn.value = true
        step(3_000)
        assertEquals(2, t.background.sessions, "unplugged: back to the screen-on window")
        step(10_000)
        assertEquals(0, t.background.open, "which is the short one")

        // On the charger, a screen-on edge opens no second window beside sustained listening.
        t.screenOn.value = false
        t.charging.value = true
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        assertEquals(1, t.background.open)
        t.screenOn.value = true
        step(500)
        assertEquals(1, t.background.open, "one recognizer at a time")

        // Unplugged just after a screen-on edge: what's left of that edge's window is used.
        t.screenOn.value = false
        runCurrent()
        val before = t.background.sessions
        t.screenOn.value = true
        step(1_000)
        assertEquals(before, t.background.sessions, "continuous listening goes on through the edge")
        t.charging.value = false
        step(100)
        assertEquals(before + 1, t.background.sessions, "unplugged: the rest of the screen-on window")
        assertEquals(1, t.background.open)
        step(WAKE_SCREEN_WINDOW_MS)
        assertEquals(0, t.background.open, "no more than the five seconds from the edge")

        // The other way round: the screen-on window opened unplugged, then plugged in and out within it.
        t.screenOn.value = false
        runCurrent()
        step(WAKE_PLAYBACK_COOLDOWN_MS)
        val before2 = t.background.sessions
        t.screenOn.value = true
        step(1_000)
        assertEquals(before2 + 1, t.background.sessions, "the ordinary screen-on window")
        t.charging.value = true
        step(1_000)
        assertEquals(before2 + 2, t.background.sessions, "plugged in: continuous listening takes over")
        t.charging.value = false
        step(100)
        assertEquals(before2 + 3, t.background.sessions, "unplugged again: what's left of the window it cut short")
        assertEquals(1, t.background.open)
        step(3_000)
        assertEquals(0, t.background.open, "no more than the five seconds from the edge")

        // Plugged in and out twice within one screen-on window: what's left of it each time.
        t.screenOn.value = false
        runCurrent()
        step(WAKE_PLAYBACK_COOLDOWN_MS)
        val before3 = t.background.sessions
        t.screenOn.value = true
        step(500)
        assertEquals(before3 + 1, t.background.sessions, "the ordinary screen-on window")
        t.charging.value = true
        step(500)
        t.charging.value = false
        step(100)
        assertEquals(before3 + 3, t.background.sessions, "unplugged: the rest of it")
        t.charging.value = true
        step(500)
        t.charging.value = false
        step(100)
        assertEquals(before3 + 5, t.background.sessions, "unplugged again: still the rest of it")
        assertEquals(1, t.background.open)
        step(WAKE_SCREEN_WINDOW_MS)
        assertEquals(0, t.background.open, "no more than the five seconds from the edge")
    }

    @Test
    fun aRecognizerThatKeepsFailingIsSaidNotToListenUntilASessionListensAgain() = runTest {
        val t = Sustained(this, always)
        t.failing = true
        t.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        assertFalse(t.runner.backgroundUnavailable.value, "one failure isn't a recognizer that can't listen")
        step(5_000)
        assertTrue(t.runner.backgroundUnavailable.value, "three in a row: it says it isn't listening")
        t.failing = false
        step(70_000)
        assertFalse(t.runner.backgroundUnavailable.value, "a session listens again: said so")
        assertEquals(1, t.background.open)

        // Ordinary standby says so too: no on-device recognizer at a screen-on window.
        val o = Sustained(this, AppSettings(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova"))
        o.onDevice = false
        o.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        o.screenOn.value = true
        step(1_000)
        assertTrue(o.runner.backgroundUnavailable.value, "the screen-on window found nothing to listen with")
    }

    @Test
    fun alwaysListenWithNoOnDeviceRecognizerSaysItCantListenTriesNowAndThenAndTakesOneUpOnceThere() = runTest {
        val t = Sustained(this, always)
        t.onDevice = false
        t.runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 100)
        assertTrue(t.runner.backgroundUnavailable.value, "it says it can't listen rather than claiming it does")
        step(30 * 60_000L)
        assertTrue(t.background.sessions in 2..32, "tried about once a minute, not over and over: ${t.background.sessions}")
        assertEquals(0, t.foreground.sessions, "nor falls back to the network recognizer out of sight")
        assertTrue(t.runner.backgroundUnavailable.value)

        // The recognizer installed meanwhile: taken up at the next try, and it's said to listen again.
        t.onDevice = true
        step(PHONE_SUSTAINED_GAP_MS + PHONE_SUSTAINED_WINDOW_MS)
        assertEquals(false, t.runner.backgroundUnavailable.value)
        assertTrue(t.background.open == 1 || t.background.sessions > 0)
    }
}
