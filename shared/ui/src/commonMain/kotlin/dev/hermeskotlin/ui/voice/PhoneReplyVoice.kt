package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.custom.PhoneReplyOutput
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * The phone reading aloud a reply the watch asked for, through the chained chat's route
 * ([SpeechPlayer.chainedChatAudio]): earphones that go away stop it, and it never moves on to the phone's speaker;
 * picked for its earphones, it plays only if they're still there once that route is open. A voice chat or Talk
 * starting on the phone stops it ([VoiceChats.endOthers]), and none is on when it starts.
 */
class PhoneReplyVoice(private val player: SpeechPlayer) : PhoneReplyOutput {
    override fun earphones(): Boolean = player.earphonesConnected()

    override fun free(): Boolean = !VoiceChats.on

    override suspend fun play(earphonesOnly: Boolean, next: suspend (index: Int) -> SpokenAudio?): Boolean {
        if (!free()) return false
        var started = true
        coroutineScope {
            var reading: Job? = null
            var lost = false
            // A voice chat that starts now has the phone's voice: this reading stops for it.
            val unquiet = VoiceChats.quietWith(this@PhoneReplyVoice) {
                lost = true
                reading?.cancel()
            }
            // The route first, so the first clip already plays through it. Earphones gone: what played has stopped
            // already, and nothing more plays.
            val close = player.chainedChatAudio(false) {
                lost = true
                reading?.cancel()
            }
            try {
                // Picked for its earphones, which went in the meantime: the route has no private output to watch, so
                // the phone's speaker would play it. Nothing plays.
                if (earphonesOnly && !player.earphonesConnected()) {
                    started = false
                    return@coroutineScope
                }
                if (lost) return@coroutineScope
                val job = launch {
                    var index = 0
                    while (true) player.play(next(index++) ?: break)
                }
                reading = job
                if (lost) job.cancel()
                job.join()
            } finally {
                close()
                unquiet()
            }
        }
        return started
    }
}
