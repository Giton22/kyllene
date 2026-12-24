package dev.hermeskotlin.core.connection

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.DeviceNetwork
import dev.hermeskotlin.core.gateway.GatewayEndpoints
import dev.hermeskotlin.core.gateway.LocalAddressFallback
import dev.hermeskotlin.core.gateway.LocalNetwork
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.GatewayFailure
import dev.hermeskotlin.core.network.gatewayFailure
import dev.hermeskotlin.core.network.httpFailure
import dev.hermeskotlin.core.rpc.GatewayCloseCodes
import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.rpc.HandshakeRejectedException
import dev.hermeskotlin.core.rpc.HeartbeatTimeoutException
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.rpc.ServerRequest
import dev.hermeskotlin.core.rpc.TransportClosedException
import io.ktor.util.date.getTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

sealed interface ConnectionState {
    data object Idle : ConnectionState

    data class Connecting(val attempt: Int) : ConnectionState

    data class Connected(
        val client: JsonRpcClient,
        val ready: JsonObject,
        /** The gateway this is, by the address its session and chats belong to. */
        val gateway: GatewayUrl,
        /** Where the socket actually is: the gateway's own-network address while on that network, else [gateway]. */
        val reachedAt: GatewayUrl = gateway,
    ) : ConnectionState

    /**
     * Lost or failed to connect; retrying at [retryAtMillis] (epoch ms). [failure] says why, for the words the user
     * sees; [reason] is the same for logs.
     */
    data class Reconnecting(
        val attempt: Int,
        val retryAtMillis: Long,
        val reason: String,
        val failure: GatewayFailure = GatewayFailure.Other,
    ) : ConnectionState

    /** The dashboard session is gone (refresh failed). The user must sign in again. */
    data object SessionExpired : ConnectionState

    /** Retrying won't help (e.g. 4403 Host/Origin guard). [retry] restarts manually. [failure] says why, as in [Reconnecting]. */
    data class Failed(val reason: String, val failure: GatewayFailure = GatewayFailure.Other) : ConnectionState
}

/**
 * Keeps one authenticated `/api/ws` JSON-RPC connection alive for a gateway:
 * fresh WS ticket per attempt, exponential backoff, and terminal states for auth/guard failures.
 */
