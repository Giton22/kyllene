package dev.hermeskotlin.android.notify

internal data class LiveUpdateState(
    val chat: String,
    val icons: List<String>,
    val count: Int,
    val needsYou: Boolean,
)

/** Keep the current run steady while new ones start, and waiting requests in arrival order. */
internal class LiveUpdateSelection(private val isBotChat: (String) -> Boolean = { false }) {
    private var opened: String? = null
    private var featured: String? = null
    private var running = emptySet<String>()
    private var waiting = emptySet<String>()

    fun update(
        openChat: String?,
        active: Set<String>,
        needsYou: Set<String>,
        preferOpened: Boolean = false,
    ): LiveUpdateState? {
        running = running.intersect(active) + active
        val blocked = needsYou.intersect(active)
        waiting = waiting.intersect(blocked) + blocked
        if ((openChat != opened || preferOpened) && openChat in running) featured = openChat
        opened = openChat
        val workingChat = featured?.takeIf { it in running }
            ?: openChat?.takeIf { it in running }
            ?: running.firstOrNull()
        featured = workingChat
        if (workingChat == null) return null
        val waitingChat = waiting.firstOrNull()
        return if (waitingChat != null) {
            LiveUpdateState(waitingChat, listOf(waitingChat), running.size, true)
        } else {
            val ordered = listOf(workingChat) + (running - workingChat)
            val icons = ordered.take(3)
            val featuredIsBot = isBotChat(workingChat)
            // Keep both kinds visible when the first three sessions are all the same kind.
            val otherKind = ordered.drop(3).firstOrNull { isBotChat(it) != featuredIsBot }
            val visibleIcons = if (otherKind != null && icons.all { isBotChat(it) == featuredIsBot }) {
                icons.dropLast(1) + otherKind
            } else icons
            LiveUpdateState(workingChat, visibleIcons, running.size, false)
        }
    }

    fun clear() {
        opened = null
        featured = null
        running = emptySet()
        waiting = emptySet()
    }
}
