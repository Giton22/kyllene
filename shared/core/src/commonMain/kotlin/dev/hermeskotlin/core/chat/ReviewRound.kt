package dev.hermeskotlin.core.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive

/** An opt-in presentation for a single free-text clarification. Each prompt owns its own draft and submission. */
class ReviewRound private constructor(val title: String, val items: List<String>) {
    enum class Decision { Approve, Change, Skip }
    enum class Status { Open, Sending, Unknown, Closed }

    // Keep edits in memory across layout changes, never in saved state keyed by a reusable prompt id.
    data class Draft(val decisions: List<Decision?>, val notes: List<String>)
    var draft = Draft(items.map { null }, items.map { "" })

    private val submission = MutableStateFlow(Status.Open)
    val status = submission.asStateFlow()
    internal fun claim() = submission.compareAndSet(Status.Open, Status.Sending)
    internal fun finish(outcome: Status) { submission.value = outcome }

    // Quote labels and notes so a newline in a note cannot add a decision to the next row.
    fun feedback(decisions: List<Decision?>, notes: List<String>): String? {
        if (items.isEmpty() || items.size != decisions.size || notes.size != items.size) return null
        if (decisions.any { it == null } || notes.any { it.length > 500 }) return null
        return buildString {
            appendLine("Feedback only — $title")
            items.forEachIndexed { index, item ->
                append("${index + 1}. ${JsonPrimitive(item)} — ${decisions[index]}")
                if (notes[index].isNotBlank()) append(" — ${JsonPrimitive(notes[index])}")
                appendLine()
            }
        }.trimEnd().takeIf { it.encodeToByteArray().size <= 8192 }
    }

    companion object {
        internal const val MARKER = "[Review v1]"

        /** Reserved but malformed requests stay visible without offering a free-text submission. */
        internal fun parse(id: String, questions: List<ClarifyQuestion>, delivery: InputRequestDelivery): ReviewRound? {
            if (questions.none { it.question.startsWith(MARKER) }) return null
            val invalid = ReviewRound("", emptyList())
            val q = questions.singleOrNull() ?: return invalid
            if (id.isBlank()) return invalid
            when (delivery) {
                InputRequestDelivery.ServerRequest -> if (!id.startsWith("srq-") || id.length == 4) return invalid
                is InputRequestDelivery.PendingControl -> if (delivery.executionGeneration == null) return invalid
            }
            if (q.qid?.isBlank() == true || q.choices.isNotEmpty() || q.multiSelect || q.question.length > 1200) return invalid
            val lines = q.question.trimEnd().lines()
            val title = lines.first().removePrefix(MARKER).trim()
            if (title.length !in 1..160 || lines.size !in 2..6) return invalid
            val items = lines.drop(1).mapIndexed { i, line ->
                val prefix = "${i + 1}. "
                if (!line.startsWith(prefix)) return invalid
                line.removePrefix(prefix).trim().takeIf { it.length in 1..160 } ?: return invalid
            }
            return ReviewRound(title, items)
        }
    }
}
