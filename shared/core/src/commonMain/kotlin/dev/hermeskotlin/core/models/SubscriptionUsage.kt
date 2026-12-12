package dev.hermeskotlin.core.models

import dev.hermeskotlin.core.chat.asObjectList
import dev.hermeskotlin.core.rpc.RpcException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.time.Instant

internal fun parseSubscriptions(result: JsonObject?): List<SubscriptionUsage> {
    val providers = result?.get("providers") as? JsonArray
        ?: throw RpcException(0, "The gateway returned an invalid model catalog.")
    return providers.asObjectList().groupBy { it.text("slug") }.mapNotNull { (slug, matching) ->
        if (slug.isNullOrBlank()) return@mapNotNull null
        // Stock model.options attaches usage to the signed-in row, not a custom catalog alias.
        // Two quota payloads for the same slug still have no reliable provider identity.
        val row = matching.singleOrNull { it["usage"] is JsonObject } ?: return@mapNotNull null
        val name = row.text("name")?.trim()?.takeIf { it.isNotEmpty() } ?: slug
        SubscriptionUsage.parse(slug, row["usage"] as? JsonObject).copy(name = name).takeIf { it.hasWindows }
    }
}

/** Cached `model.options` allowances. No snapshot timestamp is reported on this wire. */
data class SubscriptionUsage(
    val provider: String,
    val windows: List<SubscriptionWindow> = emptyList(),
    val accounts: List<SubscriptionAccount>? = null,
    val name: String = provider,
) {
    val hasWindows: Boolean get() = windows.isNotEmpty() || accounts.orEmpty().any { it.windows.isNotEmpty() }
    companion object {
        internal fun parse(provider: String, usage: JsonObject?): SubscriptionUsage {
            fun reset(row: JsonObject): Long? = row.text("resets_at")
                ?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }

            fun windows(row: JsonObject?): List<SubscriptionWindow> =
                (row?.get("windows") as? JsonArray).orEmpty().take(16).mapNotNull { item ->
                    val window = item as? JsonObject ?: return@mapNotNull null
                    val label = window.text("label")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 80 }
                        ?: return@mapNotNull null
                    val used = (window["used_percent"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                        ?.takeIf { it.isFinite() } ?: return@mapNotNull null
                    SubscriptionWindow(label, used.coerceIn(0.0, 100.0), reset(window))
                }
            val accounts = usage?.get("accounts")
            if (accounts != null && accounts !is JsonNull) {
                return SubscriptionUsage(provider, accounts = (accounts as? JsonArray).orEmpty().take(64).mapNotNull { item ->
                    val row = item as? JsonObject ?: return@mapNotNull null
                    val state = row.text("state")
                    SubscriptionAccount(row.text("label").orEmpty().take(80),
                        if (state == "ready" || state == "limited") windows(row) else emptyList(),
                        limited = state == "limited", resetsAtMillis = reset(row))
                })
            }
            return SubscriptionUsage(provider, windows(usage))
        }
    }
}

data class SubscriptionAccount(
    val label: String,
    val windows: List<SubscriptionWindow>,
    val limited: Boolean = false,
    val resetsAtMillis: Long? = null,
)
data class SubscriptionWindow(val label: String, val usedPercent: Double, val resetsAtMillis: Long? = null) {
    val remainingPercent: Double get() = 100.0 - usedPercent
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
