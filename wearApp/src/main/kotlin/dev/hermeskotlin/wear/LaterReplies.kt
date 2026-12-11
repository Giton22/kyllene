package dev.hermeskotlin.wear

import dev.hermeskotlin.wearlink.ReplyUpdate

/** How long a call the phone asked for, to tell a later reply, may take to go live before it's let go. */
internal const val LATER_CALL_UP_MS = 30_000L

/** How long a later reply's voice may take to start before the next one waiting stops waiting on it. */
internal const val LATER_VOICE_WITHIN_MS = 20_000L

/**
 * Replies that came later in the watch's chat, unasked ([ReplyUpdate.unasked]), while the watch was still speaking the
 * one before: each waits here, its voice with it, and takes the screen and the voice once that one is done, in order.
 * Thread-safe: the phone's messages and clips arrive on their own threads.
 */
internal class LaterReplies(private val kept: Int = KEPT) {
    /** A reply waiting, and the clips of its voice that came meanwhile. */
    class Waiting(update: ReplyUpdate) {
        var update: ReplyUpdate = update
            internal set
        val clips = ArrayList<Clip>()
    }

    /** One clip of a waiting reply's voice. */
    class Clip(val index: Int, val count: Int, val mimeType: String, val bytes: ByteArray)

    private val waiting = ArrayList<Waiting>()

    /** Clips of a later reply that came before the reply itself (a channel can beat a message), by ask id. */
    private val early = LinkedHashMap<String, MutableList<Clip>>()

    /** Keeps [clip] of later reply [askId], which hasn't come yet (or with it, if it has come to wait meanwhile). */
    @Synchronized
    fun early(askId: String, clip: Clip) {
        waiting.firstOrNull { it.update.askId == askId }?.let {
            it.clips += clip
            return
        }
        early.getOrPut(askId) { ArrayList() } += clip
        while (early.size > kept) early.remove(early.keys.first())
    }

    /** The clips of [askId] that came before it, let go. */
    @Synchronized
    fun takeEarly(askId: String): List<Clip> = early.remove(askId).orEmpty()

    /** Keeps [update] waiting (a newer frame of one already waiting takes its place); false for an older frame. */
    @Synchronized
    fun hold(update: ReplyUpdate): Boolean {
        val same = waiting.firstOrNull { it.update.askId == update.askId }
        if (same != null) {
            if (update.seq <= same.update.seq) return false
            same.update = update
            return true
        }
        waiting += Waiting(update).also { it.clips += early.remove(update.askId).orEmpty() }
        // Too many waiting: the oldest goes, as a reply nobody heard in time.
        while (waiting.size > kept) waiting.removeAt(0)
        return true
    }

    /** Whether the reply [askId] is waiting. */
    @Synchronized
    fun holds(askId: String): Boolean = waiting.any { it.update.askId == askId }

    /** Keeps [clip] with its waiting reply [askId]; false when that reply isn't waiting. */
    @Synchronized
    fun clip(askId: String, clip: Clip): Boolean {
        val reply = waiting.firstOrNull { it.update.askId == askId } ?: return false
        reply.clips += clip
        return true
    }

    /** The reply whose turn it is now, still kept (its clips go on gathering until [take]); null when none waits. */
    @Synchronized
    fun first(): Waiting? = waiting.firstOrNull()

    /** Lets [askId] go: the clips of its voice that came while it waited. */
    @Synchronized
    fun take(askId: String): List<Clip> {
        val reply = waiting.firstOrNull { it.update.askId == askId } ?: return emptyList()
        waiting.remove(reply)
        return reply.clips.toList()
    }

    /** The replies [which] names, waiting or not come yet, and their clips, let go. */
    @Synchronized
    fun drop(which: (String) -> Boolean) {
        waiting.removeAll { which(it.update.askId) }
        early.keys.removeAll(which)
    }

    /** Nothing waits any more (the person silenced the voice, or asked again). */
    @Synchronized
    fun clear() {
        waiting.clear()
        early.clear()
    }

    private companion object {
        const val KEPT = 8
    }
}
