package dev.hermeskotlin.core.settings

import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.wear.watchWakeSettings
import dev.hermeskotlin.wearlink.WatchWakeSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Per-device Background wake phrase settings on [AppSettings]:
 * - [AppSettings.phoneWakeBackground] defaults OFF, preserves pre-existing persisted settings without opting in,
 *   and persists independently without turning on [AppSettings.phoneWake] or [AppSettings.watchWake].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundWakeSettingsRedTest {

    @Test
    fun phoneBackgroundWakeDefaultsOffSurvivesReloadAndStaysIndependent() = runTest {
        val defaults = AppSettings()
        assertFalse(defaults.phoneWake)
        assertFalse(defaults.phoneWakeBackground)
        assertFalse(defaults.phoneWakeAlways, "Always listen is off until turned on")
        assertFalse(defaults.phoneWakeCharging, "Listening while charging is off until turned on")
        assertFalse(defaults.watchWake)

        // Existing settings saved before phoneWakeBackground existed must keep it OFF even when phoneWake is ON.
        val disk = InMemoryKeyValueStore()
        disk.put("settings.v1", """{"theme":"Dark","phoneWake":true,"watchWake":false,"wakePhrases":"nova"}""")
        val store = SettingsStore(disk, backgroundScope)
        val legacy = store.settings.filterNotNull().first()
        assertTrue(legacy.phoneWake)
        assertFalse(legacy.phoneWakeBackground)
        assertFalse(legacy.phoneWakeAlways)
        assertFalse(legacy.phoneWakeCharging)
        assertFalse(legacy.watchWake)

        // Enabling phoneWakeBackground persists across reload without turning on watchWake.
        store.update { it.copy(phoneWakeBackground = true) }
        advanceUntilIdle()

        val reloaded = SettingsStore(disk, backgroundScope).settings.filterNotNull().first()
        assertTrue(reloaded.phoneWakeBackground)
        assertTrue(reloaded.phoneWake)
        assertFalse(reloaded.watchWake, "Enabling Phone background wake must not enable Watch wake")
        assertFalse(watchWakeSettings(reloaded).enabled)

        // Toggling phoneWakeBackground on when master phoneWake is off must not enable master phoneWake.
        store.update { it.copy(phoneWake = false, phoneWakeBackground = false) }
        advanceUntilIdle()
        store.update { it.copy(phoneWakeBackground = true) }
        advanceUntilIdle()

        val bgOnly = SettingsStore(disk, backgroundScope).settings.filterNotNull().first()
        assertTrue(bgOnly.phoneWakeBackground)
        assertFalse(bgOnly.phoneWake, "Toggling Phone background wake must never enable master phoneWake")
        assertFalse(bgOnly.watchWake)
    }

    @Test
    fun disablingOrEnablingPhoneWakeAloneNeverChangesWatchWakeOwnership() {
        val fresh = AppSettings()
        assertFalse(fresh.phoneWake)
        assertFalse(fresh.phoneWakeBackground)
        assertFalse(fresh.watchWake)
        assertEquals("", fresh.wakePhrases)
        assertEquals(WatchWakeSettings(), watchWakeSettings(fresh))

        val phoneOnly = fresh.copy(phoneWake = true, phoneWakeBackground = true, wakePhrases = "nova")
        assertEquals(WatchWakeSettings(enabled = false, phrases = "nova"), watchWakeSettings(phoneOnly))

        val watchOnly = fresh.copy(watchWake = true, wakePhrases = "nova", wakeEndSilenceMs = 3_500)
        assertFalse(watchOnly.phoneWake)
        assertFalse(watchOnly.phoneWakeBackground)
        assertEquals(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 3_500), watchWakeSettings(watchOnly))
    }
}
