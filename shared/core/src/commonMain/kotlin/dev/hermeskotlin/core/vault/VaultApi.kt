package dev.hermeskotlin.core.vault

import dev.hermeskotlin.core.chat.asObjectList
import dev.hermeskotlin.core.chat.boolean
import dev.hermeskotlin.core.chat.string
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What a login's account is called on its site, as the vault keeps it beside the login (`identifier_type`). */
enum class LoginIdentifier(val wire: String) {
    Email("email"),
    Phone("phone"),
    Username("username"),
    ;

    companion object {
        fun of(wire: String?): LoginIdentifier? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * A saved login as `vault.list` describes it: what it's called, the site it's for and the account, never the
 * password. [backend] is where it lives: [VaultApi.LOCAL] for the gateway's own vault, else a password manager
 * (`onepassword`, `bitwarden`, `browser`), whose logins are changed there and can't be removed from here.
 */
data class VaultLogin(
    val id: String,
    val label: String,
    val origin: String?,
    val identifier: String? = null,
    val identifierType: LoginIdentifier? = null,
    /** The vault makes the site's sign-in codes too. */
    val hasOtp: Boolean = false,
    val backend: String = VaultApi.LOCAL,
) {
    val removable: Boolean get() = backend == VaultApi.LOCAL
}

/**
 * The gateway's credential vault for one profile (`vault.*`, tui_gateway/methods_vault.py): the logins Hermes
 * signs in with. Passwords only ever go to the gateway; no answer carries one back. Every call names the gateway
 * it's meant for and is refused when the connection is to another one, so a password typed for one gateway
 * never reaches the next.
 */
class VaultApi(private val connection: GatewayConnection) {

    /** `vault.list`: the profile's logins, from the vault and any unlocked password manager. */
    suspend fun logins(gateway: GatewayUrl, profile: String?): List<VaultLogin> {
        // Listing a browser profile's logins can start a browser on the gateway the first time.
        val reply = client(gateway).request("vault.list", buildJsonObject { profile?.let { put("profile", it) } }, timeoutMs = LIST_TIMEOUT_MS)
        return parseLogins(reply)
    }

    /**
     * `vault.add`: saves a login for [origin] to the profile's vault and answers its id. A refusal (code
     * [VAULT_ERROR]) says why in words the gateway made safe to show. [otpSecret] is an authenticator's setup key
     * or its `otpauth://totp` link.
     */
    suspend fun addLogin(
        gateway: GatewayUrl,
        profile: String?,
        label: String,
        origin: String,
        identifierType: LoginIdentifier,
        identifier: String,
        password: String,
        otpSecret: String?,
    ): String? {
        val reply = client(gateway).request(
            "vault.add",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("kind", "login")
                put("label", label)
                put("origin", origin)
                put(
                    "secret",
                    buildJsonObject {
                        put("identifier_type", identifierType.wire)
                        put("identifier", identifier)
                        put("password", password)
                        otpSecret?.let { put("otp_secret", it) }
                    },
                )
            },
        ) as? JsonObject
        return reply.string("id")
    }

    /** `vault.remove`: deletes login [id] from the profile's vault; false when it was already gone. */
    suspend fun remove(gateway: GatewayUrl, profile: String?, id: String): Boolean {
        val reply = client(gateway).request(
            "vault.remove",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("id", id)
            },
        ) as? JsonObject
        return reply.boolean("removed") == true
    }

    private fun client(gateway: GatewayUrl): JsonRpcClient =
        (connection.state.value as? ConnectionState.Connected)?.takeIf { it.gateway == gateway }?.client
            ?: throw RpcException(0, "Not connected to the gateway.")

    companion object {
        const val LOCAL = "local"

        /** The JSON-RPC code of every vault refusal; its message is safe to show. */
        const val VAULT_ERROR = 5095

        private const val LIST_TIMEOUT_MS = 60_000L

        /** The logins in a `vault.list` answer; cards and addresses, and rows without an id, are left out. */
        internal fun parseLogins(reply: JsonElement?): List<VaultLogin> =
            (reply as? JsonObject)?.get("items").asObjectList().mapNotNull { item ->
                if (item.string("kind") != "login") return@mapNotNull null
                val id = item.string("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val origin = item.string("origin")?.takeIf { it.isNotBlank() }
                VaultLogin(
                    id = id,
                    label = item.string("label")?.takeIf { it.isNotBlank() } ?: origin?.let(::host) ?: id,
                    origin = origin,
                    identifier = item.string("identifier")?.takeIf { it.isNotBlank() },
                    identifierType = LoginIdentifier.of(item.string("identifier_type")),
                    hasOtp = item.boolean("has_otp") == true,
                    backend = item.string("backend")?.takeIf { it.isNotBlank() } ?: LOCAL,
                )
            }

        /**
         * The origin the vault keys a login by (`scheme://host[:port]`) for what the user typed: a bare
         * `example.com` is taken as https, and a path or query is dropped, as the gateway drops them. Null when it
         * isn't a web address.
         */
        fun origin(site: String): String? {
            val text = site.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() }) return null
            val delim = text.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) text.length else it }
            val schemeSep = text.indexOf("://").takeIf { it in 0 until delim }
            val scheme = if (schemeSep != null) text.substring(0, schemeSep).lowercase() else "https"
            if (scheme != "https" && scheme != "http") return null
            val afterScheme = if (schemeSep != null) text.substring(schemeSep + 3) else text
            val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            // Credentials in the address aren't the site's; the vault keeps the account apart.
            val hostPort = authority.substringAfterLast('@')
            val (host, port) = if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']').takeIf { it > 1 } ?: return null
                val inside = hostPort.substring(1, close)
                if (':' !in inside || inside.any { !(it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.') }) return null
                val rest = hostPort.substring(close + 1)
                val portPart = when {
                    rest.isEmpty() -> null
                    rest.startsWith(':') -> rest.substring(1)
                    else -> return null
                }
                hostPort.substring(0, close + 1) to portPart
            } else {
                hostPort.substringBefore(':') to (if (':' in hostPort) hostPort.substringAfter(':') else null)
            }
            if (host.isEmpty() || host.startsWith('.') || host.startsWith('-')) return null
            if (!host.startsWith("[") && host.any { !(it.isLetterOrDigit() || it == '.' || it == '-') }) return null
            val number = port?.let { it.toIntOrNull()?.takeIf { n -> n in 1..65535 } ?: return null }
            val default = if (scheme == "https") 443 else 80
            return "$scheme://${host.lowercase()}" + (number?.takeIf { it != default }?.let { ":$it" } ?: "")
        }

        /** The host of [origin], what a login is named when the user gives it no name. */
        fun host(origin: String): String =
            origin.substringAfter("://").substringBefore('/').let { if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':') }

        /** The host and any non-default port of [origin], shown beside a login's account. */
        fun site(origin: String): String =
            origin.substringAfter("://").substringBefore('/')
    }
}
