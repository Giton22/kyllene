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
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #661 Phase 1 RED + guardrail tests on [PhoneWakeRunner].
 *
 * Pre-edit behavioral substitute note:
 * Until Phase 2 introduces the typed microphone FGS standby-admission seam on [PhoneWakeRunner] /
 * `PhoneWakeController`, [explicitBackgroundOptInAllowsFiveSecondScreenOnWindowAfterVisibleToHiddenWithoutChatInFront]
 * exercises [PhoneWakeRunner]'s existing constructor with an explicit Phone background-wake opt-in discovered from
 * [AppSettings.serializer]. In Phase 2, if [PhoneWakeRunner] receives an explicit FGS-admission state flow,
 * wire that flow here so truthful standby requires FGS admission.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalSerializationApi::class)
class PhoneBackgroundWakeRunnerRedTest {

    private val defaultEncodingJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private fun phoneBackgroundWakeKey(): String? {
        val descriptor = AppSettings.serializer().descriptor
        return (0 until descriptor.elementsCount)
            .filter { descriptor.getElementDescriptor(it).kind == PrimitiveKind.BOOLEAN }
            .map { descriptor.getElementName(it) }
            .firstOrNull { name ->
                name != "phoneWake" &&
                    name != "watchWake" &&
                    name.contains("wake", ignoreCase = true) &&
                    !name.contains("watch", ignoreCase = true)
            }
    }

    private fun withBackgroundWakeEnabled(base: AppSettings, key: String): AppSettings {
        val encoded = defaultEncodingJson.encodeToJsonElement(AppSettings.serializer(), base).jsonObject
        return defaultEncodingJson.decodeFromJsonElement(
            AppSettings.serializer(),
            JsonObject(encoded + (key to JsonPrimitive(true))),
        )
    }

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
    fun explicitBackgroundOptInAllowsFiveSecondScreenOnWindowAfterVisibleToHiddenWithoutChatInFront() = runTest {
        val optInKey = assertNotNull(
            phoneBackgroundWakeKey(),
            "#661: AppSettings lacks a dedicated Phone background-wake opt-in boolean separate from phoneWake",
        )
        val settings = MutableStateFlow<AppSettings?>(
            withBackgroundWakeEnabled(
                AppSettings(phoneWake = true, wakePhrases = "nova", wakeEndSilenceMs = 3_500),
                optInKey,
            ),
        )
        val visible = MutableStateFlow(true)
        val screenOn = MutableStateFlow(true)
        val busy = MutableStateFlow(false)
        var chatInFront = false
        var claims = 0
        val wakes = mutableListOf<Int>()
        val openAtWake = mutableListOf<Int>()
        val recognizer = FakeRecognizer { onReady, onText ->
            onReady()
            delay(1_000)
            onText("nova check status")
            awaitCancellation()
        }
        val runner = PhoneWakeRunner(
            recognizer = recognizer,
            settings = settings,
            visible = visible,
            screenOn = screenOn,
            busy = busy,
            now = { testScheduler.currentTime },
            allowed = { true },
            chatInFront = { chatInFront },
            claim = { claims++; true },
            wake = { ms ->
                wakes += ms
                openAtWake += recognizer.open
                true
            },
        )
        runner.start(backgroundScope)
        step(WAKE_PLAYBACK_COOLDOWN_MS + 1_000L)

        // Armed while visible, then app leaves foreground with no Activity/ChatScreen/ViewModel bound.
        visible.value = false
        chatInFront = false
        runCurrent()

        // Actual screen OFF -> ON transition opens one bounded 5-second wake window without reopening UI.
        screenOn.value = false
        step(200)
        screenOn.value = true
        step(2_500)

        assertEquals(1, recognizer.sessions, "#661: hidden screen OFF->ON after opt-in must open a wake window")
        assertEquals(1, claims, "matched hidden wake must arbitrate mutual paired WakeClaim")
        assertEquals(listOf(3_500), wakes, "missing running Activity/ViewModel must not block app-scoped wake start")
        assertEquals(listOf(0), openAtWake, "recognizer must release microphone before handing off to Talk/Live")

        // Duplicate ON / staying on must not mint a fresh listening budget.
        step(60_000)
        assertEquals(1, recognizer.sessions)
        assertEquals(1, wakes.size)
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
