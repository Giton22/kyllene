package dev.hermeskotlin.core.custom

import dev.hermeskotlin.core.voice.SpokenAudio

/** Where a voice request was made, and which device may read its reply. */
enum class VoiceDevice { Phone, Watch }

/**
 * Which device reads an automatic reply aloud, with a watch paired: earphones connected to only one device take it;
 * with none, or earphones on both, it stays where it was asked ([origin]), as before. It's read once, on one device.
 */
object ReplyOutput {
    fun choose(origin: VoiceDevice, phoneEarphones: Boolean, watchEarphones: Boolean): VoiceDevice = when {
        phoneEarphones == watchEarphones -> origin
        phoneEarphones -> VoiceDevice.Phone
        else -> VoiceDevice.Watch
    }
}

/**
 * The phone reading aloud a reply asked for on the watch, when [ReplyOutput] picks the phone. The phone's own voice
 * stays one owner's: [free] is false while a voice chat or Talk is on.
 */
interface PhoneReplyOutput {
    /** Earphones are connected to the phone now. */
    fun earphones(): Boolean

    /** No voice chat or Talk is on on the phone now. */
    fun free(): Boolean

    /**
     * Plays the reply's clips in turn as [next] makes them (null: no more), through the phone's chained-chat route.
     * Stops at once, and plays nothing more, when the earphones it plays through go away (never on to the phone's
     * speaker) or a voice chat starts; cancelling stops it too. [earphonesOnly]: the phone was picked for its earphones,
     * so with none connected once the route is open, nothing plays at all. False when nothing could start.
     */
    suspend fun play(earphonesOnly: Boolean, next: suspend (index: Int) -> SpokenAudio?): Boolean
}

/** What the connected watch said it can play a reply through. */
data class WatchOutputState(val earphones: Boolean, val canPlay: Boolean)

/** How far a phone reply sent to the watch got. */
enum class WatchDelivery {
    /** Nothing of it reached the watch: no clip was sent, so nothing can sound there. */
    NotStarted,

    /** It went to the watch (all of it, or until it was stopped): whatever happens there, it isn't read again here. */
    Started,
}

/**
 * The watch reading aloud a reply to a request made on the phone, when [ReplyOutput] picks the watch. The relay to the
 * watch implements it ([dev.hermeskotlin.core.wear.WatchRelay]).
 */
interface WatchReplyOutput {
    /** What the connected watch last said it can play through; null when none has (none paired, or an older watch). */
    fun watchOutput(): WatchOutputState?

    /**
     * Reads a reply of [count] clips, made by [next] in turn (null: no more), on the watch, for [gateway] (the watch
     * takes it only when paired through that gateway); [earphonesOnly]: only through its earphones. One phone reply at
     * a time: a new one, a new watch ask, the watch's Stop and cancelling all stop it there. Never sent again after a
     * failure: what was uncertain stays unheard.
     */
    suspend fun play(gateway: String, count: Int, earphonesOnly: Boolean, next: suspend (index: Int) -> SpokenAudio?): WatchDelivery
}

/** The app's watch output, set where the watch relay is made; null without a watch companion. */
object WatchReplyRoute {
    @kotlin.concurrent.Volatile
    var output: WatchReplyOutput? = null
}
