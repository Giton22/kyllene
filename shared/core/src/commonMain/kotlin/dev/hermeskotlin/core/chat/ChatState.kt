package dev.hermeskotlin.core.chat

import kotlinx.serialization.Serializable

/** Live timing a device observed for one tool call, optionally kept in its sealed transcript copy. */
@Serializable
data class ToolTiming(val startedAt: Double? = null, val durationSeconds: Double? = null)

/** One tool call inside an assistant reply. [running] until `tool.complete` arrives. */
data class ToolActivity(
    val id: String,
    val name: String,
    /** Short description of what it is doing (`context`/`preview`), when the gateway sends one. */
    val detail: String? = null,
    val running: Boolean = false,
    val summary: String? = null,
    val durationSeconds: Double? = null,
    /** What it was given: a command or query as itself, else the arguments as JSON. */
    val input: String? = null,
    /** What it gave back. */
    val output: String? = null,
    /** The stored row with the whole result, when the gateway sent only its beginning ([ChatSession.toolResult] reads it). */
    val cutRow: Long? = null,
    /** The edit a file tool made, as a unified diff. */
    val diff: String? = null,
    /** It reported an error (the turn may still have carried on). */
    val failed: Boolean = false,
    /** What's here of its result doesn't say whether the call worked, so it shows as neither until the whole is read. */
    val outcomeUnknown: Boolean = false,
    /** Its output was scanned and looked like a prompt injection or a leaked secret. */
    val risk: ToolRisk? = null,
    /** For `delegate_task`: the tasks it handed out to subagents. */
    val tasks: List<DelegatedTask> = emptyList(),
    /** For a `delegate_task` sent to the background: the ids its results are reported under later. */
    val delegationIds: List<String> = emptyList(),
    /** For `image_generate`: the picture it made. */
    val generatedImage: GeneratedImage? = null,
    /** Opaque handle only. The gateway registry identifies the plugin that owns this tool. */
    val pluginResult: PluginResultRef? = null,
    /** For `phone_show_ui`: the screen the agent drew in the chat. */
    val agentScreen: AgentScreen? = null,
    /** Client receipt time for an observed live start. */
    val startedAt: Double? = null,
    /** A completion event or a saved result confirms that the tool ended. */
    val completed: Boolean = false,
    /** Stored before a compression, or under a session the chat moved on from: the live agent no longer holds it. */
    val earlier: Boolean = false,
)

/** What reading a call's whole result ([ChatSession.toolResult]) gave. */
sealed interface ToolResult {
    data class Whole(val output: String?, val failed: Boolean) : ToolResult

    /** [message] is the gateway's or the connection's reason, when there is one. */
    data class Failed(val message: String?) : ToolResult
}

/** Why a tool's output was flagged (`tool.output_risk`): the scanner's finding ids. Advisory; nothing was blocked. */
@Serializable
data class ToolRisk(val findings: List<String>, val redacted: Boolean = false) {
    /** The ids (tools/threat_patterns.py, e.g. `exfil_curl`) as readable words: "Exfil curl". */
    val labels: List<String>
        get() = findings.map { id -> id.replace('_', ' ').trim().replaceFirstChar { it.uppercaseChar() } }.distinct()
}

enum class TurnOutcome { Complete, Interrupted, Error }

/** Delivery status for a prompt kept in the transcript for checking or resending. */
enum class SendCheck {
    /** Looking for it in the stored transcript. */
    Checking,

    /** The transcript couldn't tell: it may be running, so it shouldn't simply be sent again. */
    Unknown,

    /** The standalone gateway did not return an identifier that could verify this send. */
    UnconfirmedThread,

    /** The gateway rejected the prompt or a transcript check found it missing, so it's safe to resend. */
    NotReceived,
}

/** [sent] of [total] bytes of attachment [name] uploaded so far. */
data class UploadProgress(val name: String, val sent: Long, val total: Long) {
    val percent: Int get() = if (total <= 0) 0 else (sent * 100 / total).toInt().coerceIn(0, 100)
}

/** How a send ended. */
enum class SendOutcome {
    Sent,

    /** It never reached Hermes; the bubble is gone, so the text should go back to the composer. */
    NotSent,

    /** Its bubble stays, marked by a [SendCheck], so delivery can be checked or the prompt resent. */
    Unsettled,
}

/** What went out for a bubble marked by a [SendCheck]: [text] as sent, [display] as shown. */
/**
 * A prompt whose delivery isn't known yet, as it went out. [files] are the `@file:` references it carried, each
 * with its card: they stay in the session's workspace, so a resend refers to them again.
 */
/** An image staged on the gateway by `image.attach_bytes`, passed in `prompt.submit` `attachments` on session authority. */
internal data class StagedImage(val path: String, val mime: String)

