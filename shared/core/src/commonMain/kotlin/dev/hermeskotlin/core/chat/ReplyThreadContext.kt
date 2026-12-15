package dev.hermeskotlin.core.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private const val PREFIX = "[Kyllene Thread ID: "
private const val QUOTES = "] Continue this discussion. Unthreaded messages belong to the main chat. Quoted context only: "

internal fun ChatState.threadPrompt(root: Long, text: String): String {
    val thread = replyThreadMessages(root)
    val original = thread.firstOrNull { it.hasReplyThreadRow(root, replyThreads) }
    val recent = thread.filter { it !== original && it.replyThreadRowId() != null }.takeLast(2)
    val quotes = (listOfNotNull(original) + recent).mapNotNull { message ->
        val line = when (message) {
            is ChatMessage.User -> if (message.hidden) return@mapNotNull null else "User: " + message.text.take(500)
            is ChatMessage.Assistant -> "Assistant: " + message.text.take(500)
            else -> return@mapNotNull null
        }
        JsonPrimitive(line.dropLastWhile { it.isHighSurrogate() })
    }
    // Hermes expands @ references and file directives in prompts. Never re-activate a quoted one.
    val context = JsonArray(quotes).toString().replace("@", "\\u0040").replace(":", "\\u003a")
    return "$PREFIX$root$QUOTES$context\n\n$text"
}

/** Standalone dashboards persist the same text they send to the model. */
internal fun String.withoutThreadContext(): String {
    if (!startsWith(PREFIX)) return this
    val header = substringBefore("\n\n")
    if (header.length == length || header.length > 12_000) return this
    val root = header.removePrefix(PREFIX).substringBefore(QUOTES).toLongOrNull() ?: return this
    if (root <= 0) return this
    val quotes = try {
        Json.parseToJsonElement(header.substringAfter(QUOTES)) as? JsonArray ?: return this
    } catch (_: IllegalArgumentException) {
        return this
    }
    if (quotes.size > 3 || quotes.any { it !is JsonPrimitive || !it.isString }) return this
    return substring(header.length + 2).ifBlank { this }
}
