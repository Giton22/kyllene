package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.sessions.SessionsApi
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
class UsageControllerTest {
    @Test
    fun reopeningDropsAnOlderLoadAndFetchesAgain() = runTest {
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val client = createHttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
            val read = ++reads
            if (read == 1) withContext(NonCancellable) { release.await() }
            respond("""{"input_tokens":$read,"output_tokens":0}""", headers = headersOf("Content-Type", "application/json"))
            }
        }))
        val controller = UsageController(SessionsApi(client), backgroundScope)
        val gateway = SavedGateway("https://gateway.example").gatewayUrl
        controller.load(gateway, "first", "profile-a", null)
        runCurrent()
        controller.load(gateway, "second", "profile-b", null)
        runCurrent()
        assertEquals(2, reads)
        val fresh = controller.state.value
        assertFalse(fresh.loading)
        assertEquals(2L, fresh.totals?.inputTokens)
        release.complete(Unit)
        runCurrent()
        assertEquals(fresh, controller.state.value)
        controller.load(gateway, "second", "profile-b", null)
        runCurrent()
        assertEquals(3, reads)
        client.close()
    }
}
