package dev.hermeskotlin.ui.plugins

import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.auth.WebCookieJar
import dev.hermeskotlin.core.auth.WebSession
import dev.hermeskotlin.core.auth.isLoginPath
import dev.hermeskotlin.core.auth.isSameDocumentFragmentReload
import dev.hermeskotlin.core.auth.nextSessionRenewalDelayMs
import dev.hermeskotlin.core.auth.sameGateway
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.text
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.chat.BarButton
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.app_open_link
import dev.hermeskotlin.ui.resources.app_try_again
import dev.hermeskotlin.ui.resources.plugins_close_page
import dev.hermeskotlin.ui.resources.plugins_page_failed
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.currentKoinScope
import org.koin.compose.koinInject

/**
 * The plugin page in a WebView: the gateway's own HTML and JS for it, loaded at the gateway's origin.
 * The app lends the view its access token before the first request ([WebCookieJar]), so the gateway sees
 * the same signed-in session every other call carries, and lends a fresh one each time it renews.
 *
 * When connected with a native RFC 8252 token to a gateway-hosted Hermes Webapp (`session_authority: true`),
 * WebView cannot send `Authorization: Bearer` on subresource/POST calls and Hermes Webapp refuses bare
 * cookies without its server-bound `hermes_webapp_signin_<gw>` cookie. Those opens hand off directly to
 * the browser via [LocalUriHandler] and close cleanly instead of bouncing to sign-in.
 */
@Composable
actual fun PluginWebView(url: String, gateway: String, title: String, onClose: () -> Unit) {
    val cookies = koinInject<WebCookieJar>()
    val koinScope = currentKoinScope()
    val connection = remember(koinScope) { koinScope.getOrNull<GatewayConnection>() }
    val knownWebapp = LocalWebappGateway.current
    val links by rememberUpdatedState(LocalUriHandler.current)
    val close by rememberUpdatedState(onClose)

    var initialSession by remember(url, gateway) { mutableStateOf<WebSession?>(null) }
    LaunchedEffect(url, gateway) {
        val session = unlessFailed { cookies.sessionFor(url, gateway) } ?: WebSession(emptyList(), emptyMap(), null)
        currentCoroutineContext().ensureActive()
        if (shouldHandOffToBrowser(session, isWebappGateway(connection?.state?.value, gateway, knownWebapp))) {
            runCatching { links.openUri(url) }
            close()
            return@LaunchedEffect
        }
        initialSession = session
    }

    val ready = initialSession
    if (ready != null) {
        InAppPluginWebView(url, gateway, title, cookies, ready, onClose)
    }
}

