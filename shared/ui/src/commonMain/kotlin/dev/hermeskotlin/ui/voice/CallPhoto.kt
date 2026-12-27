package dev.hermeskotlin.ui.voice

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.AttachmentKind
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.OutgoingAttachment
import dev.hermeskotlin.core.chat.SendOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Owned by one call. Never put a camera result in the composer's draft or the next spoken turn. */
class CallPhoto internal constructor(
    private val scope: CoroutineScope,
    private val current: () -> ChatState?,
    private val send: suspend (OutgoingAttachment) -> SendOutcome,
) {
    internal var pending by mutableStateOf<OutgoingAttachment?>(null)
        private set
    internal var sending by mutableStateOf(false)
        private set
    internal var outcome by mutableStateOf<SendOutcome?>(null)
        private set
    internal var error by mutableStateOf<String?>(null)
        private set
    private var origin: Pair<String?, Attachment>? = null

    private fun idle() = current()?.takeUnless { chat ->
        chat.running || chat.inputRequests.isNotEmpty() ||
            chat.messages.any { it is ChatMessage.User && (it.pending || it.queued) }
    }

    private fun stillHere(): Boolean {
        val chat = idle() ?: return false
        val from = origin ?: return false
        return chat.storedSessionId == from.first && chat.attachment == from.second
    }

    internal fun begin(): Boolean {
        if (sending || pending != null) return false
        error = null
        origin = idle()?.let { it.storedSessionId to it.attachment }
        outcome = if (origin == null) SendOutcome.NotSent else null
        return origin != null
    }

    internal fun picked(items: List<OutgoingAttachment>) {
        pending = items.singleOrNull()?.takeIf { it.kind == AttachmentKind.Image && stillHere() }
        if (pending == null) {
            dismiss()
            outcome = SendOutcome.NotSent
        }
    }

    internal fun dismiss() {
        pending = null
        origin = null
    }

    internal fun failed(message: String) {
        dismiss()
        error = message
    }

    internal fun confirm() {
        val photo = pending ?: return
        pending = null
        sending = true
        scope.launch {
            try {
                outcome = if (stillHere()) send(photo) else SendOutcome.NotSent
            } finally {
                origin = null
                sending = false
            }
        }
    }
}
