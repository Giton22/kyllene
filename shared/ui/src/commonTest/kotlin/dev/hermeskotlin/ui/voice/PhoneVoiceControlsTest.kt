package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.custom.HeadsetAudio
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceRecorder
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.launch
import dev.hermeskotlin.ui.resources.Res
import dev.hermeskotlin.ui.resources.voice_error_headset_lost
import org.jetbrains.compose.resources.getString
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fork behaviour on the phone's real voice paths: the chained chat asking for the earphones' microphone and stopping
 * when they go.
 */
class PhoneVoiceControlsTest {
    private val gateway = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    /** Listens and hears nothing, for good. */
    private class QuietRecorder : VoiceRecorder {
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording = awaitCancellation()
        override fun finish() = Unit
    }

    /** The phone's player: records how the chat asked for its audio, and can lose the earphones. */
    private class EarphonePlayer(private val micUnavailable: Boolean = false) : SpeechPlayer {
        val asked = mutableListOf<Boolean>()
        var lose: (() -> Unit)? = null
        var closed = 0
        /** Told on the first close, before the count goes up. */
        var onFirstClose: () -> Unit = {}
        override suspend fun play(audio: SpokenAudio) = Unit
        override fun chainedChatAudio(talkOver: Boolean, onHeadsetLost: () -> Unit): () -> Unit {
            asked += talkOver
            lose = onHeadsetLost
            return {
                if (closed == 0) onFirstClose()
                closed++
            }
        }

        override fun headsetMicUnavailable() = micUnavailable
    }