@Composable
private fun InAppPluginWebView(
    url: String,
    gateway: String,
    title: String,
    cookies: WebCookieJar,
    initialSession: WebSession,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    // Links off the gateway open like every other web link in the app: in its browser (a Custom Tab).
    val links by rememberUpdatedState(LocalUriHandler.current)
    val close by rememberUpdatedState(onClose)
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    // What the first load sent beyond cookies; a retry sends it again, as a plain reload wouldn't.
    var headers by remember { mutableStateOf(initialSession.headers) }
    var committedUrl by remember { mutableStateOf<String?>(null) }
    // When a `#<path>` URL needs a real reload with extra access headers (or a different fragment on the same
    // base URL), bounce briefly through `about:blank` so Chromium doesn't treat `loadUrl` as a same-document no-op.
    var pendingBlankReload by remember { mutableStateOf<Pair<String, Map<String, String>>?>(null) }

    /** Puts the app's current sign-in in the view's jar; [fresh] first drops whatever the jar held. */
    suspend fun lend(fresh: Boolean): WebSession {
        val session = unlessFailed { cookies.sessionFor(url, gateway) } ?: WebSession(emptyList(), emptyMap(), null)
        // A page closed meanwhile has cleared the jar: lend nothing after that.
        currentCoroutineContext().ensureActive()
        headers = session.headers
        CookieManager.getInstance().put(url, session.cookies, fresh)
        return session
    }

    /** Renews the app's session (forced on bounce/retry), then lends it and opens [target] again. */
    suspend fun renewAndReload(webView: WebView, target: String) {
        unlessFailed { cookies.renew(gateway, url, force = true) }
        lend(fresh = false)
        val currentUrl = webView.url?.takeIf { it.isNotBlank() } ?: committedUrl
        when (planWebViewReload(currentUrl, target, headers.isNotEmpty())) {
            WebViewReloadAction.LoadUrl -> {
                pendingBlankReload = null
                webView.loadUrl(target, headers)
            }
            WebViewReloadAction.ReloadInPlace -> {
                pendingBlankReload = null
                webView.reload()
            }
            WebViewReloadAction.BounceViaBlank -> {
                pendingBlankReload = target to headers
                webView.loadUrl("about:blank")
            }
        }
    }

    // When the borrowed token ran out before the app lent a new one, the gateway sends the page to its
    // sign-in. Renew instead and open the page again; twice in a row means the app is signed out too.
    var lastRecovery by remember { mutableStateOf(0L) }
    fun recover(webView: WebView) {
        val now = System.currentTimeMillis()
        if (now - lastRecovery < RECOVERY_WINDOW_MS) {
            loading = false
            failed = true
            return
        }
        lastRecovery = now
        scope.launch { renewAndReload(webView, url) }
    }

    val webView = remember {
        WebView(context).apply {
            // AndroidView leaves a view at wrap_content, and a WebView that wraps its height gives the
            // page a zero-high viewport: every vh/dvh is 0 and the dashboard's h-dvh shell draws nothing.
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    // The gateway's own pages stay here; anywhere else is the app's browser's to show, not
                    // a page passed off under this plugin's title. Embeds (iframes) load where they are.
                    if (!request.isForMainFrame) return false
                    val target = request.url.toString()
                    if (sameGateway(target, gateway)) {
                        if (!isLoginPath(target, gateway)) return false
                        recover(view)
                        return true
                    }
                    if (request.isRedirect) {
                        // The gateway sent the page elsewhere (a sign-in in front of it): nothing to show here.
                        loading = false
                        failed = true
                        return true
                    }
                    runCatching { links.openUri(target) }
                    return true
                }

                override fun onPageFinished(view: WebView, finishedUrl: String?) {
                    if (finishedUrl == "about:blank") {
                        val pending = pendingBlankReload
                        if (pending != null) {
                            pendingBlankReload = null
                            view.loadUrl(pending.first, pending.second)
                            return
                        }
                    }
                    committedUrl = finishedUrl
                    loading = false
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    // Sub-resource misses still draw the page; only the page itself failing is a failure.
                    if (request.isForMainFrame) {
                        loading = false
                        failed = true
                    }
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    // The gateway refusing the page (signed out, plugin gone) is a failure too, not a JSON body to show.
                    if (request.isForMainFrame && response.statusCode >= 400) {
                        loading = false
                        failed = true
                    }
                }
            }
        }
    }
    LaunchedEffect(url) {
        // The jar first, so the first navigation already carries the session.
        var session = initialSession
        headers = session.headers
        CookieManager.getInstance().put(url, session.cookies, fresh = true)
        webView.loadUrl(url, headers)
        // Keep the borrowed token current: once it lapses (or ahead of expiry for native tokens),
        // the app renews its own session and lends the new token before the page needs it again.
        var lastAttemptMs: Long? = null
        var lastAdvanced = true
        while (true) {
            val expiresAt = session.expiresAt ?: break
            val isBearer = session.bearerToken != null
            delay(
                nextSessionRenewalDelayMs(
                    expiresAt = expiresAt,
                    isBearer = isBearer,
                    nowMs = System.currentTimeMillis(),
                    lastAttemptMs = lastAttemptMs,
                    lastAdvanced = lastAdvanced,
                    leadMs = BEARER_RENEW_BEFORE_MS,
                    afterMs = RENEW_AFTER_MS,
                    minIntervalMs = MIN_PROACTIVE_RENEW_INTERVAL_MS,
                    retryMs = RENEW_RETRY_MS,
                ),
            )
            lastAttemptMs = System.currentTimeMillis()
            unlessFailed { cookies.renew(gateway, url, force = isBearer) }
            val next = lend(fresh = false)
            lastAdvanced = (next.expiresAt ?: 0) > expiresAt || (isBearer && next.bearerToken != session.bearerToken)
            session = next
        }
    }
    DisposableEffect(webView) {
        onDispose {
            webView.destroy()
            // The view's jar is on disk and outlives the page: leave no copy of the session there once it
            // closes. The app's own jar still has it, and the next page is lent it fresh.
            CookieManager.getInstance().removeAllCookies(null)
        }
    }
    // Back walks the page's own history first (the dashboard moves between its pages in place),
    // skipping any temporary `about:blank` hop inserted for a fragment-URL reload.
    PlatformBackHandler(enabled = true) {
        val history = webView.copyBackForwardList()
        val prev = history.currentIndex - 1
        when {
            prev >= 0 && history.getItemAtIndex(prev)?.url == "about:blank" -> {
                if (prev - 1 >= 0) webView.goBackOrForward(-2) else onClose()
            }
            webView.canGoBack() -> webView.goBack()
            else -> onClose()
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Theme[colors][background])
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BarButton(Lucide.X, stringResource(Res.string.plugins_close_page), onClick = onClose)
            Text(
                title,
                style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold),
                color = Theme[colors][text],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (loading) Spinner(Modifier.size(16.dp))
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
            if (failed) {
                Column(
                    Modifier.fillMaxSize().background(Theme[colors][background]).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                ) {
                    Text(stringResource(Res.string.plugins_page_failed), style = Theme[typography][body], color = Theme[colors][textTertiary])
                    Button(stringResource(Res.string.app_try_again), onClick = {
                        failed = false
                        loading = true
                        val target = (webView.url?.takeIf { it.isNotBlank() } ?: committedUrl)?.takeUnless { it == "about:blank" } ?: url
                        scope.launch { renewAndReload(webView, target) }
                    }, variant = ButtonVariant.Secondary)
                    Button(
                        stringResource(Res.string.app_open_link),
                        onClick = {
                            runCatching { links.openUri(url) }
                            close()
                        },
                        variant = ButtonVariant.Secondary,
                        leadingIcon = Lucide.ExternalLink,
                    )
                }
            }
        }
    }
}

