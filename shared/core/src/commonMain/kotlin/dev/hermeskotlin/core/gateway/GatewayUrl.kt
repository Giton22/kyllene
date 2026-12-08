package dev.hermeskotlin.core.gateway

import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.encodedPath
import io.ktor.http.takeFrom
import kotlin.jvm.JvmInline

/** An address that isn't one: [problem] says why, for the app to word; [detail] is the scheme or parser's message. */
class InvalidGatewayUrlException(val problem: Problem, val detail: String = "", message: String) : IllegalArgumentException(message) {
    enum class Problem { Required, Scheme, Invalid, NoHost }
}

/**
 * Normalized base URL of a remote Hermes dashboard ("remote gateway"), e.g. `http://100.64.0.1:9119`.
 *
 * Mirrors the desktop's `normalizeRemoteBaseUrl`: scheme-less `host:port` gets `http://`, only
 * http/https are accepted, query/fragment are dropped and trailing slashes are trimmed.
 */
@JvmInline
value class GatewayUrl private constructor(val value: String) {

    /** `ws(s)://host[:port][/prefix]/api/ws` for the JSON-RPC socket. */
    val webSocketUrl: String get() = siblingSocketUrl("api/ws")

    /** `ws(s)://host[:port][/prefix]/<path>`, for the gateway's sockets beside `/api/ws` (voice audio). */
    fun siblingSocketUrl(path: String): String {
        val url = Url(value)
        val scheme = if (url.protocol == URLProtocol.HTTPS) "wss" else "ws"
        return "$scheme://${url.hostWithPortIfSpecified}${url.encodedPath.trimEnd('/')}/${path.trimStart('/')}"
    }

    /** Host name only, e.g. `hermes.example.ts.net`. */
    val host: String get() = Url(value).host

    /** True when this address points to this device itself (loopback, reachable without an external network). */
    val isLoopback: Boolean get() = isLoopbackHost(host)

    /** The port to reach, explicit or the scheme's own; only a hint for pickers, never a connection. */
    val port: Int get() = Url(value).port

    /**
     * Plain `http://` to a host that isn't on a private network, so the password, session cookie and
     * every message cross the internet readable. A Tailscale address is already encrypted by Tailscale.
     */
    val isExposed: Boolean get() = Url(value).protocol != URLProtocol.HTTPS && !isPrivateHost(host)

    fun resolve(path: String): String = value + "/" + path.trimStart('/')

    /**
     * This address without a `user:password@` part, for anything that leaves the device (a backup): those are
     * credentials. The same address when it has none.
     */
    fun withoutUserInfo(): GatewayUrl {
        val url = Url(value)
        if (url.encodedUser == null && url.encodedPassword == null) return this
        val bare = URLBuilder(url).apply {
            encodedUser = null
            encodedPassword = null
        }
        return GatewayUrl(bare.buildString().trimEnd('/'))
    }

    override fun toString(): String = value

    companion object {
        private val SCHEME = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)

        fun parse(raw: String): GatewayUrl {
            var input = raw.trim()
            if (input.isEmpty()) throw InvalidGatewayUrlException(InvalidGatewayUrlException.Problem.Required, message = "Gateway URL is required.")
            if (!SCHEME.containsMatchIn(input)) input = "http://$input"

            val scheme = input.substringBefore("://").lowercase()
            if (scheme != "http" && scheme != "https") {
                throw InvalidGatewayUrlException(
                    InvalidGatewayUrlException.Problem.Scheme,
                    "$scheme://",
                    "Gateway URL must be http:// or https://, got $scheme://",
                )
            }

            val builder = try {
                URLBuilder().takeFrom(input)
            } catch (e: Exception) {
                throw InvalidGatewayUrlException(
                    InvalidGatewayUrlException.Problem.Invalid,
                    e.message.orEmpty(),
                    "Gateway URL is not valid: ${e.message}",
                )
            }
            if (builder.host.isBlank()) {
                throw InvalidGatewayUrlException(InvalidGatewayUrlException.Problem.NoHost, message = "Gateway URL has no host.")
            }

            builder.parameters.clear()
            builder.fragment = ""
            builder.encodedPath = builder.encodedPath.trimEnd('/')
            return GatewayUrl(builder.buildString().trimEnd('/'))
        }

        fun parseOrNull(raw: String): GatewayUrl? = try {
            parse(raw)
        } catch (_: InvalidGatewayUrlException) {
            null
        }
    }
}

/** Loopback hosts (this device itself), which stay reachable even when no external network is up. */
internal fun isLoopbackHost(host: String): Boolean {
    val name = host.lowercase().trim('[', ']').trimEnd('.')
    if (name == "localhost" || name.endsWith(".localhost") || name == "::1") return true
    val octets = name.split('.').map { it.toIntOrNull() ?: return false }
    return octets.size == 4 && octets[0] == 127 && octets.all { it in 0..255 }
}

/** Loopback, LAN and Tailscale (100.64.0.0/10, MagicDNS `.ts.net`) hosts, and local-only names. */
internal fun isPrivateHost(host: String): Boolean {
    val name = host.lowercase().trim('[', ']').trimEnd('.')
    if (name == "localhost" || PRIVATE_SUFFIXES.any { name.endsWith(it) } || '.' !in name && ':' !in name) return true
    if (':' in name) return name == "::1" || name.startsWith("fc") || name.startsWith("fd") || name.startsWith("fe80")
    val octets = name.split('.').map { it.toIntOrNull() ?: return false }
    if (octets.size != 4) return false
    val (a, b) = octets
    return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 100 && b in 64..127) || (a == 169 && b == 254)
}

private val PRIVATE_SUFFIXES = listOf(".ts.net", ".local", ".lan", ".home.arpa", ".internal", ".localhost")

private val Url.hostWithPortIfSpecified: String
    get() = if (specifiedPort == 0 || specifiedPort == protocol.defaultPort) host else "$host:$specifiedPort"
