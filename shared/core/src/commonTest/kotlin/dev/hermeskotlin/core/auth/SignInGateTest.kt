package dev.hermeskotlin.core.auth

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A live call's request made for one sign-in goes with that sign-in's credentials or not at all: a sign-in waits for
 * one already going out, and one made for a sign-in that has since changed isn't sent.
 */
class SignInGateTest {
    private val gateway = GatewayUrl.parse("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun aSignInWaitsForALiveRequestAlreadyGoingOutAndOneForAnOldSignInIsntSent() = runTest {
        val seen = mutableListOf<String>()
        val inFlight = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = createHttpClient(
            MockEngine { request ->
                seen += request.url.encodedPath
                if (request.url.encodedPath == "/api/audio/voice-live/session") {
                    inFlight.complete(Unit)
                    release.await()
                    respond("""{"ok":true,"transport":{"type":"webrtc","sdp":"v=0 answer\r\n"}}""", HttpStatusCode.OK, json)
                } else {
                    respond("""{"ok":true}""", HttpStatusCode.OK, json)
                }
            },
            PersistentCookiesStorage(InMemoryKeyValueStore()),
        )
        val auth = AuthApi(client, PersistentCookiesStorage(InMemoryKeyValueStore()))
        val audio = AudioApi(client)
        val signIn = SignInGate.holding { it }

        val call = launch { audio.startVoiceLive(gateway, "v=0 offer", emptyList(), null, authority = signIn) }
        inFlight.await()
        val signingIn = launch { auth.signIn(gateway, "password", "b", "synthetic") }
        testScheduler.runCurrent()
        assertEquals(listOf("/api/audio/voice-live/session"), seen, "the sign-in waits for the request going out")
        release.complete(Unit)
        call.join()
        signingIn.join()
        assertEquals(listOf("/api/audio/voice-live/session", "/auth/password-login"), seen)

        // Made for the sign-in before: not sent.
        assertEquals(ApiResult.SessionExpired, audio.startVoiceLive(gateway, "v=0 offer", emptyList(), null, authority = signIn))
        assertEquals(2, seen.size)
        // For the sign-in now, and with none given (nothing kept to bind): sent.
        release.complete(Unit)
        assertTrue(audio.startVoiceLive(gateway, "v=0 offer", emptyList(), null, authority = SignInGate.holding { it }) is ApiResult.Success)
        assertTrue(audio.startVoiceLive(gateway, "v=0 offer", emptyList(), null) is ApiResult.Success)
        assertEquals(4, seen.size)
    }
}
