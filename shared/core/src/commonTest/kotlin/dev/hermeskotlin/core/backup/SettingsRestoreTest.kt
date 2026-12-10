package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.settings.DictationEngine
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

    private fun plan(
        current: AppSettings,
        backup: String,
        hasScreenLock: Boolean = true,
        fromPhone: Boolean = true,
        gateways: List<String> = emptyList(),
    ) = planSettingsRestore(current, Json.parseToJsonElement(backup), RestoreDevice(hasScreenLock, fromPhone, gateways))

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
        install.settings.update {
            it.copy(zoom = 125, sidebarWidth = 280, detailRailWidth = 420, closeToTray = true, quickEntry = false, projectsAsDropdown = true, language = "de", wrapCode = true)
        }

        val written = SettingsSection(install.settings, install.checks, install.gateways).export().jsonObject
        for (key in listOf("zoom", "sidebarWidth", "detailRailWidth", "closeToTray", "quickEntry", "projectsAsDropdown", "language")) assertFalse(key in written, key)
        assertTrue("wrapCode" in written)

        // A backup that has them anyway (written by hand, or before a field was marked) doesn't reach them.
        val here = AppSettings(zoom = 125, sidebarWidth = 280, detailRailWidth = 420, closeToTray = true, quickEntry = false, projectsAsDropdown = true, language = "de")
        val plan = plan(here, """{"zoom":100,"sidebarWidth":304,"detailRailWidth":510,"closeToTray":false,"quickEntry":true,"projectsAsDropdown":false,"language":"fr","wrapCode":true}""")
        assertEquals(here.copy(wrapCode = true), plan.settings)
        assertTrue(plan.unknownKeys.isEmpty())
    }

    @Test
    fun aWakeSwitchStaysWithItsPhoneAndThePhrasesComeOnlyFromAPhone() = runTest {
        val install = TestInstall(this)
        install.current()
        install.settings.update {
            it.copy(
                phoneWake = true, phoneWakeBackground = true, phoneWakeAlways = true, phoneWakeCharging = true, watchWake = true,
                wakePhrases = "juniper", wakeEndSilenceMs = 3000,
            )
        }
        val written = SettingsSection(install.settings, install.checks, install.gateways).export().jsonObject
        assertFalse("phoneWake" in written)
        assertFalse("phoneWakeBackground" in written)
        assertFalse("phoneWakeAlways" in written)
        assertFalse("phoneWakeCharging" in written)
        assertFalse("watchWake" in written)
        assertTrue("wakePhrases" in written && "wakeEndSilenceMs" in written)

        // Another phone's backup with wake on doesn't start this phone or its watch listening; its phrases do come over.
        val on = """{"phoneWake":true,"phoneWakeBackground":true,"phoneWakeAlways":true,"phoneWakeCharging":true,"watchWake":true,""" +
            """"wakePhrases":"juniper","wakeEndSilenceMs":3000}"""
        val restored = plan(AppSettings(), on, fromPhone = true).settings
        assertEquals(AppSettings(wakePhrases = "juniper", wakeEndSilenceMs = 3000), restored)
        assertFalse(restored.phoneWakeBackground)
        assertFalse(restored.phoneWakeAlways)
        assertFalse(restored.phoneWakeCharging)

        // A desktop writes the defaults for all seven, and none of them reaches the phone.
        val here = AppSettings(
            phoneWake = true, phoneWakeBackground = true, phoneWakeAlways = true, phoneWakeCharging = true, watchWake = true,
            wakePhrases = "juniper", wakeEndSilenceMs = 3000,
        )
        val desktop = HermesJson.encodeToString(AppSettings.serializer(), AppSettings())
        assertEquals(here, plan(here, desktop, fromPhone = false).settings)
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

        // On here already: nothing to say, with or without a screen lock.
        val already = plan(AppSettings(appLock = true), """{"appLock":true}""", hasScreenLock = false)
        assertTrue(already.settings.appLock)
        assertTrue(already.skipped.isEmpty())
    }

    @Test
    fun aRestoreNeverTurnsAppLockOff() {
        for (hasScreenLock in listOf(true, false)) {
            val plan = plan(AppSettings(appLock = true), """{"appLock":false,"wrapCode":true}""", hasScreenLock)
            assertTrue(plan.settings.appLock)
            assertTrue(plan.settings.wrapCode)
            assertEquals(1, plan.changed)
            assertTrue(plan.skipped.isEmpty())
        }
    }

    private val phoneOnly = AppSettings(
        pebble = false, pebbleAnswers = true, pebblePrompts = listOf("Status?"), watchRings = false, phoneRings = true,
        phoneRingsTalk = false, quietHours = true, quietFrom = 60, quietUntil = 120, openWebLinksInBrowser = true,
        dictationEngine = DictationEngine.Gateway, otherChatsVibrate = false, phoneToolsAsk = mapOf("phone_sound" to false),
    )

    @Test
    fun aDesktopsBackupLeavesThePhonesOwnSettingsAlone() {
        // What a desktop writes for them: the defaults it never showed a switch for.
        val desktop = HermesJson.encodeToString(AppSettings.serializer(), AppSettings(wrapCode = true))
        assertTrue("\"pebble\":true" in desktop && "\"quietHours\":false" in desktop)
        val plan = plan(phoneOnly, desktop, fromPhone = false)
        assertEquals(phoneOnly.copy(wrapCode = true), plan.settings)
        assertEquals(1, plan.changed)
        assertTrue(plan.skipped.isEmpty() && plan.unknownKeys.isEmpty())
    }

    @Test
    fun aPhonesBackupRestoresThePhonesOwnSettings() = runTest {
        val backup = HermesJson.encodeToString(AppSettings.serializer(), phoneOnly)
        assertEquals(phoneOnly, plan(AppSettings(), backup, fromPhone = true).settings)

        // The header's platform decides: the same settings in a backup from a laptop don't come over.
        val install = TestInstall(this)
        val section = SettingsSection(install.settings, install.checks, install.gateways)
        val settings = Json.parseToJsonElement("""{"pebble":false,"quietHours":true,"wrapCode":true}""")
        assertEquals(1, section.preview(settings, headerFrom("linux")).changes)
        assertEquals(3, section.preview(settings, headerFrom("android")).changes)
        section.restore(settings, headerFrom("macos"))
        assertEquals(AppSettings(wrapCode = true), install.current())
        section.restore(settings, headerFrom("android"))
        assertEquals(AppSettings(wrapCode = true, pebble = false, quietHours = true), install.current())
    }

    @Test
    fun phoneOnlySettingsAreStillWrittenByEveryDevice() = runTest {
        val install = TestInstall(this)
        install.current()
        install.settings.update { phoneOnly }
        val written = SettingsSection(install.settings, install.checks, install.gateways).export().jsonObject
        for (key in listOf("pebble", "pebbleAnswers", "pebblePrompts", "watchRings", "phoneRings", "phoneRingsTalk", "quietHours", "quietFrom", "quietUntil", "openWebLinksInBrowser", "dictationEngine", "otherChatsVibrate", "phoneToolsAsk")) {
            assertTrue(key in written, key)
        }
    }

    @Test
    fun settingsKeptPerGatewayAreMergedEntryByEntryWithTheBackupWinning() {
        val here = AppSettings(
            callTargets = mapOf("https://gateway.test" to CallTarget(label = "mine"), "https://only-here.gateway.test" to CallTarget(label = "kept")),
            lastProjects = mapOf("https://gateway.test" to "/mine", "https://only-here.gateway.test#work" to "/kept"),
        )
        val backup = """{
            "callTargets":{"https://gateway.test":{"label":"theirs"},"https://new.gateway.test":{"label":"new"}},
            "lastProjects":{"https://gateway.test":"/theirs","https://new.gateway.test#work":"/new"}
        }"""
        val plan = plan(here, backup)
        assertEquals(
            mapOf(
                "https://gateway.test" to CallTarget(label = "theirs"),
                "https://only-here.gateway.test" to CallTarget(label = "kept"),
                "https://new.gateway.test" to CallTarget(label = "new"),
            ),
            plan.settings.callTargets,
        )
        assertEquals(
            mapOf("https://gateway.test" to "/theirs", "https://only-here.gateway.test#work" to "/kept", "https://new.gateway.test#work" to "/new"),
            plan.settings.lastProjects,
        )
        assertEquals(2, plan.changed)

        // A backup with none (a desktop's defaults) takes none away.
        assertEquals(here, plan(here, """{"callTargets":{},"lastProjects":{}}""").settings)
    }

    @Test
    fun perGatewaySettingsAreWrittenWithoutCredentialsAndComeBackUnderTheAddressSavedHere() = runTest {
        val install = TestInstall(this)
        install.current()
        val saved = "https://made-up-user:made-up-password@gateway.test"
        install.gateways.save(SavedGateway(saved))
        install.settings.update {
            it.copy(callTargets = mapOf(saved to CallTarget(label = "bot")), lastProjects = mapOf("$saved#work" to "/project", saved to "/home"))
        }
        val section = SettingsSection(install.settings, install.checks, install.gateways)

        val written = section.export()
        assertFalse("made-up" in written.toString(), written.toString())
        assertEquals(setOf("https://gateway.test"), written.jsonObject.getValue("callTargets").jsonObject.keys)
        assertEquals(setOf("https://gateway.test#work", "https://gateway.test"), written.jsonObject.getValue("lastProjects").jsonObject.keys)

        // Back on the device that has the credentials in its address: the same entries, not a second set beside them.
        assertEquals(0, section.preview(written, headerFrom()).changes)
        val theirs = Json.parseToJsonElement("""{"callTargets":{"https://gateway.test":{"label":"other"}},"lastProjects":{"https://gateway.test#work":"/other"}}""")
        section.restore(theirs, headerFrom())
        assertEquals(mapOf(saved to CallTarget(label = "other")), install.current().callTargets)
        assertEquals(mapOf("$saved#work" to "/other", saved to "/home"), install.current().lastProjects)

        // A backup written by hand with credentials in a key doesn't bring them in.
        val handmade = Json.parseToJsonElement("""{"lastProjects":{"https://someone:else@new.gateway.test":"/there"}}""")
        section.restore(handmade, headerFrom())
        assertEquals("/there", install.current().lastProjects["https://new.gateway.test"])
        assertFalse(install.current().lastProjects.keys.any { "someone" in it })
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
        val section = SettingsSection(install.settings, install.checks, install.gateways)
        val backup = Json.parseToJsonElement("""{"notifyReplies":true,"phoneRings":true}""")

        assertFalse(section.restore(backup, headerFrom()).notificationPermissionWanted)

        install.settings.update { it.copy(notifyReplies = false, phoneRings = false) }
        install.checks.notifications = false
        val result = section.restore(backup, headerFrom())
        assertTrue(result.notificationPermissionWanted)
        // Restored all the same: the permission is the user's to give.
        assertTrue(install.current().notifyReplies)
        assertTrue(install.current().phoneRings)
        assertEquals(2, result.applied)
    }
}
