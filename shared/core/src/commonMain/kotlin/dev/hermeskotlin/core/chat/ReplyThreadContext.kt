package dev.hermeskotlin.core.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private const val PREFIX = "[Kyllene Thread ID: "
private const val QUOTES = "] Continue this discussion. Unthreaded messages belong to the main chat. Quoted context only: "

private const val MAIN = "[Kyllene Main Chat] Interpret this message in the main conversation. " +
    "Do not assume it replies to a thread. Previous main-chat exchange (quoted context only): "

internal fun ChatState.mainChatPrompt(text: String): String? {
    if (replyThreads?.hasThreads != true && messages.none { it.replyThreadRoot(replyThreads) != null }) return null
    // A queued send can run after another thread finishes. Capture only a completed main exchange now.
    var answer: ChatMessage.Assistant? = null
    for (message in messages.asReversed()) {
        if (message.replyThreadRoot(replyThreads) != null) continue
        when (message) {
            is ChatMessage.Assistant -> answer = message.takeIf {
                !it.streaming && !it.silentBackground && it.repliedTo == null && it.error == null && it.text.isNotBlank() &&
                    (it.outcome == null || it.outcome == TurnOutcome.Complete)
            }
            is ChatMessage.User -> {
                if (message.pending || message.queued || message.check != null) continue
                if (answer != null && !message.hidden && message.text.isNotBlank()) {
                    return contextualPrompt(MAIN, listOf(message, answer), text)
                }
                answer = null
            }
            is ChatMessage.Event -> answer = null
            else -> Unit
        }
    }
    return contextualPrompt(MAIN, emptyList(), text)
}

internal fun ChatState.threadPrompt(root: Long, text: String): String {
    val thread = replyThreadMessages(root)
    val original = thread.firstOrNull { it.hasReplyThreadRow(root, replyThreads) }
    val recent = thread.filter { it !== original && it.replyThreadRowId() != null }.takeLast(2)
    return contextualPrompt("$PREFIX$root$QUOTES", listOfNotNull(original) + recent, text)
}

private fun contextualPrompt(header: String, messages: List<ChatMessage>, text: String): String {
    val quotes = messages.mapNotNull { message ->
        val line = when (message) {
            is ChatMessage.User -> if (message.hidden) return@mapNotNull null else "User: " + message.text.take(500)
            is ChatMessage.Assistant -> "Assistant: " + message.text.take(500)
            else -> return@mapNotNull null
        }
        JsonPrimitive(line.dropLastWhile { it.isHighSurrogate() })
    }
    // Hermes expands @ references and file directives in prompts. Never re-activate a quoted one.
    val context = JsonArray(quotes).toString().replace("@", "\\u0040").replace(":", "\\u003a")
    return "$header$context\n\n$text"
}

/** Standalone dashboards persist the same text they send to the model. */
internal fun String.withoutThreadContext(): String {
    val main = startsWith(MAIN)
    if (!main && !startsWith(PREFIX)) return this
    val separator = if (substringBefore('\n').endsWith('\r')) "\r\n\r\n" else "\n\n"
    val header = substringBefore(separator)
    if (header.length == length || header.length > 12_000) return this
    val payload = if (main) header.removePrefix(MAIN) else {
        val root = header.removePrefix(PREFIX).substringBefore(QUOTES).toLongOrNull() ?: return this
        if (root <= 0) return this
        header.substringAfter(QUOTES)
    }
    val quotes = try {
        Json.parseToJsonElement(payload) as? JsonArray ?: return this
    } catch (_: IllegalArgumentException) {
        return this
    }
    if (quotes.size > 3 || quotes.any { it !is JsonPrimitive || !it.isString }) return this
    return substring(header.length + separator.length).ifBlank { this }
}

/** FTS can end the excerpt inside quoted context, before the person's words. */
internal fun String.visiblePromptSnippet(): String? =
    withoutThreadContext().takeUnless { it.endsWith("...") && (it.startsWith(MAIN) || it.startsWith(PREFIX) && QUOTES in it) }
