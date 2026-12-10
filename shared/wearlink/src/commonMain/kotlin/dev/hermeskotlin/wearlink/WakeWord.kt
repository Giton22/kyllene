package dev.hermeskotlin.wearlink

import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.updateAndFetch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/*
 * A wake phrase on the phone and on the watch, heard by the device's own speech recognizer in one
 * short window while the app is on screen. Hearing one of the phrases starts a live call (Live on) or one request (Live
 * off), as the device's own button does; it is only a start: words said after it aren't taken as the request. The
 * phrase is matched once the utterance it opens has ended (the recognizer's final hypothesis), so the request's
 * recording opens after it and only what's said then is the request. What both
 * apps share is here: the phrases and how they match, the watch's settings as the phone sends them, the claim that keeps
 * one utterance from starting on both devices, and the listening loop over a platform recognizer. The app passes
 * nothing heard on: the recognizer's text is only matched here. Where the recognizer itself runs is the platform's
 * (AndroidWakeRecognizer).
 */

/** The phrases as typed in Settings: space-separated, with these limits. None is built in: nothing typed, nothing heard. */
object WakePhrases {
    const val MAX_PHRASES = 24
    const val MAX_PHRASE_CHARS = 40
    const val MAX_TOTAL_CHARS = 240

    /** A greeting that may come first: "hey <phrase>", "안녕, <phrase>". */
    val GREETINGS = setOf("hey", "hi", "hello", "ok", "okay", "안녕", "저기")

    /**
     * [typed] as phrases: split on spaces, each cut to [MAX_PHRASE_CHARS], repeats dropped, at most [MAX_PHRASES] and
     * [MAX_TOTAL_CHARS] in all (what doesn't fit is left off). `*` matches inside a word, so one that is nothing else
     * (or punctuation) once cut isn't a phrase: it would take any word. Saved or restored, the phrases are read through
     * this. Empty: no phrase, so the wake phrase never listens.
     */
    fun parse(typed: String): List<String> {
        val words = typed.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        var total = 0
        for (word in words) {
            val phrase = word.take(MAX_PHRASE_CHARS)
            if (phrase.none { it != '*' && it !in PUNCTUATION }) continue
            if (out.any { it.equals(phrase, ignoreCase = true) }) continue
            if (out.size == MAX_PHRASES || total + phrase.length > MAX_TOTAL_CHARS) break
            out += phrase
            total += phrase.length
        }
        return out
    }

    /** What's saved: the phrases [parse] keeps, joined; empty stays empty (no phrase). */
    fun normalize(typed: String): String = if (typed.isBlank()) "" else parse(typed).joinToString(" ")

    /**
     * Whether [said] starts with one of [phrases] (or with one greeting and then a phrase). Word by word, case aside,
     * punctuation around a word ignored; `*` stands for any characters inside one word. Only a start: a phrase later
     * in the sentence doesn't count.
     */
    fun matches(said: String, phrases: List<String>): Boolean {
        val words = said.split(WHITESPACE).map { it.trim(*PUNCTUATION).lowercase() }.filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        val patterns = phrases.map(::pattern)
        if (patterns.any { it.matches(words[0]) }) return true
        return words.size > 1 && words[0] in GREETINGS && patterns.any { it.matches(words[1]) }
    }

    /** Whether any phrase is Korean, so the recognizer is asked for Korean. */
    fun korean(phrases: List<String>): Boolean = phrases.any { phrase -> phrase.any { it in '가'..'힣' || it in 'ㄱ'..'ㆎ' } }

    private fun pattern(phrase: String): Regex = Regex(
        phrase.lowercase().trim(*PUNCTUATION).split('*').joinToString("[^\\s]*") { Regex.escape(it) },
    )

    private val WHITESPACE = Regex("\\s+")
    private val PUNCTUATION = charArrayOf(',', '.', '!', '?', '~', '…', '"', '\'', '“', '”', '‘', '’', '(', ')', ':', ';', '、', '。', '！', '？')
}

/** How long a quiet spell ends a request a wake word started: 0.5 to 10 seconds in 0.5 steps, 2.0 by default. */
object WakeEndSilence {
    const val DEFAULT_MS = 2_000
    const val MIN_MS = 500
    const val MAX_MS = 10_000
    const val STEP_MS = 500

    fun clamp(ms: Int): Int = ((ms.coerceIn(MIN_MS, MAX_MS) + STEP_MS / 2) / STEP_MS * STEP_MS).coerceIn(MIN_MS, MAX_MS)

    /** Every value Settings offers. */
    val choices: List<Int> = (MIN_MS..MAX_MS step STEP_MS).toList()
}

/** With nothing said this long after the wake word, nothing is sent. */
const val WAKE_IDLE_MS = 8_000L

