package dev.hermeskotlin.core.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.sessions.SessionMessage

enum class ReplyReaction(val emoji: String, private val instruction: String? = null) {
    Acknowledge("👍", "I’ve read this. If we already agreed on a next step and it’s still pending, carry it out. Otherwise, end the turn silently with a no-op."),
    Continue("▶️", "Continue with the next step from this reply within the authority already granted. Ask if the next step is ambiguous."),
    Verify("🔍", "Verify the claims or results in this reply. Say what holds up and what is still uncertain."),
    Explain("❓", "Explain this reply in plain language.");

    /**
     * The follow-up sent once it's set: what to do, and the end of the reply it's about, by which the agent finds
     * it. The agent can't look up a transcript row ID.
     */
    fun prompt(reply: String): String? = instruction?.let {
        val tail = reply.trim().takeLast(600)
        val quote = (if (tail.firstOrNull()?.isLowSurrogate() == true) tail.drop(1) else tail)
            // The gateway expands `@file:`, `@diff` and the like anywhere in a prompt: a word joiner after each `@`
            // keeps a quoted one from pulling in files the user never asked for.
            .replace("@", "@\u2060")
        "$it$QUOTE_PREFIX${JsonPrimitive(quote)}"
    }

    companion object {
        private const val QUOTE_PREFIX = "\n\nThe reply ends: "

        internal fun isGeneratedPrompt(text: String): Boolean =
            entries.any { reaction -> reaction.instruction?.let { text.startsWith(it + QUOTE_PREFIX) } == true }
    }
}

/** The hidden reaction prompt is a turn boundary even though its text is omitted from the transcript. */
internal fun SessionMessage.isHiddenReactionPrompt(): Boolean =
    role == "user" && isHidden && ReplyReaction.isGeneratedPrompt(storedText)

/** A row's `display_metadata`: an object, or a string holding one on older backends. */
internal fun displayMetadataObject(value: JsonElement?): JsonObject? = when (value) {
    is JsonObject -> value
    is JsonPrimitive -> value.contentOrNull?.trim()?.takeIf { it.startsWith("{") }
        ?.let { runCatching { HermesJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    else -> null
}

internal fun userReactionEmoji(value: JsonElement?): String? = reactionEmoji(value, "user")

internal fun reactionEmoji(value: JsonElement?, author: String): String? =
    (value as? JsonArray).orEmpty().asSequence().filterIsInstance<JsonObject>()
        .firstOrNull { it.string("author") == author }?.string("emoji")?.takeIf { it.isNotBlank() }

/** Keep live reactions on retained pages and events that arrived during a transcript read. */
internal fun List<ChatMessage>.keepShownAgentReactions(
    shown: List<ChatMessage>,
    freshRows: Set<Long> = emptySet(),
    shownBeforeRead: List<ChatMessage> = emptyList(),
): List<ChatMessage> {
    val currentByRow = shown.filterIsInstance<ChatMessage.User>().associateBy { it.agentReactionRowId }
    val beforeByRow = shownBeforeRead.filterIsInstance<ChatMessage.User>().associateBy { it.agentReactionRowId }
    return map { message ->
        val rowId = (message as? ChatMessage.User)?.agentReactionRowId
        val current = rowId?.let(currentByRow::get)
        if (message is ChatMessage.User && current != null &&
            (rowId !in freshRows || (beforeByRow[rowId]?.agentReactionRevision ?: 0) != current.agentReactionRevision)
        ) message.copy(
            agentReaction = current.agentReaction,
            agentReactionRevision = current.agentReactionRevision,
        ) else message
    }
}
