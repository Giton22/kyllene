package dev.hermeskotlin.ui.voice

/** What one press of the earphones' button does to Talk on the chat in front. */
enum class VoicePress {
    /** No voice on, and the chat's Voice button would start Talk: start it, recording at once. */
    Start,
    /** Talk is recording: send it, heard or not, as Send does. */
    Send,
    /** Talk is Ready: record the next request, as the Mic button does. */
    Record,
    /** Talk is on and busy (connecting, writing the request down, waiting for or reading the reply): taken, nothing done. */
    Wait,
    /** Not Talk's: the key goes on to wherever it would have gone. */
    None,
}

/** What a press does to [chat], where [canStart] says whether the chat in front would start Talk. */
internal fun voicePress(chat: VoiceChatState, canStart: Boolean): VoicePress = when {
    chat.phase == VoicePhase.Off -> if (canStart) VoicePress.Start else VoicePress.None
    // A live call and the chained chat keep their keys.
    !chat.manual || chat.live -> VoicePress.None
    chat.phase == VoicePhase.Ready -> VoicePress.Record
    canSendNow(chat) -> VoicePress.Send
    else -> VoicePress.Wait
}

/**
 * The earphones' play/pause button for Talk (Phone Live off), on the chat in front: with no voice on it starts Talk, as
 * the chat's Voice button does; while Talk records it sends; at Ready it records the next request. While Talk is
 * otherwise busy a press is taken and does nothing, so music doesn't start over it. End stays on the screen.
 *
 * Only while a chat screen is resumed, and only for Talk: a live call, the chained chat, dictation, Read aloud and Phone
 * Live on leave the key where it would have gone. Out of sight, [BackgroundTalkController] handles presses delivered
 * through the platform media session while sharing press deduplication with [VoiceButton].
 *
 * A press is one press however it's told (its down, repeats while held, its up, the same event again): each is known by
 * its device and the time it went down, so the next press, which went down later, is its own.
 *
 * The chat screen binds itself while it shows ([bind]) and says when it's resumed ([resumed]); the activity's key events
 * come in through [press]. Main thread only.
 */
object VoiceButton {
    private class Target(val owner: Any, val voice: VoiceController, val canStart: () -> Boolean, val start: () -> Unit)

    private var targets = emptyList<Target>()

    /** Owners whose chat screen is resumed: in front, taking input. */
    private var resumed = emptyList<Any>()

    /** Presses acted on, by device and the time they went down; their repeats and ups are theirs too. */
    private val acted = ArrayDeque<Pair<Int, Long>>()

    /** [voice] is the chat's on screen; [canStart] says whether its Voice button would start Talk, which [start] does. */
    fun bind(owner: Any, voice: VoiceController, canStart: () -> Boolean, start: () -> Unit) {
        targets = targets.filterNot { it.owner === owner } + Target(owner, voice, canStart, start)
    }

    fun unbind(owner: Any) {
        targets = targets.filterNot { it.owner === owner }
        resumed = resumed.filterNot { it === owner }
    }

    /** [owner]'s chat screen was resumed ([on]) or paused. */
    fun resumed(owner: Any, on: Boolean) {
        resumed = resumed.filterNot { it === owner } + listOfNotNull(owner.takeIf { on })
    }

    /**
     * One key event of the button: [down] or up, [repeat] while held, [downTime] when its press went down, from
     * [device]. True when Talk took it, false to let it go on.
     */
    fun press(down: Boolean, repeat: Int, downTime: Long, device: Int): Boolean {
        dedupCheck(down, repeat, downTime, device)?.let { return it }
        val target = targets.lastOrNull { target -> resumed.any { it === target.owner } } ?: return false
        val voice = target.voice
        // Read aloud and dictation keep the button while they run.
        val idle = voice.reading.value.key == null && !voice.dictation.value.active
        val action = voicePress(voice.chat.value, canStart = idle && target.canStart())
        if (action == VoicePress.None) return false
        rememberActed(downTime, device)
        when (action) {
            VoicePress.Start -> target.start()
            VoicePress.Send -> voice.sendNow()
            VoicePress.Record -> voice.talk()
            VoicePress.Wait, VoicePress.None -> Unit
        }
        return true
    }

    /**
     * Shared down/repeat/up deduplication across foreground and background Talk entry points. Returns a final
     * consumed verdict for repeats, key-ups, and duplicate downs; null for a fresh initial press.
     */
    internal fun dedupCheck(down: Boolean, repeat: Int, downTime: Long, device: Int): Boolean? {
        val id = device to downTime
        return if (!down || repeat > 0 || id in acted) id in acted else null
    }

    /** Records an acted-on press so its repeats, ups, and duplicate deliveries follow the same verdict. */
    internal fun rememberActed(downTime: Long, device: Int) {
        acted.addLast(device to downTime)
        while (acted.size > MAX_REMEMBERED) acted.removeFirst()
    }

    /** For tests: forgets every binding and press. */
    internal fun reset() {
        targets = emptyList()
        resumed = emptyList()
        acted.clear()
    }

    private const val MAX_REMEMBERED = 32
}
