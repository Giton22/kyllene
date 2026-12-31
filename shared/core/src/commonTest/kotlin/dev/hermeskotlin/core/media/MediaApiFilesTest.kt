package dev.hermeskotlin.core.media

import dev.hermeskotlin.core.chat.AttachmentUploads
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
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

        assertIs<ApiResult.Success<FetchedFile>>(api.file(url, "/app.apk"))
        assertIs<ApiResult.Success<ByteArray>>(api.download(url, "/app.apk"))

        assertEquals(setOf("/api/files/download", "/api/fs/download"), timeouts.keys)
        for ((path, timeout) in timeouts) {
            assertEquals(HttpTimeoutConfig.INFINITE_TIMEOUT_MS, timeout?.requestTimeoutMillis, path)
            assertEquals(AttachmentUploads.STALL_TIMEOUT_MS, timeout?.socketTimeoutMillis, path)
        }
    }

    /** `/api/files/download` as the gateway's `FileResponse` answers it: a range only while `If-Range` names the file's tag. */
    private fun MockRequestHandleScope.fileResponse(request: HttpRequestData, body: String, tag: String): HttpResponseData {
        val part = request.headers[HttpHeaders.Range] == "bytes=0-0" && request.headers[HttpHeaders.IfRange].let { it == null || it == tag }
        return if (part) {
            respond(body.take(1), HttpStatusCode.PartialContent, headersOf(HttpHeaders.ETag to listOf(tag), HttpHeaders.ContentRange to listOf("bytes 0-0/${body.length}")))
        } else {
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, tag))
        }
    }

    @Test
    fun aKnownFileIsOnlySentAgainWhenItChanged() = runTest {
        var body = "first"
        var tag = "\"1\""
        val sent = mutableListOf<Int>()
        val api = MediaApi(createHttpClient(MockEngine { request ->
            fileResponse(request, body, tag).also { sent += if (it.statusCode == HttpStatusCode.PartialContent) 1 else body.length }
        }))
        val first = assertIs<ApiResult.Success<FetchedFile>>(api.file(url, "/a.png")).value
        assertEquals("first", first.bytes.decodeToString())

        val same = assertIs<ApiResult.Success<FetchedFile>>(api.file(url, "/a.png", first)).value
        assertEquals("first", same.bytes.decodeToString())
        assertEquals(listOf(5, 1), sent)

        body = "other"
        tag = "\"2\""
        val changed = assertIs<ApiResult.Success<FetchedFile>>(api.file(url, "/a.png", same)).value
        assertEquals("other", changed.bytes.decodeToString())
        assertEquals("\"2\"", changed.tag)
        assertEquals(listOf(5, 1, 5), sent)
    }

    @Test
    fun aRangeOfAnotherVersionIsNotTakenForTheKnownFile() = runTest {
        // A proxy that passes the range on without its condition.
        val api = MediaApi(createHttpClient(MockEngine { request ->
            if (request.headers[HttpHeaders.Range] != null) respond("o", HttpStatusCode.PartialContent, headersOf(HttpHeaders.ETag, "\"2\""))
            else respond("other", HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "\"2\""))
        }))

        val file = assertIs<ApiResult.Success<FetchedFile>>(api.file(url, "/a.png", FetchedFile("first".encodeToByteArray(), "\"1\""))).value

        assertEquals("other", file.bytes.decodeToString())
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
}
