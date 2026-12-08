package dev.hermeskotlin.core.backup

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A made-up gateway's managed files, answering as `hermes_cli/web_routers/files.py` does: the listing, the
 * multipart upload that won't overwrite, the download and the delete. It keeps what was asked of it.
 */
class FakeGatewayFiles(private val home: String = "/home/tester", private val separator: String = "/") {

    class Stored(val bytes: ByteArray, val mtime: Double)

    val folder = home + separator + GatewayBackups.FOLDER
    val files = mutableMapOf<String, Stored>()

    /** Folders inside the backups folder, by path. */
    val folders = mutableSetOf<String>()

    /** Every request, as `METHOD /path?query`. */
    val requests = mutableListOf<String>()

    /** The paths asked for by download, the upload bodies as sent, and the delete bodies. */
    val downloads = mutableListOf<String>()
    val uploads = mutableListOf<String>()
    val deletes = mutableListOf<String>()

    /** Set to have every upload, or every download, turned down with this status. */
    var uploadFails: HttpStatusCode? = null
    var downloadFails: HttpStatusCode? = null

    /** Set to answer every call with a page, as a proxy that doesn't forward `/api/files` does. */
    var page = false

    /** Set to answer only the calls with a `path` that way: the default folder was already known. */
    var pageForFolders = false

    private var clock = 1_800_000_000.0

    val engine = MockEngine { request -> answer(request) }

    fun path(name: String) = folder + separator + name

    /** Puts a file in the backups folder, newer than every one before it. */
    fun put(name: String, bytes: ByteArray) {
        clock += 60
        files[path(name)] = Stored(bytes, clock)
    }

    fun names(): List<String> = files.keys.map { it.substringAfterLast(separator) }.sorted()

    suspend fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData {
        val route = request.url.encodedPath
        requests += "${request.method.value} $route" + request.url.encodedQuery.let { if (it.isEmpty()) "" else "?$it" }
        val asked = request.url.parameters["path"]
        if (page || (pageForFolders && asked != null)) return respond("<html>Sign in</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
        return when {
            route == "/api/files" && request.method == HttpMethod.Get -> when (asked) {
                null -> json("""{"path":${quoted(home)},"parent":null,"entries":[],$META}""")
                folder -> if (files.isEmpty() && folders.isEmpty()) detail(HttpStatusCode.NotFound, "Path not found") else json(listing())
                else -> detail(HttpStatusCode.NotFound, "Path not found")
            }
            route == "/api/files/upload-stream" && request.method == HttpMethod.Post -> upload(request)
            route == "/api/files/download" && request.method == HttpMethod.Get -> {
                downloads += asked.orEmpty()
                val file = files[asked]
                when {
                    downloadFails != null -> detail(downloadFails!!, "Could not stat file")
                    file == null -> detail(HttpStatusCode.NotFound, "File not found")
                    else -> respond(file.bytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
            route == "/api/files" && request.method == HttpMethod.Delete -> {
                val body = request.body.toByteArray().decodeToString()
                deletes += body
                val path = Json.parseToJsonElement(body).jsonObject.getValue("path").jsonPrimitive.content
                if (files.remove(path) == null) detail(HttpStatusCode.NotFound, "Path not found") else json("""{"ok":true,"path":${quoted(path)},$META}""")
            }
            else -> detail(HttpStatusCode.NotFound, "Not Found")
        }
    }

    private suspend fun MockRequestHandleScope.upload(request: HttpRequestData): HttpResponseData {
        val body = request.body.toByteArray().decodeToString()
        uploads += body
        uploadFails?.let { return detail(it, if (it == HttpStatusCode.PayloadTooLarge) "File is too large" else "File is not writable") }
        val target = field(body, "path")
        if (target in files && field(body, "overwrite") != "true") return detail(HttpStatusCode.Conflict, "File already exists")
        clock += 60
        val bytes = field(body, "file").encodeToByteArray()
        files[target] = Stored(bytes, clock)
        return json("""{"ok":true,"entry":${entry(target, files.getValue(target))},"path":${quoted(target)},$META}""")
    }

    private fun listing(): String {
        val entries = folders.map {
            """{"name":${quoted(it.substringAfterLast(separator))},"path":${quoted(it)},"is_directory":true,"size":null,"mtime":$clock,"mime_type":null}"""
        } + files.map { (path, file) -> entry(path, file) }
        return """{"path":${quoted(folder)},"parent":${quoted(home)},"entries":[${entries.joinToString(",")}],$META}"""
    }

    private fun entry(path: String, file: Stored) =
        """{"name":${quoted(path.substringAfterLast(separator))},"path":${quoted(path)},"is_directory":false,"size":${file.bytes.size},"mtime":${file.mtime},"mime_type":"application/json"}"""

    private fun MockRequestHandleScope.json(body: String) = respond(body, HttpStatusCode.OK, JSON)

    private fun MockRequestHandleScope.detail(status: HttpStatusCode, detail: String) = respond("""{"detail":"$detail"}""", status, JSON)

    private fun quoted(text: String) = JsonPrimitive(text).toString()

    private companion object {
        val JSON = headersOf(HttpHeaders.ContentType, "application/json")
        const val META = """"root":null,"locked_root":null,"can_change_path":true"""

        /** One part of a multipart form, by its name, quoted or not. */
        fun field(body: String, name: String): String =
            Regex("""Content-Disposition: form-data; name="?$name"?[^\r\n]*\r\n(?:[^\r\n]+\r\n)*\r\n(.*?)\r\n--""", RegexOption.DOT_MATCHES_ALL)
                .find(body)?.groupValues?.get(1) ?: error("no $name in the form")
    }
}