class GatewayConnection(
    private val auth: AuthApi,
    private val openSocket: suspend (GatewayUrl, String) -> RpcTransport,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { getTimeMillis() },
    private val readyTimeoutMs: Long = 15_000,
    private val network: DeviceNetwork = DeviceNetwork.Unknown,
    /** Which of a gateway's addresses to open the socket at; [LocalNetwork.Never] always the public one. */
    private val endpoints: GatewayEndpoints = GatewayEndpoints(LocalNetwork.Never),
    private val localFallback: LocalAddressFallback = LocalAddressFallback(network, clock),
) {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    /** Server events from whichever socket is currently connected; silent while disconnected. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val events: Flow<GatewayEvent> = state.flatMapLatest { state ->
        (state as? ConnectionState.Connected)?.client?.events ?: emptyFlow()
    }

    /** Server→client requests from the connected socket; dropped while nothing collects them. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val serverRequests: Flow<ServerRequest> = state.flatMapLatest { state ->
        (state as? ConnectionState.Connected)?.client?.serverRequests ?: emptyFlow()
    }

    private var job: Job? = null
    // Where the socket goes, and the gateway it is: with an address for its own network the two differ.
    private var url: GatewayUrl? = null
    private var session: GatewayUrl? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val _idle = MutableStateFlow(false)

    /** Whether nobody is looking (Android: out of sight with no voice call, assistant panel or watch turn; Desktop: always false). */
    val idle: StateFlow<Boolean> = _idle.asStateFlow()

    /** Opens the socket at whichever of [gateway]'s addresses suits this network, for its public address's session. */
    fun start(gateway: SavedGateway) = start(endpoints.resolve(gateway), gateway.gatewayUrl)

    fun start(gateway: GatewayUrl) = start(gateway, gateway)

    /**
     * Opens the socket at [connect] while the session, and so the chats and profiles, belong to [session]. A gateway
     * reached at its own-network address signs in with the public one, which is where its session was stored.
     */
    fun start(connect: GatewayUrl, session: GatewayUrl) {
        if (url == connect && this.session == session && job?.isActive == true) return
        stop()
        url = connect
        this.session = session
        // A start is the user's own doing, or a fresh screen: the next outage may leave the local address again.
        localFallback.reset()
        job = scope.launch { loop(session, connect) }
    }

    fun isConnectedTo(gatewayUrl: String): Boolean =
        (state.value as? ConnectionState.Connected)?.gateway?.value == gatewayUrl

    fun stop() {
        job?.cancel()
        job = null
        (_state.value as? ConnectionState.Connected)?.client?.let { client -> scope.launch { runCatching { client.close() } } }
        _state.value = ConnectionState.Idle
    }

    /** Nobody is looking: the socket's heartbeat slows down ([JsonRpcClient.setIdle]) and background pollers back off or pause. */
    fun setIdle(idle: Boolean) {
        _idle.value = idle
    }

    /** Skip the current backoff wait, or restart after [ConnectionState.Failed]. */
    fun retry() {
        val current = url ?: return
        if (job?.isActive == true) wake.trySend(Unit) else start(current)
    }

    private suspend fun loop(session: GatewayUrl, start: GatewayUrl) {
        var attempt = 0
        var ticketRejections = 0
        // The address the socket is opened at: [start] until this outage gives up on the local one.
        var at = start
        while (true) {
            attempt++
            _state.value = ConnectionState.Connecting(attempt)

            val ticket = when (val result = auth.mintWsTicket(session)) {
                is ApiResult.Success -> result.value.ticket
                ApiResult.SessionExpired -> {
                    _state.value = ConnectionState.SessionExpired
                    return
                }
                is ApiResult.Unavailable -> null.also { backoff(at, attempt, "Can't reach gateway: ${result.message}", result.failure) }
                ApiResult.RateLimited -> null.also { backoff(at, attempt, "Rate limited by gateway", GatewayFailure.Other) }
                // Status 0: a reply that wasn't a ticket (a captive portal, or another server on the port).
                is ApiResult.Failed -> null.also {
                    val failure = result.failure ?: if (result.status == 0) GatewayFailure.UnexpectedReply else httpFailure(result.status)
                    backoff(at, attempt, result.message, failure)
                }
                ApiResult.InvalidCredentials -> null.also { backoff(at, attempt, "Not signed in", GatewayFailure.SessionExpired) }
            } ?: continue

            var connectedAt: Long? = null
            val failure: Exception = try {
                runSession(session, at, openSocket(at, ticket)) { connectedAt = clock() }
            } catch (e: TimeoutCancellationException) {
                // The ready wait gives up as a cancellation; that is a failed attempt, not a cancelled loop.
                e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }

            // A connection that held for a while starts the backoff ladder (and ticket budget) over.
            if (connectedAt?.let { clock() - it > STABLE_CONNECTION_MS } == true) {
                attempt = 0
                ticketRejections = 0
            }

            val cause = gatewayFailure(failure)
            // On the gateway's own-network address and nothing answers there: go back to the public one, once an
            // outage has gone on long enough that the local address, not the machine, is the likely culprit.
            if (at != session && localFallback.leave(cause)) {
                at = session
                url = session
                attempt = 0
                ticketRejections = 0
                continue
            }
            when {
                failure is TransportClosedException && failure.code == GatewayCloseCodes.REQUEST_GUARD -> {
                    _state.value = ConnectionState.Failed(
                        "The gateway refused the connection (Host/Origin guard, 4403). " +
                            "Use the exact address the dashboard is configured for.",
                        cause,
                    )
                    return
                }
                failure is HandshakeRejectedException && failure.status == 403 -> {
                    // The ticket mint just succeeded, so a repeated 403 means the Host/Origin guard (or chat
                    // disabled on the dashboard), not an expired session. Retry with fresh tickets first.
                    if (++ticketRejections > 2) {
                        _state.value = ConnectionState.Failed(
                            "The gateway refused the chat connection (HTTP 403). Check that the address matches " +
                                "the dashboard's configured host and that embedded chat is enabled.",
                            cause,
                        )
                        return
                    }
                }
                failure is HandshakeRejectedException && failure.status in 300..399 -> {
                    // Hermes never redirects the upgrade; a login page in front of /api/ws won't go away by retrying.
                    _state.value = ConnectionState.Failed(
                        "The chat connection was sent to a login page (HTTP ${failure.status}). Behind Cloudflare " +
                            "Access, add a service token for this gateway; otherwise check that the proxy forwards /api/ws.",
                        cause,
                    )
                    return
                }
                failure is HandshakeRejectedException && failure.status == 404 -> {
                    _state.value = ConnectionState.Failed("This dashboard has no chat endpoint (/api/ws). Check that the proxy forwards /api/ws.", cause)
                    return
                }
                failure is TransportClosedException && failure.code == GatewayCloseCodes.TICKET_REJECTED -> {
                    // The ticket was minted moments ago; retry with a fresh one, then treat it as a lost session.
                    if (++ticketRejections > 2) {
                        _state.value = ConnectionState.SessionExpired
                        return
                    }
                }
                failure is HeartbeatTimeoutException -> backoff(at, maxOf(attempt, 1), "Gateway stopped responding", cause)
                failure is TimeoutCancellationException -> backoff(at, maxOf(attempt, 1), "Gateway never said it was ready", cause)
                failure is TransportClosedException -> backoff(at, maxOf(attempt, 1), failure.reason ?: "Connection lost", cause)
                else -> backoff(at, maxOf(attempt, 1), failure.message ?: "Connection failed", cause)
            }
        }
    }

    /**
     * Waits for `gateway.ready`, publishes [ConnectionState.Connected], then pumps until the socket
     * dies. Never returns normally.
     */
    private suspend fun runSession(session: GatewayUrl, at: GatewayUrl, transport: RpcTransport, onConnected: () -> Unit): Nothing = coroutineScope {
        val client = JsonRpcClient(transport, answers = InputRequest.METHODS::contains)
        // Followed for the socket's whole life, the wait for gateway.ready included: a change made then isn't lost.
        launch { _idle.collect { client.setIdle(it) } }
        val pump = async { client.run() }
        val ready = try {
            withTimeout(readyTimeoutMs) { client.ready.await() }
        } catch (e: Exception) {
            pump.cancel()
            runCatching { transport.close() }
            throw e
        }
        onConnected()
        // An answer starts the outage over: the local address may be tried again next time.
        localFallback.reset()
        _state.value = ConnectionState.Connected(client, ready, session, reachedAt = at)
        pump.await()
    }

    private suspend fun backoff(gateway: GatewayUrl, attempt: Int, reason: String, failure: GatewayFailure) {
        val delayMs = BACKOFF_MS[(attempt - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
        // Nothing answered, and the device has no network: no remote address would have, whatever the socket said.
        // Loopback addresses stay reachable without an external network, so their own error stands.
        val cause = if (failure is GatewayFailure.Unreachable && !gateway.isLoopback && !network.online()) {
            GatewayFailure.Unreachable(GatewayFailure.Unreachable.Kind.Offline)
        } else failure
        _state.value = ConnectionState.Reconnecting(attempt, clock() + delayMs, reason, cause)
        withTimeoutOrNull(delayMs) { wake.receive() }
    }

    private companion object {
        val BACKOFF_MS = longArrayOf(1_000, 2_000, 4_000, 8_000, 16_000, 30_000)
        const val STABLE_CONNECTION_MS = 30_000L
    }
}
