package dev.hermeskotlin.ui.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Voice phases that leave the microphone and the speaker free: no chat, or Talk waiting at Ready. */
internal val IDLE_PHASES = setOf(VoicePhase.Off, VoicePhase.Ready)

/**
 * Whether any voice on the phone has the microphone or the speaker (chats, dictation and Read aloud alike), for
 * [LatestVoiceReplies], which reads only while none does and stops when one takes it. Told, never asked: each
 * [VoiceController] reports its own.
 */
internal object VoiceMedia {
    private val owners = MutableStateFlow<Set<Any>>(emptySet())
    private val _busy = MutableStateFlow(false)

    /** True while one does, as each changes. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun report(owner: Any, busy: Boolean) {
        owners.update { if (busy) it + owner else it - owner }
        _busy.value = owners.value.isNotEmpty()
    }
}
