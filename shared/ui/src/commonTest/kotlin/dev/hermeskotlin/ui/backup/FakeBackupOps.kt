package dev.hermeskotlin.ui.backup

import dev.hermeskotlin.core.backup.BackupEncryption
import dev.hermeskotlin.core.backup.BackupError
import dev.hermeskotlin.core.backup.BackupExport
import dev.hermeskotlin.core.backup.BackupHeader
import dev.hermeskotlin.core.backup.BackupPreview
import dev.hermeskotlin.core.backup.BackupResult
import dev.hermeskotlin.core.backup.GatewayBackupEntry
import dev.hermeskotlin.core.backup.GatewaysSection
import dev.hermeskotlin.core.backup.RestoreSummary
import dev.hermeskotlin.core.backup.SectionPreview
import dev.hermeskotlin.core.backup.SettingsSection
import dev.hermeskotlin.core.backup.WallpaperSection
import dev.hermeskotlin.core.gateway.GatewayUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow

internal val HOME = GatewayUrl.parse("https://gateway.test")
internal val OTHER = GatewayUrl.parse("https://other.gateway.test")

internal fun header(encrypted: Boolean = false, device: String = "pixel-8") = BackupHeader(
    appVersion = "1.42.0",
    platform = "android",
    device = device,
    installId = "install-a",
    createdAt = "2026-12-03T10:15:00Z",
    encryption = BackupEncryption(iterations = 1, salt = "c2FsdA", nonce = "bm9uY2U").takeIf { encrypted },
)

internal fun entry(name: String = "kyllene-backup-pixel-8-2026-12-03-1015.json", size: Long = 2_048) =
    GatewayBackupEntry(name = name, path = "/home/agent/.kyllene-backups/$name", size = size, mtime = 1_796_292_900.0)

internal val samplePreview = BackupPreview(
    header = header(),
    sections = linkedMapOf(
        SettingsSection.ID to SectionPreview(changes = 12, unknownKeys = listOf("futureToggle", "futureMode")),
        GatewaysSection.ID to SectionPreview(changes = 2, added = listOf("gateway.test", "other.gateway.test:9119")),
        WallpaperSection.ID to SectionPreview(changes = 1),
    ),
    unknownSections = listOf("stickers"),
)

/** A [BackupOps] that answers from what a test set, and records what it was asked. */
internal class FakeBackupOps : BackupOps {
    var sections = listOf(SettingsSection.ID, GatewaysSection.ID)
    override val canUndo = MutableStateFlow(false)

    val exports = mutableListOf<Pair<Set<String>, String?>>()
    var exportResult: BackupResult<BackupExport> = BackupResult.Success(BackupExport(byteArrayOf(1, 2, 3), "kyllene-backup-test-2026-12-04-1015.json"))

    /** When set, [export] waits for it. */
    var exportGate: CompletableDeferred<Unit>? = null

    var encrypted = false

    /** The passphrase that opens an encrypted backup. */
    var secret = "correct horse"
    var preview = samplePreview

    val restores = mutableListOf<Set<String>>()
    var restoreResult: BackupResult<RestoreSummary> = BackupResult.Success(RestoreSummary(applied = mapOf(SettingsSection.ID to 12)))
    var restoreGate: CompletableDeferred<Unit>? = null

    var listResult: BackupResult<List<GatewayBackupEntry>> = BackupResult.Success(listOf(entry()))
    var listGate: CompletableDeferred<Unit>? = null
    val listed = mutableListOf<GatewayUrl>()
    val uploads = mutableListOf<Triple<GatewayUrl, Int, String>>()
    var uploadResult: BackupResult<GatewayBackupEntry> = BackupResult.Success(entry())
    val downloads = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    var deleteGate: CompletableDeferred<Unit>? = null
    val offered = mutableListOf<GatewayUrl>()

    override suspend fun exportSections() = sections

    override suspend fun export(include: Set<String>, passphrase: String?): BackupResult<BackupExport> {
        exports += include to passphrase
        exportGate?.await()
        return exportResult
    }

    /** When set, [readHeader] waits for it, as parsing a large file takes a while. */
    var headerGate: CompletableDeferred<Unit>? = null

    override suspend fun readHeader(bytes: ByteArray): BackupResult<BackupHeader> {
        headerGate?.await()
        return if (bytes.isEmpty()) BackupResult.Failure(BackupError.NotABackup) else BackupResult.Success(header(encrypted))
    }

    override suspend fun preview(bytes: ByteArray, passphrase: String?): BackupResult<BackupPreview> = when {
        encrypted && passphrase != secret -> BackupResult.Failure(BackupError.WrongPassphraseOrDamaged)
        else -> BackupResult.Success(preview.copy(header = header(encrypted)))
    }

    override suspend fun restore(bytes: ByteArray, passphrase: String?, chosen: Set<String>): BackupResult<RestoreSummary> {
        restores += chosen
        restoreGate?.await()
        if (restoreResult is BackupResult.Success) canUndo.value = true
        return restoreResult
    }

    override suspend fun undo(): Boolean = canUndo.value.also { canUndo.value = false }

    override suspend fun list(gateway: GatewayUrl): BackupResult<List<GatewayBackupEntry>> {
        listed += gateway
        listGate?.await()
        return listResult
    }

    override suspend fun upload(gateway: GatewayUrl, bytes: ByteArray, name: String): BackupResult<GatewayBackupEntry> {
        uploads += Triple(gateway, bytes.size, name)
        return uploadResult
    }

    override suspend fun download(gateway: GatewayUrl, path: String): BackupResult<ByteArray> {
        downloads += path
        return BackupResult.Success(byteArrayOf(9))
    }

    override suspend fun delete(gateway: GatewayUrl, path: String): BackupResult<Unit> {
        deleted += path
        deleteGate?.await()
        return BackupResult.Success(Unit)
    }

    override suspend fun rememberOffered(gateway: GatewayUrl) {
        offered += gateway
    }
}
