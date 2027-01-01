package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.ReplyReaction
import androidx.compose.foundation.text.input.TextFieldState
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ControlAction
import dev.hermeskotlin.core.chat.ConnectionRequest
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.SessionControl
import dev.hermeskotlin.core.chat.TodoList
import dev.hermeskotlin.core.media.LinkPreview
import dev.hermeskotlin.core.settings.RunningSend
import dev.hermeskotlin.core.slash.SlashSuggestion
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject

private val DefaultRunningSend: StateFlow<RunningSend> = MutableStateFlow(RunningSend.Steer).asStateFlow()

/**
 * What the chat's layout ([ChatView]) asks of whatever runs the chat: [ChatViewModel] in the app,
 * sample data in previews.
 */
interface ChatActions {
    /** What's being typed. */
    val composer: TextFieldState

    /**
     * Sends the composer. Mid-turn it goes the way [mode] says (steered in, queued, or sent after a stop),
     * or as [runningSend] says when no mode was picked for this message.
     */
    fun send(mode: RunningSend? = null, hideKeyboard: () -> Unit = {})

    /** What Send does while a reply runs, from Settings. */
    val runningSend: StateFlow<RunningSend> get() = DefaultRunningSend

    /**
     * Sends [text] as a prompt of its own, leaving the composer and its files as they are (the desktop's quick
     * entry). Mid-turn it steers, or queues when Send would stop the reply.
     */
    fun sendPrompt(text: String) {}

    fun reactToReply(key: String, reaction: ReplyReaction) {}

    fun interrupt()

    fun removeAttachment(id: String)

    /** Adds a comment on [anchor]'s selection to the next send; returns its id. */
    fun addComment(source: CommentSource, anchor: SelectionAnchor): Long

    fun removeComment(id: Long)

    /** Asks the agent to explain the selection: at once when nothing else waits to go out, else as a comment. */
    fun explain(source: CommentSource, anchor: SelectionAnchor)

    fun canAskAside(): Boolean = composer.text.isEmpty()

    /** Starts a `/btw` side question about the selection in the composer. */
    fun askAside(source: CommentSource, anchor: SelectionAnchor)

    fun answerConnection(request: ConnectionRequest, name: String?, allow: Boolean, values: Map<String, String>)
    fun answer(request: InputRequest, result: JsonObject)

    fun pickSuggestion(suggestion: SlashSuggestion)

    /** Puts the suggested next message in the composer, to look over and send. */
    fun useSuggestedReply(reply: SuggestedReply) {}

    /** Closes the suggested next message. */
    fun dismissSuggestedReply() {}

    /** Already loaded bytes for the first frame of a gallery returning to the screen. */
    fun cachedMedia(source: String, scope: String? = null): ByteArray? = null

    /** The bytes behind a picture or file in the chat, or null when it can't be had. */
    suspend fun loadMedia(source: String, scope: String? = null): ByteArray?

    /** Fetches a delivered file fresh (never from the in-memory image cache), for Save and Share. */
    suspend fun downloadMedia(source: String): ByteArray? = loadMedia(source)

    /** Webpage metadata and thumbnail, or null when unavailable. */
    suspend fun loadLinkPreview(url: String): LinkPreview? = null

    fun stopSubagent(subagentId: String)

    /**
     * `/undo`: takes the last prompt and its reply off the chat and puts the prompt back in the composer.
     * Does nothing unless prompt [key] is still the last one and the chat [can change][canChangeChat].
     */
    fun editLastPrompt(key: String)

    /** Copies the chat up to message [key] into a new chat (`session.branch`) and opens it, if it [can change][canChangeChat]. */
    fun branchFrom(key: String)

    /** Drops reply [key] and everything after it and sends the prompt it answered again, if the chat [can change][canChangeChat]. */
    fun regenerate(key: String)

    /**
     * Puts prompt [key] in the composer to change it; the next send replaces it and everything after it.
     * What was being typed waits and comes back when the edit is sent or [cancelled][cancelEdit].
     */
    fun startEdit(key: String)

    /**
     * Puts prompt [key], still queued behind the running turn, in the composer to change it; the next send changes it
     * where it waits, cutting nothing. Only where the gateway [offers that][dev.hermeskotlin.core.chat.canEditQueued].
     */
    fun startQueuedEdit(key: String) {}

    fun cancelEdit()

    /** Looks in the transcript again for a prompt whose delivery is unknown. */
    fun checkDelivery(key: String)

    /** Sends an unsettled prompt again (the screen warns first when it may already have arrived). */
    fun resend(key: String)

    fun dismissReactionFollowUp(key: String) {}
    fun dismissFailedSend(message: ChatMessage.User) {}

    /** Takes an unsettled prompt back into the composer to change it. */
    fun editMessage(key: String)

    /** Dismisses the local copy when a standalone thread prompt's delivery could not be confirmed. */
    fun dismissUnconfirmedSend(key: String)

    fun retry()

    /** Loads the page of the conversation before what's shown, as the reader scrolls to the top. */
    fun loadOlder() {}

    /**
     * Runs an action from the goal and loops panel (pause, resume, clear, sub-goal edits) on the open
     * chat. The snapshot it answers with lands in [ChatState.control]; failures show in the sheet.
     */
    fun runControl(action: ControlAction, text: String? = null, index: Int? = null) {}

    fun dismissError()

    /** Hides the gateway notice with [key] (its ×). */
    fun dismissNotice(key: String) {}

    /** Hides the automation strip without stopping the automation. */
    fun dismissControl(control: SessionControl) {}

    /** Hides the last plan without affecting live progress. */
    fun dismissPlan(plan: TodoList) {}

    /** Hides the finished command card the user tapped. */
    fun dismissSideCard(card: ChatMessage.Command) {}

    fun dismissAttachmentError()

    fun skipSpeech()

    /** Sends what the voice chat has heard so far, without waiting for a pause. */
    fun sendVoiceNow() {}

    fun stopVoiceChat()

    /** Turns the microphone off or on in a GPT-Live call. */
    fun toggleVoiceMute() {}

    fun dismissVoiceChatError()

    fun dismissDictationError()

    /** Reads reply [key] aloud with the gateway's voice; [text] is the reply as shown. Another being read stops. */
    fun readAloud(key: String, text: String) {}

    fun stopReading() {}

    fun pauseReading() {}

    fun resumeReading() {}

    fun dismissReadAloudError() {}
}

/**
 * Whether editing the last prompt or branching may run now: on a stored chat, while [connected], with no task
 * writing to it and no command still waiting on its answer (a second `/undo` would take another turn).
 * A `/btw` side question doesn't count; it leaves the transcript alone.
 */
internal fun ChatState.canChangeChat(connected: Boolean): Boolean =
    storedSessionId != null && !running && connected &&
        messages.none { it is ChatMessage.Command && it.running && it.taskId == null }
