package dev.hermeskotlin.ui.plugins

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.config.ConfigApi
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.plugins.GENUI_TODAY
import dev.hermeskotlin.core.plugins.GenUiApi
import dev.hermeskotlin.core.plugins.GenUiDashboard
import dev.hermeskotlin.core.plugins.GenUiDashboardStatus
import dev.hermeskotlin.core.plugins.dashboardStatus
import dev.hermeskotlin.core.plugins.dashboards
import dev.hermeskotlin.core.plugins.genUiDashboardLink
import dev.hermeskotlin.core.plugins.refreshDashboard
import dev.hermeskotlin.core.plugins.today
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.SystemBrowserUriHandler
import dev.hermeskotlin.ui.resources.*
import dev.hermeskotlin.ui.sessions.CenteredSpinner
import dev.hermeskotlin.ui.sessions.SubpageHeader
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@Composable
internal fun GenUiDashboardsPage(
    api: GenUiApi,
    gateway: GatewayUrl,
    profile: String?,
    onBack: () -> Unit,
    onOpenInApp: (url: String, title: String) -> Unit,
    webappProfile: String?,
) {
    val configApi: ConfigApi = koinInject()
    val browser = LocalUriHandler.current
    key(gateway, profile, webappProfile) {
        var selected by remember { mutableStateOf<GenUiDashboard?>(null) }
        var retry by remember { mutableIntStateOf(0) }
        val index by produceState<DashboardIndex?>(null, retry) {
            val today = api.today(gateway, profile)
            val pages = api.dashboards(gateway, profile)
            val title = (today as? ApiResult.Success)?.value?.title?.takeIf { it.isNotBlank() }
            value = DashboardIndex(
                listOfNotNull(title?.let { GenUiDashboard(GENUI_TODAY, it, GENUI_TODAY) }) +
                    (pages as? ApiResult.Success)?.value.orEmpty(),
                failed = today !is ApiResult.Success || pages !is ApiResult.Success,
            )
        }
        PlatformBackHandler(enabled = true) { if (selected == null) onBack() else selected = null }
        val page = selected
        if (page == null) {
            GenUiDashboardIndex(index?.entries.orEmpty(), index == null, index?.failed == true, onBack, { retry++ }) { selected = it }
        } else key(page.slug) {
            LaunchedEffect(page.slug, webappProfile) {
                if (webappProfile == null) return@LaunchedEffect
                // Read Web Access for the connected gateway; the link itself targets the selected profile.
                val config = (configApi.values(gateway, null) as? ApiResult.Success)?.value ?: return@LaunchedEffect
                val link = genUiDashboardLink(gateway, config, webappProfile, page.slug) ?: return@LaunchedEffect
                ensureActive()
                if (selected != page) return@LaunchedEffect
                when {
                    link.inApp -> onOpenInApp(link.url, page.title.ifBlank { page.slug })
                    browser is SystemBrowserUriHandler -> browser.openInSystemBrowser(link.url)
                    else -> runCatching { browser.openUri(link.url) }.getOrDefault(Unit)
                }
            }
            GenUiDashboardStatusPage(api, gateway, profile, page) { selected = null }
        }
    }
}

private data class DashboardIndex(val entries: List<GenUiDashboard>, val failed: Boolean)

@Composable
internal fun GenUiDashboardIndex(
    entries: List<GenUiDashboard>,
    loading: Boolean,
    failed: Boolean,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    open: (GenUiDashboard) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        SubpageHeader("Hermes GenUI", onBack = onBack)
        if (loading) CenteredSpinner()
        else LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(entries, key = { it.slug }) { entry ->
                Button(entry.title.ifBlank { entry.slug }, { open(entry) }, variant = ButtonVariant.Secondary)
            }
            if (failed) item {
                DashboardText(stringResource(Res.string.plugins_page_failed))
                Button(stringResource(Res.string.app_try_again), onRetry, variant = ButtonVariant.Secondary)
            } else if (entries.isEmpty()) item {
                DashboardText(stringResource(Res.string.plugins_genui_no_dashboards))
            }
        }
    }
}

@Composable
private fun GenUiDashboardStatusPage(
    api: GenUiApi,
    gateway: GatewayUrl,
    profile: String?,
    page: GenUiDashboard,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<GenUiDashboardStatus?>(null) }
    var readFailed by remember { mutableStateOf(false) }
    var refreshFailed by remember { mutableStateOf(false) }
    var check by remember { mutableIntStateOf(0) }
    var checking by remember { mutableStateOf(true) }
    var requesting by remember { mutableStateOf(false) }
    LaunchedEffect(check) {
        do {
            val response = api.dashboardStatus(gateway, profile, page.slug)
            ensureActive()
            if (response is ApiResult.Success) status = response.value
            readFailed = response !is ApiResult.Success
            if (!readFailed) refreshFailed = false
            checking = false
            if (readFailed || status?.refreshing != true) break
            delay(5_000)
        } while (true)
    }
    Column(Modifier.fillMaxSize()) {
        SubpageHeader(page.title.ifBlank { page.slug }, onBack = onBack)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { DashboardText(stringResource(Res.string.plugins_genui_preview_unavailable)) }
            val snapshot = status
            if (snapshot == null && checking) item { CenteredSpinner() }
            snapshot?.at?.let { timestamp ->
                item { DashboardText(stringResource(Res.string.plugins_genui_snapshot, timestamp)) }
            }
            snapshot?.error?.let { error -> item { DashboardText(error) } }
            if (readFailed || refreshFailed) item {
                DashboardText(stringResource(if (refreshFailed) Res.string.plugins_genui_refresh_unconfirmed else Res.string.plugins_page_failed))
                Button(stringResource(Res.string.plugins_genui_check_status), {
                    checking = true
                    check++
                }, enabled = !checking, variant = ButtonVariant.Secondary)
            }
            if (snapshot?.refreshing == true && !readFailed) item {
                DashboardText(stringResource(Res.string.plugins_genui_refreshing))
            }
            if (snapshot != null && !readFailed && !refreshFailed) item {
                Button(
                    stringResource(Res.string.plugins_genui_refresh),
                    onClick = {
                        if (!requesting && !checking && status?.refreshing != true) {
                            requesting = true
                            scope.launch {
                                try {
                                    val reply = api.refreshDashboard(gateway, profile, page.slug)
                                    ensureActive()
                                    if (reply is ApiResult.Success) {
                                        status = reply.value
                                        if (reply.value.refreshing) check++
                                    } else refreshFailed = true
                                } finally {
                                    requesting = false
                                }
                            }
                        }
                    },
                    enabled = !checking && snapshot.refreshing != true,
                    loading = requesting,
                    variant = ButtonVariant.Secondary,
                )
            }
        }
    }
}

@Composable
private fun DashboardText(text: String) {
    Text(text, modifier = Modifier.padding(vertical = 2.dp), style = Theme[typography][body], color = Theme[colors][textSecondary])
}