/** The one window: on the watch after the screen turns on with the app showing, on the phone as a chat comes on screen. */
const val WAKE_SCREEN_WINDOW_MS = 5_000L

/**
 * The phone's standard standby, its older out-of-app policy, which Always listen (or while charging) keeps to while
 * Battery Saver is on and the phone isn't charging: out of sight it listens in windows this long, the screen on or off,
 * with [PHONE_SUSTAINED_GAP_MS] between them (the screen turning on cuts a pause short). Not continuous: a phrase said
 * in a pause isn't heard. Otherwise those options listen continuously.
 */
const val PHONE_SUSTAINED_WINDOW_MS = 30_000L

/** The pause between the phone's standard standby windows: longer than the window, for the battery. */
const val PHONE_SUSTAINED_GAP_MS = 60_000L

/** After a reply played, the wake word waits this long, so the reply's end isn't heard as the phrase. */
const val WAKE_PLAYBACK_COOLDOWN_MS = 4_000L

/** A claim stands this long: the other device hearing the same words then is turned down. */
const val WAKE_CLAIM_TTL_MS = 10_000L

/**
 * The watch waits this long for the phone's answer to its claim, which the phone gives once it has checked the chat the
 * claim is for (connecting to the gateway first, if it must).
 */
const val WAKE_CLAIM_TIMEOUT_MS = 6_000L

/** The longest recording the watch can send. */
const val WATCH_RECORDING_MAX_MS = 60_000L

/** An unused watch grant gives the watch its recording cap plus 60 seconds for profile sync and transfer. */
const val WAKE_WATCH_SETUP_MS = WATCH_RECORDING_MAX_MS + 60_000L

/** Withdrawn claims remembered, in case one comes after its withdrawal. */
private const val WITHDRAWN_KEPT = 8


/**
 * The watch's wake word settings, as the phone keeps them and sends them ([PhoneStatus.wake]). Null there means the
 * phone said nothing (an older phone, or a status without them): the watch keeps what it has.
 */
@Serializable
data class WatchWakeSettings(
    val enabled: Boolean = false,
    /** As typed ([WakePhrases.normalize]); empty is no phrase, and the watch doesn't listen. */
    val phrases: String = "",
    val endSilenceMs: Int = WakeEndSilence.DEFAULT_MS,
)

/**
 * Watch → phone: the wake word was heard on the watch; may it start? Phone → watch: the same [id], [granted] or not. The
 * phone grants the first claim of the last [WAKE_CLAIM_TTL_MS] as it gets them, its own included, and turns the others
 * down; the watch's only for a chat the phone finds it can start in.
 */
@Serializable
data class WakeClaim(
    val id: String,
    val granted: Boolean? = null,
    /** Watch → phone: the chat selected as the phrase was heard ([chatId], or [botProfile]'s), in [scope]. */
    val chatId: String? = null,
    val botProfile: String? = null,
    val scope: WatchScope? = null,
    /** Watch → phone: it got no answer in time and didn't start, so the claim [id] no longer holds. Not answered. */
    val withdrawn: Boolean = false,
    /**
     * Watch → phone: what the claim [id] started is over. It still stands for [WAKE_CLAIM_TTL_MS] from when the phone
     * got it, so the same words heard late on the phone aren't a second start. Not answered.
     */
    val over: Boolean = false,
)

/**
 * The first claim of the last [WAKE_CLAIM_TTL_MS] wins; the same claim asked again gets the same answer. On the phone,
 * for its own wake word and the watch's alike, judged by when the phone got each ([at]: when the watch's came, though it
 * was checked a while before it's asked). A claim also holds for as long as what it started is going ([stillGoing],
 * asked with the held claim's id): one voice at a time across the two devices, and an utterance heard late on the other
 * device isn't a second start. A claim [withdraw]n (its device gave up and didn't start) no longer holds. [now]: a
 * monotonic clock in milliseconds.
 */
@OptIn(ExperimentalAtomicApi::class)
class WakeClaims(private val stillGoing: (String) -> Boolean = { false }, private val now: () -> Long) {
    /** The watch and target confirmed when this claim was granted. */
    class WatchGrant(val node: String, val claim: WakeClaim, val chatId: String)

    private data class Held(val id: String, val at: Long, val watch: WatchGrant? = null,
        val open: Boolean = watch != null, val used: Boolean = false, val grantedAt: Long = at) {
        fun isOpen(now: Long): Boolean = open && (used || now - grantedAt < WAKE_WATCH_SETUP_MS)
    }

    private data class State(val held: Held? = null, val discarded: List<String> = emptyList(),
        val watchEpochs: Map<String, Long> = emptyMap()) {
        fun discarding(id: String) = if (id in discarded) discarded else (discarded + id).takeLast(WITHDRAWN_KEPT)
        fun watchEpoch(node: String) = watchEpochs[node] ?: 0L
    }

