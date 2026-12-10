package dev.hermeskotlin.core.plugins

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.apiCall
import dev.hermeskotlin.core.network.map
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import kotlinx.serialization.Serializable

const val GENUI_PLUGIN = "hermes-genui"
const val GENUI_TODAY = "today"

@Serializable
data class GenUiToday(val title: String? = null)

@Serializable
data class GenUiDashboard(val slug: String, val title: String, val kind: String)

@Serializable
data class GenUiDashboardStatus(
    val at: String? = null,
    val refreshing: Boolean = false,
    val error: String? = null,
)

@Serializable
private data class PagesResponse(val pages: List<GenUiDashboard>)

@Serializable
private data class TodaySnapshot(val snapshots: GenUiDashboardStatus? = null)

private val pageSlug = Regex("[a-z0-9-]{1,40}")

suspend fun GenUiApi.today(url: GatewayUrl, profile: String?): ApiResult<GenUiToday> =
    dashboardResource(url, profile, "dashboard/head")

suspend fun GenUiApi.dashboards(url: GatewayUrl, profile: String?): ApiResult<List<GenUiDashboard>> =
    dashboardResource<PagesResponse>(url, profile, "pages").map { response ->
        response.pages.filter { it.kind == "dashboard" && it.slug != GENUI_TODAY && pageSlug.matches(it.slug) }
            .distinctBy { it.slug }
    }

suspend fun GenUiApi.dashboardStatus(
    url: GatewayUrl,
    profile: String?,
    slug: String,
): ApiResult<GenUiDashboardStatus?> {
    if (!pageSlug.matches(slug)) return ApiResult.Failed(400, "Invalid GenUI dashboard")
    if (slug == GENUI_TODAY) {
        return dashboardResource<TodaySnapshot>(url, profile, "dashboard").map { it.snapshots }
    }
    return dashboardResource<GenUiDashboardStatus>(url, profile, "pages/$slug")
}

suspend fun GenUiApi.refreshDashboard(
    url: GatewayUrl,
    profile: String?,
    slug: String,
): ApiResult<GenUiDashboardStatus> {
    if (!pageSlug.matches(slug)) return ApiResult.Failed(400, "Invalid GenUI dashboard")
    return apiCall {
        client.post(url.resolve("api/plugins/$GENUI_PLUGIN/pages/$slug/refresh")) {
            profile?.let { parameter("profile", it) }
        }
    }.map { it.body() }
}

private suspend inline fun <reified T> GenUiApi.dashboardResource(
    url: GatewayUrl,
    profile: String?,
    path: String,
): ApiResult<T> = apiCall {
    client.get(url.resolve("api/plugins/$GENUI_PLUGIN/$path")) {
        profile?.let { parameter("profile", it) }
    }
}.map { it.body<T>() }
