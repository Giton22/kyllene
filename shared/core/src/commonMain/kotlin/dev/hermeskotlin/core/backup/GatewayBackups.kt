package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.chat.AttachmentUploadException
import dev.hermeskotlin.core.chat.AttachmentUploads
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.network.apiCall
import dev.hermeskotlin.core.network.errorMessage
import dev.hermeskotlin.core.network.map
import dev.hermeskotlin.core.storage.KeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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

/** `GET /api/files?path=…`: the folder's entries. Its other fields aren't used here. */
@Serializable
private data class BackupFolder(val entries: List<BackupFile> = emptyList())

/**
 * One entry as `_managed_file_entry` writes it (hermes_cli/web_server_files.py): a folder has no `size`, and a
 * link to nothing has neither `size` nor `mtime`.
 */
@Serializable
private data class BackupFile(
    val name: String = "",
    val path: String = "",
    @SerialName("is_directory") val isDirectory: Boolean = false,
    val size: Long? = null,
    val mtime: Double? = null,
)

/** `POST /api/files/upload-stream`'s reply (`_managed_write_result`): the file as it now is on the gateway. */
@Serializable
private data class BackupUploadReply(val path: String = "", val entry: BackupFile? = null)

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
    /** Where a file's header is read: it parses the whole file, so not on the caller's (often the main) thread. */
    private val work: CoroutineDispatcher = Dispatchers.Default,
) {

    private val lock = Mutex()

    /** Headers already read, by gateway and the file as it was listed, so a prune doesn't fetch a file twice. */
    private val headers = mutableMapOf<String, BackupHeader>()

    /** The backups on [gateway], newest first; none when the folder isn't there yet. Only files named as backups. */
    suspend fun list(gateway: GatewayUrl): BackupResult<List<GatewayBackupEntry>> = calling {
        val folder = folder(gateway)
        val result = apiCall { client.get(gateway.resolve("api/files")) { parameter("path", folder.path) } }
        if (result !is ApiResult.Success) {
            // The gateway's own "Path not found": nothing was ever backed up to it. Any other 404 (a proxy's page) fails.
            if (result is ApiResult.Failed && result.status == 404 && result.message == PATH_NOT_FOUND) {
                return@calling BackupResult.Success(emptyList())
            }
            return@calling result.failure()
        }
        val files = result.value.json<BackupFolder>()?.entries ?: return@calling BackupResult.Failure(BackupError.FilesNotForwarded)
        BackupResult.Success(
            files.filter { !it.isDirectory && isBackupPath(it.path) && isBackupFileName(it.name) }
                .sortedWith(compareByDescending<BackupFile> { it.mtime ?: Double.NEGATIVE_INFINITY }.thenByDescending { it.name })
                .map { GatewayBackupEntry(it.name, it.path, it.size ?: 0, it.mtime) },
        )
    }

    /**
     * Puts [bytes] in the folder as [name] without overwriting: one made the same minute as another gets the next free
     * `-2` … `-[SAME_MINUTE]` before `.json`. Then [prune]s.
     */
    suspend fun upload(gateway: GatewayUrl, bytes: ByteArray, name: String): BackupResult<GatewayBackupEntry> {
        val uploaded = calling {
            // Only a backup under a backup's name goes up: the name is also where on the gateway it's written.
            if (!isBackupFileName(name)) return@calling BackupResult.Failure(BackupError.NotABackup)
            val header = withContext(work) { codec.readHeader(bytes) }
            val folder = folder(gateway)
            var result = put(gateway, folder.file(name), name, bytes)
            var n = 2
            while (result is ApiResult.Failed && result.status == 409 && n <= SAME_MINUTE) {
                val next = name.removeSuffix(JSON) + "-" + n++ + JSON
                result = put(gateway, folder.file(next), next, bytes)
            }
            if (result !is ApiResult.Success) return@calling result.failure()
            val entry = result.value ?: return@calling BackupResult.Failure(BackupError.FilesNotForwarded)
            lock.withLock { headers[headerKey(gateway, entry)] = header }
            BackupResult.Success(entry.copy(header = header))
        }
        if (uploaded is BackupResult.Success) prune(gateway)
        return uploaded
    }

    /** The file at [path] on [gateway], one [list] named; over [BACKUP_MAX_BYTES] it's refused part-read. */
    suspend fun download(gateway: GatewayUrl, path: String): BackupResult<ByteArray> = calling {
        if (!isBackupPath(path)) return@calling BackupResult.Failure(BackupError.NotABackup)
        client.prepareGet(gateway.resolve("api/files/download")) {
            parameter("path", path)
            patient()
        }.execute { response ->
            val checked = apiCall { response }
            when {
                // The gateway's own cap (100 MiB) is over ours.
                checked is ApiResult.Failed && checked.status == 413 -> BackupResult.Failure(BackupError.TooLarge)
                checked !is ApiResult.Success -> checked.failure()
                (response.contentLength() ?: 0) > BACKUP_MAX_BYTES -> BackupResult.Failure(BackupError.TooLarge)
                else -> {
                    val bytes = response.bodyAsChannel().readRemaining(BACKUP_MAX_BYTES + 1).readByteArray()
                    if (bytes.size > BACKUP_MAX_BYTES) BackupResult.Failure(BackupError.TooLarge) else BackupResult.Success(bytes)
                }
            }
        }
    }

    /** Removes the backup at [path] on [gateway]; one already gone is as good. */
    suspend fun delete(gateway: GatewayUrl, path: String): BackupResult<Unit> = calling {
        if (!isBackupPath(path)) return@calling BackupResult.Failure(BackupError.NotABackup)
        val result = apiCall {
            client.delete(gateway.resolve("api/files")) {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("path", path) })
            }
        }
        when {
            result is ApiResult.Success ->
                if (result.value.json<JsonObject>() != null) BackupResult.Success(Unit)
                else BackupResult.Failure(BackupError.FilesNotForwarded)
            result is ApiResult.Failed && result.status == 404 && result.message == PATH_NOT_FOUND -> BackupResult.Success(Unit)
            else -> result.failure()
        }
    }

    /**
     * Best effort: keeps this install's newest [KEEP] backups on [gateway] and deletes its older ones. Only files
     * named with this device's label are read, and only those whose header has this install's id go, so another
     * device's backups are never read or touched, even one of the same model.
     */
    suspend fun prune(gateway: GatewayUrl) {
        try {
            val listed = (list(gateway) as? BackupResult.Success)?.value ?: return
            val mine = install.id()
            var kept = 0
            for (entry in listed) {
                if (backupFileDevice(entry.name) != device.label) continue
                // One that can't be read can't be told to be this install's, so it stays.
                if (header(gateway, entry)?.installId != mine) continue
                if (kept < KEEP) kept++ else delete(gateway, entry.path)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // An older backup left behind is only a file; the next upload tries again.
        }
    }

    /**
     * The backup to offer after a sign-in to [gateway]: its newest readable one, when that's from another install and
     * [shouldOffer] says the user hasn't answered for this gateway. Unreadable files at the top are skipped up to
     * [OFFER_SCAN_LIMIT]; null otherwise, and when the gateway can't be asked.
     */
    suspend fun offer(gateway: GatewayUrl): GatewayBackupEntry? = try {
        if (!shouldOffer(gateway)) return null
        val listed = (list(gateway) as? BackupResult.Success)?.value ?: return null
        val mine = install.id()
        for (entry in listed.take(OFFER_SCAN_LIMIT)) {
            val header = header(gateway, entry) ?: continue
            return if (header.installId == mine) null else entry.copy(header = header)
        }
        null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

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

    /** [entry]'s header, read from the file; null when it can't be fetched or isn't a backup this version reads. */
    private suspend fun header(gateway: GatewayUrl, entry: GatewayBackupEntry): BackupHeader? {
        val key = headerKey(gateway, entry)
        lock.withLock { headers[key] }?.let { return it }
        if (entry.size > BACKUP_MAX_BYTES) return null
        val bytes = (download(gateway, entry.path) as? BackupResult.Success)?.value ?: return null
        val header = try {
            withContext(work) { codec.readHeader(bytes) }
        } catch (_: BackupException) {
            return null
        }
        lock.withLock { headers[key] = header }
        return header
    }

    /** A file is read again once the listing shows it changed. */
    private fun headerKey(gateway: GatewayUrl, entry: GatewayBackupEntry) = "${gateway.value}\n${entry.path}\n${entry.size}\n${entry.mtime}"

    /** Sends [bytes] to be kept at [target]; null in a success is a reply that wasn't the gateway's. */
    private suspend fun put(gateway: GatewayUrl, target: String, name: String, bytes: ByteArray): ApiResult<GatewayBackupEntry?> {
        val form = MultiPartFormDataContent(formData {
            append("path", target)
            append("overwrite", "false")
            append("file", bytes, Headers.build {
                append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                append(HttpHeaders.ContentDisposition, "filename=\"$name\"")
            })
        })
        return apiCall {
            client.post(gateway.resolve("api/files/upload-stream")) {
                patient()
                setBody(form)
            }
        }.map { response ->
            response.json<BackupUploadReply>()?.let { reply ->
                val path = reply.entry?.path?.ifEmpty { null } ?: reply.path.ifEmpty { target }
                GatewayBackupEntry(name, path, reply.entry?.size ?: bytes.size.toLong(), reply.entry?.mtime)
            }
        }
    }

    /** Where backups go on [gateway], under the folder [AttachmentUploads.home] found. */
    private suspend fun folder(gateway: GatewayUrl): Folder {
        val home = try {
            uploads.home(gateway)
        } catch (e: AttachmentUploadException) {
            throw BackupException(if (e.notForwarded) BackupError.FilesNotForwarded else BackupError.Gateway(e.message.orEmpty()))
        }
        // A Windows gateway gives its home with backslashes.
        val separator = if ('/' !in home && '\\' in home) "\\" else "/"
        return Folder(home.trimEnd('/', '\\') + separator + FOLDER, separator)
    }

    private class Folder(val path: String, private val separator: String) {
        fun file(name: String) = path + separator + name
    }

    /** [block] with what it throws turned into a failure; cancellation stays cancellation. */
    private suspend fun <T> calling(block: suspend () -> BackupResult<T>): BackupResult<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: BackupException) {
        BackupResult.Failure(e.error)
    } catch (e: Exception) {
        BackupResult.Failure(BackupError.Gateway(e.message ?: e::class.simpleName ?: "Connection failed"))
    }

    private fun ApiResult<*>.failure(): BackupResult.Failure = BackupResult.Failure(
        if (this is ApiResult.Failed && status == 413) BackupError.TooLargeForGateway else BackupError.Gateway(errorMessage.orEmpty()),
    )

    /** The reply read as [T]; null when it isn't JSON, so something in front of the gateway answered for it. */
    private suspend inline fun <reified T> HttpResponse.json(): T? = try {
        body<T>()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** A backup with a chat background in it over a slow link takes as long as it takes; only a stall gives up. */
    private fun HttpRequestBuilder.patient() = timeout {
        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        socketTimeoutMillis = AttachmentUploads.STALL_TIMEOUT_MS
    }

    /** Whether [path] is a backup file directly inside [FOLDER], with no `..` traversal. */
    private fun isBackupPath(path: String): Boolean {
        val parts = path.split('/', '\\')
        if (parts.any { it == ".." }) return false
        val name = parts.lastOrNull() ?: return false
        val parent = parts.getOrNull(parts.size - 2) ?: return false
        return parent == FOLDER && isBackupFileName(name)
    }

    companion object {
        /** The folder backups are kept in, under the managed files' default folder. */
        const val FOLDER = ".kyllene-backups"

        /** How many of this install's backups stay on a gateway. */
        const val KEEP = 10

        /** How many newest files [offer] tries before giving up when unreadable files sit at the top. */
        const val OFFER_SCAN_LIMIT = 5

        /** The most backups one minute gets names for: the first, then `-2` to this. */
        const val SAME_MINUTE = 9

        private const val JSON = ".json"

        /** `list_managed_files`' detail for a folder that isn't there (hermes_cli/web_routers/files.py). */
        private const val PATH_NOT_FOUND = "Path not found"
        private const val OFFERED_KEY = "backup.offered.v1"
        private val URLS = SetSerializer(String.serializer())
    }
}
