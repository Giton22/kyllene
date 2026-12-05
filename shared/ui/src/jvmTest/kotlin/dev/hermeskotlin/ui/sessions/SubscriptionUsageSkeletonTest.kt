package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.compose.KoinApplication
import org.koin.dsl.module
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class SubscriptionUsageSkeletonTest {
    @Test
    fun openPageRecoversWithoutRetryAndCachedWindowsExpireDespiteRefreshFailure() = runDesktopComposeUiTest {
        val gateway = SavedGateway("https://quota.example", name = "Demo")
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val http = createHttpClient(MockEngine {
            respond("""{"ticket":"T","ttl_seconds":30}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }, cookies)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ready = """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}"""
        class Socket(private val result: String) : RpcTransport {
            val frames = Channel<String>(Channel.UNLIMITED)
            val reads = AtomicInteger()
            override val incoming = frames.receiveAsFlow()
            override suspend fun close(code: Short, reason: String) { frames.close() }
            override suspend fun send(text: String) {
                val call = Json.parseToJsonElement(text).jsonObject
                val id = call["id"] ?: return
                val reply = when {
                    call["method"]?.jsonPrimitive?.content != "model.options" -> "\"result\":{}"
                    reads.incrementAndGet() == 1 -> result
                    else -> """"error":{"code":-32000,"message":"Offline"}"""
                }
                frames.send("""{"jsonrpc":"2.0","id":$id,$reply}""")
            }
        }
        val first = Socket(""""error":{"code":-32000,"message":"Offline"}""")
        val reset = "2099-01-01T00:00:00Z"
        val second = Socket(""""result":{"providers":[{"slug":"demo","name":"Demo quota","usage":{"accounts":[{"label":"Work","state":"ready","windows":[{"label":"Daily","used_percent":25,"resets_at":"$reset"},{"label":"Weekly","used_percent":40}]}]}}]}""")
        val retryOpened = CompletableDeferred<Unit>()
        var attempts = 0
        val connection = GatewayConnection(AuthApi(http, cookies), { _, _ ->
            if (++attempts == 1) first else second.also { retryOpened.complete(Unit) }
        }, scope)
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
            setContent {
                KoinApplication(application = { modules(module { single { GatewayRepository(InMemoryKeyValueStore()) } }) }) {
                    HermesTheme(ColorScheme.Light) { SubscriptionUsagePage(gateway, "work", {}, models, connection, clock) }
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
            val daily = onNodeWithText("75.0% remaining · 25.0% used")
            mainClock.advanceTimeBy(120_000)
            waitUntil(timeoutMillis = 5_000) { second.reads.get() == 2 }
            daily.assertExists()
            mainClock.advanceTimeBy(60_000)
            mainClock.advanceTimeByFrame()
            daily.assertDoesNotExist()
            onNodeWithText("Unavailable").assertExists()
            onNodeWithText("60.0% remaining · 40.0% used").assertExists()
        } finally {
            scope.cancel()
            http.close()
        }
    }

    @Test
    fun loadingMirrorsQuotaTracksWithContentInsets() {
        for (theme in listOf(ColorScheme.Light, ColorScheme.Dark)) {
            runDesktopComposeUiTest(width = 360, height = 780) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f)) {
                        HermesTheme(theme) {
                            SubscriptionUsageView(null, "Demo data · loading", {}, {})
                        }
                    }
                }
                mainClock.advanceTimeBy(240)
                onNodeWithText("Subscription usage").assertExists()
                onNodeWithContentDescription("Loading").assertExists()
                val tracks = onAllNodes(SemanticsMatcher("full-width 6dp quota track") {
                    it.boundsInRoot.height == 6f && it.boundsInRoot.width == 320f
                }, useUnmergedTree = true)
                tracks.assertCountEquals(4)
                tracks.fetchSemanticsNodes().forEach { assertEquals(20f, it.boundsInRoot.left) }
            }
        }
    }
}
