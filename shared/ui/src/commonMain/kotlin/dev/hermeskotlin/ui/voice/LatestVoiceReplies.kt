package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthUser
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.hasWordsToSay
import dev.hermeskotlin.core.voice.speakableText
import dev.hermeskotlin.core.voice.speechChunks
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Only while the person turned it on ([enabled]; off by default). Reads aloud, once each, the later finals of the chat
 * the latest input went to, when that input was a Talk request (Phone Live off; [VoiceController] arms it, and counts
 * any other voice chat's request as a newer input only):
 * a turn the gateway starts in that chat on its own (a background process or delegation finishing) and a scheduled
 * job's result the gateway writes into it as a note ([ChatSession.LaterTurn]). "Remind me in 15 minutes" is answered
 * "Set." (read by Talk), and "15 minutes have passed." is read when it lands in that chat. The voice panel may be
 * closed by then; the chat must still be open in the app on a live connection, and nothing survives the process.
 *
 * - One slot for the whole app: the chat of the latest input taken for sending, if that was a Talk request
 *   ([voiceInput], then [follow]). A Talk request in another chat moves the slot there. Text sent anywhere
 *   ([textInput]) empties it, at once, until the next voice request; so does another device's input in the slot's
 *   chat. A request's reply arriving late never arms it again ([Ticket]). Drafts, opening or reading a chat,
 *   reconnecting and the gateway's own events aren't input. No time limit.
 * - Only a later final told live by its own identity: never the history read on opening a chat, a turn resumed on
 *   attach, tool output, a partial reply, a plugin's card, another chat or account; each once.
 * - Text decides what starts automatically from then on, nothing else: a clip already sounding plays out, but no clip
 *   starts sounding after it, not even one whose voice was being fetched, or that the player was still getting ready
 *   or holding, as the text went ([SpeechPlayer.playIf]). Read aloud, by hand, is unaffected, as are voice chats and
 *   live calls.
 * - On the phone, as Talk plays its own reply, only once no other voice has the media ([VoiceMedia]), and stopped
 *   when one takes it.
 */
@OptIn(ExperimentalAtomicApi::class)
class LatestVoiceReplies(
    private val audio: AudioApi,
    private val player: SpeechPlayer,
    private val appScope: CoroutineScope,
    /**
     * The person's opt-in (Settings › Voice › Read background results aloud, off by default): off, nothing is armed or
     * read, and a reading due or under way starts no further clip.
     */
    private val enabled: () -> Boolean,
    /** The gateway's verified account, or null when it can't say; a reply is read only on the one that asked. */
    private val account: suspend (GatewayUrl) -> String? = { null },
    /** How long a due reading waits for another voice to let go of the media. */
    private val busyWaitMs: Long = BUSY_WAIT_MS,
    /** What became of each later final, and of each armed slot that went off; for tests and diagnostics. */
    private val onOutcome: (Outcome) -> Unit = {},
) {
    /** How a later final, or the armed slot, ended. */
    enum class Outcome { Off, Silenced, NoWords, Busy, Phone, Refused }

    /** A voice request's place among the inputs taken for sending. */
    class Ticket internal constructor(internal val order: Long)

    private class Armed(
        val chat: ChatSession,
        val gateway: GatewayUrl,
        val profile: String?,
        val ticket: Ticket,
        val account: String?,
    ) {
        var listen: Job? = null
    }

    /** Inputs taken for sending, voice and text, in the order this app took them. */
    private val inputs = AtomicLong(0L)
    /** The one armed chat; null: nothing is read. */
    private val slot = AtomicReference<Armed?>(null)
    /** Later finals already read (or let go), so two copies of one chat never read one twice. Under [toldLock]. */
    private val told = ArrayDeque<String>()
    private val toldLock = Mutex()
    /** One reading at a time. */
    private val reading = Mutex()

    /** The chat the slot holds, or null; for tests and diagnostics. */
    val armedChat: ChatSession? get() = slot.load()?.chat

    /** A voice request is being sent: it's the latest input now. Its chat is armed by [follow]. */
    fun voiceInput(): Ticket = Ticket(inputs.incrementAndFetch())

    /**
     * Text is being sent, anywhere: no reply to an earlier voice request starts being read automatically any more.
     * At once, before the text goes, and whether or not the gateway takes it.
     */
    fun textInput() = otherInput()

    /**
     * Another input this phone takes for sending that this reader doesn't follow (a watch's ask, a chained voice chat's
     * or a call's request): it's the latest now,
     * so, as with text, nothing earlier is read automatically any more.
     */
    fun otherInput() {
        inputs.incrementAndFetch()
        slot.exchange(null)?.let { was ->
            onOutcome(Outcome.Off)
            was.listen?.cancel()
        }
    }

    /** Whether [ticket]'s voice request is still the latest input taken for sending. */
    internal fun isLatest(ticket: Ticket): Boolean = inputs.load() == ticket.order

    /**
     * [chat] is where [ticket]'s voice request went: its later finals are read while that request is the latest input.
     * Told again once a new chat has its stored session; a request that isn't the latest any more changes nothing.
     */
    suspend fun follow(chat: ChatSession, gateway: GatewayUrl, profile: String?, ticket: Ticket) {
        chat.state.value.storedSessionId ?: return
        if (!enabled() || !isLatest(ticket)) return
        val current = slot.load()
        if (current != null && current.chat === chat && current.ticket === ticket) return
        val entry = Armed(chat, gateway, profile, ticket, accountOf(gateway))
        if (!isLatest(ticket) || !slot.compareAndSet(current, entry)) return
        // Text taken meanwhile: it's off again.
        if (!isLatest(ticket)) {
            if (slot.compareAndSet(entry, null)) onOutcome(Outcome.Off)
            return
        }
        current?.listen?.cancel()
        if (current != null && current.chat !== chat) onOutcome(Outcome.Off)
        // Subscribed before this returns: only what happens in the chat from now on.
        entry.listen = appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            chat.laterTurns.collect { turn ->
                if (slot.load() !== entry || !isLatest(entry.ticket)) return@collect off(entry)
                when (turn) {
                    is ChatSession.LaterTurn.OtherInput -> off(entry)
                    is ChatSession.LaterTurn.Final -> if (tellOnce(turn.identity)) {
                        appScope.launch { onOutcome(reading.withLock { read(entry, turn.body) }) }
                    }
                }
            }
        }
        if (slot.load() !== entry) entry.listen?.cancel()
    }

    private fun off(entry: Armed) {
        if (slot.compareAndSet(entry, null)) onOutcome(Outcome.Off)
        entry.listen?.cancel()
    }

    private suspend fun tellOnce(identity: String): Boolean = toldLock.withLock {
        if (identity in told) return@withLock false
        told.addLast(identity)
        while (told.size > TOLD_KEPT) told.removeFirst()
        true
    }

    private suspend fun accountOf(gateway: GatewayUrl): String? =
        try { account(gateway) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /**
     * Still turned on, the latest input's chat, on the account that asked. The account is asked first: text sent while
     * the gateway answers is seen by the checks after it. An account the gateway didn't name (as the request went or
     * now) is never the one that asked.
     */
    private suspend fun mayRead(entry: Armed): Boolean {
        val asked = entry.account ?: return false
        return accountOf(entry.gateway) == asked && mayStart(entry)
    }

    /** Still turned on and the latest input's chat, answered at once: asked by the player where a clip would start. */
    private fun mayStart(entry: Armed): Boolean = enabled() && slot.load() === entry && isLatest(entry.ticket)

    private suspend fun read(entry: Armed, body: String): Outcome {
        if (!mayRead(entry)) return Outcome.Silenced
        val text = speakableText(body).trim().takeIf(::hasWordsToSay) ?: return Outcome.NoWords
        val chunks = speechChunks(text, maxChars = CLIP_CHARS)
        // Only once no other voice has the media.
        if (withTimeoutOrNull(busyWaitMs) { VoiceMedia.busy.first { !it } } == null) return Outcome.Busy
        if (!mayRead(entry)) return Outcome.Silenced
        suspend fun clip(index: Int): SpokenAudio? {
            if (index >= chunks.size || !mayRead(entry)) return null
            val made = (audio.speak(entry.gateway, chunks[index], entry.profile) as? ApiResult.Success)?.value ?: return null
            // Text may have come while its voice was being made: nothing starts after it.
            return made.takeIf { mayRead(entry) }
        }
        return when {
            play(entry) { clip(it) } > 0 -> Outcome.Phone
            // Nothing started: text (or another account) came first.
            !mayRead(entry) -> Outcome.Silenced
            else -> Outcome.Refused
        }
    }

    /** Plays clips from [next] until it has none, or one may no longer start; how many it played. */
    private suspend fun play(entry: Armed, next: suspend (index: Int) -> SpokenAudio?): Int {
        if (VoiceMedia.busy.value) return 0
        var played = 0
        coroutineScope {
            val job = launch {
                var index = 0
                while (true) {
                    val clip = next(index++) ?: break
                    // A clip the player can't play ends this reading, never the app. Nor does one start once text
                    // came: the player asks where it would first sound.
                    val started = try {
                        player.playIf(clip) { mayStart(entry) }
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { break }
                    if (!started) break
                    played++
                }
            }
            // Another voice taking the media stops it.
            val taken = launch { VoiceMedia.busy.first { it }; job.cancel() }
            job.join()
            taken.cancel()
        }
        return played
    }

    companion object {
        const val BUSY_WAIT_MS = 10 * 60_000L
        private const val CLIP_CHARS = 400
        private const val TOLD_KEPT = 64

        /**
         * An account as the gateway says it (`GET /api/auth/me`: `provider` and `user_id`, both needed); null when it
         * doesn't say.
         */
        fun accountOf(user: AuthUser?): String? {
            val provider = user?.provider?.takeIf { it.isNotBlank() } ?: return null
            val id = user.userId?.takeIf { it.isNotBlank() } ?: return null
            return "$provider\u0000$id"
        }
    }
}
