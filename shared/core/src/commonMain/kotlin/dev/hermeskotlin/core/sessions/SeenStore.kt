package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/**
 * How far the user has read each chat on a gateway and profile: the activity time it had when last
 * looked at. [since] is when this phone started keeping track; activity before it counts as read, so a
 * first launch doesn't mark the whole history unread.
 */
@Serializable
data class SeenChats(
    val since: Double,
    val chats: Map<String, Double> = emptyMap(),
    /** Chats the user left on this phone while a turn still ran in them, until they look at them again. */
    val leftRunning: Set<String> = emptySet(),
    /**
     * Chats the user marked unread on this phone, oldest first, until they read them or mark them read: each with
     * the gateway's read watermark ([SessionSummary.lastReadAt]) when it was marked, -1 for none.
     */
    val markedUnread: Map<String, Double> = emptyMap(),
    /**
     * How many messages ([SessionSummary.messageCount]) each chat had when last read here. Used when a chat has no
     * shared read watermark, so activity that writes no message (such as a subagent heartbeat) never marks it unread.
     */
    val messageCounts: Map<String, Int> = emptyMap(),
    /**
     * Gateway-clock timestamps read to the end on this device whose shared read update has not yet been
     * confirmed by the gateway, cleared once the gateway confirms the read or the chat is marked unread.
     */
    val unconfirmedRead: Map<String, Double> = emptyMap(),
) {

    /**
     * The gateway's tracked read state takes precedence over a local look. With no shared watermark,
     * a chat with a known [SessionSummary.messageCount] is unread only when its message count rises past what was
     * last read here; rows without a message count (or chats not yet read with one) fall back to activity after the
     * local look. `is_active` stays set after a turn ends and cannot rule it out.
     *
     * A compressed chat may also have a local look under [resolvedId], its current stored transcript.
     * A chat from outside the gateway's clients ([isExternalSource]: Telegram, Discord, a plugin's bridge) is read
     * where it came in, so as in Hermes Desktop its activity alone doesn't count: only the gateway's read state
     * ([SessionSummary.unread]) or a turn the user left running here does. A chat the user marked unread
     * ([markedUnread]) is unread, as they asked, until it's read on another client: the gateway's watermark moving
     * past the one it had then ends the mark. A list read before that still has the old one.
     */
    fun isUnread(session: SessionSummary, resolvedId: String? = null): Boolean {
        val shared = session.lastReadAt?.takeIf { it.isFinite() && it >= 0 }
        markedUnread[session.id]?.let { markedAt -> if (shared == null || shared <= markedAt) return true }
        if (shared != null) {
            val activity = session.activityAt ?: 0.0
            // A read here outranks the watermark until the gateway's catches up with it (or its write fails). Zero is
            // an explicit mark-unread, which no earlier look outranks.
            val lookedHere = listOfNotNull(chats[session.id], resolvedId?.let { chats[it] }).maxOrNull()
            if (shared > 0 && lookedHere != null && activity <= lookedHere + SEEN_SLACK_SECONDS) return false
            return session.unread || activity > shared
        }
        if (session.unread) return true
        val count = session.messageCount?.takeIf { it >= 0 }
        val seenCount = seenMessageCount(session.id, resolvedId)
        val hasNew = when {
            count != null && seenCount != null -> count > seenCount
            count == 0 -> false
            else -> {
                val activity = session.activityAt ?: return false
                val looked = resolvedId?.let { maxOf(lastLook(session.id), lastLook(it)) } ?: lastLook(session.id)
                activity > looked + SEEN_SLACK_SECONDS
            }
        }
        if (!hasNew) return false
        return !isExternalSource(session.source) || session.id in leftRunning || resolvedId in leftRunning
    }

    /**
     * The shared watermark, with a local fallback for untracked or explicitly marked-unread chats;
     * null when nothing has happened since. Zero marks unread but is not an exact reading position.
     */
    fun readUpTo(session: SessionSummary): Double? = if (isUnread(session)) {
        session.lastReadAt?.takeIf { it.isFinite() && it > 0 } ?: lastLook(session.id)
    } else null

    /** When the user last looked at the chat [sessionId] on this phone, or when tracking began if never. */
    fun lastLook(sessionId: String): Double = chats[sessionId] ?: since

    private fun seenMessageCount(sessionId: String, resolvedId: String?): Int? {
        if (resolvedId == null || resolvedId == sessionId) return messageCounts[sessionId]
        val latestLook = listOfNotNull(chats[sessionId], chats[resolvedId]).maxOrNull()
        fun currentCount(id: String): Int? {
            val count = messageCounts[id] ?: return null
            if (latestLook == null) return count
            val looked = chats[id] ?: return null
            return count.takeIf { looked + SEEN_SLACK_SECONDS >= latestLook }
        }
        return listOfNotNull(currentCount(sessionId), currentCount(resolvedId)).maxOrNull()
    }
}

/** A chat by its gateway, profile (null: the launch profile) and stored id. */
data class CaughtUp(val gateway: GatewayUrl, val profile: String?, val sessionId: String)

