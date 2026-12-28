package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.sessions.CRON_SOURCE
import dev.hermeskotlin.core.sessions.SessionListFilter
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.sessions_no_matches
import dev.hermeskotlin.ui.resources.sessions_none_running
import dev.hermeskotlin.ui.resources.sessions_none_waiting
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
 * Whether scheduled (cron) runs can appear in [filter]'s list: Archived does not exclude them server-side,
 * and Recent only has them if an older gateway returned one anyway.
 */
internal fun canShowScheduledRuns(filter: SessionListFilter, sessions: List<SessionSummary>): Boolean =
    CRON_SOURCE !in filter.excludeSources || sessions.any { it.source?.trim() == CRON_SOURCE }

/**
 * The effective [ChatListScope] for [filter]: `hideScheduled` only activates where scheduled runs can appear,
 * so toggling it on Recent (which already excludes cron server-side) never falsely disables pagination or sections.
 */
internal fun effectiveListScope(
    filter: SessionListFilter,
    source: String?,
    model: String?,
    hideScheduled: Boolean,
    sessions: List<SessionSummary> = emptyList(),
): ChatListScope = ChatListScope(
    source = source,
    model = model,
    hideScheduled = hideScheduled && canShowScheduledRuns(filter, sessions),
)

/**
 * Empty-state notice when a filter leaves no matching rows. Preserves specific "Nothing is running" and
 * "Nothing needs you" notices when no additional [listScope] filter is active.
 */
internal fun emptyFilterNotice(
    attentionFilter: AttentionFilter,
    listScope: ChatListScope,
    hasMatches: Boolean,
): StringResource? = when {
    hasMatches -> null
    !listScope.active && attentionFilter == AttentionFilter.Running -> Res.string.sessions_none_running
    !listScope.active && attentionFilter == AttentionFilter.NeedsAttention -> Res.string.sessions_none_waiting
    attentionFilter != AttentionFilter.All || listScope.active -> Res.string.sessions_no_matches
    else -> null
}

/**
 * Whether [session] is in the list as [scope] narrows it: a chat in a source, a model and, when
 * [ChatListScope.hideScheduled], a scheduled job's run is left out.
 */
internal fun SessionSummary.matchesList(scope: ChatListScope): Boolean =
    (scope.source == null || source?.trim() == scope.source) &&
        (scope.model == null || model?.trim() == scope.model) &&
        !(scope.hideScheduled && source?.trim() == CRON_SOURCE)

/**
 * The chats ordered as [sort] says, the pinned ones first when [pinsFirst]. A chat with no activity (or start, or
 * messages) goes last; chats that tie keep the gateway's order, by id.
 */
internal fun sortChats(rows: List<SessionSummary>, sort: ChatSort, pinsFirst: Boolean): List<SessionSummary> {
    val ordered = rows.sortedWith(chatOrder(sort))
    // sortedWith is stable, so the pinned chats keep the order they were put in, before the rest.
    return if (pinsFirst) ordered.sortedWith(compareBy { if (it.pinned) 0 else 1 }) else ordered
}

/** [sort] as an order between two chats: see [sortChats]. */
internal fun chatOrder(sort: ChatSort): Comparator<SessionSummary> {
    fun Number?.orLow(): Double = this?.toDouble()?.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY
    fun Number?.orHigh(): Double = this?.toDouble()?.takeIf { it.isFinite() } ?: Double.POSITIVE_INFINITY
    return Comparator { a, b ->
        var order = when (sort) {
            ChatSort.Recent -> b.activityAt.orLow().compareTo(a.activityAt.orLow())
            ChatSort.Oldest -> a.activityAt.orHigh().compareTo(b.activityAt.orHigh())
            ChatSort.Created -> b.startedAt.orLow().compareTo(a.startedAt.orLow())
            ChatSort.Title -> naturalCompare(a.displayTitle.trim(), b.displayTitle.trim())
            ChatSort.Messages -> b.messageCount.orLow().compareTo(a.messageCount.orLow())
        }
        if (order == 0) order = b.activityAt.orLow().compareTo(a.activityAt.orLow())
        if (order == 0) order = a.id.compareTo(b.id)
        order
    }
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
