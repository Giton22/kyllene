package dev.hermeskotlin.ui.assistant

import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.voice.DeviceDictation
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceRecorder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class PanelSpeech : DeviceDictation, VoiceRecorder, SpeechPlayer {
    var starts = 0
    var finishes = 0
    var result = CompletableDeferred<String>()
    override fun available() = true
    override suspend fun listen(onPartial: (String) -> Unit, onLevel: (Float) -> Unit): String {
        result = CompletableDeferred()
        starts++
        return result.await()
    }
    override fun finish() {
        finishes++
        result.complete("spoken")
    }
    override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit) =
        error("Only device dictation is expected")
    override suspend fun play(audio: SpokenAudio) = Unit
}

internal class PanelSocket : RpcTransport {
    private val inbound = Channel<String>(Channel.UNLIMITED).apply {
        trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
    }
    override val incoming = inbound.receiveAsFlow()
    var submissions = 0
    var prompt = ""
    @Volatile var pending: String? = null

    override suspend fun send(text: String) {
        val call = Json.parseToJsonElement(text).jsonObject
        val id = call["id"] ?: return
        val result = when (call["method"]?.jsonPrimitive?.content) {
            "session.create" -> """{"session_id":"panel","running":false}"""
            "prompt.submit" -> {
                submissions++
                prompt = call.getValue("params").jsonObject.getValue("text").jsonPrimitive.content
                pending = id.toString()
                return
            }
            else -> "{}"
        }
        inbound.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
    }

    fun answer(refused: Boolean) {
        val id = checkNotNull(pending)
        pending = null
        val body = if (refused) {
            """"error":{"code":4090,"message":"busy","data":{"reason":"MAX_CONCURRENT_SESSIONS"}}"""
        } else {
            """"result":{"status":"started"}"""
        }
        inbound.trySend("""{"jsonrpc":"2.0","id":$id,$body}""").getOrThrow()
    }

    override suspend fun close(code: Short, reason: String) { inbound.close() }
}
