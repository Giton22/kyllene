package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.sessions.CRON_SOURCE
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.sessions_sort_created
import dev.hermeskotlin.ui.resources.sessions_sort_messages
import dev.hermeskotlin.ui.resources.sessions_sort_oldest
import dev.hermeskotlin.ui.resources.sessions_sort_recent
import dev.hermeskotlin.ui.resources.sessions_sort_title
import org.jetbrains.compose.resources.StringResource

/** How the chat list is ordered. [Recent] is the gateway's own order, by latest activity, with the date buckets. */
enum class ChatSort(val label: StringResource) {
    Recent(Res.string.sessions_sort_recent),
    Oldest(Res.string.sessions_sort_oldest),
    Created(Res.string.sessions_sort_created),
    Title(Res.string.sessions_sort_title),
    Messages(Res.string.sessions_sort_messages),
}

/** What the chat list is narrowed to, besides the Running and Needs you pills. */
data class ChatListScope(
    val source: String? = null,
    val model: String? = null,
    val hideScheduled: Boolean = false,
) {
    /** Whether any of the filter's options is set. */
    val active: Boolean get() = source != null || model != null || hideScheduled
}

/**
 * Whether [session] is in the list as [scope] narrows it and its row shows [status] and [draft]: a chat in a source,
 * a model and, when [hideScheduled], a scheduled job's run is left out.
 */
internal fun SessionSummary.matchesList(scope: ChatListScope): Boolean =
    (scope.source == null || source == scope.source) &&
        (scope.model == null || model == scope.model) &&
        !(scope.hideScheduled && source == CRON_SOURCE)

/**
 * The chats ordered as [sort] says, the pinned ones first when [pinsFirst]. A chat with no activity (or start, or
 * messages) goes last; chats that tie keep the gateway's order, by id.
 */
internal fun sortChats(rows: List<SessionSummary>, sort: ChatSort, pinsFirst: Boolean): List<SessionSummary> {
    fun Number?.orLow(): Double = this?.toDouble() ?: Double.NEGATIVE_INFINITY
    fun Number?.orHigh(): Double = this?.toDouble() ?: Double.POSITIVE_INFINITY
    val ordered = rows.sortedWith { a, b ->
        var order = 0
        when (sort) {
            ChatSort.Recent -> order = b.activityAt.orLow().compareTo(a.activityAt.orLow())
            ChatSort.Oldest -> order = a.activityAt.orHigh().compareTo(b.activityAt.orHigh())
            ChatSort.Created -> order = b.startedAt.orLow().compareTo(a.startedAt.orLow())
            ChatSort.Title -> order = naturalCompare(a.displayTitle.trim(), b.displayTitle.trim())
            ChatSort.Messages -> order = b.messageCount.compareTo(a.messageCount)
        }
        if (order == 0) order = b.activityAt.orLow().compareTo(a.activityAt.orLow())
        if (order == 0) order = a.id.compareTo(b.id)
        order
    }
    // sortedWith is stable, so the pinned chats keep the order they were put in, before the rest.
    return if (pinsFirst) ordered.sortedWith(compareBy { if (it.pinned) 0 else 1 }) else ordered
}

/**
 * Compares two titles the way a person reads them: letters case-insensitively, and a run of digits by its number,
 * so "Chat 2" comes before "Chat 10".
 */
internal fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]
        val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            var ai = i
            var bj = j
            while (ai < a.length && a[ai].isDigit()) ai++
            while (bj < b.length && b[bj].isDigit()) bj++
            val an = a.substring(i, ai).trimStart('0')
            val bn = b.substring(j, bj).trimStart('0')
            val byLength = an.length.compareTo(bn.length)
            val byDigits = if (byLength != 0) byLength else an.compareTo(bn)
            if (byDigits != 0) return byDigits
            i = ai
            j = bj
            continue
        }
        val lower = ca.lowercaseChar().compareTo(cb.lowercaseChar())
        if (lower != 0) return lower
        i++
        j++
    }
    return (a.length - i).compareTo(b.length - j)
}
