package dev.hermeskotlin.ui.backup

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.hermeskotlin.core.backup.BACKUP_MIN_PASSPHRASE
import dev.hermeskotlin.core.backup.BackupError
import dev.hermeskotlin.core.backup.BackupExport
import dev.hermeskotlin.core.backup.BackupHeader
import dev.hermeskotlin.core.backup.BackupPreview
import dev.hermeskotlin.core.backup.BackupResult
import dev.hermeskotlin.core.backup.GatewayBackupEntry
import dev.hermeskotlin.core.backup.RestoreSummary
import dev.hermeskotlin.core.gateway.GatewayUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Where an export goes: a file the user saves, or the gateway in use. */
enum class BackupTarget { File, Gateway }

/** Why the export form can't be saved yet. */
enum class ExportProblem { NothingChosen, PassphraseTooShort, PassphraseMismatch }

/** What's wrong with an export of [include] as the form stands; null when it can be made. */
internal fun exportProblem(include: Set<String>, encrypt: Boolean, passphrase: String, confirm: String): ExportProblem? = when {
    include.isEmpty() -> ExportProblem.NothingChosen
    !encrypt -> null
    passphrase.length < BACKUP_MIN_PASSPHRASE -> ExportProblem.PassphraseTooShort
    passphrase != confirm -> ExportProblem.PassphraseMismatch
    else -> null
}

/** Why a backup's file couldn't be saved or opened. */
enum class BackupFileProblem { DialogFailed, TooLarge, ReadFailed, WriteFailed }

/** What stopped a step, for the page to word. */
sealed interface BackupFailure {
    data class Engine(val error: BackupError) : BackupFailure
    data class File(val problem: BackupFileProblem) : BackupFailure

    /** Something no one planned for; [message] is the error's own. */
    data class Unexpected(val message: String?) : BackupFailure
}

/** The backup page on screen. */
sealed interface BackupStep {
    data object Closed : BackupStep

    /** The export form: [sections] are offered, [include] are ticked. [busy] while the backup is made and saved. */
    data class Export(
        val target: BackupTarget,
        val sections: List<String>,
        val include: Set<String>,
        val encrypt: Boolean = true,
        val busy: Boolean = false,
        val failure: BackupFailure? = null,
    ) : BackupStep

    data class Exported(val target: BackupTarget) : BackupStep

    /** A backup is being fetched or read. */
    data object Opening : BackupStep

    /** An encrypted backup waits for its passphrase; [wrong] after one that didn't open it. */
    data class Passphrase(val header: BackupHeader, val wrong: Boolean = false, val busy: Boolean = false) : BackupStep

    data class Preview(val preview: BackupPreview, val chosen: Set<String>, val busy: Boolean = false) : BackupStep

    data class Summary(val summary: RestoreSummary, val undone: Boolean = false, val busy: Boolean = false) : BackupStep

    /** The gateway's backups; [entries] is null while they load. [deleting] is the path of one being deleted. */
    data class Gateway(
        val entries: List<GatewayBackupEntry>? = null,
        val failure: BackupFailure? = null,
        val deleting: String? = null,
    ) : BackupStep

    /** A backup that can't be read or fetched. */
    data class Failed(val failure: BackupFailure) : BackupStep
}

/**
 * Settings › Backup and the connect page's Import: the export form, the restore preview and summary, and the
 * gateway's list of backups, one [step] at a time.
 *
 * An answer that comes in after the page was closed, or after the gateway changed, is dropped: every piece of work
 * is numbered, and only the newest may change the page.
 */
class BackupViewModel(private val ops: BackupOps) : ViewModel() {

    private val _step = MutableStateFlow<BackupStep>(BackupStep.Closed)
    val step: StateFlow<BackupStep> = _step.asStateFlow()

    val canUndo: StateFlow<Boolean> get() = ops.canUndo

    /** The export form's passphrase and its repeat. Never kept: cleared when the page closes. */
    val passphrase = TextFieldState()
    val confirm = TextFieldState()

    /** The passphrase typed to open an encrypted backup. */
    val opening = TextFieldState()

