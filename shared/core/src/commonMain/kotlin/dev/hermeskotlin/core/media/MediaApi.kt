package dev.hermeskotlin.core.media

import dev.hermeskotlin.core.chat.AttachmentUploads
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.apiCall
import dev.hermeskotlin.core.network.gatewayFailure
import dev.hermeskotlin.core.network.map
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import io.ktor.client.request.parameter
import io.ktor.http.ContentType
import io.ktor.http.contentLength
import io.ktor.http.contentType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Serializable
private data class MediaResponse(@SerialName("data_url") val dataUrl: String = "")

@Serializable
private data class ReadTextResponse(
    val text: String = "",
    val byteSize: Long = 0,
    val truncated: Boolean = false,
    val binary: Boolean = false,
    val language: String? = null,
)

/**
 * Gateway-side images for a remote client (hermes_cli/web_routers/files.py `GET /api/media`), e.g. the
 * photos a stored prompt refers to with `@image:<path>`. Limited by the gateway to its media roots.
 */
class MediaApi(
    private val client: HttpClient,
    /** For pictures from the open web: no gateway cookies go along. */
    private val web: HttpClient = client,
    /** The most a linked file is fetched into memory for Save or Share ([download]). */
    private val maxDownloadBytes: Long = MAX_DOWNLOAD_BYTES,
) {

    /**
     * Any file on the gateway by absolute path (`GET /api/files/download`, what Desktop opens remote
     * `MEDIA:` files with), falling back to [image] for pictures when managed files are locked down.
     */
    suspend fun file(url: GatewayUrl, path: String): ApiResult<ByteArray> {
        val download = apiCall {
            client.get(url.resolve("api/files/download")) {
                parameter("path", path)
                patient()
            }
        }.map { it.body<ByteArray>() }
        if (download is ApiResult.Success) return download
        val isImage = path.substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
        return if (isImage) image(url, path) else download
    }

    /** The viewer needs a complete managed attachment, with a smaller byte limit only for preview. */
    suspend fun downloadAttachment(url: GatewayUrl, path: String, previewLimit: Long? = null): ApiResult<ByteArray> =
        try {
            client.prepareGet(url.resolve("api/files/download")) { parameter("path", path) }.execute { response ->
                val checked = apiCall { response }
                if (checked !is ApiResult.Success) return@execute checked.map { ByteArray(0) }
                val length = response.contentLength()
                if (response.status.value != 200 || response.headers["Content-Range"] != null) {
                    return@execute ApiResult.Failed(0, "Incomplete attachment")
                }
                if (previewLimit != null && length != null && length > previewLimit) return@execute ApiResult.Failed(0, PREVIEW_TOO_LARGE)
                val channel = response.bodyAsChannel()
                val bytes = if (previewLimit == null) channel.readRemaining().readByteArray()
                    else channel.readRemaining(previewLimit + 1).readByteArray()
                when {
                    previewLimit != null && bytes.size > previewLimit -> ApiResult.Failed(0, PREVIEW_TOO_LARGE)
                    length != null && length != bytes.size.toLong() -> ApiResult.Failed(0, "Incomplete attachment")
                    else -> ApiResult.Success(bytes)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Unavailable(e.message ?: "Download failed")
        }

    /**
     * The start of a gateway file as text, for a preview (`GET /api/fs/read-text`, Desktop's file
     * preview): up to the gateway's 512 KB cap, with whether it stopped short and whether the file
     * looked binary. [profile] picks the profile's backend when it runs in a sandbox.
     */
    suspend fun readText(url: GatewayUrl, path: String, profile: String? = null): ApiResult<FileText> = apiCall {
        client.get(url.resolve("api/fs/read-text")) {
            parameter("path", path)
            profile?.let { parameter("profile", it) }
        }
    }.map { response ->
        val body = response.body<ReadTextResponse>()
        FileText(body.text, body.byteSize, body.truncated, body.binary, body.language?.takeIf { it.isNotBlank() && it != "text" })
    }

    /**
     * A whole gateway file a reply linked to (`GET /api/fs/download`, which reads through the profile's
     * backend like the preview does).
     */
    suspend fun download(url: GatewayUrl, path: String, profile: String? = null): ApiResult<ByteArray> = try {
        // Streamed and counted: unlike the managed route, /api/fs/download has no size cap of its own.
        client.prepareGet(url.resolve("api/fs/download")) {
            parameter("path", path)
            profile?.let { parameter("profile", it) }
            patient()
        }.execute { response ->
            apiCall { response }.let { checked ->
                if (checked !is ApiResult.Success) return@execute checked.map { ByteArray(0) }
                if ((response.contentLength() ?: 0) > maxDownloadBytes) return@execute ApiResult.Failed(413, TOO_LARGE)
                val bytes = response.bodyAsChannel().readRemaining(maxDownloadBytes + 1).readByteArray()
                if (bytes.size > maxDownloadBytes) ApiResult.Failed(413, TOO_LARGE) else ApiResult.Success(bytes)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Also when no answer came at all: the caller shows a failure, and an exception would end the app.
        ApiResult.Unavailable(e.message ?: "Download failed", gatewayFailure(e))
    }

    /** A large file over a slow link takes as long as it takes; only a stall gives up. */
    private fun HttpRequestBuilder.patient() = timeout {
        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        socketTimeoutMillis = AttachmentUploads.STALL_TIMEOUT_MS
    }

    /**
     * Makes the folder [path] on the gateway's machine, and any folders above it that are missing
     * (`POST /api/files/mkdir`, Desktop's New folder). One already there is fine. `~/` paths are the
     * gateway's home; like the managed downloads, this is the host's disk, not a sandboxed profile's.
     */
    suspend fun makeFolder(url: GatewayUrl, path: String): ApiResult<Unit> = apiCall {
        client.post(url.resolve("api/files/mkdir")) {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("path", path) })
        }
    }.map { }

    /** A reply's picture from the web (`![alt](https://...)`). */
    suspend fun remote(url: String): ApiResult<ByteArray> = apiCall { web.get(url) }.map { response ->
        // A reply can point anywhere; a huge "picture" mustn't fill the phone's memory.
        check((response.contentLength() ?: 0) <= MAX_REMOTE_BYTES) { "Picture is too large" }
        response.body<ByteArray>().also { check(it.size <= MAX_REMOTE_BYTES) { "Picture is too large" } }
    }

    companion object {
        private const val MAX_REMOTE_BYTES = 20L * 1024 * 1024

        const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024

        const val PREVIEW_TOO_LARGE = "Preview too large"

        const val TOO_LARGE = "It's over 64 MB, too large to fetch to the phone from the chat."
    }

    /** The image's bytes, decoded from the `data_url` the gateway answers with (media folders only). */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun image(url: GatewayUrl, path: String): ApiResult<ByteArray> = apiCall {
        client.get(url.resolve("api/media")) { parameter("path", path) }
    }.map { response ->
        val dataUrl = response.body<MediaResponse>().dataUrl
        Base64.decode(dataUrl.substringAfter("base64,"))
    }
}
