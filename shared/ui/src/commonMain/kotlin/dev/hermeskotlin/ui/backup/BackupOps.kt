package dev.hermeskotlin.ui.backup

import dev.hermeskotlin.core.backup.BackupExport
import dev.hermeskotlin.core.backup.BackupHeader
import dev.hermeskotlin.core.backup.BackupPreview
import dev.hermeskotlin.core.backup.BackupResult
import dev.hermeskotlin.core.backup.GatewayBackupEntry
import dev.hermeskotlin.core.backup.GatewayBackups
import dev.hermeskotlin.core.backup.RestoreSummary
import dev.hermeskotlin.core.backup.SettingsBackup
import dev.hermeskotlin.core.backup.WallpaperSection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.settings.WallpaperStore
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/**
 * What the backup pages ask of the app: making and reading backups on this device, and keeping them on a gateway.
 * An interface so the pages' logic is tested against a fake; [EngineBackupOps] is the real one.
 */
interface BackupOps {
    /** The sections an export offers, in order; the chat background only when there is one. */
    suspend fun exportSections(): List<String>

    /** There's a restore to take back. */
    val canUndo: StateFlow<Boolean>

    suspend fun export(include: Set<String>, passphrase: String?): BackupResult<BackupExport>

    suspend fun readHeader(bytes: ByteArray): BackupResult<BackupHeader>

    suspend fun preview(bytes: ByteArray, passphrase: String?): BackupResult<BackupPreview>

    suspend fun restore(bytes: ByteArray, passphrase: String?, chosen: Set<String>): BackupResult<RestoreSummary>

    suspend fun undo(): Boolean

    /** The backups on [gateway], newest first. */
    suspend fun list(gateway: GatewayUrl): BackupResult<List<GatewayBackupEntry>>

    suspend fun upload(gateway: GatewayUrl, bytes: ByteArray, name: String): BackupResult<GatewayBackupEntry>

    suspend fun download(gateway: GatewayUrl, path: String): BackupResult<ByteArray>

    suspend fun delete(gateway: GatewayUrl, path: String): BackupResult<Unit>

    /** A backup from [gateway] was restored, so restoring from it isn't offered after a sign-in again. */
    suspend fun rememberOffered(gateway: GatewayUrl)
}

/** [BackupOps] over the app's own backup engine. */
class EngineBackupOps(
    private val backup: SettingsBackup,
    private val gateways: GatewayBackups,
    private val wallpapers: WallpaperStore,
) : BackupOps {

    override val canUndo: StateFlow<Boolean> get() = backup.canUndo

    // An export leaves an empty section out, so a checkbox for a background that isn't there would do nothing.
    override suspend fun exportSections(): List<String> {
        val hasWallpaper = wallpapers.wallpaper.filterNotNull().first().image != null
        return backup.sectionIds.filter { it != WallpaperSection.ID || hasWallpaper }
    }

    override suspend fun export(include: Set<String>, passphrase: String?) = backup.export(include, passphrase)
    override suspend fun readHeader(bytes: ByteArray) = backup.readHeader(bytes)
    override suspend fun preview(bytes: ByteArray, passphrase: String?) = backup.preview(bytes, passphrase)
    override suspend fun restore(bytes: ByteArray, passphrase: String?, chosen: Set<String>) = backup.restore(bytes, passphrase, chosen)
    override suspend fun undo() = backup.undo()
    override suspend fun list(gateway: GatewayUrl) = gateways.list(gateway)
    override suspend fun upload(gateway: GatewayUrl, bytes: ByteArray, name: String) = gateways.upload(gateway, bytes, name)
    override suspend fun download(gateway: GatewayUrl, path: String) = gateways.download(gateway, path)
    override suspend fun delete(gateway: GatewayUrl, path: String) = gateways.delete(gateway, path)
    override suspend fun rememberOffered(gateway: GatewayUrl) = gateways.rememberOffered(gateway)
}