    private val _saveName = MutableStateFlow<String?>(null)

    /** The name of a backup that's ready for the system's Save dialog; the page opens it once, with [beginSave]. */
    val saveName: StateFlow<String?> = _saveName.asStateFlow()

    private var pendingSave: BackupExport? = null
    private var saveBegun = false

    /** The work whose answers still count. */
    private var generation = 0

    /** The gateway in use; null on the connect page. */
    private var gateway: GatewayUrl? = null

    /** The backup being restored, and the gateway it came from (null: a file). */
    private var bytes: ByteArray? = null
    private var source: GatewayUrl? = null

    /** The gateway's backups as last listed, to go back to from a preview. */
    private var listed: List<GatewayBackupEntry>? = null
    private var notificationsAsked = false

    /** The gateway in use is [gateway] now. Another one than before closes the page: what's on it was the other's. */
    fun bind(gateway: GatewayUrl?) {
        if (gateway == this.gateway) return
        this.gateway = gateway
        close()
    }

    fun close() {
        generation++
        bytes = null
        source = null
        listed = null
        pendingSave = null
        saveBegun = false
        notificationsAsked = false
        _saveName.value = null
        passphrase.clearText()
        confirm.clearText()
        opening.clearText()
        _step.value = BackupStep.Closed
    }

    /** Back from the page: to the gateway's list from a backup opened there, else closed. */
    fun back() {
        val entries = listed
        val step = _step.value
        if (entries == null || step is BackupStep.Gateway || step is BackupStep.Summary) return close()
        generation++
        bytes = null
        opening.clearText()
        _step.value = BackupStep.Gateway(entries)
    }

    // Export

    fun openExport(target: BackupTarget) {
        if (target == BackupTarget.Gateway && gateway == null) return
        close()
        work { current ->
            val sections = ops.exportSections()
            if (current()) _step.value = BackupStep.Export(target, sections, sections.toSet())
        }
    }

    fun toggleExportSection(id: String) = onExport { it.copy(include = if (id in it.include) it.include - id else it.include + id) }

    fun setEncrypt(on: Boolean) = onExport { it.copy(encrypt = on) }

    private fun onExport(change: (BackupStep.Export) -> BackupStep.Export) {
        val form = _step.value as? BackupStep.Export ?: return
        if (!form.busy) _step.value = change(form).copy(failure = null)
    }

    /** What keeps the form from being saved as it stands. */
    fun exportProblem(form: BackupStep.Export): ExportProblem? =
        exportProblem(form.include, form.encrypt, passphrase.text.toString(), confirm.text.toString())

    /** Makes the backup, then uploads it, or hands it to the Save dialog through [saveName]. A second tap does nothing. */
    fun export() {
        val form = _step.value as? BackupStep.Export ?: return
        if (form.busy || exportProblem(form) != null) return
        val to = gateway
        val secret = passphrase.text.toString().takeIf { form.encrypt }
        _step.value = form.copy(busy = true, failure = null)
        work { current ->
            val made = attempt { ops.export(form.include, secret) }
            if (!current()) return@work
            val export = made.valueOr { return@work fail(form, it) }
            if (form.target == BackupTarget.File) {
                pendingSave = export
                saveBegun = false
                _saveName.value = export.fileName
                return@work
            }
            if (to == null) return@work fail(form, BackupFailure.Unexpected(null))
            val uploaded = attempt { ops.upload(to, export.bytes, export.fileName) }
            if (!current()) return@work
            uploaded.valueOr { return@work fail(form, it) }
            finishExport(form.target)
        }
    }

    private fun fail(form: BackupStep.Export, failure: BackupFailure) = show(form.copy(busy = false, failure = failure))

    private fun show(step: BackupStep) {
        _step.value = step
    }

    private fun finishExport(target: BackupTarget) {
        pendingSave = null
        _saveName.value = null
        passphrase.clearText()
        confirm.clearText()
        _step.value = BackupStep.Exported(target)
    }

