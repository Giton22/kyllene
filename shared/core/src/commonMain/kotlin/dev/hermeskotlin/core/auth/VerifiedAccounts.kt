package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.rpc.JsonRpcClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

/**
 * Which account a gateway's session is, as the gateway itself says (`GET /api/auth/me`: `provider`
 * and `user_id`), for live call transcripts kept per account.
 *
 * Only an answer with both is an account; anything else (no answer, an older gateway, a session gone) is unknown, and
 * it fails closed: nothing kept is given to a call. An answer stands
 * only for the socket it was asked on: a reconnect, a sign-out or another sign-in asks again, so one account's
 * answer never stands for the next one's. Each answer is also for one sign-in ([SignInGate]): it is read while
 * nobody can sign in or out, and says which sign-in it was, so what's sent for that account later can check it's
 * still the same one. Nothing is written to disk. No new server API.
 */
class VerifiedAccounts(
    private val connection: GatewayConnection,
    private val me: suspend (GatewayUrl) -> ApiResult<AuthUser>,
) {
    private class Known(val gateway: GatewayUrl, val client: JsonRpcClient, val epoch: Long, val owner: String)

    /** An account as the gateway said it, and the sign-in ([SignInGate] epoch) it said it for; null: not bound to one. */
    data class Verified(val owner: String, val epoch: Long? = null)

    private val lock = Mutex()
    private var known: Known? = null

    private fun liveClient(): JsonRpcClient? = (connection.state.value as? ConnectionState.Connected)?.client

    /** The account [gateway]'s session is now, asked of the gateway for this socket once; null when it can't say. */
    suspend fun owner(gateway: GatewayUrl): String? = verified(gateway)?.owner

    /**
     * The account [gateway]'s session is now and the sign-in it's for, asked of the gateway once per socket and
     * sign-in, while nobody signs in or out; null when it can't say.
     */
    suspend fun verified(gateway: GatewayUrl): Verified? {
        val client = liveClient() ?: return null
        return SignInGate.holding { epoch ->
            val cached = lock.withLock { known?.takeIf { it.gateway == gateway && it.client === client && it.epoch == epoch }?.owner }
            if (cached != null) return@holding Verified(cached, epoch)
            val user = try {
                (me(gateway) as? ApiResult.Success)?.value
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val owner = key(user) ?: return@holding null
            // Answered on another socket than it was asked on: not this one's answer.
            if (liveClient() !== client) return@holding null
            lock.withLock { known = Known(gateway, client, epoch, owner) }
            Verified(owner, epoch)
        }
    }

    companion object {
        fun key(user: AuthUser?): String? {
            val provider = user?.provider?.takeIf { it.isNotBlank() } ?: return null
            val id = user.userId?.takeIf { it.isNotBlank() } ?: return null
            return "$provider\u0000$id"
        }
    }
}
