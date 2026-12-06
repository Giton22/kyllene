package dev.hermeskotlin.core.settings

import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.wear.watchWakeSettings
import dev.hermeskotlin.wearlink.WatchWakeSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #661 Phase 1 RED tests for per-device Background wake phrase settings on [AppSettings]:
 * - Phone gets its own opt-in boolean setting separate from [AppSettings.phoneWake] and [AppSettings.watchWake],
 *   defaulting OFF and preserving legacy pre-#661 persisted settings.
 * - Phone and Watch wake settings stay independent; enabling Phone wake options must not enable Watch wake.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalSerializationApi::class)
class BackgroundWakeSettingsRedTest {

    private val defaultEncodingJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /** Discovers any Phone-scoped background-wake boolean property on [AppSettings] without assuming its exact name. */
    private fun phoneBackgroundWakeKeys(): List<String> {
        val descriptor = AppSettings.serializer().descriptor
        return (0 until descriptor.elementsCount)
            .filter { descriptor.getElementDescriptor(it).kind == PrimitiveKind.BOOLEAN }
            .map { descriptor.getElementName(it) }
            .filter { name ->
                name != "phoneWake" &&
                    name != "watchWake" &&
                    name.contains("wake", ignoreCase = true) &&
                    !name.contains("watch", ignoreCase = true)
            }
    }

    @Test
    fun phoneSettingsExposesDedicatedBackgroundWakeOptionDefaultOffAndSurvivesReload() = runTest {
        val keys = phoneBackgroundWakeKeys()
        assertTrue(
            keys.isNotEmpty(),
            "#661: AppSettings must expose a dedicated Phone background-wake boolean option separate from phoneWake/watchWake",
        )
        val key = keys.single()

        // Default must be OFF.
        val defaultJson = defaultEncodingJson.encodeToJsonElement(AppSettings.serializer(), AppSettings()).jsonObject
        assertEquals(
            false,
            defaultJson[key]?.jsonPrimitive?.booleanOrNull,
            "#661: Phone background-wake option '$key' must default to false",
        )

        // Pre-#661 settings saved before this option existed must keep it OFF even when phoneWake is ON.
        val disk = InMemoryKeyValueStore()
        disk.put("settings.v1", """{"theme":"Dark","phoneWake":true,"watchWake":false,"wakePhrases":"nova"}""")
        val store = SettingsStore(disk, backgroundScope)
        val legacy = store.settings.filterNotNull().first()
        val legacyJson = defaultEncodingJson.encodeToJsonElement(AppSettings.serializer(), legacy).jsonObject
        assertTrue(legacy.phoneWake)
        assertFalse(legacy.watchWake)
        assertEquals(false, legacyJson[key]?.jsonPrimitive?.booleanOrNull)

        // Opting in persists across reload without turning on Watch wake.
        val optedIn = defaultEncodingJson.decodeFromJsonElement(
            AppSettings.serializer(),
            JsonObject(legacyJson + (key to JsonPrimitive(true))),
        )
        store.update { optedIn }
        advanceUntilIdle()

        val reloaded = SettingsStore(disk, backgroundScope).settings.filterNotNull().first()
        val reloadedJson = defaultEncodingJson.encodeToJsonElement(AppSettings.serializer(), reloaded).jsonObject
        assertEquals(true, reloadedJson[key]?.jsonPrimitive?.booleanOrNull)
        assertFalse(reloaded.watchWake, "Enabling Phone background wake must not enable Watch wake")
        assertFalse(watchWakeSettings(reloaded).enabled)
    }

    @Test
    fun disablingOrEnablingPhoneWakeAloneNeverChangesWatchWakeOwnership() {
        val fresh = AppSettings()
        assertFalse(fresh.phoneWake)
        assertFalse(fresh.watchWake)
        assertEquals("", fresh.wakePhrases)
        assertEquals(WatchWakeSettings(), watchWakeSettings(fresh))

        val phoneOnly = fresh.copy(phoneWake = true, wakePhrases = "nova")
        assertEquals(WatchWakeSettings(enabled = false, phrases = "nova"), watchWakeSettings(phoneOnly))

        val watchOnly = fresh.copy(watchWake = true, wakePhrases = "nova", wakeEndSilenceMs = 3_500)
        assertFalse(watchOnly.phoneWake)
        assertEquals(WatchWakeSettings(enabled = true, phrases = "nova", endSilenceMs = 3_500), watchWakeSettings(watchOnly))
    }
}
