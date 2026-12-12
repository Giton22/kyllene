package dev.hermeskotlin.ui.assistant

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.ui.voice.replyText
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A finished answer to read aloud: its last reply's [key], and the whole of what the turn said. */
internal data class SpokenAnswer(val key: String, val text: String)

/**
 * Where the answer to the question asked after [usersBefore] earlier prompts starts in [messages]: just past that
 * question. Counted by prompts, not rows, so a transcript read again (notices dropped, rows compacted) doesn't move it.
 * Null while the question isn't there, rather than a guess that could read an earlier answer aloud.
 */
internal fun answerStart(messages: List<ChatMessage>, usersBefore: Int): Int? {
    var seen = 0
    messages.forEachIndexed { i, m ->
        if (m is ChatMessage.User && ++seen == usersBefore + 1) return i + 1
    }
    return null
}

private fun ChatState.settledReply(usersBefore: Int): Boolean {
    val from = answerStart(messages, usersBefore) ?: return false
    // A reply read back from the transcript has no outcome; one being written is still streaming.
    // Any reply after it, a later prompt's too: that ends the wait, and the answer itself stops at the next prompt.
    return messages.drop(from).any { it is ChatMessage.Assistant && !it.streaming }
}

/**
 * The answer to a question asked by voice, once its turn is done: what the agent said after it. [usersBefore] is how
 * many prompts the chat had before the question went. Null when there's nothing to say aloud: no words in it, the turn
 * stopped or failed, it stopped to ask something (an approval, a question), which the panel shows to answer by hand,
 * or it never started within [startWithinMs].
 */
internal suspend fun spokenAnswer(state: StateFlow<ChatState>, usersBefore: Int, startWithinMs: Long = TURN_START_MS): SpokenAnswer? {
    // A turn that came and went between two looks still left its reply.
    val begun = withTimeoutOrNull(startWithinMs) {
        state.first { it.running || it.inputRequests.isNotEmpty() || it.settledReply(usersBefore) }
    } ?: return null
    val done = if (begun.running && begun.inputRequests.isEmpty()) state.first { !it.running || it.inputRequests.isNotEmpty() } else begun
    if (done.inputRequests.isNotEmpty()) return null
    val from = answerStart(done.messages, usersBefore) ?: return null
    // The answer ends at the next prompt: a transcript read again may already hold a later question and its reply.
    val answer = done.messages.drop(from).takeWhile { it !is ChatMessage.User }
    val last = answer.lastOrNull { it is ChatMessage.Assistant } as? ChatMessage.Assistant ?: return null
    // A reply left mid-sentence (the turn refused or lost on the way) isn't read as if it were whole.
    if (last.streaming || last.outcome == TurnOutcome.Interrupted || last.outcome == TurnOutcome.Error) return null
    val text = replyText(answer, 0)
    return if (text.isBlank()) null else SpokenAnswer(last.key, text)
}

/** How long a sent question's turn may take to start before its answer isn't waited for. */
internal const val TURN_START_MS = 15_000L