    /** True the first time it's asked for a backup that's ready: the Save dialog opens once, not again after a rotation. */
    fun beginSave(): Boolean {
        if (pendingSave == null || saveBegun) return false
        saveBegun = true
        return true
    }

    /** The backup the Save dialog is for. */
    fun pendingBytes(): ByteArray? = pendingSave?.bytes

    /** The Save dialog ended: saved (null), cancelled, or failed with [problem]. */
    fun saveEnded(saved: Boolean, problem: BackupFileProblem? = null) {
        if (pendingSave == null) return
        val form = _step.value as? BackupStep.Export ?: return
        if (saved) return finishExport(form.target)
        pendingSave = null
        _saveName.value = null
        _step.value = form.copy(busy = false, failure = problem?.let(BackupFailure::File))
    }

    // Restore

    /** A backup file was picked: reads where it's from, then asks for its passphrase or shows what it would change. */
    fun openFile(picked: ByteArray) {
        close()
        _step.value = BackupStep.Opening
        work { current -> read(picked, from = null, current) }
    }

    /** The file picked couldn't be read. */
    fun openFailed(problem: BackupFileProblem) {
        close()
        _step.value = BackupStep.Failed(BackupFailure.File(problem))
    }

    /** Reads [picked]'s header, which parses the whole file, off this thread; dropped once [current] is false. */
    private suspend fun read(picked: ByteArray, from: GatewayUrl?, current: () -> Boolean) {
        val read = attempt { ops.readHeader(picked) }
        if (!current()) return
        val header = read.valueOr { return show(BackupStep.Failed(it)) }
        bytes = picked
        source = from
        opening.clearText()
        if (header.encrypted) {
            _step.value = BackupStep.Passphrase(header)
        } else {
            _step.value = BackupStep.Opening
            preview(header, null)
        }
    }

    /** Opens the encrypted backup with the passphrase typed. */
    fun submitPassphrase() {
        val asking = _step.value as? BackupStep.Passphrase ?: return
        if (asking.busy || opening.text.isEmpty()) return
        _step.value = asking.copy(busy = true, wrong = false)
        preview(asking.header, opening.text.toString())
    }

    private fun preview(header: BackupHeader, secret: String?) {
        val picked = bytes ?: return
        work { current ->
            val result = attempt { ops.preview(picked, secret) }
            if (!current()) return@work
            val preview = result.valueOr { failure ->
                val wrong = (failure as? BackupFailure.Engine)?.error == BackupError.WrongPassphraseOrDamaged
                _step.value = if (wrong && header.encrypted) BackupStep.Passphrase(header, wrong = true) else BackupStep.Failed(failure)
                return@work
            }
            _step.value = BackupStep.Preview(preview, preview.sections.keys)
        }
    }

    fun toggleRestoreSection(id: String) {
        val preview = _step.value as? BackupStep.Preview ?: return
        if (preview.busy || id !in preview.preview.sections) return
        _step.value = preview.copy(chosen = if (id in preview.chosen) preview.chosen - id else preview.chosen + id)
    }

    /** Restores the ticked sections. A second tap does nothing. */
    fun restore() {
        val preview = _step.value as? BackupStep.Preview ?: return
        val picked = bytes ?: return
        if (preview.busy || preview.chosen.isEmpty()) return
        val secret = opening.text.toString().takeIf { preview.preview.header.encrypted }
        val from = source
        _step.value = preview.copy(busy = true)
        // Not tied to the page: a restore under way finishes even when the page is left, only its summary is dropped.
        work { current ->
            val result = attempt { ops.restore(picked, secret, preview.chosen) }
            // Restored from a gateway: its backup isn't offered after a sign-in again.
            if (result is Attempt.Done && from != null) attempt { BackupResult.Success(ops.rememberOffered(from)) }
            if (!current()) return@work
            val summary = result.valueOr { return@work show(BackupStep.Failed(it)) }
            bytes = null
            opening.clearText()
            _step.value = BackupStep.Summary(summary)
        }
    }

