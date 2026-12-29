package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.gateway.AccessTokens
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_ID
import dev.hermeskotlin.core.gateway.CF_ACCESS_CLIENT_SECRET
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.PANGOLIN_ACCESS_TOKEN
import dev.hermeskotlin.core.gateway.PANGOLIN_ACCESS_TOKEN_ID
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.isSecure
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a page in the app's WebView needs to be signed in to its gateway, in text form. */
data class WebSession(
    /** `Set-Cookie` values for the view's cookie store. */
    val cookies: List<String>,
    /** Headers sent on gateway requests beyond cookies (e.g. Cloudflare Access or Pangolin access tokens). */
    val headers: Map<String, String>,
    /** When the lent access token lapses, in epoch ms; the app renews and lends a fresh one then. Null when unknown. */
    val expiresAt: Long?,
    /** Native RFC 8252 access token for gateways signed in via browser PKCE; null for cookie sessions. */
    val bearerToken: String? = null,
)

/**
 * Lends the app's sign-in to the plugin WebView, which must not need — or be able to reach — the Ktor types
 * this module keeps to itself.
 *
 * The page gets the access token only, never the refresh token: the gateway rotates that on every renewal,
 * and a provider with reuse detection revokes the whole session when a rotated token comes back, so the
 * page renewing behind the app's back would sign the app out. Without it the page can't renew, and the
 * dashboard's own sign-out has nothing of the app's to revoke. The app renews instead ([renew]) and lends
 * the fresh token.
 *
 * A browser sign-in (bearer tokens, no cookies) goes in the same way: the gateway checks the access-token
 * cookie with the same providers it checks a bearer token with.
 */
class WebCookieJar(
    private val storage: PersistentCookiesStorage,
    private val access: AccessTokens,
    private val tokens: NativeTokens,
    private val auth: AuthApi,
    private val clock: () -> Long = { getTimeMillis() },
) {

    /** The sign-in for the page at [url] on [gateway], whose address says where a proxy mounts it. */
    suspend fun sessionFor(url: String, gateway: String): WebSession {
        val parsed = runCatching { Url(url) }.getOrNull() ?: return WebSession(emptyList(), emptyMap(), null)
        val native = tokens.forRequest(parsed)
        if (native != null) {
            val mount = runCatching { Url(GatewayUrl.parse(gateway).value).encodedPath.trimEnd('/') }.getOrDefault("")
            return WebSession(
                cookies = nativeCookies(parsed, mount, native),
                headers = accessHeaders(parsed),
                expiresAt = native.expiresAt.takeIf { it > 0 }?.times(1000),
                bearerToken = native.accessToken,
            )
        }
        val cookies = storage.webCookies(url)
        return WebSession(cookies.values, accessHeaders(parsed), cookies.accessExpiresAt)
    }

    /**
     * Renews the app's session with [gateway] once its access token has lapsed (or immediately when [force] is true,
     * such as after a 401, a login bounce, or proactive pre-expiry renewal). Native bearer sessions refresh directly
     * through `/auth/native/refresh` under the shared per-gateway lock; cookie sessions hit `/api/auth/me` so the
     * gateway rotates the cookie session. Afterwards [sessionFor] lends the new token for [page].
     *
     * One renewal at a time, and none while the token is still good (unless [force] is set): the page's timer, its
     * trip to the sign-in and Try again all land at the same moment, and two renewals carrying one refresh token
     * would replay it.
     */
    suspend fun renew(gateway: String, page: String, force: Boolean = false) {
        val url = runCatching { GatewayUrl.parse(gateway) }.getOrNull() ?: return
        val before = sessionFor(page, gateway)
        val beforeNative = tokens.get(url)
        renewing.withLock {
            val now = clock()
            val current = sessionFor(page, gateway)
            if (beforeNative != null) {
                val currentNative = tokens.get(url) ?: return@withLock
                if (currentNative.accessToken != beforeNative.accessToken) return@withLock
                val slotRefreshedAt = tokens.refreshSlotFor(url.value).refreshedAt
                val recentRefresh = listOfNotNull(lastForcedRenewAt[url.value], slotRefreshedAt).maxOrNull()
                if (force && recentRefresh != null && (now - recentRefresh) in 0 until FORCED_RENEW_DEBOUNCE_MS) {
                    return@withLock
                }
                if (!force && current.expiresAt != null && current.expiresAt > now) return@withLock
                if (auth.refreshNative(url, currentNative, clock)) {
                    lastForcedRenewAt[url.value] = clock()
                }
                return@withLock
            }
            if (current.cookies != before.cookies && current.cookies.isNotEmpty()) return@withLock
            val lastForced = lastForcedRenewAt[url.value]
            if (force && lastForced != null && (now - lastForced) in 0 until FORCED_RENEW_DEBOUNCE_MS) {
                return@withLock
            }
            if (!force && current.expiresAt != null && current.expiresAt > now) return@withLock
            auth.me(url)
            if (force) lastForcedRenewAt[url.value] = clock()
        }
    }

    private val renewing = Mutex()
    private val lastForcedRenewAt = mutableMapOf<String, Long>()

    /**
     * The access token and provider hint, under the names the gateway sets and reads itself: bare over plain
     * http, `__Host-` over https. Since hermes-agent 0.23.2 the gateway reads no other name over https
     * (`hermes_cli/dashboard_auth/cookies.py`, `_read_with_fallback`); older ones read every form.
     *
     * Behind a proxy that mounts it at [mount] (`/hermes`) and says so (`X-Forwarded-Prefix`), the gateway
     * reads `__Secure-` with that path instead. The app can't see whether the proxy does, so the page gets both.
     */
    private fun nativeCookies(url: Url, mount: String, session: NativeSession): List<String> {
        val values = buildList {
            add(SESSION_AT to session.accessToken)
            session.provider?.takeIf { it.isNotBlank() }?.let { add(SESSION_PROVIDER to it) }
        }
        if (!url.protocol.isSecure()) return values.map { (name, value) -> "$name=$value; Path=/; HttpOnly" }
        return buildList {
            values.forEach { (name, value) -> add("__Host-$name=$value; Path=/; Secure; HttpOnly") }
            if (mount.isNotEmpty()) values.forEach { (name, value) -> add("__Secure-$name=$value; Path=$mount; Secure; HttpOnly") }
        }
    }

    /**
     * The host's Cloudflare Access service token and/or Pangolin resource access token, over https only, as
     * every other gateway request sends them.
     */
    private suspend fun accessHeaders(url: Url): Map<String, String> {
        if (!url.protocol.isSecure()) return emptyMap()
        return buildMap {
            access.get(url.host)?.let { token ->
                put(CF_ACCESS_CLIENT_ID, token.clientId)
                put(CF_ACCESS_CLIENT_SECRET, token.clientSecret)
            }
            access.getPangolin(url.host)?.let { token ->
                put(PANGOLIN_ACCESS_TOKEN_ID, token.pangolinAccessTokenId)
                put(PANGOLIN_ACCESS_TOKEN, token.pangolinAccessTokenSecret)
            }
        }
    }
}

