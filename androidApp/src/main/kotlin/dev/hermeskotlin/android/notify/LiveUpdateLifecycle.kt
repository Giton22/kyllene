package dev.hermeskotlin.android.notify

/** What the Live Update shows: a turn running (or waiting on the user), or the last chat with nothing running. */
internal enum class LivePhase { Working, Idle }

internal enum class LiveAction { Post, Hide, End }

/** What to do with the notification, and whether a swipe-away no longer holds (a new turn, or another gateway). */
internal data class LiveStep(val action: LiveAction, val resetDismissal: Boolean = false)

/**
 * When the Live Update shows, hides or ends. A swipe-away holds for the rest of the run, also across a dropped
 * link: a reconnect is not a new turn. The Idle card after a run is shown once: when the app has been open
 * since, it isn't posted again each time Kyllene goes to the background.
 */
internal class LiveUpdateLifecycle {
    private var lastPhase: LivePhase? = null
    private var lastGateway: String? = null
    private var idleSeen = false

    /** [phase] is null without a link, with the setting off, or before the new link's first answer. */
    fun step(phase: LivePhase?, gateway: String?, visible: Boolean, permitted: Boolean): LiveStep {
        if (phase == null || gateway == null) return LiveStep(LiveAction.Hide)
        val otherGateway = lastGateway != null && lastGateway != gateway
        if (otherGateway) {
            lastPhase = null
            idleSeen = false
        }
        lastGateway = gateway
        val newTurn = phase == LivePhase.Working && lastPhase == LivePhase.Idle
        lastPhase = phase
        val reset = otherGateway || newTurn
        return when (phase) {
            LivePhase.Working -> {
                idleSeen = false
                LiveStep(if (visible || !permitted) LiveAction.Hide else LiveAction.Post, reset)
            }
            LivePhase.Idle -> {
                if (visible) idleSeen = true
                when {
                    idleSeen -> LiveStep(LiveAction.End, reset)
                    !permitted -> LiveStep(LiveAction.Hide, reset)
                    else -> LiveStep(LiveAction.Post, reset)
                }
            }
        }
    }
}
