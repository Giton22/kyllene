package dev.hermeskotlin.ui.backup

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.backup.BackupError
import dev.hermeskotlin.core.backup.BackupResult
import dev.hermeskotlin.core.backup.GatewaysSection
import dev.hermeskotlin.core.backup.RestoreSummary
import dev.hermeskotlin.core.backup.SettingsSection
import dev.hermeskotlin.core.backup.WallpaperSection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BackupViewModelTest {

    @BeforeTest fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private val ops = FakeBackupOps()
    private val vm = BackupViewModel(ops).also { it.bind(HOME) }

    private fun type(passphrase: String, confirm: String = passphrase) {
        vm.passphrase.setTextAndPlaceCursorAtEnd(passphrase)
        vm.confirm.setTextAndPlaceCursorAtEnd(confirm)
    }

    @Test
    fun aPassphraseMustBeLongEnoughAndRepeatedTheSame() {
        val all = setOf(SettingsSection.ID)
        assertEquals(ExportProblem.PassphraseTooShort, exportProblem(all, encrypt = true, passphrase = "", confirm = ""))
        assertEquals(ExportProblem.PassphraseTooShort, exportProblem(all, encrypt = true, passphrase = "seven77", confirm = "seven77"))
        assertEquals(ExportProblem.PassphraseMismatch, exportProblem(all, encrypt = true, passphrase = "eight888", confirm = "eight889"))
        assertNull(exportProblem(all, encrypt = true, passphrase = "eight888", confirm = "eight888"))
    }

    @Test
    fun withEncryptionOffNoPassphraseIsAskedFor() {
        assertNull(exportProblem(setOf(SettingsSection.ID), encrypt = false, passphrase = "", confirm = "x"))
        assertEquals(ExportProblem.NothingChosen, exportProblem(emptySet(), encrypt = false, passphrase = "", confirm = ""))
    }

    @Test
    fun theFormOffersTheChatBackgroundOnlyWhenThereIsOne() {
        vm.openExport(BackupTarget.File)
        assertEquals(listOf(SettingsSection.ID, GatewaysSection.ID), assertIs<BackupStep.Export>(vm.step.value).sections)
        ops.sections = listOf(SettingsSection.ID, GatewaysSection.ID, WallpaperSection.ID)
        vm.openExport(BackupTarget.File)
        val form = assertIs<BackupStep.Export>(vm.step.value)
        assertTrue(WallpaperSection.ID in form.include)
        assertTrue(form.encrypt, "encryption starts on")
    }

    @Test
    fun anInvalidFormIsNotExported() {
        vm.openExport(BackupTarget.File)
        type("short")
        vm.export()
        type("long enough", "long enoug")
        vm.export()
        assertTrue(ops.exports.isEmpty())
    }

    @Test
    fun aFileExportIsHandedToTheSaveDialogOnce() {
        vm.openExport(BackupTarget.File)
        vm.toggleExportSection(GatewaysSection.ID)
        type("long enough")
        vm.export()
        assertEquals<List<Pair<Set<String>, String?>>>(listOf(setOf(SettingsSection.ID) to "long enough"), ops.exports)
        assertEquals("kyllene-backup-test-2026-12-04-1015.json", vm.saveName.value)
        assertTrue(vm.beginSave())
        assertFalse(vm.beginSave(), "a rotation mustn't open a second Save dialog")
        assertEquals(3, vm.pendingBytes()?.size)

        vm.saveEnded(saved = true)
        assertEquals(BackupStep.Exported(BackupTarget.File), vm.step.value)
        assertEquals("", vm.passphrase.text.toString(), "the passphrase isn't kept")
        assertNull(vm.pendingBytes())
    }

    @Test
    fun aCancelledSaveDialogGoesBackToTheForm() {
        vm.openExport(BackupTarget.File)
        vm.setEncrypt(false)
        vm.export()
        assertEquals<List<Pair<Set<String>, String?>>>(listOf(setOf(SettingsSection.ID, GatewaysSection.ID) to null), ops.exports)
        vm.saveEnded(saved = false)
        val form = assertIs<BackupStep.Export>(vm.step.value)
        assertFalse(form.busy)
        assertNull(form.failure)

        vm.export()
        vm.saveEnded(saved = false, problem = BackupFileProblem.WriteFailed)
        assertEquals(BackupFailure.File(BackupFileProblem.WriteFailed), assertIs<BackupStep.Export>(vm.step.value).failure)
    }

    @Test
    fun aSecondTapDoesNotExportTwice() {
        ops.exportGate = CompletableDeferred()
        vm.openExport(BackupTarget.File)
        vm.setEncrypt(false)
        vm.export()
        vm.export()
        assertEquals(1, ops.exports.size)
        assertTrue(assertIs<BackupStep.Export>(vm.step.value).busy)
    }

    @Test
    fun aGatewayBackupIsUploadedToTheGatewayInUse() {
        vm.openExport(BackupTarget.Gateway)
        type("long enough")
        vm.export()
        assertEquals(listOf(Triple(HOME, 3, "kyllene-backup-test-2026-12-04-1015.json")), ops.uploads)
        assertEquals(BackupStep.Exported(BackupTarget.Gateway), vm.step.value)
        assertNull(vm.saveName.value)
    }

    @Test
    fun aGatewayThatRefusesTheBackupSaysWhy() {
        ops.uploadResult = BackupResult.Failure(BackupError.TooLargeForGateway)
        vm.openExport(BackupTarget.Gateway)
        vm.setEncrypt(false)
        vm.export()
        val form = assertIs<BackupStep.Export>(vm.step.value)
        assertFalse(form.busy)
        assertEquals(BackupFailure.Engine(BackupError.TooLargeForGateway), form.failure)
    }

    @Test
    fun aPlainBackupGoesStraightToItsPreview() {
        vm.openFile(byteArrayOf(1))
        val preview = assertIs<BackupStep.Preview>(vm.step.value)
        assertEquals(setOf(SettingsSection.ID, GatewaysSection.ID, WallpaperSection.ID), preview.chosen)
    }

    @Test
    fun aPickedFileIsReadBehindThePageAndDroppedOnceThePageIsClosed() {
        // Reading where a backup is from parses the whole file, so the page waits for it instead of freezing.
        val gate = CompletableDeferred<Unit>().also { ops.headerGate = it }
        vm.openFile(byteArrayOf(1))
        assertEquals(BackupStep.Opening, vm.step.value)
        gate.complete(Unit)
        assertIs<BackupStep.Preview>(vm.step.value)

        val late = CompletableDeferred<Unit>().also { ops.headerGate = it }
        vm.openFile(byteArrayOf(1))
        vm.close()
        late.complete(Unit)
        assertEquals(BackupStep.Closed, vm.step.value)
    }

    @Test
    fun aFileThatIsNotABackupSaysSo() {
        vm.openFile(byteArrayOf())
        assertEquals(BackupStep.Failed(BackupFailure.Engine(BackupError.NotABackup)), vm.step.value)
        vm.openFailed(BackupFileProblem.TooLarge)
        assertEquals(BackupStep.Failed(BackupFailure.File(BackupFileProblem.TooLarge)), vm.step.value)
    }

    @Test
    fun anEncryptedBackupAsksForItsPassphraseFirst() {
        ops.encrypted = true
        vm.openFile(byteArrayOf(1))
        assertFalse(assertIs<BackupStep.Passphrase>(vm.step.value).wrong)

        vm.opening.setTextAndPlaceCursorAtEnd("not it")
        vm.submitPassphrase()
        assertTrue(assertIs<BackupStep.Passphrase>(vm.step.value).wrong)

        vm.opening.setTextAndPlaceCursorAtEnd(ops.secret)
        vm.submitPassphrase()
        assertIs<BackupStep.Preview>(vm.step.value)
    }

    @Test
    fun onlyTheTickedSectionsAreRestored() {
        vm.openFile(byteArrayOf(1))
        vm.toggleRestoreSection(GatewaysSection.ID)
        vm.restore()
        assertEquals(listOf(setOf(SettingsSection.ID, WallpaperSection.ID)), ops.restores)
        assertEquals(12, assertIs<BackupStep.Summary>(vm.step.value).summary.applied[SettingsSection.ID])
        assertTrue(ops.offered.isEmpty(), "a file isn't a gateway's backup")
    }

    @Test
    fun aSecondTapDoesNotRestoreTwice() {
        ops.restoreGate = CompletableDeferred()
        vm.openFile(byteArrayOf(1))
        vm.restore()
        vm.restore()
        assertEquals(1, ops.restores.size)
    }

    @Test
    fun aSummaryThatComesInAfterThePageWasLeftIsDropped() {
        val gate = CompletableDeferred<Unit>().also { ops.restoreGate = it }
        vm.openFile(byteArrayOf(1))
        vm.restore()
        vm.close()
        gate.complete(Unit)
        assertEquals(BackupStep.Closed, vm.step.value)
        // The restore itself still finished, so Settings › Backup offers to undo it.
        assertTrue(vm.canUndo.value)
    }

    @Test
    fun aRestoreCanBeUndoneFromItsSummary() {
        vm.openFile(byteArrayOf(1))
        vm.restore()
        vm.undo()
        assertTrue(assertIs<BackupStep.Summary>(vm.step.value).undone)
        assertFalse(vm.canUndo.value)
    }

    @Test
    fun theNotificationPermissionIsAskedForOncePerRestore() {
        ops.restoreResult = BackupResult.Success(RestoreSummary(applied = emptyMap(), notificationPermissionWanted = true))
        assertFalse(vm.claimNotificationAsk())
        vm.openFile(byteArrayOf(1))
        vm.restore()
        assertTrue(vm.claimNotificationAsk())
        assertFalse(vm.claimNotificationAsk())
    }

    @Test
    fun aGatewaysBackupIsFetchedThenPreviewedAndBackReturnsToTheList() {
        vm.openGatewayList()
        val listed = assertIs<BackupStep.Gateway>(vm.step.value).entries.orEmpty()
        assertEquals(1, listed.size)
        vm.openEntry(listed.single())
        assertEquals(listOf(listed.single().path), ops.downloads)
        assertIs<BackupStep.Preview>(vm.step.value)

        vm.back()
        assertEquals(listed, assertIs<BackupStep.Gateway>(vm.step.value).entries)
        vm.back()
        assertEquals(BackupStep.Closed, vm.step.value)
    }

    @Test
    fun restoringFromAGatewayIsRememberedSoItIsNotOfferedAgain() {
        vm.openOffered(HOME, entry())
        assertIs<BackupStep.Preview>(vm.step.value)
        vm.restore()
        assertEquals(listOf(HOME), ops.offered)
    }

    @Test
    fun aListThatComesInAfterAGatewaySwitchIsDropped() {
        val gate = CompletableDeferred<Unit>().also { ops.listGate = it }
        vm.openGatewayList()
        vm.bind(OTHER)
        gate.complete(Unit)
        assertEquals(BackupStep.Closed, vm.step.value)
        assertEquals(listOf(HOME), ops.listed)
    }

    @Test
    fun aGatewayThatCannotListSaysWhyAndCanBeAskedAgain() {
        ops.listResult = BackupResult.Failure(BackupError.FilesNotForwarded)
        vm.openGatewayList()
        assertEquals(BackupFailure.Engine(BackupError.FilesNotForwarded), assertIs<BackupStep.Gateway>(vm.step.value).failure)
        ops.listResult = BackupResult.Success(emptyList())
        vm.reloadGatewayList()
        val list = assertIs<BackupStep.Gateway>(vm.step.value)
        assertNull(list.failure)
        assertEquals(emptyList(), list.entries)
    }

    @Test
    fun deletingABackupTakesItOffTheListAndOnlyOneGoesAtATime() {
        val older = entry("kyllene-backup-pixel-8-2026-11-30-0900.json")
        ops.listResult = BackupResult.Success(listOf(entry(), older))
        val gate = CompletableDeferred<Unit>().also { ops.deleteGate = it }
        vm.openGatewayList()
        vm.delete(older)
        vm.delete(entry())
        vm.openEntry(entry())
        assertEquals(listOf(older.path), ops.deleted)
        assertTrue(ops.downloads.isEmpty())
        assertEquals(older.path, assertIs<BackupStep.Gateway>(vm.step.value).deleting)

        gate.complete(Unit)
        assertEquals(listOf(entry()), assertIs<BackupStep.Gateway>(vm.step.value).entries)
    }

    @Test
    fun withoutAGatewayThereIsNoGatewayBackup() {
        vm.bind(null)
        vm.openExport(BackupTarget.Gateway)
        vm.openGatewayList()
        assertEquals(BackupStep.Closed, vm.step.value)
        assertTrue(ops.listed.isEmpty())
    }

    @Test
    fun unbindingClearsOpenPageAndTypedPassphrasesBeforeRebindingSameGateway() {
        vm.openExport(BackupTarget.Gateway)
        type("correct horse")
        assertIs<BackupStep.Export>(vm.step.value)

        // Signing out or losing a session unbinds; signing back into the same gateway starts closed and blank.
        vm.bind(null)
        assertEquals(BackupStep.Closed, vm.step.value)
        assertEquals("", vm.passphrase.text.toString())
        assertEquals("", vm.confirm.text.toString())

        vm.bind(HOME)
        assertEquals(BackupStep.Closed, vm.step.value)
    }
}