private const val FORCED_RENEW_DEBOUNCE_MS = 5_000L

/**
 * True when [target] is an http(s) URL on [gateway]'s exact scheme, host, effective port, and path-prefix mount.
 * For example, a gateway at `https://host/hermes` matches `https://host/hermes` and `https://host/hermes/kanban`,
 * but not `https://host/hermes2`, `https://host/other`, or path traversal out of `/hermes`.
 */
fun sameGateway(target: String, gateway: String): Boolean = relativeGatewayPath(target, gateway) != null

/** True when [target] is on [gateway] and points at an `/auth` or `/auth/...` route (never `/api/auth/...`). */
fun isAuthPath(target: String, gateway: String): Boolean {
    val rel = relativeGatewayPath(target, gateway) ?: return false
    return rel.equals("/auth", ignoreCase = true) || rel.startsWith("/auth/", ignoreCase = true)
}

/** True when [target] is on [gateway] and points at its sign-in bounce route (`/login` or `/auth/login`). */
fun isLoginPath(target: String, gateway: String): Boolean {
    val rel = relativeGatewayPath(target, gateway)?.trimEnd('/') ?: return false
    return rel.equals("/login", ignoreCase = true) || rel.equals("/auth/login", ignoreCase = true)
}

/** True when [target] is on [gateway] and points at an `/api` or `/api/...` route. */
fun isGatewayApiPath(target: String, gateway: String): Boolean {
    val rel = relativeGatewayPath(target, gateway) ?: return false
    return rel == "/api" || rel.startsWith("/api/")
}

/**
 * Computes how long to wait before the next session renewal attempt.
 *
 * Native bearer tokens renew ahead of [expiresAt] ([leadMs]) so subresource fetches never hit 401; cookie
 * sessions renew shortly after [expiresAt] ([afterMs]) once the app's own jar has dropped the access cookie.
 * After a previous attempt at [lastAttemptMs], enforces a minimum cooldown ([minIntervalMs] when the renewal
 * succeeded, [retryMs] when it did not) so short-lived tokens (TTL <= 60 s) or a fast client clock never spin
 * in a zero-delay refresh loop.
 */