internal class UnsettledPrompt(
    val text: String,
    val display: String?,
    val startsTurn: Boolean,
    val files: List<Pair<String, ShownAttachment>> = emptyList(),
    val images: List<Pair<StagedImage, ShownAttachment>> = emptyList(),
    val keepRejected: Boolean = false,
    /**
     * For a [keepRejected] prompt, whose text can repeat word for word: how many prompts holding it the transcript
     * showed when it went, or null without a baseline. One more there later means it arrived.
     */
    val copiesBefore: Int? = 0,
    /** Went by `session.steer`: the agent reads it into the turn, so no user row of the transcript shows it. */
    val steer: Boolean = false,
    val hidden: Boolean = false,
    /** The owner relay may still be holding this send even when the local gateway is idle. */
    val forwardingUnconfirmed: Boolean = false,
)

internal fun ChatMessage?.isLiveNotice(text: String): Boolean =
    this is ChatMessage.Notice && !stored && this.text == text

/** Collapses runs of identical live notices, keeping the first of each run and every stored row. */
internal fun List<ChatMessage>.coalescingLiveNotices(): List<ChatMessage> {
    var hasDuplicate = false
    for (i in 1 until size) {
        val message = this[i]
        if (message is ChatMessage.Notice && !message.stored && this[i - 1].isLiveNotice(message.text)) {
            hasDuplicate = true
            break
        }
    }
    if (!hasDuplicate) return this
    return filterIndexed { index, message ->
        message !is ChatMessage.Notice || message.stored || !getOrNull(index - 1).isLiveNotice(message.text)
    }
}

sealed interface ChatMessage {
    val key: String

    /**
     * [pending] while `prompt.submit` has not answered; [queued] when the gateway held it behind a running
     * turn; [check] when it went out without a reply.
     */
    data class User(
        override val key: String,
        val text: String,
        val pending: Boolean = false,
        val queued: Boolean = false,
        val attachments: List<ShownAttachment> = emptyList(),
        val check: SendCheck? = null,
        /** Its stored row (`messages.id`), where a regenerate or an edit cuts the chat; null when it can't be cut there. */
        val rowId: Long? = null,
        /** What went out for it, to send again; null when that can't be had (pictures or files rode along). */
        val sentText: String? = null,
        /** When it was sent, in epoch seconds: the stored row's time, or when this device sent it. */
        val timestamp: Double? = null,
        /** A large attachment going up over HTTP before the prompt is sent; null once it's up. */
        val upload: UploadProgress? = null,
        /** The `submission_id` it went out with on the session authority, which names it when its turn reports its row. */
        val submissionId: String? = null,
        /** The `admission_id` the session authority gave it, which its turn's events carry; null elsewhere. */
        val admissionId: String? = null,
        val agentReaction: String? = null,
        val agentReactionRevision: Int = 0,
        /** A visible saved prompt may still take a reaction after it stops being a rewind target. */
        val reactionRowId: Long? = null,
        val replyThreadRoot: Long? = null,
        internal val steeredPromptRow: Long? = null,
        /** Hide a generated reaction prompt unless delivery needs attention. */
        val hidden: Boolean = false,
        /** The assistant row that prompted a locally generated reaction follow-up. */
        val replyReactionRowId: Long? = null,
        /** An accepted steer can only be replaced by a later stored row. */
        val steerAfter: Long? = null,
        val steerInTurn: Boolean = false,
        /** Last known prompt row when this queued prompt started, before its own row was available. */
        val queuedAfter: Long? = null,
        /** Keep the original main-chat context across edits and retries of this queued prompt. */
        internal val queuedMainContext: String? = null,
    ) : ChatMessage {
        val canDismissFailedSend: Boolean
            get() = check == SendCheck.NotReceived && !hidden && !pending && !queued && rowId == null

        internal val agentReactionRowId: Long? get() = reactionRowId ?: rowId
    }

