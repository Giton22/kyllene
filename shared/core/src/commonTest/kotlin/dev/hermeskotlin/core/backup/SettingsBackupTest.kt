package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.settings.ThemeMode
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsBackupTest {

    /** An install with something in every section. */
    private suspend fun TestScope.filled(deviceName: String = "Test Phone 8"): TestInstall {
        val install = TestInstall(this, deviceName)
        install.current()
        install.settings.update { it.copy(theme = ThemeMode.Dark, startInstruction = "Keep it short", zoom = 125) }
        install.gateways.save(SavedGateway("https://gateway.test", name = "Home"))
        install.wallpaper.set(byteArrayOf(1, 2, 3))
        return install
    }

    @Test
    fun exportsEverySectionUnderAHeaderAndANameForTheFile() = runTest {
        val install = filled()
        val export = install.backup.export().value()

        assertEquals("kyllene-backup-test-phone-8-2026-12-04-1115.json", export.fileName)
        val header = install.backup.readHeader(export.bytes).value()
        assertEquals(BackupHeader(1, "1.42.0", "android", "test-phone-8", install.installs.id(), "2026-12-04T10:15:42Z"), header)

        val sections = export.bytes.json().getValue("sections").jsonObject
        assertEquals(setOf("settings", "gateways", "wallpaper"), sections.keys)
        assertEquals(JsonPrimitive("Dark"), sections.getValue("settings").jsonObject["theme"])
        assertEquals(JsonPrimitive("AQID"), sections["wallpaper"])
    }

    @Test
    fun exportsOnlyWhatIsChosenAndLeavesOutAMissingBackground() = runTest {
        val install = filled()
        assertEquals(setOf("gateways"), install.backup.export(setOf("gateways")).value().bytes.json().getValue("sections").jsonObject.keys)

        install.wallpaper.clear()
        assertEquals(setOf("settings", "gateways"), install.backup.export().value().bytes.json().getValue("sections").jsonObject.keys)
    }

    @Test
    fun aPassphraseEncryptsAndAShortOneIsTurnedDown() = runTest {
        val install = filled()
        assertEquals(BackupError.PassphraseTooShort, install.backup.export(passphrase = "short").error())

        val export = install.backup.export(passphrase = "correct horse").value()
        assertTrue(install.backup.readHeader(export.bytes).value().encrypted)
        assertFalse("gateway.test" in export.bytes.decodeToString())
        assertEquals(BackupError.PassphraseNeeded, install.backup.preview(export.bytes).error())
        assertEquals(BackupError.WrongPassphraseOrDamaged, install.backup.restore(export.bytes, "wrong horse").error())
        assertFalse(install.backup.canUndo.value)
    }

    @Test
    fun theInstallIdIsMadeOnceAndANewInstallGetsAnother() = runTest {
        val install = TestInstall(this)
        assertNull(install.disk.get("backup.install.v1"))
        val first = install.backup.readHeader(install.backup.export().value().bytes).value().installId
        assertEquals(first, install.disk.get("backup.install.v1"))
        // 16 random bytes, base64url without padding.
        assertTrue(Regex("[A-Za-z0-9_-]{22}").matches(first), first)
        assertEquals(first, install.backup.readHeader(install.backup.export().value().bytes).value().installId)

        // The same model after a reinstall: the same label and file name, another install.
        val reinstalled = TestInstall(this)
        val again = reinstalled.backup.readHeader(reinstalled.backup.export().value().bytes).value()
        assertEquals("test-phone-8", again.device)
        assertNotEquals(first, again.installId)
    }

    @Test
    fun aBackupFromOneInstallRestoresOnAnother() = runTest {
        val export = filled().backup.export(passphrase = "correct horse").value()

        val laptop = TestInstall(this, "test-laptop")
        laptop.current()
        laptop.settings.update { it.copy(zoom = 150) }
        laptop.gateways.save(SavedGateway("https://other.gateway.test"))

        val preview = laptop.backup.preview(export.bytes, "correct horse").value()
        assertEquals("test-phone-8", preview.header.device)
        assertEquals(SectionPreview(changes = 2), preview.sections["settings"])
        assertEquals(SectionPreview(changes = 1, added = listOf("gateway.test")), preview.sections["gateways"])
        assertEquals(SectionPreview(changes = 1), preview.sections["wallpaper"])
        // Looking changed nothing.
        assertEquals(AppSettings(zoom = 150), laptop.current())
        assertFalse(laptop.backup.canUndo.value)

        val summary = laptop.backup.restore(export.bytes, "correct horse").value()
        assertEquals(mapOf("settings" to 2, "gateways" to 1, "wallpaper" to 1), summary.applied)
        assertTrue(summary.skipped.isEmpty())
        assertEquals(AppSettings(theme = ThemeMode.Dark, startInstruction = "Keep it short", zoom = 150), laptop.current())
        val list = laptop.gateways.all()
        assertEquals(listOf("https://other.gateway.test", "https://gateway.test"), list.gateways.map { it.url })
        assertEquals("https://other.gateway.test", list.currentUrl)
        assertContentEquals(byteArrayOf(1, 2, 3), laptop.wallpaper.wallpaper.value?.image)
    }

    @Test
    fun onlyTheChosenSectionsAreRestored() = runTest {
        val export = filled().backup.export().value()
        val other = TestInstall(this)
        val summary = other.backup.restore(export.bytes, chosen = setOf("gateways")).value()
        assertEquals(mapOf("gateways" to 1), summary.applied)
        assertEquals(AppSettings(), other.current())
        assertNull(other.wallpaper.wallpaper.value?.image)
    }

    @Test
    fun importingWithNoGatewaySavedAddsThemSignedOut() = runTest {
        val export = filled().backup.export().value()
        val fresh = TestInstall(this)
        fresh.backup.restore(export.bytes).value()
        val list = fresh.gateways.all()
        assertEquals(listOf(SavedGateway("https://gateway.test", name = "Home")), list.gateways)
        assertEquals("https://gateway.test", list.primaryUrl)
        assertNull(list.currentUrl)
        // No sign-in came with it.
        assertNull(fresh.disk.get("cookies.v1"))
        assertNull(fresh.disk.get("native_tokens.v1"))
    }

    @Test
    fun anUnknownSectionIsNamedAndAFailedOneIsSkippedWhileTheRestApply() = runTest {
        val install = TestInstall(this)
        val file = backupFile("""{"settings":{"theme":"Sepia","wrapCode":true,"holograms":1},"gateways":"not a list","stickers":{"a":1}}""")

        val preview = install.backup.preview(file).value()
        assertEquals(listOf("stickers"), preview.unknownSections)
        assertEquals(listOf("gateways"), preview.unreadableSections)
        assertEquals(SectionPreview(changes = 1, unknownKeys = listOf("holograms")), preview.sections["settings"])

        val summary = install.backup.restore(file).value()
        assertEquals(mapOf("settings" to 1), summary.applied)
        assertEquals(listOf(SkippedItem("gateways", null, SkipReason.SectionFailed)), summary.skipped)
        assertEquals(listOf("stickers"), summary.unknownSections)
        assertEquals(listOf("holograms"), summary.unknownKeys)
        assertEquals(AppSettings(wrapCode = true), install.current())
    }

    @Test
    fun theSummaryCarriesWhatWasSkippedAndWhatToTurnBackOn() = runTest {
        val install = TestInstall(this)
        install.checks.screenLock = false
        install.checks.notifications = false
        val summary = install.backup.restore(backupFile("""{"settings":{"appLock":true,"pushAnywhere":true,"phoneTools":true}}""")).value()
        assertEquals(listOf(SkippedItem("settings", "appLock", SkipReason.NoScreenLock)), summary.skipped)
        assertEquals(listOf(TurnBackOn.PhoneTools, TurnBackOn.PushAnywhere), summary.turnBackOn)
        assertTrue(summary.notificationPermissionWanted)
        assertEquals(AppSettings(), install.current())
    }

    @Test
    fun undoGivesBackWhatWasHereBeforeTheRestore() = runTest {
        val export = filled().backup.export().value()

        val install = TestInstall(this)
        install.current()
        install.settings.update { it.copy(startInstruction = "Mine", zoom = 110) }
        install.gateways.save(SavedGateway("https://other.gateway.test", name = "Mine"))
        install.wallpaper.set(byteArrayOf(9, 9))
        val before = install.current()
        assertFalse(install.backup.canUndo.value)
        assertFalse(install.backup.undo())

        install.backup.restore(export.bytes).value()
        assertTrue(install.backup.canUndo.value)
        assertNotEquals(before, install.current())
        // The copy for the undo is on the device, and a later export doesn't carry it.
        assertContentEquals(byteArrayOf(9, 9), install.undoFile.bytes)
        assertFalse("backup.undo" in install.backup.export().value().bytes.decodeToString())

        assertTrue(install.backup.undo())
        assertFalse(install.backup.canUndo.value)
        assertEquals(before, install.current())
        assertEquals(listOf(SavedGateway("https://other.gateway.test", name = "Mine")), install.gateways.all().gateways)
        assertContentEquals(byteArrayOf(9, 9), install.wallpaper.wallpaper.value?.image)
        assertFalse(install.backup.undo())
    }

    @Test
    fun undoTakesAwayARestoredBackgroundAndKeepsAGatewaySignedInToSince() = runTest {
        val export = filled().backup.export().value()
        val install = TestInstall(this)
        install.backup.restore(export.bytes).value()
        // The restored gateway was signed in to, which makes it the one in use.
        install.gateways.save(SavedGateway("https://gateway.test"))

        assertTrue(install.backup.undo())
        assertNull(install.wallpaper.wallpaper.value?.image)
        assertEquals(listOf("https://gateway.test"), install.gateways.all().gateways.map { it.url })
        assertEquals(AppSettings(), install.current())
    }

    @Test
    fun theUndoOutlivesARestartAndTheNextRestoreReplacesIt() = runTest {
        val disk = InMemoryKeyValueStore()
        val install = TestInstall(this, disk = disk)
        install.backup.restore(backupFile("""{"settings":{"wrapCode":true}}""")).value()
        runCurrent()

        val restarted = TestInstall(this, disk = disk)
        runCurrent()
        assertTrue(restarted.backup.canUndo.value)
        assertTrue(restarted.current().wrapCode)

        // A second restore: undo now goes back to just before it, not to the start.
        restarted.backup.restore(backupFile("""{"settings":{"glow":false}}""")).value()
        assertTrue(restarted.backup.undo())
        assertEquals(AppSettings(wrapCode = true), restarted.current())
    }

    @Test
    fun undoKeepsARestoredGatewaySignedInToSinceEvenWhenAnotherIsInUse() = runTest {
        val export = filled().backup.export().value()
        val install = TestInstall(this)
        install.gateways.save(SavedGateway("https://other.gateway.test"))
        install.backup.restore(export.bytes).value()
        install.signedIn += "https://gateway.test"

        assertTrue(install.backup.undo())
        assertEquals(listOf("https://other.gateway.test", "https://gateway.test"), install.gateways.all().gateways.map { it.url })
    }

    @Test
    fun aRestoreWithoutABackgroundDropsTheOneKeptForTheLastUndo() = runTest {
        val install = TestInstall(this)
        install.wallpaper.set(byteArrayOf(9, 9))
        install.backup.restore(filled().backup.export().value().bytes).value()
        assertContentEquals(byteArrayOf(9, 9), install.undoFile.bytes)

        // The next restore replaces that undo and has no background in it: the old image isn't kept for nothing.
        install.backup.restore(backupFile("""{"settings":{"wrapCode":true}}""")).value()
        assertNull(install.undoFile.bytes)
        assertTrue(install.backup.undo())
        assertContentEquals(byteArrayOf(1, 2, 3), install.wallpaper.wallpaper.value?.image)
    }

    @Test
    fun aFilesHeaderIsReadOffTheCallersThread() = runTest(UnconfinedTestDispatcher()) {
        val install = TestInstall(this)
        val file = backupFile("""{"settings":{}}""")
        // Started on the caller's thread and run until it first waits: with the parsing here, it would be done.
        val reading = async(start = CoroutineStart.UNDISPATCHED) { install.backup.readHeader(file) }
        assertFalse(reading.isCompleted)
        assertEquals("test-laptop", reading.await().value().device)
    }

    @Test
    fun theSectionsAreReadAndWrittenOffTheCallersThread() = runTest {
        val install = TestInstall(this)
        val seen = mutableListOf<Pair<String, ContinuationInterceptor?>>()
        val probe = object : UndoableSection {
            override val id = "probe"
            private suspend fun note(what: String) = seen.add(what to currentCoroutineContext()[ContinuationInterceptor])
            override suspend fun export() = JsonPrimitive(1).also { note("export") }
            override suspend fun preview(backup: JsonElement, from: BackupHeader) = SectionPreview(0).also { note("preview") }
            override suspend fun restore(backup: JsonElement, from: BackupHeader) = SectionResult(0).also { note("restore") }
            override suspend fun snapshot(backup: JsonElement) = JsonPrimitive(1).also { note("snapshot") }
            override suspend fun revert(snapshot: JsonElement) { note("revert") }
        }
        val backup = SettingsBackup(install.codec, listOf(probe), install.device, install.installs, install.disk, backgroundScope, work = install.work)

        val file = backup.export().value().bytes
        backup.preview(file).value()
        backup.restore(file).value()
        assertTrue(backup.undo())
        assertEquals(listOf("export", "preview", "snapshot", "restore", "revert"), seen.map { it.first })
        for ((what, dispatcher) in seen) assertSame(install.work, dispatcher, what)
    }

    @Test
    fun nothingSecretOrPerDeviceIsEverInABackup() = runTest {
        val install = filled()
        // The stores a backup must not reach, by the keys the app keeps them under, each with a value to look for.
        // Seeding them proves less than it looks: no section reads the key/value store by key, so these would stay
        // out even if a section were added for one. What it does catch is a section that copies the store wholesale,
        // or a key that starts being written into a store a section does carry. The stronger guard is the one list
        // of sections (`appBackupSections`, which this install and the app's graph both use) and the last line here.
        val secrets = mapOf(
            "cookies.v1" to "made-up-session-cookie",
            "native_tokens.v1" to "made-up-access-token",
            "cf_access_tokens.v1" to "made-up-access-secret",
            "pangolin_access_tokens.v1" to "made-up-pangolin-secret",
            "push.identity.v1" to "made-up-push-key",
            "linux.push.identity.v1" to "made-up-linux-push-key",
            "linux.push.replay.v1" to "made-up-replay-window",
            "phone.identity" to "made-up-phone-identity",
            "phone.reported.https://gateway.test" to "made-up-reported-tools",
            "offline_cache_key" to "made-up-cache-key",
            "chat.toolRisk.v1" to "made-up-tool-risk",
            "update.dismissed.v1" to "made-up-dismissed-release",
            "notice.support.v1" to "made-up-support-notice",
        )
        for ((key, value) in secrets) install.disk.put(key, value)
        // What the stores a backup does carry hold beside what it takes from them: a client certificate's alias, and
        // credentials typed into a gateway's address, which also keys its per-gateway settings.
        val withCredentials = "https://made-up-user:made-up-password@second.gateway.test"
        install.gateways.save(SavedGateway(withCredentials, name = "Second", clientCertAlias = "made-up-second-alias"))
        install.gateways.setClientCert("https://gateway.test", "made-up-cert-alias")
        install.settings.update {
            it.copy(callTargets = mapOf(withCredentials to CallTarget(label = "Daily")), lastProjects = mapOf("$withCredentials#work" to "/project"))
        }
        // A restore leaves its undo copy and the offer's memory behind, which stay on the device too.
        install.backup.restore(install.backup.export().value().bytes).value()
        runCurrent()

        val plain = install.backup.export().value().bytes
        val encrypted = install.backup.export(passphrase = "correct horse").value().bytes
        val opened = install.codec.decode(encrypted, "correct horse").sections.toString()
        // The stores are in it at all, the gateway with credentials and its settings too: otherwise this proves nothing.
        for (carried in listOf("Keep it short", "https://gateway.test", "https://second.gateway.test", "Daily", "/project")) {
            assertTrue(carried in opened, "$carried isn't in the backup")
        }

        val forbidden = secrets.keys + secrets.values + listOf(
            "phone.reported", "made-up", "clientCertAlias", "@second.gateway.test", "backup.install.v1", "backup.undo.v1",
            "backup.offered.v1", "settings.v1", "gateways.v1", "correct horse",
        )
        for ((what, text) in listOf("plain" to plain.decodeToString(), "encrypted" to encrypted.decodeToString(), "opened" to opened)) {
            for (word in forbidden) assertFalse(word in text, "$word is in the $what backup")
        }
        // Nothing but the app's own sections; the wiring tests check the app's graph has the same ones.
        assertEquals(setOf("settings", "gateways", "wallpaper"), plain.json().getValue("sections").jsonObject.keys)
        assertEquals(install.sections.map { it.id }, install.backup.sectionIds)
    }

    @Test
    fun aFailedRestoreDoesNotAdvertiseUndoOrWipeThePriorUndo() = runTest {
        val fresh = TestInstall(this)
        val broken = backupFile("""{"gateways":"not a list","wallpaper":"not-base64!!!"}""")
        val failed = fresh.backup.restore(broken).value()
        assertTrue(failed.applied.isEmpty())
        assertEquals(2, failed.skipped.size)
        assertFalse(fresh.backup.canUndo.value)
        assertFalse(fresh.backup.undo())

        // With an existing undo from a real restore, a later broken restore keeps the prior undo intact.
        val install = TestInstall(this)
        install.wallpaper.set(byteArrayOf(9, 9))
        install.backup.restore(filled().backup.export().value().bytes).value()
        assertTrue(install.backup.canUndo.value)
        assertContentEquals(byteArrayOf(9, 9), install.undoFile.bytes)

        val brokenSecond = install.backup.restore(broken).value()
        assertTrue(brokenSecond.applied.isEmpty())
        assertTrue(install.backup.canUndo.value)
        assertContentEquals(byteArrayOf(9, 9), install.undoFile.bytes)
        assertTrue(install.backup.undo())
        assertContentEquals(byteArrayOf(9, 9), install.wallpaper.wallpaper.value?.image)
    }

    @Test
    fun aSectionThatFailsDuringRestoreIsNotIncludedInUndo() = runTest {
        val install = TestInstall(this)
        var reverted = false
        var discarded = false
        val failing = object : UndoableSection {
            override val id = "failing"
            override suspend fun export() = JsonPrimitive(1)
            override suspend fun preview(backup: JsonElement, from: BackupHeader) = SectionPreview(1)
            override suspend fun restore(backup: JsonElement, from: BackupHeader): SectionResult = error("disk full")
            override suspend fun snapshot(backup: JsonElement) = JsonPrimitive(1)
            override suspend fun revert(snapshot: JsonElement) { reverted = true }
            override suspend fun discardSnapshot() { discarded = true }
        }
        val backup = SettingsBackup(
            install.codec,
            listOf(SettingsSection(install.settings, install.checks, install.gateways), failing),
            install.device, install.installs, install.disk, backgroundScope, work = install.work,
        )
        val summary = backup.restore(backupFile("""{"settings":{"wrapCode":true},"failing":1}""")).value()
        assertEquals(mapOf("settings" to 1), summary.applied)
        assertEquals(listOf(SkippedItem("failing", null, SkipReason.SectionFailed)), summary.skipped)
        assertTrue(discarded)
        assertTrue(backup.canUndo.value)

        assertTrue(backup.undo())
        assertFalse(install.current().wrapCode)
        assertFalse(reverted)
    }

    @Test
    fun undoPreservesDeviceLocalTurnBackOnAndPostRestoreAppLock() = runTest {
        val export = filled().backup.export().value()
        val install = TestInstall(this)
        install.current()
        install.settings.update { it.copy(startInstruction = "Mine", zoom = 110, language = "en", projectsAsDropdown = false) }

        install.backup.restore(export.bytes).value()
        // User turns things on from the Summary screen and changes device-local settings or enables App lock.
        install.settings.update {
            it.copy(
                pushAnywhere = true,
                liveUpdates = true,
                phoneTools = true,
                phoneToolsOn = listOf("phone_battery"),
                appLock = true,
                zoom = 140,
                language = null,
                projectsAsDropdown = true,
            )
        }

        assertTrue(install.backup.undo())
        val after = install.current()
        assertEquals("Mine", after.startInstruction)
        assertEquals(ThemeMode.System, after.theme)
        assertTrue(after.pushAnywhere)
        assertTrue(after.liveUpdates)
        assertTrue(after.phoneTools)
        assertEquals(listOf("phone_battery"), after.phoneToolsOn)
        assertTrue(after.appLock)
        assertEquals(140, after.zoom)
        assertNull(after.language)
        assertTrue(after.projectsAsDropdown)
    }

    @Test
    fun failingAfterSnapshotDiscardsSidecarAndDoesNotLeaveOrphanedUndo() = runTest {
        val install = TestInstall(this)
        var discarded = false
        val failing = object : UndoableSection {
            override val id = "failing"
            override suspend fun export() = JsonPrimitive(1)
            override suspend fun preview(backup: JsonElement, from: BackupHeader) = SectionPreview(1)
            override suspend fun restore(backup: JsonElement, from: BackupHeader): SectionResult = error("disk full")
            override suspend fun snapshot(backup: JsonElement) = JsonPrimitive(1)
            override suspend fun revert(snapshot: JsonElement) = Unit
            override suspend fun discardSnapshot() { discarded = true }
        }
        val backup = SettingsBackup(
            install.codec,
            listOf(failing),
            install.device, install.installs, install.disk, backgroundScope, work = install.work,
        )
        val summary = backup.restore(backupFile("""{"failing":1}""")).value()
        assertTrue(summary.applied.isEmpty())
        assertTrue(discarded)
        assertFalse(backup.canUndo.value)
    }
}