    /** Takes the restore just summarised back. */
    fun undo() {
        val summary = _step.value as? BackupStep.Summary ?: return
        if (summary.busy || summary.undone) return
        _step.value = summary.copy(busy = true)
        work { current ->
            val undone = runCatching { ops.undo() }.getOrDefault(false)
            if (current()) _step.value = summary.copy(busy = false, undone = undone)
        }
    }

    /** Settings › Backup › Undo last restore, with no page open. */
    fun undoLast() {
        viewModelScope.launch { runCatching { ops.undo() } }
    }

    /** True once per summary: the notification permission is asked for one time, not again after a rotation. */
    fun claimNotificationAsk(): Boolean {
        val summary = (_step.value as? BackupStep.Summary)?.summary ?: return false
        if (!summary.notificationPermissionWanted || notificationsAsked) return false
        notificationsAsked = true
        return true
    }

    // Gateway

    fun openGatewayList() {
        val from = gateway ?: return
        close()
        _step.value = BackupStep.Gateway()
        load(from)
    }

    fun reloadGatewayList() {
        val from = gateway ?: return
        val list = _step.value as? BackupStep.Gateway ?: return
        if (list.deleting != null) return
        _step.value = BackupStep.Gateway()
        load(from)
    }

    private fun load(from: GatewayUrl) {
        work { current ->
            val result = attempt { ops.list(from) }
            if (!current()) return@work
            val entries = result.valueOr { return@work show(BackupStep.Gateway(entries = emptyList(), failure = it)) }
            listed = entries
            _step.value = BackupStep.Gateway(entries)
        }
    }

    /** Fetches [entry] from the gateway in use and opens it as a picked file is. */
    fun openEntry(entry: GatewayBackupEntry) {
        val from = gateway ?: return
        if ((_step.value as? BackupStep.Gateway)?.deleting != null) return
        fetch(from, entry)
    }

    /** The backup offered after a sign-in to [from], opened straight away. */
    fun openOffered(from: GatewayUrl, entry: GatewayBackupEntry) {
        gateway = from
        close()
        fetch(from, entry)
    }

    private fun fetch(from: GatewayUrl, entry: GatewayBackupEntry) {
        _step.value = BackupStep.Opening
        work { current ->
            val result = attempt { ops.download(from, entry.path) }
            if (!current()) return@work
            val fetched = result.valueOr { return@work show(BackupStep.Failed(it)) }
            read(fetched, from, current)
        }
    }

    /** Deletes [entry] from the gateway in use. One at a time. */
    fun delete(entry: GatewayBackupEntry) {
        val from = gateway ?: return
        val list = _step.value as? BackupStep.Gateway ?: return
        val entries = list.entries ?: return
        if (list.deleting != null) return
        _step.value = list.copy(deleting = entry.path, failure = null)
        work { current ->
            val result = attempt { ops.delete(from, entry.path) }
            if (!current()) return@work
            result.valueOr { return@work show(list.copy(deleting = null, failure = it)) }
            val left = entries.filter { it.path != entry.path }
            listed = left
            _step.value = BackupStep.Gateway(left)
        }
    }

    /** Runs [block] as the newest work; `current()` turns false once the page was closed or other work began. */
    private fun work(block: suspend (current: () -> Boolean) -> Unit) {
        val mine = ++generation
        viewModelScope.launch { block { mine == generation } }
    }

    /** [call]'s result, with anything it throws as a failure: every spinner ends. */
    private suspend fun <T> attempt(call: suspend () -> BackupResult<T>): Attempt<T> = try {
        when (val result = call()) {
            is BackupResult.Success -> Attempt.Done(result.value)
            is BackupResult.Failure -> Attempt.Failed(BackupFailure.Engine(result.error))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Attempt.Failed(BackupFailure.Unexpected(e.message))
    }

    private sealed interface Attempt<out T> {
        class Done<T>(val value: T) : Attempt<T>
        class Failed(val failure: BackupFailure) : Attempt<Nothing>
    }

    private inline fun <T> Attempt<T>.valueOr(otherwise: (BackupFailure) -> Nothing): T = when (this) {
        is Attempt.Done -> value
        is Attempt.Failed -> otherwise(failure)
    }
}