    /** One reply: streamed text, reasoning and the tools it ran. [streaming] until `message.complete`. */
    data class Assistant(
        override val key: String,
        val text: String = "",
        val reasoning: String = "",
        val tools: List<ToolActivity> = emptyList(),
        val streaming: Boolean = false,
        val outcome: TurnOutcome? = null,
        val error: String? = null,
        /** Tokens the turn took; only for turns watched live (the transcript doesn't keep it). */
        val usage: TurnUsage? = null,
        /** Something the gateway wants known about the finished turn, e.g. that it wasn't saved. */
        val warning: String? = null,
        /** The bot whose message this answered; such a reply folds away under it, as on Desktop. */
        val repliedTo: String? = null,
        /**
         * When it finished, in epoch seconds: its last stored row's time, or when this device saw it end
         * (live events carry no time). Null while it streams.
         */
        val timestamp: Double? = null,
        val reactionRowId: Long? = null,
        val userReaction: String? = null,
        val commentary: List<String> = emptyList(),
        val replyThreadRoot: Long? = null,
        internal val steeredPromptRow: Long? = null,
        /** The preferred stable thread row, including a stored fallback for tool-only replies. */
        internal val storedReplyRowId: Long? = reactionRowId,
        /** Earlier and later assistant steps merged into this bubble can already have saved thread links. */
        internal val otherStoredReplyRows: List<Long> = emptyList(),
        /** Stored tool activity closed by an explicit silence marker on a gateway background delivery. */
        val silentBackground: Boolean = false,
        // The delivery stays in history even when the timeline shows it together with its tools.
        val silentRoutine: ChatMessage.Event? = null,
    ) : ChatMessage

    /**
     * A row written by the machinery rather than the person: another bot's message, a delivery, a routine…
     * [timestamp] is the stored row's time (epoch seconds), when it has one.
     */
    data class Event(override val key: String, val event: TranscriptEvent, val timestamp: Double? = null) : ChatMessage

    /**
     * A one-line notice about the session: a live `notice`, shown on this device only, or a [stored] row
     * the transcript keeps for the agent (e.g. background subagents reporting back) put in a line.
     */
    data class Notice(override val key: String, val text: String, val stored: Boolean = false) : ChatMessage

    /**
     * A slash command and what it printed, shown on this device only (the transcript never holds it).
     * [running] until the gateway answers; [failed] when [output] is an error.
     */
    data class Command(
        override val key: String,
        val command: String,
        val output: String = "",
        val running: Boolean = true,
        val failed: Boolean = false,
        /** The side task answering a `/btw` or `/bg`, whose `btw.complete` / `background.complete` fills [output] in. */
        val taskId: String? = null,
        /** Identifies the same row across updates to its answer, within its current chat session. */
        internal val rowIdentity: Any = Any(),
    ) : ChatMessage {
        val canDismiss: Boolean get() = !running
    }
}

sealed interface Attachment {
    /** Nothing live yet: a new chat (created on first send) or waiting for the socket. */
    data object Detached : Attachment

    data object Attaching : Attachment

    data class Attached(
        val runtimeSessionId: String,
        /** Physical row whose authenticated resume confirmed a different canonical conversation. */
        internal val resumedFrom: String? = null,
    ) : Attachment

    data class Failed(val message: String) : Attachment
}

/**
 * The live reply [replyKey]'s text from [offset] on is the response the model is writing now, the one after its last
 * tool. `message.complete` sends that response again as its `text`, which fills in what didn't stream. [carried] is
 * the start of that response that went into the reply a correction sealed above it, so it isn't shown twice.
 * [toolOffset] is where the text after the last tool begins, so text added whole beside the calls since (which the
 * final may repeat) is told from the segments before that tool.
 */
data class ResponseStart(val replyKey: String, val offset: Int, val carried: String = "", val toolOffset: Int = 0)

/** How trustworthy [ChatState.turnStartedAtMillis] currently is, so loaded history refines a fallback without overriding a real start. */
enum class TurnStartSource { None, Fallback, Stashed, Authoritative }

