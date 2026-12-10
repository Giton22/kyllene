package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.rpc.GatewayEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** The voice already following a turn keeps its reply when a question is answered in another voice. */
class TurnVoices internal constructor() {
    data class Key internal constructor(
        internal val gateway: GatewayUrl,
        internal val profile: String?,
        internal val chat: String,
        private val turn: Any,
    )

    internal data class LegacySequence(val epoch: String, val seq: Long)

    /** Both sessions on the same socket receive the same frame when a legacy gateway supplies no sequence. */
    internal class LegacyStart(private val frame: GatewayEvent) {
        override fun equals(other: Any?): Boolean = other is LegacyStart && frame === other.frame
        override fun hashCode(): Int = frame.receiveOrder.hashCode()
    }

    private data class Reader(val session: ChatSession, val job: Job) {
        val active: Boolean get() = job.isActive && !session.stopped
    }
    private data class Claims(val reading: Map<Key, Reader> = emptyMap(), val spoken: List<Key> = emptyList())
    private val claims = MutableStateFlow(Claims())

    /** A second session can join after the start. Its pending question still identifies the incumbent's turn. */
    fun forAnswer(session: ChatSession, state: ChatState, request: InputRequest): Key? =
        state.voiceTurn ?: claims.value.reading.entries.firstOrNull { (key, reader) ->
            reader.active && key.gateway == session.gateway && key.profile == session.profile &&
                key.chat == (state.storedSessionId ?: state.runtimeSessionId) && reader.session.state.value.let {
                    it.voiceTurn == key && it.inputRequests.any { pending -> pending.id == request.id }
                }
        }?.key

    /** Claims [turn] for [owner] while that reader lives. A voice can check again after another reader hangs up. */
    fun claim(turn: Key?, session: ChatSession, owner: Job): Boolean {
        if (turn == null) return true
        while (owner.isActive && !session.stopped) {
            val before = claims.value
            if (turn in before.spoken) return false
            val reader = before.reading[turn]
            if (reader?.active == true) return reader.job === owner
            val after = before.copy(reading = before.reading + (turn to Reader(session, owner)))
            if (!claims.compareAndSet(before, after)) continue
            owner.invokeOnCompletion {
                claims.update { if (it.reading[turn]?.job === owner) it.copy(reading = it.reading - turn) else it }
            }
            return owner.isActive
        }
        return false
    }

    fun claimed(turn: Key?): Boolean {
        val current = claims.value
        return turn != null && (turn in current.spoken || current.reading[turn]?.active == true)
    }

    /** Keep a finished claim long enough for the other session to receive the same final. */
    fun spoken(turn: Key?, owner: Job) {
        if (turn == null) return
        claims.update {
            if (it.reading[turn]?.job !== owner) it
            else Claims(it.reading - turn, (it.spoken + turn).takeLast(64))
        }
    }
}
