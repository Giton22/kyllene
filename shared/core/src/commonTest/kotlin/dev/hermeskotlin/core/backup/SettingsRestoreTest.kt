package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.TextSize
import dev.hermeskotlin.core.settings.ThemeMode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsRestoreTest {

    private fun plan(current: AppSettings, backup: String, hasScreenLock: Boolean = true) =
        planSettingsRestore(current, Json.parseToJsonElement(backup), hasScreenLock)

    @Test
    fun aKeyMissingFromAnOlderBackupKeepsTheValueHere() {
        val here = AppSettings(theme = ThemeMode.Dark, startInstruction = "Keep it short", wrapCode = true)
        val plan = plan(here, """{"theme":"Light"}""")
        assertEquals(here.copy(theme = ThemeMode.Light), plan.settings)
        assertEquals(1, plan.changed)
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun aKeyThisVersionDoesNotKnowIsListedAndTheRestApplies() {
        val plan = plan(AppSettings(), """{"wrapCode":true,"holograms":true,"warpFactor":9}""")
        assertTrue(plan.settings.wrapCode)
        assertEquals(listOf("holograms", "warpFactor"), plan.unknownKeys)
        assertEquals(1, plan.changed)
    }

    @Test
    fun anEnumValueThisVersionDoesNotKnowTakesTheDefaultAndTheRestApplies() {
        val here = AppSettings(theme = ThemeMode.Dark)
        val plan = plan(here, """{"theme":"Sepia","textSize":"Large","startInstruction":"Be brief"}""")
        assertEquals(ThemeMode.System, plan.settings.theme)
        assertEquals(TextSize.Large, plan.settings.textSize)
        assertEquals("Be brief", plan.settings.startInstruction)
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun aValueOfTheWrongShapeCostsOnlyItsOwnSetting() {
        val here = AppSettings(quietFrom = 60)
        val plan = plan(here, """{"quietFrom":"late","starredModels":{"not":"a list"},"wrapCode":true,"quietUntil":300}""")
        assertEquals(60, plan.settings.quietFrom)
        assertEquals(emptyList(), plan.settings.starredModels)
        assertTrue(plan.settings.wrapCode)
        assertEquals(300, plan.settings.quietUntil)
        assertEquals(listOf("quietFrom" to SkipReason.Unreadable, "starredModels" to SkipReason.Unreadable), plan.skipped)
    }

    @Test
    fun deviceLocalFieldsAreNeitherWrittenNorOverwritten() = runTest {
        val install = TestInstall(this)
        install.current()
        install.settings.update { it.copy(zoom = 125, sidebarWidth = 280, closeToTray = true, quickEntry = false, language = "de", wrapCode = true) }

        val written = SettingsSection(install.settings, install.checks).export().jsonObject
        for (key in listOf("zoom", "sidebarWidth", "closeToTray", "quickEntry", "language")) assertFalse(key in written, key)
        assertTrue("wrapCode" in written)

        // A backup that has them anyway (written by hand, or before a field was marked) doesn't reach them.
        val here = AppSettings(zoom = 125, sidebarWidth = 280, closeToTray = true, quickEntry = false, language = "de")
        val plan = plan(here, """{"zoom":100,"sidebarWidth":304,"closeToTray":false,"quickEntry":true,"language":"fr","wrapCode":true}""")
        assertEquals(here.copy(wrapCode = true), plan.settings)
        assertTrue(plan.unknownKeys.isEmpty())
    }

    @Test
    fun appLockIsOnlyTurnedOnWithAScreenLock() {
        val with = plan(AppSettings(), """{"appLock":true}""", hasScreenLock = true)
        assertTrue(with.settings.appLock)
        assertTrue(with.skipped.isEmpty())

        val without = plan(AppSettings(), """{"appLock":true,"wrapCode":true}""", hasScreenLock = false)
        assertFalse(without.settings.appLock)
        assertTrue(without.settings.wrapCode)
        assertEquals(listOf("appLock" to SkipReason.NoScreenLock), without.skipped)

        // Turning it off needs nothing of the device.
        assertFalse(plan(AppSettings(appLock = true), """{"appLock":false}""", hasScreenLock = false).settings.appLock)
    }

    @Test
    fun phoneToolsAndPushAreNeverTurnedOnAndAreListedToTurnBackOn() {
        val backup = """{"phoneTools":true,"phoneToolsOn":["phone_battery"],"phoneToolsAsk":{"phone_sound":false},"pushAnywhere":true,"liveUpdates":true}"""
        val plan = plan(AppSettings(), backup)
        assertFalse(plan.settings.phoneTools)
        assertEquals(emptyList(), plan.settings.phoneToolsOn)
        assertFalse(plan.settings.pushAnywhere)
        assertFalse(plan.settings.liveUpdates)
        // The confirmations enable nothing, so they come over.
        assertEquals(mapOf("phone_sound" to false), plan.settings.phoneToolsAsk)
        assertEquals(listOf(TurnBackOn.PhoneTools, TurnBackOn.PushAnywhere, TurnBackOn.LiveUpdates), plan.turnBackOn)
    }

    @Test
    fun whatAlreadyWorksHereKeepsWorkingAndIsNotListed() {
        val here = AppSettings(phoneTools = true, phoneToolsOn = listOf("phone_battery", "phone_sound"), pushAnywhere = true, liveUpdates = true)
        val same = plan(here, """{"phoneTools":true,"phoneToolsOn":["phone_battery"],"pushAnywhere":true,"liveUpdates":true}""")
        assertEquals(here, same.settings)
        assertTrue(same.turnBackOn.isEmpty())

        // Nor does a backup that has them off turn them off here.
        val off = plan(here, """{"phoneTools":false,"phoneToolsOn":[],"pushAnywhere":false,"liveUpdates":false}""")
        assertEquals(here, off.settings)
        assertTrue(off.turnBackOn.isEmpty())
        assertEquals(0, off.changed)
    }

    @Test
    fun restoredNotificationsAskForThePermissionWhereItIsMissing() = runTest {
        val install = TestInstall(this)
        install.current()
        install.settings.update { it.copy(notifyReplies = false, notifyRequests = false) }
        val section = SettingsSection(install.settings, install.checks)
        val backup = Json.parseToJsonElement("""{"notifyReplies":true,"phoneRings":true}""")

        assertFalse(section.restore(backup).notificationPermissionWanted)

        install.settings.update { it.copy(notifyReplies = false, phoneRings = false) }
        install.checks.notifications = false
        val result = section.restore(backup)
        assertTrue(result.notificationPermissionWanted)
        // Restored all the same: the permission is the user's to give.
        assertTrue(install.current().notifyReplies)
        assertTrue(install.current().phoneRings)
        assertEquals(2, result.applied)
    }
}
