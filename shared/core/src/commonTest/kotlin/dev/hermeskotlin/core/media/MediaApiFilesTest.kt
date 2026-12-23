package dev.hermeskotlin.core.media

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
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
    fun foldersAreListedFromManagedFiles() = runTest {
        var asked: String? = null
        val api = MediaApi(createHttpClient(MockEngine { request ->
            asked = "${request.method.value} ${request.url.encodedPath}?${request.url.encodedQuery}"
            respond(
                """{"path":"/srv","parent":"/","entries":[
                    {"name":"notes.txt","path":"/srv/notes.txt","is_directory":false,"size":42},
                    {"name":"src","path":"/srv/src","is_directory":true,"size":null},
                    {"name":"Site/","path":"/srv/Site","is_directory":true,"size":null},
                    {"name":"app","path":"/srv/app","is_directory":true,"size":null},
                    {"name":"app","path":"/srv/app","is_directory":true,"size":null},
                    {"name":"","path":"/srv/","is_directory":true,"size":null}
                ]}""",
                HttpStatusCode.OK, json,
            )
        }))

        val folders = assertIs<ApiResult.Success<List<String>>>(api.listFolders(url, "/srv")).value

        assertEquals("GET /api/files?path=%2Fsrv", asked)
        assertEquals(listOf("app", "Site", "src"), folders)
    }

    @Test
    fun aFolderListingRefusalSaysWhatTheGatewaySaid() = runTest {
        val api = MediaApi(createHttpClient(MockEngine {
            respond("""{"detail":"Path not found"}""", HttpStatusCode.NotFound, json)
        }))

        val result = assertIs<ApiResult.Failed>(api.listFolders(url, "/missing"))

        assertEquals(404, result.status)
        assertEquals("Path not found", result.message)
    }

    @Test
    fun aNonJsonFolderListingFails() = runTest {
        val api = MediaApi(createHttpClient(MockEngine {
            respond("<html>Sign in</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
        }))

        assertIs<ApiResult.Failed>(api.listFolders(url, "~"))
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