/** Timestamps from the gateway and this phone's clock round differently. */
const val SEEN_SLACK_SECONDS = 1.0

/** Remembers [SeenChats] per gateway and profile (null: the launch profile), kept across restarts. */
class SeenStore(private val store: KeyValueStore, private val now: () -> Double) {

    private val loaded = MutableStateFlow<Map<String, SeenChats>>(emptyMap())
    private val mutex = Mutex()

    private val _caughtUp = MutableStateFlow<CaughtUp?>(null)

    /**
     * The chat on screen that the user has read to its end, until something new comes in or they leave it. The
     * lists then record its summary's activity as seen: the gateway's clock, which a reply stamped on this
     * phone, or activity after the last message (tools, a title), can run ahead of.
     */
    val caughtUp: StateFlow<CaughtUp?> = _caughtUp.asStateFlow()

    fun setCaughtUp(chat: CaughtUp?) {
        _caughtUp.value = chat
    }

    fun seen(gateway: GatewayUrl, profile: String? = null): Flow<SeenChats> {
        val key = key(gateway, profile)
        return loaded.onStart { scope(key) }.map { it[key] }.filterNotNull()
    }

    /**
     * When the user last looked at [sessionId], for a chat opened from outside the chat list (a notification),
     * where its summary isn't to hand. Messages after it are new to them.
     */
    suspend fun lastLook(gateway: GatewayUrl, sessionId: String, profile: String? = null): Double =
        mutex.withLock { scopeLocked(key(gateway, profile)) }.lastLook(sessionId)

    /** Records that the user has seen [session] as it is now, which ends a Mark unread too (Mark read). */
    suspend fun markSeen(gateway: GatewayUrl, session: SessionSummary, profile: String? = null) {
        val activity = session.activityAt
        val count = session.messageCount?.takeIf { it >= 0 }
        if (activity == null) {
            return edit(key(gateway, profile)) { current ->
                val counts = count?.let {
                    (current.messageCounts - session.id + (session.id to it)).entries.toList()
                        .takeLast(MAX_REMEMBERED).associate { e -> e.key to e.value }
                } ?: current.messageCounts
                current.copy(
                    messageCounts = counts,
                    markedUnread = current.markedUnread - session.id,
                )
            }
        }
        markLooked(gateway, session.id, activity, profile, messageCount = count)
    }

    /**
     * Records that the user had the chat [sessionId] open with everything up to [at] (epoch seconds) in it,
     * e.g. when they leave the app on it, and whether a turn was [running] in it then. Never moves a last look back.
     * Unless they only left it without reading it to its end ([read] false), it ends a Mark unread.
     */
    suspend fun markLooked(
        gateway: GatewayUrl,
        sessionId: String,
        at: Double,
        profile: String? = null,
        running: Boolean = false,
        read: Boolean = true,
        messageCount: Int? = null,
    ) = edit(key(gateway, profile)) { current ->
        val leftRunning = if (running) {
            (current.leftRunning - sessionId + sessionId).toList().takeLast(MAX_REMEMBERED).toSet()
        } else {
            current.leftRunning - sessionId
        }
        val previous = current.chats[sessionId]
        val newer = (previous ?: Double.MIN_VALUE) < at
        // The oldest entries go first; anything dropped counts as read up to `since`, which is fine.
        val chats = if (!newer) current.chats else (current.chats + (sessionId to at)).entries.sortedByDescending { it.value }
            .take(MAX_REMEMBERED).associate { it.key to it.value }
        val evicted = if (!newer) emptySet() else current.chats.keys - chats.keys
        val count = messageCount?.takeIf { it >= 0 }
        val rawCounts = when {
            count != null -> when {
                previous != null && at + SEEN_SLACK_SECONDS < previous ->
                    // An older row cannot establish a count past a newer look, though a higher count still moves forward.
                    current.messageCounts[sessionId]?.let { existing ->
                        if (count > existing) current.messageCounts - sessionId + (sessionId to count) else current.messageCounts
                    } ?: current.messageCounts
                previous != null && at < previous ->
                    current.messageCounts - sessionId + (sessionId to maxOf(current.messageCounts[sessionId] ?: count, count))
                else -> current.messageCounts - sessionId + (sessionId to count)
            }
            // Advancing the look without a message count (e.g. from the open transcript) invalidates an older count.
            newer -> current.messageCounts - sessionId
            else -> current.messageCounts
        }
        val prunedCounts = (rawCounts - evicted).let { if (sessionId !in chats) it - sessionId else it }
        val messageCounts = if (prunedCounts.size <= MAX_REMEMBERED) prunedCounts
        else prunedCounts.entries.toList().takeLast(MAX_REMEMBERED).associate { it.key to it.value }
        current.copy(
            chats = chats,
            leftRunning = leftRunning,
            markedUnread = if (read) current.markedUnread - sessionId else current.markedUnread,
            messageCounts = messageCounts,
        )
    }

