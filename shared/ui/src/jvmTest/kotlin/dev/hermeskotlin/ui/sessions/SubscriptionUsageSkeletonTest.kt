package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.rpc.TransportClosedException
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.designsystem.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class SubscriptionUsageSkeletonTest {
    @Test
    fun expirySurvivesFailedAndStalePollsAndReopeningReloads() = runDesktopComposeUiTest {
        val gateway = SavedGateway("https://quota.example", name = "Demo")
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val http = createHttpClient(MockEngine {
            respond("""{"ticket":"T","ttl_seconds":30}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }, cookies)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ready = """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}"""
        val cancelled = CompletableDeferred<Unit>()
        val offline = """"error":{"code":-32000,"message":"Offline"}"""
        class Socket(private val replyTo: suspend (Int) -> String) : RpcTransport {
            val frames = Channel<String>(Channel.UNLIMITED)
            val reads = AtomicInteger()
            override val incoming = frames.receiveAsFlow()
            override suspend fun close(code: Short, reason: String) { frames.close() }
            override suspend fun send(text: String) {
                val call = Json.parseToJsonElement(text).jsonObject
                val id = call["id"] ?: return
                val reply = if (call["method"]?.jsonPrimitive?.content == "model.options") replyTo(reads.incrementAndGet()) else "\"result\":{}"
                frames.send("""{"jsonrpc":"2.0","id":$id,$reply}""")
            }
        }
        val first = Socket { offline }
        val reset = "2099-01-01T00:00:00Z"
        val second = Socket { read ->
            if (read == 2) offline else {
                if (read == 4) try { awaitCancellation() } finally { cancelled.complete(Unit) }
                val deadline = if (read == 1) reset else "2000-01-01T00:00:00Z"
                val daily = """{"label":"Daily","used_percent":25,"resets_at":"$deadline"}"""
                """"result":{"providers":[{"slug":"plain","usage":{"windows":[$daily]}},
                    {"slug":"demo","name":"Demo quota","usage":{"accounts":[{"label":"Work","state":"ready","windows":[$daily,{"label":"Weekly","used_percent":${if (read == 1) 40 else if (read == 3) 50 else 55}}]}]}}]}""".replace("\n", "")
            }
        }
        val retryOpened = CompletableDeferred<Unit>()
        var attempts = 0
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ ->
            if (++attempts == 1) first else second.also { retryOpened.complete(Unit) }
        }, scope)
        val koin = koinApplication { modules(module { single { GatewayRepository(InMemoryKeyValueStore()) } }) }
        try {
            val models = ModelsApi(connection)
            connection.start(gateway.gatewayUrl)
            first.frames.trySend(ready).getOrThrow()
            runBlocking { withTimeout(5_000) { connection.state.first { it is ConnectionState.Connected } } }
            mainClock.autoAdvance = false
            val start = Instant.parse(reset).toEpochMilliseconds() - 180_000
            val clock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(start + mainClock.currentTime)
            }
            fun waitForText(text: String) = waitUntil(text, 5_000) {
                mainClock.advanceTimeByFrame()
                onAllNodesWithText(text).fetchSemanticsNodes().size == 1
            }
            var visible by mutableStateOf(true)
            setContent {
                KoinIsolatedContext(koin) {
                    HermesTheme(ColorScheme.Light) { SubscriptionUsagePage(gateway, "work", visible, {}, models, connection, clock) }
                }
            }
            waitForText("Offline")
            first.frames.close(TransportClosedException(1006, null))
            waitUntil(timeoutMillis = 5_000) { retryOpened.isCompleted }
            onNodeWithText("Couldn’t load").assertExists()
            second.frames.trySend(ready).getOrThrow()
            waitForText("Demo quota")
            onNodeWithText("Couldn’t load").assertDoesNotExist()
            assertEquals(1, second.reads.get())
            val daily = onAllNodesWithText("75.0% remaining · 25.0% used")
            val unavailable = onAllNodesWithText("Unavailable")
            mainClock.advanceTimeBy(120_000)
            waitUntil(timeoutMillis = 5_000) { second.reads.get() == 2 }
            daily.assertCountEquals(2)
            mainClock.advanceTimeBy(60_000)
            mainClock.advanceTimeByFrame()
            daily.assertCountEquals(0)
            unavailable.assertCountEquals(2)
            onNodeWithText("60.0% remaining · 40.0% used").assertExists()
            mainClock.advanceTimeBy(60_000)
            waitForText("50.0% remaining · 50.0% used")
            daily.assertCountEquals(0)
            unavailable.assertCountEquals(2)
            mainClock.advanceTimeBy(120_000)
            waitUntil(timeoutMillis = 5_000) { second.reads.get() == 4 }
            runOnIdle { visible = false }
            mainClock.advanceTimeBy(240_000)
            waitUntil(timeoutMillis = 5_000) { cancelled.isCompleted }
            assertEquals(4, second.reads.get())
            runOnIdle { visible = true }
            waitForText("45.0% remaining · 55.0% used")
        } finally {
            scope.cancel()
            http.close()
            koin.close()
        }
    }
}
