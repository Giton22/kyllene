package dev.hermeskotlin.ui

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Whether the app's window shows. On a desktop it can be minimized or closed to the tray, and its pages still count as
 * open. A phone says the same with [GatewayConnection.idle].
 */
object AppWindow {
    val shown = MutableStateFlow(true)
}

/**
 * Keeps a large answer of the gateway's right while it's on screen ([showing]) without asking for it at every event.
 * It is read one at a time, so an older answer never lands on a newer one, and what changes during a read is read after
 * it. A new connection reads again, as the gateway doesn't repeat what it said while there was none. A read that failed
 * is tried again, each time later. The gateway doesn't tell of everything (`cron.changed` is only about the profile it
 * runs as), so on screen it's read again a minute after the last time. Out of sight it only remembers that there is
 * something to read.
 */
internal class Rereads(
    private val connection: GatewayConnection,
    showing: Flow<Boolean>,
    /**
     * How soon after a read a change ([changed]) is read; one that comes later than that is read at once. A busy
     * gateway's scheduler and agents tell of one every few seconds, so by default it waits for the minute's read.
     */
    private val everyMs: Long = UNTOLD_MS,
) {
    private enum class Due { No, Soon, Now }

    private val due = MutableStateFlow(Due.No)
    private val onScreen = combine(showing, connection.idle, AppWindow.shown) { shows, idle, window -> shows && !idle && window }
        .distinctUntilChanged()

    /** It may have changed: read it, but not more often than [everyMs]. */
    fun changed() = due.update { maxOf(it, Due.Soon) }

    /** Read it without waiting: the user asked, or what's shown can't be trusted. */
    fun now() {
        due.value = Due.Now
    }

    /** Reads it now and then as needed, until cancelled. [read] says whether it got an answer; without one it's called again. */
    suspend fun follow(read: suspend () -> Boolean): Unit = coroutineScope {
        // Back on screen, what it missed isn't kept waiting.
        launch { onScreen.collect { shown -> if (shown) due.update { if (it == Due.Soon) Due.Now else it } } }
        // A new connection doesn't wait for a read stuck on the lost one, nor for the pause after its failures.
        connection.state.map { client() }.runningReduce { last, now -> now ?: last }.distinctUntilChanged()
            .collectLatest { keepRead(read) }
    }

    private suspend fun keepRead(read: suspend () -> Boolean) {
        now()
        var retryMs = RETRY_MS
        while (true) {
            combine(due, onScreen) { due, shown -> shown && due != Due.No }.first { it }
            // The gateway says one thing in several events; one read covers them.
            waitUnlessNow(SETTLE_MS)
            // So does what is asked in the same moment: a page bound, shown and refreshed is read once.
            yield()
            if (!onScreen.first()) continue
            due.value = Due.No
            if (read()) {
                retryMs = RETRY_MS
                waitUnlessNow(everyMs)
                withTimeoutOrNull(UNTOLD_MS - everyMs) { due.first { it != Due.No } }
                changed()
            } else {
                changed()
                waitUnlessNow(retryMs)
                retryMs = minOf(retryMs * 2, RETRY_MAX_MS)
            }
        }
    }

    private fun client() = (connection.state.value as? ConnectionState.Connected)?.client

    private suspend fun waitUnlessNow(ms: Long) {
        withTimeoutOrNull(ms) { due.first { it == Due.Now } }
    }

    private companion object {
        const val SETTLE_MS = 400L

        /** How long after a read what the gateway may not have told of is looked for. */
        const val UNTOLD_MS = 60_000L

        /** The waits after failed reads, doubled each time: a link that lost one answer would likely lose the next. */
        const val RETRY_MS = 2_000L
        const val RETRY_MAX_MS = 60_000L
    }
}
