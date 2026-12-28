package dev.hermeskotlin.core.plugins

import dev.hermeskotlin.core.gateway.GatewayUrl
import io.ktor.client.HttpClient
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray

internal const val GENUI_BOARD_ID_PATTERN = "[0-9a-f]{8}"

sealed interface GenUiPage {
    data class Ready(val html: String) : GenUiPage
    data object Missing : GenUiPage
    data object SignInRequired : GenUiPage
    data object TimedOut : GenUiPage
    data object Failed : GenUiPage
}

/** The Hermes GenUI standalone board page, fetched with the owning gateway's authenticated client. */
class GenUiApi(internal val client: HttpClient) {

    suspend fun page(url: GatewayUrl, profile: String?, boardId: String): GenUiPage {
        if (!boardIdPattern.matches(boardId)) return GenUiPage.Failed
        return try {
            client.prepareGet(url.resolve("api/plugins/hermes-genui/blocks/$boardId/page")) {
                profile?.let { parameter("profile", it) }
            }.execute { response ->
                when (response.status) {
                    HttpStatusCode.NotFound -> return@execute GenUiPage.Missing
                    HttpStatusCode.Unauthorized -> return@execute GenUiPage.SignInRequired
                    HttpStatusCode.OK -> Unit
                    else -> return@execute GenUiPage.Failed
                }
                if (response.headers["X-Hermes-GenUI-Page"] != "1" ||
                    response.contentType()?.withoutParameters() != ContentType.Text.Html ||
                    (response.contentLength() ?: 0) > MAX_PAGE_BYTES
                ) return@execute GenUiPage.Failed

                val bytes = response.bodyAsChannel().readBuffer(MAX_PAGE_BYTES + 1).readByteArray()
                if (bytes.isEmpty() || bytes.size > MAX_PAGE_BYTES) return@execute GenUiPage.Failed
                val html = bytes.decodeToString(throwOnInvalidSequence = true)
                if (html.isBlank()) GenUiPage.Failed else GenUiPage.Ready(html)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            GenUiPage.Failed
        }
    }

    private companion object {
        val boardIdPattern = Regex(GENUI_BOARD_ID_PATTERN)
        // Match the standalone page contract, including the renderer, escaped board data, and saved state.
        const val MAX_PAGE_BYTES = 4_000_000L
    }
}
