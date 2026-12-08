package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.network.GatewayFailure
import io.ktor.util.date.getTimeMillis

/**
 * When to move from a gateway that stopped answering to another address saved for the same machine
 * ([SavedGateway.group]). Fed every state of the connection to the gateway in use, it names the one to switch to once
 * nothing has answered there for [WINDOW_MS] over at least [MIN_ATTEMPTS] attempts in a row, so one blip doesn't move
 * the user. Each address is moved away from once per outage: when none is left to try, it stays where it is and keeps
 * retrying, rather than going round the machine's addresses while none answers. A gateway in no group never moves.
 */
class GatewayFailover(private val clock: () -> Long = { getTimeMillis() }) {

    private var url: String? = null
    private var since = 0L
    private var attempts = 0

    /** The addresses moved away from in this outage, until one of the machine's answers. */
    private val tried = mutableSetOf<String>()

    /**
     * Where to go from [current] (null while no chat is open, such as on the sign-in page) after [state]: the next
     * signed-in ([signedIn]) member of its group in [list] (the saved gateways), or null to stay and keep retrying.
     * Once it answers, the window starts over on the gateway moved to.
     */
    fun next(state: ConnectionState, current: SavedGateway?, list: GatewayList, signedIn: (SavedGateway) -> Boolean): SavedGateway? {
        // Between two attempts: the window goes on.
        if (state is ConnectionState.Connecting && current != null && current.url == url) return null
        val failure = (state as? ConnectionState.Reconnecting)?.failure
        // Something answered, even with an error: the machine is there, so the outage is over.
        val answered = state is ConnectionState.Connected || state is ConnectionState.SessionExpired ||
            (failure ?: (state as? ConnectionState.Failed)?.failure)?.let { it !is GatewayFailure.Unreachable } == true
        if (answered) tried.clear()
        // That, a stopped app, a page with no chat (sign-in), or no network at all (no other address would answer
        // either) starts the window over.
        if (current == null || failure !is GatewayFailure.Unreachable || failure.kind == GatewayFailure.Unreachable.Kind.Offline) {
            resetWindow()
            return null
        }
        val now = clock()
        if (current.url != url) {
            url = current.url
            since = now
            attempts = 0
        }
        attempts++
        if (now - since < WINDOW_MS || attempts < MIN_ATTEMPTS) return null
        return partner(current.url, list, signedIn)?.also {
            tried += current.url
            resetWindow()
        }
    }

    /** Starts over, as after the user picked a gateway themselves: every address may be moved away from again. */
    fun reset() {
        resetWindow()
        tried.clear()
    }

    private fun resetWindow() {
        url = null
        attempts = 0
    }

    /**
     * The member of [url]'s group after it in [GatewayList.ordered], going round, that still holds a session and hasn't
     * been moved away from in this outage.
     */
    private fun partner(url: String, list: GatewayList, signedIn: (SavedGateway) -> Boolean): SavedGateway? {
        val group = list.find(url)?.group ?: return null
        val members = list.ordered.filter { it.group == group }
        val at = members.indexOfFirst { it.url == url }
        return (members.drop(at + 1) + members.take(at)).firstOrNull { it.url !in tried && signedIn(it) }
    }

    companion object {
        /** How long nothing must have answered before moving. */
        const val WINDOW_MS = 10_000L

        /** How many attempts in a row must have found nothing there. */
        const val MIN_ATTEMPTS = 2
    }
}
