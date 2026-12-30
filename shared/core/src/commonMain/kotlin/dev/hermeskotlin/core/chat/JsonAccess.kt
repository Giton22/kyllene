package dev.hermeskotlin.core.chat

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Lenient field reads for gateway payloads: a missing or wrongly typed field is null, never an exception. */
internal fun JsonObject?.string(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/**
 * The profile that a chat's reply says the chat is of, the launch profile by its name too. Null where it doesn't say, and
 * for "custom": that is what the gateway calls a home of its own that no profile has, and nothing can be asked for by it.
 */
internal fun JsonObject?.profileName(): String? =
    (this?.get("info") as? JsonObject).string("profile_name")?.takeUnless { it.isBlank() || it == "custom" }

internal fun JsonObject?.boolean(key: String): Boolean? = (this?.get(key) as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject?.double(key: String): Double? = (this?.get(key) as? JsonPrimitive)?.doubleOrNull

internal fun JsonObject?.int(key: String): Int? = (this?.get(key) as? JsonPrimitive)?.intOrNull

internal fun JsonObject?.long(key: String): Long? = (this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