fun nextSessionRenewalDelayMs(
    expiresAt: Long,
    isBearer: Boolean,
    nowMs: Long,
    lastAttemptMs: Long? = null,
    lastAdvanced: Boolean = true,
    leadMs: Long = 60_000L,
    afterMs: Long = 2_000L,
    minIntervalMs: Long = 30_000L,
    retryMs: Long = 60_000L,
): Long {
    val renewAt = if (isBearer) expiresAt - leadMs else expiresAt + afterMs
    val scheduledDelay = (renewAt - nowMs).coerceAtLeast(0L)
    if (lastAttemptMs == null) return scheduledDelay
    val floor = if (lastAdvanced) minIntervalMs else retryMs
    val cooldownDelay = (lastAttemptMs + floor - nowMs).coerceAtLeast(0L)
    return maxOf(scheduledDelay, cooldownDelay)
}

/**
 * True when navigating from [currentUrl] to [targetUrl] would be treated by Chromium as a same-document
 * fragment navigation (no network request and no page-load completion callback) because both share the same
 * base URL and [targetUrl] carries a `#` fragment.
 */
fun isSameDocumentFragmentReload(currentUrl: String?, targetUrl: String): Boolean {
    if (currentUrl.isNullOrBlank() || currentUrl == "about:blank") return false
    if ('#' !in targetUrl) return false
    return currentUrl.substringBefore('#') == targetUrl.substringBefore('#')
}

/**
 * Resolves a dashboard plugin's [openPath] against [gateway], appending `#<relativePath>` when [openPath] has no
 * fragment yet. Standalone `BrowserRouter` ignores the hash while Hermes Webapp's `HashRouter` navigates directly
 * to the plugin route instead of falling through to chat. Under a path-prefixed mount (`/hermes`), the hash stays
 * relative (`#/kanban`, not `#/hermes/kanban`).
 */
fun pluginPageUrl(gateway: GatewayUrl, openPath: String): String {
    val resolved = gateway.resolve(openPath)
    if ('#' in openPath) return resolved
    val relative = "/" + openPath.trimStart('/')
    return "$resolved#$relative"
}

private fun relativeGatewayPath(target: String, gateway: String): String? {
    val gatewayUrl = GatewayUrl.parseOrNull(gateway)?.let { runCatching { Url(it.value) }.getOrNull() } ?: return null
    val stripped = target.trim().substringBefore('#').substringBefore('?')
    if (!stripped.startsWith("http://", ignoreCase = true) && !stripped.startsWith("https://", ignoreCase = true)) {
        return null
    }
    val targetUrl = runCatching { Url(stripped) }.getOrNull() ?: return null
    if (targetUrl.protocol != URLProtocol.HTTP && targetUrl.protocol != URLProtocol.HTTPS) return null
    if (targetUrl.protocol != gatewayUrl.protocol) return null
    if (normalizeHost(targetUrl.host) != normalizeHost(gatewayUrl.host)) return null
    if (targetUrl.port != gatewayUrl.port) return null

    val prefix = normalizePath(gatewayUrl.encodedPath).trimEnd('/')
    val path = normalizePath(targetUrl.encodedPath)
    if (prefix.isEmpty()) return path
    return when {
        path == prefix -> "/"
        path.startsWith("$prefix/") -> path.removePrefix(prefix)
        else -> null
    }
}

private fun normalizeHost(host: String): String = host.lowercase().trim('[', ']').trimEnd('.')

private fun normalizePath(raw: String): String {
    val decoded = decodePercent(raw).replace('\\', '/')
    val hadTrailingSlash = decoded.endsWith("/") && decoded.length > 1
    val segments = ArrayDeque<String>()
    for (part in decoded.split('/')) {
        when {
            part.isEmpty() || part == "." -> Unit
            part == ".." -> if (segments.isNotEmpty()) segments.removeLast()
            else -> segments.addLast(part)
        }
    }
    if (segments.isEmpty()) return "/"
    val joined = "/" + segments.joinToString("/")
    return if (hadTrailingSlash) "$joined/" else joined
}

private fun decodePercent(raw: String): String {
    if ('%' !in raw) return raw
    val bytes = ByteArray(raw.length * 3)
    var out = 0
    var i = 0
    var chunkStart = 0
    fun flushChunk(end: Int) {
        if (end <= chunkStart) return
        val encoded = raw.substring(chunkStart, end).encodeToByteArray()
        encoded.copyInto(bytes, out)
        out += encoded.size
    }
    while (i < raw.length) {
        if (raw[i] == '%' && i + 2 < raw.length) {
            val hi = hexDigit(raw[i + 1])
            val lo = hexDigit(raw[i + 2])
            if (hi >= 0 && lo >= 0) {
                flushChunk(i)
                bytes[out++] = ((hi shl 4) or lo).toByte()
                i += 3
                chunkStart = i
                continue
            }
        }
        i++
    }
    flushChunk(raw.length)
    return bytes.decodeToString(0, out)
}

private fun hexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}
