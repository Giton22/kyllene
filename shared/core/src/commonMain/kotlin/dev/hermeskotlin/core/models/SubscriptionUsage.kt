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
        val row = matching.singleOrNull() ?: return@mapNotNull null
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
            fun windows(row: JsonObject?): List<SubscriptionWindow> =
                (row?.get("windows") as? JsonArray).orEmpty().take(16).mapNotNull { item ->
                    val window = item as? JsonObject ?: return@mapNotNull null
                    val label = window.text("label")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 80 }
                        ?: return@mapNotNull null
                    val used = (window["used_percent"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                        ?.takeIf { it.isFinite() && it in 0.0..100.0 } ?: return@mapNotNull null
                    val reset = window.text("resets_at")?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }
                    SubscriptionWindow(label, used, reset)
                }
            val accounts = usage?.get("accounts")
            if (accounts != null && accounts !is JsonNull) {
                return SubscriptionUsage(provider, accounts = (accounts as? JsonArray).orEmpty().take(64).mapNotNull { item ->
                    val row = item as? JsonObject ?: return@mapNotNull null
                    SubscriptionAccount(row.text("label").orEmpty().take(80),
                        if (row.text("state") in setOf("ready", "limited")) windows(row) else emptyList())
                })
            }
            return SubscriptionUsage(provider, windows(usage))
        }
    }
}

data class SubscriptionAccount(val label: String, val windows: List<SubscriptionWindow>)
data class SubscriptionWindow(val label: String, val usedPercent: Double, val resetsAtMillis: Long? = null) {
    val remainingPercent: Double get() = 100.0 - usedPercent
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