data class ChatState(
    /** The durable `sessions` row id; null for a new chat until `session.create` answers. */
    val storedSessionId: String? = null,
    val replyThreads: BotReplyThreads? = null,
    val replyThreadSyncNeeded: Boolean = false,
    val unconfirmedThreadNoticeKey: String? = null,
    val unconfirmedStandaloneThreadRow: Long? = null,
    val title: String? = null,
    val model: String? = null,
    /** Provider slug of [model]. */
    val provider: String? = null,
    /** `none`, a level such as `medium`, or null for the profile default (see ReasoningEffort). */
    val reasoningEffort: String? = null,
    /** The profile's default level (`config.get reasoning` without a session), shown until the chat has its own. */
    val profileReasoningEffort: String? = null,
    /** Advances whenever a newer reasoning value lands (a pick, `/reasoning`, or `session.info`), so a late read yields to it. */
    val reasoningRevision: Long = 0,
    /** Priority tier on; null until the gateway reports it. */
    val fast: Boolean? = null,
    val fastRevision: Long = 0,
    /**
     * The profile's tier (`config.get fast` without a session): priority on or off, shown until the chat has its own
     * [fast]. Never sent: a new session that isn't told a tier inherits the profile's.
     */
    val profileFast: Boolean? = null,
    /** Tool approvals skipped for this chat (`/yolo`); null until the gateway reports it. */
    val yolo: Boolean? = null,
    val historyLoaded: Boolean = false,
    val historyError: String? = null,
    /**
     * When the copy of the transcript shown was saved on this device (epoch ms): the gateway couldn't be read
     * ([historyError] says why). Null once the transcript comes from the gateway.
     */
    val savedCopyAt: Long? = null,
    /** The transcript goes back further than what's loaded; scrolling to the top loads the page before. */
    val olderMessages: Boolean = false,
    /** An older page is being read. */
    val loadingOlder: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    internal val dismissedSideTaskIds: Set<String> = emptySet(),
    val attachment: Attachment = Attachment.Detached,
    val replyReactionsSupported: Boolean = true,
    /** A turn is running on the gateway (ours or one started elsewhere). */
    val running: Boolean = false,
    /** When the currently running turn began (epoch ms), for the live elapsed clock; null when idle or unknown. */
    val turnStartedAtMillis: Long? = null,
    internal val turnStartSource: TurnStartSource = TurnStartSource.None,
    /** Transient `status.update` line while a turn runs. */
    val status: String? = null,
    /** The `status.update` kind of [status] ("compacted", "process", …); null when the line came from elsewhere. */
    val statusKind: String? = null,
    /** The latest `thinking.delta` spinner frame ("(⌐■_■) formulating..."), the TUI's live activity cue. */
    val thinkingFrame: String? = null,
    /** Session-level failure outside a turn (`error` event, failed send). */
    val error: String? = null,
    /** The last prompt was turned away because the chat is busy elsewhere; cleared by the next send that goes. */
    val refused: SessionRefusal? = null,
    /** The gateway's out-of-band notices for this chat (`notification.show`), oldest first, one per key. */
    val notices: List<GatewayNotice> = emptyList(),
    /** Questions the agent is blocked on (approval, clarify, sudo, secret), oldest first. */
    val inputRequests: List<InputRequest> = emptyList(),
    val connectionRequest: ConnectionRequest? = null,
    /** The live agent's latest token totals. */
    val usage: SessionUsage? = null,
    /** [usage] when the running turn started, to tell what the turn itself took. */
    val turnStartUsage: SessionUsage? = null,
    /** The agent's latest plan: live while its turn runs, kept afterwards as the last plan (done or not). */
    val todos: TodoList? = null,
    /** [todos] was written by the turn running now, rather than kept from an earlier one. */
    val todosLive: Boolean = false,
    /** Hides Last plan until a different snapshot arrives. Live progress stays visible. */
    val planDismissed: Boolean = false,
    /** Subagents seen on this device, nested ones included; see [subagentRows]. */
    val subagents: List<Subagent> = emptyList(),
    /** The part of the running turn's reply shown before a mid-turn correction; the turn continues below it. */
    val correctedReplyKey: String? = null,
    /**
     * The session authority's latest admissions whose turns have started, so a prompt whose `prompt.submit` reply
     * ("queued") is read after its own turn began isn't marked queued.
     */
    val startedAdmissions: List<String> = emptyList(),
    /**
     * The session authority's queued admissions it offers `replace` for (`prompt.replace_queued`), from the `pending`
     * of its latest `session.info` or `session.resume`. An owner older than that verb lists none, so none is editable.
     */
    val replaceableAdmissions: Set<String> = emptySet(),
    /** The queued admissions whose `prompt.replace_queued` is on its way: not offered for another edit meanwhile. */
    val replacingAdmissions: Set<String> = emptySet(),
    /**
     * Edits of queued prompts sent with no answer yet (or none coming), by their `submission_id`. The gateway's
     * `pending` lists a replacement it took under that id as its `input_id`, which shows the edit as made.
     */
    val unansweredQueuedEdits: Map<String, UnansweredQueuedEdit> = emptyMap(),
    /** The session's goal, loop and heartbeat, null when it has none (`session.control.update`). */
    val control: SessionControl? = null,
    /** Hides the strip until an automation or its state changes. Routine ticks leave it hidden. */
    val controlDismissed: Boolean = false,
    /** Where the running reply's current response (the text after its last tool) begins; null when unknown. */
    val responseStart: ResponseStart? = null,
    /** Source of unique keys for messages created on this device. */
    val keySeq: Int = 0,
) {
    val runtimeSessionId: String? get() = (attachment as? Attachment.Attached)?.runtimeSessionId

    /** The stored messages shown are the gateway's: none failed to load, and they aren't the device's saved copy. */
    val historyRead: Boolean get() = historyError == null && savedCopyAt == null

    /** Prompts or replies exist, so the stored row does too; command output or notices alone don't make one. */
    val hasConversation: Boolean get() = messages.any { it is ChatMessage.User || it is ChatMessage.Assistant }
}
