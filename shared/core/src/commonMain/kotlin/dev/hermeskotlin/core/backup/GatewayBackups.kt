package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.chat.AttachmentUploads
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer

/**
 * A backup file on a gateway: [path] is what [GatewayBackups.download] and [GatewayBackups.delete] take, [mtime] is
 * seconds since the epoch, and [header] is there when the file was read (the listing alone doesn't have it).
 */
data class GatewayBackupEntry(
    val name: String,
    val path: String,
    val size: Long,
    val mtime: Double?,
    val header: BackupHeader? = null,
)

/**
 * Backups kept on a gateway, in `.kyllene-backups` under its managed files' default folder ([uploads] knows where
 * that is, `AttachmentUploads.home`), over the same routes attachments go up by (`hermes_cli/web_routers/files.py`).
 * The agent can read that folder with its own tools, so a backup put there is best encrypted.
 */
class GatewayBackups(
    private val client: HttpClient,
    private val uploads: AttachmentUploads,
    private val store: KeyValueStore,
    private val codec: BackupCodec,
    private val install: BackupInstall,
    private val device: BackupDevice,
) {

    private val lock = Mutex()

    /** The backups on [gateway], newest first; none when the folder isn't there yet. Only files named as backups. */
    suspend fun list(gateway: GatewayUrl): BackupResult<List<GatewayBackupEntry>> = throw NotImplementedError("phase 2")

    /**
     * Puts [bytes] in the folder as [name] without overwriting: a backup made the same minute gets `-2` before
     * `.json`, once. Then [prune]s.
     */
    suspend fun upload(gateway: GatewayUrl, bytes: ByteArray, name: String): BackupResult<GatewayBackupEntry> =
        throw NotImplementedError("phase 2")

    suspend fun download(gateway: GatewayUrl, path: String): BackupResult<ByteArray> = throw NotImplementedError("phase 2")

    suspend fun delete(gateway: GatewayUrl, path: String): BackupResult<Unit> = throw NotImplementedError("phase 2")

    /**
     * Best effort: keeps this install's newest [KEEP] backups on [gateway] and deletes its older ones. Only files
     * named with this device's label are read, and only those whose header has this install's id go, so another
     * device's backups are never read or touched, even one of the same model.
     */
    suspend fun prune(gateway: GatewayUrl): Unit = throw NotImplementedError("phase 2")

    /**
     * The backup to offer after a sign-in to [gateway]: its newest one, when that's from another install and
     * [shouldOffer] says the user hasn't answered for this gateway. One listing and one file read; null otherwise,
     * and when the gateway can't be asked.
     */
    suspend fun offer(gateway: GatewayUrl): GatewayBackupEntry? = throw NotImplementedError("phase 2")

    /** Whether restoring from [gateway] may still be offered: the user hasn't restored from it or said "Not now". */
    suspend fun shouldOffer(gateway: GatewayUrl): Boolean = lock.withLock { gateway.value !in offered() }

    /** The offer for [gateway] was answered, either way, or a backup from it was restored: it isn't made again. */
    suspend fun rememberOffered(gateway: GatewayUrl) {
        lock.withLock {
            val offered = offered()
            if (gateway.value !in offered) store.put(OFFERED_KEY, HermesJson.encodeToString(URLS, offered + gateway.value))
        }
    }

    private suspend fun offered(): Set<String> =
        store.get(OFFERED_KEY)?.let { runCatching { HermesJson.decodeFromString(URLS, it) }.getOrNull() }.orEmpty()

    companion object {
        /** The folder backups are kept in, under the managed files' default folder. */
        const val FOLDER = ".kyllene-backups"

        /** How many of this install's backups stay on a gateway. */
        const val KEEP = 10

        private const val OFFERED_KEY = "backup.offered.v1"
        private val URLS = SetSerializer(String.serializer())
    }
}