    /** The gateway: talk-over off, transcribes "hello", and never answers a reply's speech (Read aloud stays on). */
    private fun audio(talkOver: Boolean = false) = AudioApi(createHttpClient(
        MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/config" -> respond("""{"voice":{"barge_in":$talkOver}}""", HttpStatusCode.OK, json)
                "/api/audio/transcribe" -> respond("""{"ok":true,"transcript":"hello"}""", HttpStatusCode.OK, json)
                "/api/audio/tts-lease" -> respond("""{"ok":true}""", HttpStatusCode.OK, json)
                else -> awaitCancellation()
            }
        },
        PersistentCookiesStorage(InMemoryKeyValueStore()),
    ))

    /** A chat that never connects: the chained chat runs its listens, and nothing is sent. */
    private fun TestScope.offlineSession(): ChatSession {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val http = createHttpClient(MockEngine { error("no REST in this test") }, cookies)
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ -> error("not connecting") }, backgroundScope)
        return ChatSession(gateway, null, null, connection, SessionsApi(http), backgroundScope)
    }

    @Test
    fun aChainedChatAsksForTheEarphonesWithTalkOverOff() = runTest {
        val player = EarphonePlayer()
        val voice = VoiceController(audio(), QuietRecorder(), player, backgroundScope, backgroundScope)
        voice.startChat(offlineSession(), gateway, null)
        voice.chat.first { it.phase == VoicePhase.Listening }

        // Stock asked only with talk-over on; the gateway has it off here, and the chat still asks.
        assertEquals(listOf(false), player.asked)
        voice.stopChat()
        // The close action is safe to call again, and the chat may (End and its own end): closed at least once.
        assertTrue(player.closed >= 1)
    }

    @Test
    fun earphonesThatGoAwayEndTheChatSayingWhy() = runTest {
        val player = EarphonePlayer()
        val voice = VoiceController(audio(), QuietRecorder(), player, backgroundScope, backgroundScope)
        voice.startChat(offlineSession(), gateway, null)
        voice.chat.first { it.phase == VoicePhase.Listening }

        player.lose!!.invoke()

        // The chat ends first, then gets its reason (looked up after its audio closed).
        val ended = voice.chat.first { it.phase == VoicePhase.Off && it.error != null }
        assertTrue(ended.error.orEmpty().isNotEmpty(), "the chat says why it ended")
        // The close action is safe to call again, and the chat may (End and its own end): closed at least once.
        assertTrue(player.closed >= 1)
    }

    @Test
    fun losingTheEarphonesEndsTheChatBeforeItsReasonIsLookedUpAndANewChatThenRuns() = runTest {
        val player = EarphonePlayer()
        val voice = VoiceController(audio(), QuietRecorder(), player, backgroundScope, backgroundScope)
        voice.startChat(offlineSession(), gateway, null)
        voice.chat.first { it.phase == VoicePhase.Listening }
        var errorAtClose: String? = "unset"
        player.onFirstClose = { errorAtClose = voice.chat.value.error }

        player.lose!!.invoke()
        val ended = voice.chat.first { it.phase == VoicePhase.Off && it.error != null }

        // The chat's audio was closed before the (suspending) reason lookup set its error.
        assertNull(errorAtClose)
        assertTrue(ended.error!!.isNotEmpty())
        // A new chat starts and listens as usual, its error line clear.
        voice.startChat(offlineSession(), gateway, null)
        val again = voice.chat.first { it.phase == VoicePhase.Listening }
        assertNull(again.error)
        assertEquals(listOf(false, false), player.asked)
        voice.stopChat()
    }

    @Test
    fun aChainedChatsFirstOffStateAfterTheEarphonesGoAlreadySaysWhy() = runTest {
        val player = EarphonePlayer()
        val voice = VoiceController(audio(), QuietRecorder(), player, backgroundScope, backgroundScope)
        voice.startChat(offlineSession(), gateway, null)
        voice.chat.first { it.phase == VoicePhase.Listening }
        val seen = mutableListOf<VoiceChatState>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) { voice.chat.collect { seen += it } }
        var errorAtClose: String? = "unset"
        player.onFirstClose = { errorAtClose = voice.chat.value.error }

        player.lose!!.invoke()
        voice.chat.first { it.phase == VoicePhase.Off }
        repeat(3) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { kotlinx.coroutines.delay(100) }
            testScheduler.runCurrent()
        }

        // Its audio let go before anything else, then one end that says why.
        assertNull(errorAtClose)
        val reason = runCatching {
            getString(Res.string.voice_error_headset_lost)
        }.getOrNull() ?: "Your earphones disconnected, so the voice chat stopped instead of playing on the phone's speaker."
        val ends = seen.dropWhile { it.phase != VoicePhase.Off }
        assertEquals(reason, ends.first().error, "the first Off already says why")
        assertTrue(ends.all { it.phase == VoicePhase.Off && it.error == reason }, "no state without it after: $ends")
    }

    /**
     * The Android player's policy, without Android: the real [HeadsetAudio.Tracker] decides every route and loss, as
     * `AndroidSpeechPlayer` runs it. It records the routes it would take and whether it stopped what played.
     */
    private class TrackedPlayer(private var ports: HeadsetAudio.Ports) : SpeechPlayer {
        private val tracker = HeadsetAudio.Tracker()
        private val open = mutableMapOf<Any, Pair<Boolean, () -> Unit>>()
        val routes = mutableListOf<HeadsetAudio.Route>()
        var stopped = 0
        override suspend fun play(audio: SpokenAudio) = Unit
        override fun chainedChatAudio(talkOver: Boolean, onHeadsetLost: () -> Unit): () -> Unit {
            val owner = Any()
            open[owner] = talkOver to onHeadsetLost
            reroute()
            return { if (open.remove(owner) != null) reroute() }
        }

        /** The phone's outputs are now [now]: the device callback. */
        fun outputs(now: HeadsetAudio.Ports) {
            ports = now
            reroute()
        }

        private fun reroute() {
            when (val step = tracker.change(open.isNotEmpty(), open.values.any { it.first }, ports)) {
                HeadsetAudio.Step.Silence -> {
                    stopped++
                    tracker.held(HeadsetAudio.Route.Usual)
                    open.values.toList().forEach { it.second() }
                }
                is HeadsetAudio.Step.Use -> {
                    routes += step.route
                    tracker.held(step.route)
                }
            }
        }
    }

    @Test
    fun musicOnlyEarbudsGoneMidChatEndItInsteadOfMovingToTheSpeaker() = runTest {
        val earbuds = HeadsetAudio.Ports(headsetWithMic = false, privateOutput = true, earphonesWithoutUsableMic = true)
        val phoneOnly = HeadsetAudio.Ports(headsetWithMic = false, privateOutput = false, earphonesWithoutUsableMic = false)
        val player = TrackedPlayer(earbuds)
        // Talk-over on: stock would move this chat to speaker call routing once the earbuds go.
        val voice = VoiceController(audio(talkOver = true), QuietRecorder(), player, backgroundScope, backgroundScope)
        voice.startChat(offlineSession(), gateway, null)
        voice.chat.first { it.phase == VoicePhase.Listening }
        assertEquals(listOf(HeadsetAudio.Route.Usual), player.routes)

        player.outputs(phoneOnly)

        // The chat ends first, then gets its reason (looked up after its audio closed).
        val ended = voice.chat.first { it.phase == VoicePhase.Off && it.error != null }
        assertTrue(ended.error.orEmpty().isNotEmpty(), "the chat says why it ended")
        assertEquals(1, player.stopped)
        assertFalse(HeadsetAudio.Route.Speaker in player.routes, "never on the speaker: ${player.routes}")
    }

    @Test
    fun earphonesWhoseMicrophoneCantBeUsedAreSaidAndTheChatGoesOn() = runTest {
        val voice = VoiceController(audio(), QuietRecorder(), EarphonePlayer(micUnavailable = true), backgroundScope, backgroundScope)
        voice.startChat(offlineSession(), gateway, null)

        val listening = voice.chat.first { it.phase == VoicePhase.Listening && it.error != null }

        assertTrue(listening.error!!.isNotEmpty())
        assertEquals(VoicePhase.Listening, voice.chat.value.phase)
        voice.stopChat()
    }
}
