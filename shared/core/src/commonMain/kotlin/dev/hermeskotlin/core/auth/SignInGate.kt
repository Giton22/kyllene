package dev.hermeskotlin.core.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Which sign-in the stored credentials are, and a gate that keeps them from changing while something that depends
 * on whose they are runs.
 *
 * Signing in (a password, or a browser sign-in's code) and signing out each move the epoch on, inside the gate.
 * What [holding] reads about the account (`/api/auth/me`) is for that epoch's credentials, and a request sent
 * inside [holding] goes with them: nothing signs in or out until it has gone. So a request made for an account
 * read earlier can check that no sign-in or sign-out happened since, and the credentials it carries are still that
 * account's. The gateway renewing a session (its cookies, a refreshed bearer token) isn't a sign-in and doesn't move
 * it. One for the app: a sign-in on one gateway moves the others' on too, which can only make such a request stop
 * once more than it needs to.
 */
object SignInGate {
    private val gate = Mutex()
    private var epoch = 0L

    /** Signs in or out with nothing else inside the gate, moving the epoch on first. */
    internal suspend fun <T> change(block: suspend () -> T): T = gate.withLock {
        epoch++
        block()
    }

    /** Runs [block] while the stored sign-in stays as it is, given its epoch. Not reentrant. */
    suspend fun <T> holding(block: suspend (epoch: Long) -> T): T = gate.withLock { block(epoch) }
}
