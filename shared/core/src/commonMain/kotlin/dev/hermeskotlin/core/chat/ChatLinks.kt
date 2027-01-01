package dev.hermeskotlin.core.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * A chat to open, asked for from outside the app's screens: the stored session [storedSessionId], or with
 * none a new chat with [draft] in its composer. With [bot] it is that bot's permanent chat:
 * [storedSessionId] is where it was last seen, or null to look it up (a shortcut, a `hermes://bot/` link).
 */
data class ChatLink(
    val storedSessionId: String?,
    val title: String?,
    val draft: ComposeDraft? = null,
    val bot: String? = null,
    /**
     * Which chat [draft] goes to is the user's to pick, not this link's: a share from another app asks first,
     * with the open chats on offer beside a new one.
     */
    val chooseTarget: Boolean = false,
    /** Optional notification ownership, checked again after deferred UI/storage work. */
    val current: () -> Boolean = { true },
    /** The gateway URL the notification or link came from, when known. */
    val gatewayUrl: String? = null,
    /** The profile the chat belongs to (null is the launch profile when [profileKnown] is true). */
    val profile: String? = null,
    /** True when [profile] was explicitly identified (even if null for the launch profile). */
    val profileKnown: Boolean = false,
)

/**
 * What a new chat opened from outside starts with: [text] in the composer and [attachments] in its tray
 * (shared from another app), or what a voice shortcut has it [start]. Draft text and files wait for the user
 * to send them. [notice] is about anything that couldn't come along.
 */
class ComposeDraft(
    val text: String? = null,
    val attachments: List<OutgoingAttachment> = emptyList(),
    val notice: String? = null,
    val start: DraftStart? = null,
) {
    /** The same draft, telling [notice] first and then the notice it had. */
    fun withNotice(notice: String) =
        ComposeDraft(text, attachments, listOfNotNull(notice, this.notice).joinToString(" "), start)
}

/** What a voice shortcut starts in its new chat. */
enum class DraftStart {
    /** Dictation into the composer (`hermes://new-chat-voice`). */
    Dictation,

    /** A voice conversation (`hermes://voice-chat`). */
    VoiceChat,

    /** The text goes out as the first prompt once the chat is connected (the desktop's quick entry). */
    Send,

    /** The keyboard, in the composer: the chat opened for the user to type, such as a question about a report. */
    Typing,
}

/**
 * Hands a chat to open from outside the UI, like a tapped notification, to the screens. Only the latest
 * one is kept; the app takes it once it's signed in.
 */
class ChatLinks {
    private val _pending = MutableStateFlow<ChatLink?>(null)
    val pending: StateFlow<ChatLink?> = _pending.asStateFlow()

    fun open(
        storedSessionId: String,
        title: String?,
        gatewayUrl: String? = null,
        profile: String? = null,
        profileKnown: Boolean = profile != null,
    ) {
        _pending.value = ChatLink(
            storedSessionId = storedSessionId,
            title = title,
            gatewayUrl = gatewayUrl,
            profile = profile,
            profileKnown = profileKnown,
        )
    }

    /** Opens [bot]'s permanent chat, known to be [storedSessionId] when given. */
    fun openBot(
        bot: String,
        label: String?,
        storedSessionId: String? = null,
        gatewayUrl: String? = null,
    ) {
        _pending.value = ChatLink(
            storedSessionId = storedSessionId,
            title = label,
            bot = bot,
            gatewayUrl = gatewayUrl,
            profile = bot,
            profileKnown = true,
        )
    }

    /** A push names its session explicitly: it never performs a deferred lookup for another owner. */
    fun openOwnedBot(bot: String, label: String?, storedSessionId: String, current: () -> Boolean) {
        _pending.value = ChatLink(storedSessionId, label, bot = bot, current = current, profile = bot, profileKnown = true)
    }

    /** Opens a new chat that starts with [draft]. */
    fun newChat(draft: ComposeDraft = ComposeDraft()) {
        _pending.value = ChatLink(storedSessionId = null, title = null, draft = draft)
    }

    /** Opens [bot]'s permanent chat with [draft] (shared from another app) added to its composer. */
    fun shareToBot(bot: String, draft: ComposeDraft) {
        _pending.value = ChatLink(storedSessionId = null, title = null, draft = draft, bot = bot)
    }

    /**
     * A share from another app with no chat named: the user picks the chat it goes to first, an open one or a new
     * one, so nothing opens with the draft before they choose.
     */
    fun share(draft: ComposeDraft) {
        _pending.value = ChatLink(storedSessionId = null, title = null, draft = draft, chooseTarget = true)
    }

    /** Opens what a `hermes://` [link] names. */
    fun follow(link: AppLink) = when (link) {
        AppLink.NewChat -> newChat()
        AppLink.NewChatVoice -> newChat(ComposeDraft(start = DraftStart.Dictation))
        AppLink.VoiceChat -> newChat(ComposeDraft(start = DraftStart.VoiceChat))
        is AppLink.Session -> open(link.id, title = null)
        is AppLink.Bot -> openBot(link.profile, label = null)
    }

    /** Clears [link] once opened, unless a newer one came in meanwhile. */
    fun consume(link: ChatLink) = _pending.update { if (it == link) null else it }
}
