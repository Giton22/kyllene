package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.media.webUrl
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** An existing chat handoff must return to a remote endpoint, never the gateway's loopback. */
class McpBrowserLink private constructor(val url: String, val host: String) {
    companion object {
        internal fun parse(raw: String): McpBrowserLink? {
            val url = webUrl(raw)?.takeIf { it.protocol.name == "https" } ?: return null
            val redirect = url.parameters.getAll("redirect_uri")?.singleOrNull() ?: return null
            if (webUrl(redirect)?.protocol?.name != "https") return null
            return McpBrowserLink(raw, url.host)
        }
    }
}

enum class InstallState { Pending, Installing, Failed, Connected, Unavailable, Skipped, Expired }

data class InstallField(val name: String, val label: String, val secret: Boolean, val required: Boolean, val initial: String)

/** Only a pending or failed row with a reviewable launch can be approved here. */
data class McpInstall(
    val name: String,
    val launch: String? = null,
    val remote: Boolean = false,
    val directory: String? = null,
    val environment: List<String> = emptyList(),
    val fields: List<InstallField> = emptyList(),
    val instructions: String? = null,
    val state: InstallState = InstallState.Pending,
    val browser: McpBrowserLink? = null,
) {
    val actionable: Boolean get() = launch != null && (state == InstallState.Pending || state == InstallState.Failed)
    internal fun accepts(values: Map<String, String>): Boolean =
        fields.all { !it.required || !values[it.name].isNullOrBlank() } && values.keys.all { key -> fields.any { it.name == key } }
}

/** One attempt can outlive a snapshot, but its late error must never affect a retry. */
class InstallAttempt(val name: String?)

