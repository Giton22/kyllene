package dev.hermeskotlin.core.plugins

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.apiCall
import dev.hermeskotlin.core.network.map
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import kotlinx.serialization.Serializable

@Serializable
data class GenUiBoardLink(val id: String, val note: String? = null)

@Serializable
data class GenUiRevision(val version: Int, val current: Boolean = false)

@Serializable
private data class LinksResponse(val links: List<GenUiBoardLink>? = null)

@Serializable
private data class VersionsResponse(val versions: List<GenUiRevision>)

@Serializable
private data class MarkdownResponse(val markdown: String)

private val boardIdPattern = Regex(GENUI_BOARD_ID_PATTERN)

suspend fun GenUiApi.links(url: GatewayUrl, profile: String?, board: String): ApiResult<List<GenUiBoardLink>> =
    boardResource<LinksResponse>(url, profile, board, "").map { response ->
        response.links.orEmpty().filter { boardIdPattern.matches(it.id) && it.id != board }.distinctBy { it.id }
    }

suspend fun GenUiApi.versions(url: GatewayUrl, profile: String?, board: String): ApiResult<List<GenUiRevision>> =
    boardResource<VersionsResponse>(url, profile, board, "/versions").map { response ->
        response.versions.filter { it.version > 0 }.distinctBy { it.version }
    }

suspend fun GenUiApi.markdown(url: GatewayUrl, profile: String?, board: String, revision: Int?): ApiResult<String> =
    boardResource<MarkdownResponse>(url, profile, board, "/markdown", revision).map { it.markdown }

internal suspend inline fun <reified T> GenUiApi.boardResource(
    url: GatewayUrl,
    profile: String?,
    board: String,
    suffix: String,
    revision: Int? = null,
): ApiResult<T> {
    if (!boardIdPattern.matches(board) || (revision != null && revision < 1)) {
        return ApiResult.Failed(400, "Invalid GenUI board reference")
    }
    return apiCall {
        client.get(url.resolve("api/plugins/hermes-genui/blocks/$board$suffix")) {
            profile?.let { parameter("profile", it) }
            revision?.let { parameter("version", it) }
        }
    }.map { it.body<T>() }
}