/**
 * True when [state] is a live connection to [gateway] with `session_authority: true` (gateway-hosted Webapp),
 * or when [lastKnown] remembered `true` across a transient WebSocket reconnect.
 * Standalone `hermes dashboard` never sets `session_authority` and keeps in-app cookie lending (PR #460).
 */
internal fun isWebappGateway(state: ConnectionState?, gateway: String, lastKnown: Boolean? = null): Boolean {
    val parsed = GatewayUrl.parseOrNull(gateway) ?: return false
    val connected = state as? ConnectionState.Connected
    if (connected != null && connected.gateway == parsed) return connected.client.sessionAuthority
    return lastKnown == true
}

/** True when Android should open the plugin URL in the browser instead of bouncing inside WebView. */
internal fun shouldHandOffToBrowser(session: WebSession, isWebapp: Boolean): Boolean =
    session.bearerToken != null && isWebapp

internal enum class WebViewReloadAction {
    LoadUrl,
    ReloadInPlace,
    BounceViaBlank,
}

/**
 * Chooses how Android WebView should reload [targetUrl] from [currentUrl] so `#<path>` fragment URLs actually
 * issue a network reload instead of being swallowed by Chromium as a same-document fragment navigation.
 */
internal fun planWebViewReload(currentUrl: String?, targetUrl: String, hasExtraHeaders: Boolean): WebViewReloadAction = when {
    !isSameDocumentFragmentReload(currentUrl, targetUrl) -> WebViewReloadAction.LoadUrl
    !hasExtraHeaders && currentUrl == targetUrl -> WebViewReloadAction.ReloadInPlace
    else -> WebViewReloadAction.BounceViaBlank
}

/** Past the lent token's expiry, so the app's own jar has dropped it too and the next call renews. */
private const val RENEW_AFTER_MS = 2_000L
/** Refresh native tokens ahead of expiry before lending the fresh access cookie. */
private const val BEARER_RENEW_BEFORE_MS = 60_000L
/** Minimum interval between consecutive proactive renewals so short-lived tokens or fast clocks never spin. */
private const val MIN_PROACTIVE_RENEW_INTERVAL_MS = 30_000L
private const val RENEW_RETRY_MS = 60_000L
/** A second trip to the sign-in this soon after a renewal means the renewal didn't take. */
private const val RECOVERY_WINDOW_MS = 30_000L

/** [block]'s result, or null when it failed; a cancellation still cancels (a closed page must stop). */
private suspend fun <T> unlessFailed(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** Sets [values] for [url], after dropping everything in the jar when [fresh]; returns once they're in. */
private suspend fun CookieManager.put(url: String, values: List<String>, fresh: Boolean) {
    setAcceptCookie(true)
    if (fresh) suspendCancellableCoroutine { done -> removeAllCookies { done.resume(Unit) } }
    values.forEach { value -> suspendCancellableCoroutine { done -> setCookie(url, value) { done.resume(Unit) } } }
    flush()
}
