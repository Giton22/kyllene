package dev.hermeskotlin.core.media

import dev.hermeskotlin.core.chat.AttachmentUploads
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class MediaApiFilesTest {

    private val url = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun readTextAsksForThePathInTheProfile() = runTest {
        var asked: String? = null
        val api = MediaApi(createHttpClient(MockEngine { request ->
            asked = "${request.url.encodedPath}?${request.url.encodedQuery}"
            respond(
                """{"binary":false,"byteSize":900000,"language":"markdown","mimeType":"text/markdown","path":"/opt/a b.md","text":"# Hi","truncated":true}""",
                HttpStatusCode.OK, json,
            )
        }))

        val text = assertIs<ApiResult.Success<FileText>>(api.readText(url, "/opt/a b.md", "rin")).value

        assertEquals("/api/fs/read-text?path=%2Fopt%2Fa+b.md&profile=rin", asked)
        assertEquals(FileText("# Hi", 900_000, truncated = true, binary = false, language = "markdown"), text)
    }

    @Test
    fun aNewFolderIsAskedForByPath() = runTest {
        var asked: String? = null
        val api = MediaApi(createHttpClient(MockEngine { request ->
            asked = "${request.method.value} ${request.url.encodedPath} ${request.body.toByteArray().decodeToString()}"
            respond("""{"ok":true,"path":"/home/me/projects/site"}""", HttpStatusCode.OK, json)
        }))

        assertIs<ApiResult.Success<Unit>>(api.makeFolder(url, "~/projects/site"))
        assertEquals("""POST /api/files/mkdir {"path":"~/projects/site"}""", asked)
    }

    @Test
    fun aFolderTheGatewayRefusesSaysWhy() = runTest {
        val api = MediaApi(createHttpClient(MockEngine {
            respond("""{"detail":"A file already exists at that path"}""", HttpStatusCode.Conflict, json)
        }))

        assertEquals("A file already exists at that path", assertIs<ApiResult.Failed>(api.makeFolder(url, "/srv/a")).message)
    }

    @Test
    fun aFolderTheGatewayCantMakeSaysWhatItSaid() = runTest {
        val api = MediaApi(createHttpClient(MockEngine {
            respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, json)
        }))

        val result = assertIs<ApiResult.Failed>(api.makeFolder(url, "/srv/a"))

        assertEquals(404, result.status)
        assertEquals("Not Found", result.message)
    }

    @Test
    fun plainTextHasNoLanguage() = runTest {
        val api = MediaApi(createHttpClient(MockEngine {
            respond("""{"binary":false,"byteSize":2,"language":"text","text":"hi","truncated":false}""", HttpStatusCode.OK, json)
        }))
        assertEquals(null, assertIs<ApiResult.Success<FileText>>(api.readText(url, "/a.txt")).value.language)
    }

    @Test
    fun aMissingFileIsReportedNotRetriedElsewhere() = runTest {
        val paths = mutableListOf<String>()
        val api = MediaApi(createHttpClient(MockEngine { request ->
            paths += request.url.encodedPath
            respond("""{"detail":"File not found"}""", HttpStatusCode.NotFound, json)
        }))

        val result = assertIs<ApiResult.Failed>(api.download(url, "/gone.txt"))

        assertEquals(404, result.status)
        assertEquals(listOf("/api/fs/download"), paths)
    }

    @Test
    fun aProfilesFileIsOnlyAskedForThroughItsBackend() = runTest {
        val paths = mutableListOf<String>()
        val api = MediaApi(createHttpClient(MockEngine { request ->
            paths += "${request.url.encodedPath}?${request.url.encodedQuery}"
            respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, json)
        }))

        val result = assertIs<ApiResult.Failed>(api.download(url, "/a.txt", "rin"))

        assertEquals("Not Found", result.message)
        assertEquals(listOf("/api/fs/download?path=%2Fa.txt&profile=rin"), paths)
    }

    @Test
    fun aWholeFileMayTakeAsLongAsItKeepsComing() = runTest {
        val timeouts = mutableMapOf<String, HttpTimeoutConfig?>()
        val api = MediaApi(createHttpClient(MockEngine { request ->
            timeouts[request.url.encodedPath] = request.getCapabilityOrNull(HttpTimeoutCapability)
            respond("x", HttpStatusCode.OK)
        }))

        assertIs<ApiResult.Success<ByteArray>>(api.file(url, "/app.apk"))
        assertIs<ApiResult.Success<ByteArray>>(api.download(url, "/app.apk"))

        assertEquals(setOf("/api/files/download", "/api/fs/download"), timeouts.keys)
        for ((path, timeout) in timeouts) {
            assertEquals(HttpTimeoutConfig.INFINITE_TIMEOUT_MS, timeout?.requestTimeoutMillis, path)
            assertEquals(AttachmentUploads.STALL_TIMEOUT_MS, timeout?.socketTimeoutMillis, path)
        }
    }

    @Test
    fun aFileThatCantBeFetchedIsAFailureAndNoException() = runTest {
        val api = MediaApi(createHttpClient(MockEngine { throw IOException("Connection refused") }))

        assertIs<ApiResult.Unavailable>(api.file(url, "/app.apk"))
        assertIs<ApiResult.Unavailable>(api.download(url, "/app.apk"))
    }

    @Test
    fun aFileOverTheCapIsRefusedWhileItStreams() = runTest {
        val api = MediaApi(createHttpClient(MockEngine { respond("x".repeat(2_000), HttpStatusCode.OK) }), maxDownloadBytes = 1_000)

        val result = assertIs<ApiResult.Failed>(api.download(url, "/big.bin"))

        assertEquals(413, result.status)
        assertEquals(MediaApi.TOO_LARGE, result.message)
    }

    @Test
    fun aFileAtTheCapComesWhole() = runTest {
        val api = MediaApi(createHttpClient(MockEngine { respond("x".repeat(1_000), HttpStatusCode.OK) }), maxDownloadBytes = 1_000)
        assertEquals(1_000, assertIs<ApiResult.Success<ByteArray>>(api.download(url, "/ok.bin")).value.size)
    }

    @Test
    fun attachmentPreviewRequiresAWholeManagedFileWithinItsOwnLimit() = runTest {
        val api = MediaApi(createHttpClient(MockEngine { request ->
            assertEquals("/api/files/download", request.url.encodedPath)
            when (request.url.parameters["path"]) {
                "/refused.html" -> respond("Too large", HttpStatusCode.PayloadTooLarge)
                "/partial.html" -> respond("abc", HttpStatusCode.PartialContent)
                "/short.html" -> respond("abc", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "4"))
                else -> respond("abcd", HttpStatusCode.OK)
            }
        }))
        assertEquals(413, assertIs<ApiResult.Failed>(api.downloadAttachment(url, "/refused.html", 4)).status)
        assertEquals(0, assertIs<ApiResult.Failed>(api.downloadAttachment(url, "/partial.html", 4)).status)
        assertEquals(0, assertIs<ApiResult.Failed>(api.downloadAttachment(url, "/short.html", 4)).status)
        assertIs<ApiResult.Failed>(api.downloadAttachment(url, "/partial.html"))
        val capped = assertIs<ApiResult.Failed>(api.downloadAttachment(url, "/ok.html", 3))
        assertEquals(0, capped.status)
        assertEquals(MediaApi.PREVIEW_TOO_LARGE, capped.message)
        assertEquals(4, assertIs<ApiResult.Success<ByteArray>>(api.downloadAttachment(url, "/ok.html", 4)).value.size)
        assertEquals(4, assertIs<ApiResult.Success<ByteArray>>(api.downloadAttachment(url, "/ok.html")).value.size)
    }
}
