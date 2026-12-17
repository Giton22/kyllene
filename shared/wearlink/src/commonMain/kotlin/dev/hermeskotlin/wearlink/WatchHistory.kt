package dev.hermeskotlin.wearlink

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Encoded history above this size needs a small, request-scoped error instead of a channel. */
const val MAX_WATCH_HISTORY_BYTES = 4_000_000

/** A read-only request for stored messages, owned independently of the phone's browsing profile. */
@Serializable
data class HistoryRequest(
    val requestId: String,
    val scope: WatchScope,
    val browserScope: WatchScope,
    val chatId: String? = null,
    val botProfile: String? = null,
    val offset: Int = 0,
)

@Serializable
data class HistoryMessage(
    val id: String,
    val role: String,
    val text: String,
    val replyThreadRow: Long? = null,
    val replyThreadRoot: Long? = null,
    val replyThreadCount: Int = 0,
)

/** The watch localizes these failures. Older watches can still display the fallback text. */
enum class HistoryFailure(val fallback: String) {
    SignIn("Sign in to Kyllene on your phone first."),
    SelectionChanged("Conversation changed. Choose it again on your watch."),
    GatewayUnavailable("Kyllene can’t reach your gateway right now."),
    BotUnavailable("This bot is no longer available."),
    NoBotHistory("This bot has no saved conversation yet."),
    ChooseChat("Choose a saved conversation first."),
    ReadFailed("Couldn’t read the conversation. Try again."),
    GatewayTimeout("The gateway didn’t answer. Try again."),
    RateLimited("Too many attempts. Wait a minute and try again."),
    PageTooLarge("This conversation page is too large for the watch."),
    TranscriptChanged("The conversation changed. Refresh to read it again."),
}

@Serializable
data class HistoryPage(
    val request: HistoryRequest,
    val chatId: String? = null,
    val messages: List<HistoryMessage> = emptyList(),
    val nextOffset: Int? = null,
    val error: String? = null,
    @SerialName("failure") val failureCode: String? = null,
) {
    constructor(request: HistoryRequest, failure: HistoryFailure) :
        this(request, error = failure.fallback, failureCode = failure.name)

    val failure: HistoryFailure? get() = HistoryFailure.entries.firstOrNull { it.name == failureCode }
}

/** A new visit refreshes even a successful cached page. Reconnects keep usable pages. */
fun HistoryPage?.shouldLoadHistory(onEntry: Boolean): Boolean =
    onEntry || this == null || (messages.isEmpty() && error != null)

/** One scoped transcript; responses from an earlier selection never enter it. */
class HistoryPager {
    var page: HistoryPage? = null
        private set
    var loading: Boolean = false
        private set
    private var pending: HistoryRequest? = null
    var openThread: Long? = null

    fun begin(request: HistoryRequest) {
        pending = request
        loading = true
        val previous = page?.request
        if (previous == null || request.scope != previous.scope ||
            request.browserScope != previous.browserScope || (request.botProfile == null && request.chatId != previous.chatId) || request.botProfile != previous.botProfile) {
            page = HistoryPage(request)
        }
    }

    fun accept(response: HistoryPage): Boolean {
        if (response.request != pending) return false
        cancelPending()
        val previous = page
        page = when {
            previous == null -> response
            response.error != null -> previous.copy(error = response.error, failureCode = response.failureCode)
            response.request.offset == 0 -> {
                val root = openThread
                if (root == null || response.chatId != previous.chatId) response else {
                    val retained = previous.messages.filter { it.replyThreadRow == root || it.replyThreadRoot == root }
                    val freshIds = response.messages.mapTo(HashSet()) { it.id }
                    response.copy(messages = retained.filterNot { it.id in freshIds } + response.messages)
                }
            }
            response.chatId != previous.chatId -> HistoryPage(response.request, HistoryFailure.TranscriptChanged)
            else -> response.copy(messages = (response.messages + previous.messages).distinctBy { it.id })
        }
        return true
    }

    /** A reply or incoming call can adopt a different stored conversation without opening the picker. */
    fun select(scope: WatchScope?, chatId: String?, botProfile: String?): Boolean {
        val previous = pending ?: page?.request ?: return false
        if (previous.scope == scope && (botProfile != null || previous.chatId == chatId) && previous.botProfile == botProfile) return false
        reset()
        return true
    }

    fun cancelPending() {
        pending = null
        loading = false
    }

    fun reset() {
        cancelPending()
        page = null
        openThread = null
    }
}