    /**
     * Records whether a turn was [running] when the user left [sessionId], without recording a read or
     * advancing the last look.
     */
    suspend fun markLeftRunning(
        gateway: GatewayUrl,
        sessionId: String,
        running: Boolean,
        profile: String? = null,
    ) = edit(key(gateway, profile)) { current ->
        val leftRunning = if (running) {
            (current.leftRunning - sessionId + sessionId).toList().takeLast(MAX_REMEMBERED).toSet()
        } else {
            current.leftRunning - sessionId
        }
        current.copy(leftRunning = leftRunning)
    }

    /**
     * Records a gateway-clock timestamp [at] read to the end on this device while the shared read update is
     * pending or failed, so reopening the same chat does not jump back to a lagging positive watermark.
     */
    suspend fun recordUnconfirmedRead(
        gateway: GatewayUrl,
        sessionId: String,
        at: Double,
        profile: String? = null,
    ) = edit(key(gateway, profile)) { current ->
        if (!at.isFinite() || at <= 0) return@edit current
        val existing = current.unconfirmedRead[sessionId]
        if (existing != null && existing >= at) return@edit current
        val updated = (current.unconfirmedRead - sessionId + (sessionId to at)).entries.toList().takeLast(MAX_REMEMBERED)
        current.copy(unconfirmedRead = updated.associate { it.key to it.value })
    }

    /**
     * Clears an unconfirmed local read for [sessionId] once the gateway has confirmed reading up to at least
     * [upTo] (or unconditionally when [upTo] is null).
     */
    suspend fun confirmRead(
        gateway: GatewayUrl,
        sessionId: String,
        upTo: Double? = null,
        profile: String? = null,
    ) = edit(key(gateway, profile)) { current ->
        val existing = current.unconfirmedRead[sessionId] ?: return@edit current
        if (upTo != null && existing > upTo) return@edit current
        current.copy(unconfirmedRead = current.unconfirmedRead - sessionId)
    }

    /**
     * Marks the chat [sessionId] unread, until the user reads it or marks it read ([markSeen]), or another client
     * reads it: [readAt] is the gateway's read watermark for it now ([SessionSummary.lastReadAt]).
     */
    suspend fun markUnread(gateway: GatewayUrl, sessionId: String, readAt: Double?, profile: String? = null) =
        edit(key(gateway, profile)) { current ->
            // Zero is the gateway's own mark-unread, not a read.
            val markedAt = readAt?.takeIf { it.isFinite() && it > 0 } ?: -1.0
            // Past the limit the oldest marks go first; those chats go back to what their activity says.
            val marks = (current.markedUnread - sessionId + (sessionId to markedAt)).entries.toList().takeLast(MAX_REMEMBERED)
            current.copy(
                markedUnread = marks.associate { it.key to it.value },
                unconfirmedRead = current.unconfirmedRead - sessionId,
            )
        }

    /**
     * Puts the chat [sessionId]'s read state back as [before] had it: its last look, Mark unread and turn left
     * running. For a Mark read or Mark unread the gateway turned down; the one change that can move a look back.
     */
    suspend fun restore(gateway: GatewayUrl, sessionId: String, before: SeenChats, profile: String? = null) =
        edit(key(gateway, profile)) { current ->
            fun <T> Map<String, T>.like(was: Map<String, T>) = was[sessionId]?.let { this + (sessionId to it) } ?: (this - sessionId)
            current.copy(
                chats = current.chats.like(before.chats),
                leftRunning = if (sessionId in before.leftRunning) current.leftRunning + sessionId else current.leftRunning - sessionId,
                markedUnread = current.markedUnread.like(before.markedUnread),
                messageCounts = current.messageCounts.like(before.messageCounts),
                unconfirmedRead = current.unconfirmedRead.like(before.unconfirmedRead),
            )
        }

    /** Changes what is kept for [key] and saves it, when that changes anything. */
    private suspend fun edit(key: String, change: (SeenChats) -> SeenChats) {
        mutex.withLock {
            val current = scopeLocked(key)
            val next = change(current)
            if (next == current) return
            store.put(key, HermesJson.encodeToString(SeenChats.serializer(), next))
            loaded.update { it + (key to next) }
        }
    }

    private suspend fun scope(key: String) {
        if (key !in loaded.value) mutex.withLock { scopeLocked(key) }
    }

    private suspend fun scopeLocked(key: String): SeenChats {
        loaded.value[key]?.let { return it }
        val stored = store.get(key)?.let { runCatching { HermesJson.decodeFromString(SeenChats.serializer(), it) }.getOrNull() }
        val seen = stored ?: SeenChats(since = now()).also { store.put(key, HermesJson.encodeToString(SeenChats.serializer(), it)) }
        loaded.update { it + (key to seen) }
        return seen
    }

    private fun key(gateway: GatewayUrl, profile: String?) = "chat.seen.v1.$gateway" + (profile?.let { "#$it" } ?: "")

    private companion object {
        const val MAX_REMEMBERED = 300
    }
}