/** The gateway sends full snapshots. Keep the last sequence even after the buttons disappear. */
data class ConnectionRequest(
    val id: String,
    val seq: Long,
    val deadlineMillis: Long,
    val installs: List<McpInstall>,
    val sending: InstallAttempt? = null,
    val unconfirmed: Boolean = false,
    val rejected: Boolean = false,
    private val unsupported: Boolean = false,
    val allVisible: Boolean = false,
    private val changedTarget: String? = null,
) {
    val canContinue: Boolean get() = allVisible && sending == null && installs.isNotEmpty() &&
        installs.none { it.state == InstallState.Installing } &&
        installs.any { it.state == InstallState.Pending || it.state == InstallState.Failed }

    internal fun desktopOnly() = copy(
        sending = null, unsupported = true, allVisible = false,
        installs = installs.map { if (it.actionable) McpInstall(it.name, state = it.state) else it },
    )

    internal fun after(current: ConnectionRequest?): ConnectionRequest {
        if (current?.id != id) return this
        if (current.seq >= seq) return current
        if (current.unsupported) return desktopOnly()
        // An update about another server is not a receipt for our answer.
        val sent = current.sending ?: return this
        if (sent.name != null) {
            val row = installs.singleOrNull { it.name == sent.name && it.actionable } ?: return this
            if (changedTarget == sent.name || current.installs.none { it.name == sent.name && it.state == row.state }) return this
        }
        return copy(sending = current.sending, unconfirmed = current.unconfirmed)
    }

    internal fun answer(session: String, profile: String?, name: String?, allow: Boolean, values: Map<String, String>) = buildJsonObject {
        profile?.let { put("profile", it) }
        putJsonObject("owner") {
            put("type", "session")
            put("session_id", session)
        }
        put("op_id", id)
        putJsonObject("result") {
            if (name == null) {
                put("settled_by", "continue")
                return@putJsonObject
            }
            putJsonArray("targets") {
                addJsonObject {
                    put("name", name)
                    put("status", if (allow) "approved" else "skipped")
                    val supplied = values.filterValues { it.isNotBlank() }
                    if (allow && supplied.isNotEmpty()) putJsonObject("env") {
                        supplied.forEach { (key, value) -> put(key, value) }
                    }
                }
            }
        }
    }

    companion object {
        internal fun parse(payload: JsonObject?): ConnectionRequest? {
            val id = payload.string("op_id")?.takeIf { it.isNotBlank() } ?: return null
            val seq = payload.long("seq")?.takeIf { it >= 0 } ?: return null
            val deadline = payload.double("deadline_at")?.takeIf { it.isFinite() && it > 0 } ?: return null
            val targets = payload?.get("targets") as? JsonArray ?: return null
            val rows = targets.filterIsInstance<JsonObject>()
            // Hermes looks up the answer by the trimmed, lower-case name.
            val names = rows.groupingBy { it.string("name")?.trim()?.lowercase() }.eachCount()
            val settled = payload.boolean("settled") == true || payload.present("settled_at")
            val installs = if (settled) emptyList() else rows.mapNotNull { row ->
                if (row.string("kind") != "mcp" || row.string("action") != "install") {
                    return@mapNotNull null
                }
                val name = row.string("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val state = when (row.string("state")) {
                    "pending" -> InstallState.Pending
                    "failed" -> InstallState.Failed
                    "expired" -> InstallState.Expired
                    "initiated" -> if (row.present("connect_url")) {
                        val link = row.string("connect_url")?.takeIf {
                            names[name.trim().lowercase()] == 1 && row.boolean("resolved") != true
                        }?.let(McpBrowserLink::parse)
                        return@mapNotNull McpInstall(name, browser = link)
                    } else InstallState.Installing
                    "connected" -> if (!row.string("discovery_error").isNullOrBlank()) InstallState.Unavailable else InstallState.Connected
                    "skipped" -> InstallState.Skipped
                    else -> return@mapNotNull null
                }
                if (state == InstallState.Pending || state == InstallState.Failed || state == InstallState.Installing) {
                    if (row.boolean("resolved") == true) return@mapNotNull null
                    if (names[name.trim().lowercase()] == 1) return@mapNotNull row.install(name).copy(state = state)
                }
                McpInstall(name, state = state)
            }
            return ConnectionRequest(
                id, seq, (deadline * 1000).toLong(), installs,
                allVisible = installs.size == targets.size, changedTarget = payload.string("target"),
            )
        }

        private fun JsonObject.fields(): List<InstallField>? {
            if (!present("required_env")) return emptyList()
            val names = mutableSetOf<String>()
            return (get("required_env") as? JsonArray)?.map { item ->
                val field = item as? JsonObject ?: return null
                val name = field.string("name")?.takeIf { it.isNotBlank() && it == it.trim() && names.add(it) } ?: return null
                val secret = field.flag("secret") ?: return null
                val required = field.flag("required") ?: return null
                val label = field.string("prompt")?.takeIf { it.isNotBlank() } ?: name
                InstallField(name, label, secret, required, if (secret) "" else field.string("default").orEmpty())
            }
        }

        private fun JsonObject.flag(key: String) = boolean(key)?.takeIf { get(key) == JsonPrimitive(it) }

        private fun JsonObject.present(key: String) = get(key) != null && get(key) != JsonNull

        private fun JsonObject.install(name: String): McpInstall {
            val desktop = McpInstall(name)
            if (present("connect_url") || present("update") && get("update") != JsonPrimitive(false)) return desktop
            val fields = fields() ?: return desktop
            val launch = get("launch") as? JsonObject ?: return desktop
            if (launch.present("previous_target") || launch.present("cwd") && launch.string("cwd") == null) return desktop
            val kind = launch.string("kind")
            if (kind != "stdio" && kind != "remote") return desktop
            val command = launch.string("target")?.takeIf { it.isNotBlank() } ?: return desktop
            val env = if (!launch.present("env")) emptyList() else (launch["env"] as? JsonArray)?.map {
                (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: return desktop
            } ?: return desktop
            return McpInstall(name, command, kind == "remote", launch.string("cwd"), env, fields, string("instructions"))
        }
    }
}
