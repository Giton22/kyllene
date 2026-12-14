package dev.hermeskotlin.core.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A null launch means the install needs review or setup in Hermes Desktop. */
data class McpInstall(
    val name: String,
    val launch: String? = null,
    val remote: Boolean = false,
    val directory: String? = null,
    val environment: List<String> = emptyList(),
)

/** The gateway sends full snapshots. Keep the last sequence even after the buttons disappear. */
data class ConnectionRequest(
    val id: String,
    val seq: Long,
    val deadlineMillis: Long,
    val installs: List<McpInstall>,
    val sending: String? = null,
    val unconfirmed: Boolean = false,
) {
    internal fun after(current: ConnectionRequest?): ConnectionRequest {
        if (current?.id != id) return this
        if (current.seq >= seq) return current
        // An update about another server is not a receipt for our answer.
        if (current.sending == null || installs.none { it.name == current.sending && it.launch != null }) return this
        return copy(sending = current.sending, unconfirmed = current.unconfirmed)
    }

    internal fun answer(session: String, profile: String?, name: String, allow: Boolean) = buildJsonObject {
        profile?.let { put("profile", it) }
        putJsonObject("owner") {
            put("type", "session")
            put("session_id", session)
        }
        put("op_id", id)
        putJsonObject("result") {
            putJsonArray("targets") {
                addJsonObject {
                    put("name", name)
                    put("status", if (allow) "approved" else "skipped")
                }
            }
        }
    }

    companion object {
        internal fun parse(payload: JsonObject?): ConnectionRequest? {
            val id = payload.string("op_id")?.takeIf { it.isNotBlank() } ?: return null
            val seq = payload.long("seq")?.takeIf { it >= 0 } ?: return null
            val deadline = payload.double("deadline_at")?.takeIf { it.isFinite() && it > 0 } ?: return null
            val rows = (payload?.get("targets") as? JsonArray)?.filterIsInstance<JsonObject>() ?: return null
            // Hermes looks up the answer by the trimmed, lower-case name.
            val names = rows.groupingBy { it.string("name")?.trim()?.lowercase() }.eachCount()
            val settled = payload.boolean("settled") == true || payload.present("settled_at")
            val installs = if (settled) emptyList() else rows.mapNotNull { row ->
                if (row.string("kind") != "mcp" || row.string("action") != "install" || row.boolean("resolved") == true) {
                    return@mapNotNull null
                }
                val name = row.string("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                when (row.string("state")) {
                    "pending" -> if (names[name.trim().lowercase()] == 1) row.install(name) else McpInstall(name)
                    "failed", "expired" -> McpInstall(name)
                    "initiated" -> if (row.present("connect_url")) McpInstall(name) else null
                    else -> null
                }
            }
            return ConnectionRequest(id, seq, (deadline * 1000).toLong(), installs)
        }

        private fun JsonObject.present(key: String) = get(key) != null && get(key) != JsonNull

        private fun JsonObject.install(name: String): McpInstall {
            val desktop = McpInstall(name)
            if (present("connect_url") || present("update") && get("update") != JsonPrimitive(false)) return desktop
            if (present("required_env") && get("required_env") != JsonArray(emptyList())) return desktop
            val launch = get("launch") as? JsonObject ?: return desktop
            if (launch.present("previous_target") || launch.present("cwd") && launch.string("cwd") == null) return desktop
            val kind = launch.string("kind")
            if (kind != "stdio" && kind != "remote") return desktop
            val command = launch.string("target")?.takeIf { it.isNotBlank() } ?: return desktop
            val env = if (!launch.present("env")) emptyList() else (launch["env"] as? JsonArray)?.map {
                (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: return desktop
            } ?: return desktop
            return McpInstall(name, command, kind == "remote", launch.string("cwd"), env)
        }
    }
}