    // Asked from the phone's main thread and the relay's coroutines alike: one compare-and-set decides.
    private val state = AtomicReference(State())

    fun claim(id: String, at: Long = now()): Boolean = claim(Held(id, at))

    fun watchEpoch(node: String): Long = state.load().watchEpoch(node)

    fun claimWatch(node: String, claim: WakeClaim, chatId: String, at: Long, epoch: Long): Boolean =
        claim(Held(claim.id, at, WatchGrant(node, claim, chatId), grantedAt = now()), epoch)

    private fun claim(next: Held, epoch: Long = 0L): Boolean {
        while (true) {
            val before = state.load()
            if (next.watch != null && before.watchEpoch(next.watch.node) != epoch) return false
            val current = before.held
            if (current?.id == next.id) return current.watch?.node == next.watch?.node && current.watch?.claim == next.watch?.claim
            if (next.id in before.discarded) return false
            if (current != null) {
                // Within the claim's time of the one held (the same utterance), or before it, or the start it won still
                // going: the first stands.
                if (next.at - current.at < WAKE_CLAIM_TTL_MS || current.isOpen(now()) || stillGoing(current.id)) return false
            }
            if (state.compareAndSet(before, before.copy(held = next))) return true
        }
    }

    /** Reserves the open grant for one request or call, solely from the watch that holds it. */
    fun takeWatch(node: String, id: String): WatchGrant? {
        while (true) {
            val before = state.load()
            val current = before.held?.takeIf { it.id == id && !it.used && it.isOpen(now()) } ?: return null
            val grant = current.watch?.takeIf { it.node == node } ?: return null
            // Keep the id after the hold ends too, so a late retry of the claim cannot reset its use.
            if (state.compareAndSet(before, before.copy(held = current.copy(used = true), discarded = before.discarding(id)))) return grant
        }
    }

    fun isOpen(grant: WatchGrant): Boolean = state.load().held?.let { it.watch === grant && it.isOpen(now()) } == true

    /** Stops holding a watch's grant open; the ordinary time for deduplicating an utterance still applies. */
    fun closeWatch(node: String, matches: (String) -> Boolean = { true }) =
        closeWatchMatching { it.node == node && matches(it.claim.id) }

    fun closeWatch(grant: WatchGrant) = closeWatchMatching { it === grant }

    private fun closeWatchMatching(matches: (WatchGrant) -> Boolean) {
        while (true) {
            val before = state.load()
            val current = before.held ?: return
            val grant = current.watch ?: return
            if (!current.open || !matches(grant)) return
            if (state.compareAndSet(before, before.copy(held = current.copy(open = false)))) return
        }
    }

    /** Invalidates pending lookups and closes the node's grant in the same state update. */
    fun watchGone(node: String) {
        state.updateAndFetch { before ->
            val held = before.held
            before.copy(
                held = if (held != null && held.open && held.watch?.node == node) held.copy(open = false) else held,
                watchEpochs = before.watchEpochs + (node to (before.watchEpoch(node) + 1)),
            )
        }
    }

    /**
     * The claim [id] came to nothing (its device gave up waiting, or didn't start): the next one isn't turned down for
     * it, the same words heard on the other device included. Withdrawn before it came, it isn't granted when it does.
     */
    fun withdraw(id: String, node: String? = null) {
        while (true) {
            val before = state.load()
            val held = before.held
            if (held != null && held.id == id && node != null && held.watch?.node != node) return
            if (state.compareAndSet(before, before.copy(held = held?.takeUnless { it.id == id }, discarded = before.discarding(id)))) return
        }
    }
}

/** How one recognizer session ended. */
sealed interface WakeSessionEnd {
    /** It ended by itself (heard nothing it could make out, or a sentence that wasn't a phrase). */
    data object Quiet : WakeSessionEnd

    /** It failed; worth trying again after a while. */
    data class Failed(val code: Int) : WakeSessionEnd

    /** It can't run here at all (no recognizer, not the language, no permission): don't try again. */
    data class Unavailable(val why: String) : WakeSessionEnd
}

/**
 * The platform's speech recognizer, one session at a time: [onReady] once it actually listens, [onText] for each
 * hypothesis it settles on (on Android the final one, once the utterance has ended), then it returns how it ended. Cancelling stops the recognizer and releases the
 * microphone; nothing it says after that is passed on.
 */
fun interface WakeRecognizer {
    suspend fun session(onReady: () -> Unit, onText: (String) -> Unit): WakeSessionEnd
}

/** How a listening window ended. */
enum class WakeWindowEnd { Matched, TimedOut, Unavailable }

