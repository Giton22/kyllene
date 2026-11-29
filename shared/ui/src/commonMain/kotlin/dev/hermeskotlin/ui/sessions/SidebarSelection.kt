package dev.hermeskotlin.ui.sessions

import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.components.localMoment
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource

/**
 * Multi-select state for the sessions sidebar. Entering selection mode with a chat already chosen
 * sets [active] and seeds [ids]; clearing the last tick keeps [active] true until the user cancels
 * or finishes an action.
 */
internal data class SelectionState(
    val active: Boolean = false,
    val ids: Set<String> = emptySet(),
) {
    fun start(initialId: String? = null): SelectionState =
        SelectionState(active = true, ids = initialId?.let(::setOf).orEmpty())

    fun toggle(id: String): SelectionState =
        if (!active) this else copy(ids = if (id in ids) ids - id else ids + id)

    /** Selects every id in [selectableIds], or clears the selection when every one is already picked. */
    fun toggleAll(selectableIds: Collection<String>): SelectionState {
        if (!active) return this
        val target = selectableIds.toSet()
        return copy(ids = if (target.isNotEmpty() && target.all { it in ids }) emptySet() else target)
    }

    /** Drops ids that left the list (for example, deleted or archived from another client). */
    fun retain(validIds: Set<String>): SelectionState =
        if (!active) this else copy(ids = ids.intersect(validIds))

    fun clear(): SelectionState = SelectionState()

    fun allSelected(selectableIds: Collection<String>): Boolean =
        selectableIds.isNotEmpty() && selectableIds.all { it in ids }
}

/**
 * Whether a bulk pin action should pin (true) or unpin (false) [selected]: unpin only when every
 * picked chat is already pinned.
 */
internal fun bulkPinTarget(selected: List<SessionSummary>): Boolean =
    selected.any { !it.pinned }

/**
 * Whether the All / Running / Needs you filter chips should show above the recent chats: hidden
 * when nothing is running or waiting and the user hasn't narrowed the list.
 */
internal fun shouldShowAttentionFilters(
    selected: AttentionFilter,
    running: Int,
    needsAttention: Int,
): Boolean = selected != AttentionFilter.All || running > 0 || needsAttention > 0

/** Chronological section for unpinned recent chats on the phone sidebar. */
internal enum class SessionDateBucket(val label: StringResource) {
    Today(Res.string.sessions_group_today),
    Yesterday(Res.string.sessions_group_yesterday),
    Previous7Days(Res.string.sessions_group_previous_week),
    Older(Res.string.sessions_group_older),
}

/** Places a chat with [activityAtSeconds] (epoch seconds) into its calendar bucket relative to [nowMillis]. */
internal fun dateBucketOf(
    activityAtSeconds: Double?,
    nowMillis: Long,
    epochDayOf: (Long) -> Long = { localMoment(it).epochDay },
): SessionDateBucket {
    val seconds = activityAtSeconds?.takeIf { it > 0.0 } ?: return SessionDateBucket.Older
    val delta = epochDayOf(nowMillis) - epochDayOf((seconds * 1000.0).toLong())
    return when {
        delta <= 0L -> SessionDateBucket.Today
        delta == 1L -> SessionDateBucket.Yesterday
        delta <= 7L -> SessionDateBucket.Previous7Days
        else -> SessionDateBucket.Older
    }
}

/** Groups [sessions] into non-empty chronological buckets, preserving their existing order within each bucket. */
internal fun groupByDateBucket(
    sessions: List<SessionSummary>,
    nowMillis: Long,
    epochDayOf: (Long) -> Long = { localMoment(it).epochDay },
): List<Pair<SessionDateBucket, List<SessionSummary>>> {
    if (sessions.isEmpty()) return emptyList()
    val byBucket = LinkedHashMap<SessionDateBucket, MutableList<SessionSummary>>()
    for (bucket in SessionDateBucket.entries) byBucket[bucket] = mutableListOf()
    for (session in sessions) {
        byBucket.getValue(dateBucketOf(session.activityAt, nowMillis, epochDayOf)).add(session)
    }
    return byBucket.entries.mapNotNull { (bucket, rows) -> rows.takeIf { it.isNotEmpty() }?.let { bucket to it } }
}

/**
 * Splits out chats actively blocked on user input (approval, question, secret/sudo) so the phone sidebar
 * can surface them in a priority "Needs you" section without duplicating them lower down.
 */
internal fun splitPriorityWaiting(
    sessions: List<SessionSummary>,
    statuses: Map<String, RowStatus>,
): Pair<List<SessionSummary>, List<SessionSummary>> =
    sessions.partition { statuses[it.id]?.waiting != null }
