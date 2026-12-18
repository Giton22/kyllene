package dev.hermeskotlin.ui.assistant

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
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
import io.ktor.http.Cookie
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame

class AssistantPanelModelTest {

    private val home = SavedGateway("http://100.64.0.1:9119")
    private val work = SavedGateway("https://hermes.work.example")

    private val store = InMemoryKeyValueStore()
    private val cookies = PersistentCookiesStorage(store)
    private val gateways = GatewayRepository(store)

    // The connection waits on its ticket for good (a retry loop would keep the test clock busy, so a missed
    // chat would hang instead of time out); every other call fails.
    private val client = createHttpClient(
        MockEngine { request ->
            if (request.url.encodedPath.endsWith("ws-ticket")) awaitCancellation()
            respond("", HttpStatusCode.ServiceUnavailable)
        },
        cookies,
    )
    private val auth = AuthApi(client, cookies)

    private object Silent : VoiceRecorder, SpeechPlayer {
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit) =
            Recording(byteArrayOf(), "audio/wav", false)

        override fun finish() = Unit

        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private fun TestScope.model(): AssistantPanelModel {
        val connection = GatewayConnection(auth, openSocket = { _, _ -> error("no socket in tests") }, scope = backgroundScope)
        return AssistantPanelModel(
            gateways, auth, ProfileStore(store), connection, SessionsApi(client), AudioApi(client), Silent, Silent, backgroundScope,
        )
    }

    private suspend fun signedIn(gateway: SavedGateway) =
        cookies.addCookie(Url(gateway.url + "/"), Cookie("hermes_session_at", "token", path = "/"))

    @Test
    fun aCallUpAfterHeraldSwitchedGatewaysStartsTheChatOnTheNewOne() = runTest {
        gateways.save(home)
        signedIn(home)
        gateways.save(work)
        signedIn(work)
        gateways.select(home.url)
        val model = model()
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }

        // Herald switches to the other gateway while the panel is hidden, then the user calls it up again.
        gateways.select(work.url)
        model.begin(expectText = false, expectScreenshot = false)

        val next = model.session.first { it != null && it !== first }
        assertNotNull(next)
        assertNotSame(first, next)
        model.close()
    }

    @Test
    fun aCallUpOnTheSameGatewayKeepsAnUnusedChat() = runTest {
        gateways.save(home)
        signedIn(home)
        val model = model()
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }

        model.begin(expectText = false, expectScreenshot = false)

        assertEquals(first, model.session.value)
        model.close()
    }

    /** Dictation is over, the turn hasn't started: the question waits on the screenshot and is still on its way. */
    @Test
    fun aQuestionWaitingOnTheScreenshotIsOnItsWay() = runTest {
        gateways.save(home)
        signedIn(home)
        val model = model()
        model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }
        model.begin(expectText = false, expectScreenshot = true)
        model.setIncludeScreen(true)
        model.composer.setTextAndPlaceCursorAtEnd("What's this?")

        model.send()
        runCurrent()
        assertEquals(1, model.sending.value)
        advanceTimeBy(1_000)
        assertEquals(1, model.sending.value, "still waiting on the screenshot")
        // The screenshot never comes: the question goes without it (here it can't: no socket) and is on its way no longer.
        advanceTimeBy(2_000)
        model.sending.first { it == 0 }
        model.close()
    }

    @Test
    fun aSendThatCantGoLeavesTheComposerAsTyped() = runTest {
        val model = model()
        // No gateway, so no chat to send to: the empty item Enter left stays until the send goes ahead.
        model.composer.setTextAndPlaceCursorAtEnd("- milk\n- ")
        model.send()
        assertEquals("- milk\n- ", model.composer.text.toString())
        model.close()
    }
}