/**
 * Listening in windows over [recognizer]: a window renews sessions that end early until a phrase is heard, the window
 * is up, or the recognizer can't run. Sessions that fail wait before the next, longer each time (to a minute), so a
 * broken recognizer never spins; quiet ones that end at once wait too. [now] is a monotonic clock in milliseconds.
 */
class WakeLoop(
    private val recognizer: WakeRecognizer,
    private val phrases: () -> List<String>,
    private val now: () -> Long,
) {
    private var backoffMs = 0L
    /** Sessions in a row that failed without one listening in between. */
    private var failures = 0

    /** Why the recognizer can't run, once it said so; null while it can. */
    var unavailable: String? = null
        private set

    /**
     * Listens up to [windowMs] (or for good: [Long.MAX_VALUE]). [onReady] when the recognizer first actually listens in
     * this window; [onSessionReady] each time a session does (after a run of failures, only once that session has kept
     * listening for [HEALTHY_MS] or ended normally). [onFailing] once [FAILING_AFTER] sessions in a row have failed,
     * whether or not they said they were ready first: it isn't listening, though it keeps trying. A session that
     * listened and ended at once (a short final result) is followed by the next at once. Returns how it ended; the
     * recognizer is let go either way.
     */
    suspend fun window(
        windowMs: Long,
        onFailing: () -> Unit = {},
        onSessionReady: () -> Unit = {},
        onReady: () -> Unit = {},
    ): WakeWindowEnd {
        var ready = false
        // A wait grown in earlier windows never fills this one: a short window still tries, after a short pause.
        if (windowMs != Long.MAX_VALUE) backoffMs = backoffMs.coerceAtMost(MIN_BACKOFF_MS)
        val end = withTimeoutOrNull(windowMs) {
            var outcome: WakeWindowEnd? = null
            while (outcome == null) {
                if (backoffMs > 0) delay(backoffMs)
                var matched = false
                var listened = false
                val started = now()
                // Heard: the session is cancelled at once (the recognizer lets go of the microphone), not left to run on.
                val result = coroutineScope {
                    val sessionScope = this
                    val heard = CompletableDeferred<Unit>()
                    var healthy: Job? = null
                    val session = async {
                        try {
                            recognizer.session(
                                onReady = {
                                    listened = true
                                    // After a run of failures, ready alone doesn't show it listens: one that fails at once
                                    // after saying so still counts as failing.
                                    if (failures < FAILING_AFTER) {
                                        onSessionReady()
                                    } else if (healthy == null) {
                                        healthy = sessionScope.launch {
                                            delay(HEALTHY_MS)
                                            failures = 0
                                            onSessionReady()
                                        }
                                    }
                                    if (!ready) { ready = true; onReady() }
                                },
                                onText = { text ->
                                    if (!matched && WakePhrases.matches(text, phrases())) {
                                        matched = true
                                        heard.complete(Unit)
                                    }
                                },
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            WakeSessionEnd.Failed(-1)
                        }
                    }
                    val stopper = launch {
                        heard.await()
                        session.cancel()
                    }
                    try {
                        session.await()
                    } catch (e: CancellationException) {
                        if (!matched || !isActive) throw e
                        WakeSessionEnd.Quiet
                    } finally {
                        stopper.cancel()
                        healthy?.cancel()
                    }
                }
                when {
                    matched -> {
                        backoffMs = 0
                        // Heard the phrase: it listens, whatever it said before.
                        if (failures >= FAILING_AFTER) onSessionReady()
                        failures = 0
                        outcome = WakeWindowEnd.Matched
                    }
                    result is WakeSessionEnd.Unavailable -> {
                        unavailable = result.why
                        outcome = WakeWindowEnd.Unavailable
                    }
                    result is WakeSessionEnd.Failed -> {
                        backoffMs = (backoffMs * 2).coerceIn(MIN_BACKOFF_MS, MAX_BACKOFF_MS)
                        if (++failures == FAILING_AFTER) onFailing()
                    }
                    else -> {
                        // One that listened and ended (even at once, on a short final result) is followed directly; one
                        // that ended at once without listening waits a little, so a broken recognizer never spins.
                        backoffMs = if (now() - started < MIN_SESSION_MS && !listened) MIN_BACKOFF_MS else 0
                        if (listened) {
                            if (failures >= FAILING_AFTER) onSessionReady()
                            failures = 0
                        }
                    }
                }
            }
            outcome
        }
        return end ?: WakeWindowEnd.TimedOut
    }

    companion object {
        /** A session shorter than this, or a failure, waits at least [MIN_BACKOFF_MS] before the next. */
        const val MIN_SESSION_MS = 1_000L
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L
        /** This many failed sessions in a row, with none listening between, and it says it isn't listening. */
        const val FAILING_AFTER = 3
        /** After a run of failures, a session that keeps listening this long shows the recognizer is back. */
        const val HEALTHY_MS = 2_000L
    }
}
