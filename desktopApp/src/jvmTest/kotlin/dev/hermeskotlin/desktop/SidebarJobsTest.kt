package dev.hermeskotlin.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.sun.net.httpserver.HttpServer
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.settings.InMemoryBlobFile
import dev.hermeskotlin.core.settings.WallpaperStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.core.voice.NoSpeechPlayer
import dev.hermeskotlin.core.voice.NoVoiceRecorder
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.ui.App
import dev.hermeskotlin.ui.AppViewModel
import dev.hermeskotlin.ui.Route
import dev.hermeskotlin.ui.di.sharedModules
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

/**
 * The real App and its sidebar, which counts the bots with a failing routine on its Bots tab. A new connection reads
 * the jobs at once when something shows them, so these don't wait for the minute's read.
 */
@OptIn(ExperimentalTestApi::class)
class SidebarJobsTest {
    private val reads = AtomicInteger()
    @Volatile private var jobs = """[{"id":"r","name":"[bot:scribe] Brief","profile":"scribe","last_status":"error","last_error":"No model"}]"""

    @Test fun onHubTheCountOnTheBotsTabStaysRight() = withApp { _, reconnect ->
        onNode(hasContentDescription("Hub") and hasClickAction()).performClick()
        waitForIdle()
        assertEquals(1, onAllNodes(failing).fetchSemanticsNodes().size)

        jobs = "[]"
        reconnect()
        waitUntil(timeoutMillis = 10_000) { onAllNodes(failing).fetchSemanticsNodes().isEmpty() }
        assertTrue(onAllNodes(hasContentDescription("Bots")).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun whileAGatewayIsAddedNoJobsAreRead() = withApp { app, reconnect ->
        runOnIdle { app.addGateway() }
        waitUntil(timeoutMillis = 10_000) { app.route.value is Route.Connect && onAllNodes(failing).fetchSemanticsNodes().isEmpty() }
        waitForIdle()
        val before = reads.get()
        reconnect()
        Thread.sleep(2_000)
        waitForIdle()
        assertEquals(before, reads.get())

        // Back on the chats, what was missed is read.
        jobs = "[]"
        runOnIdle { app.cancelAddGateway() }
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasContentDescription("Bots")).fetchSemanticsNodes().isNotEmpty() }
    }

    private val failing = hasContentDescription("Bots, 1")

    private fun withApp(block: ComposeUiTest.(AppViewModel, reconnect: () -> Unit) -> Unit) = runComposeUiTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val body = when (exchange.requestURI.path) {
                    "/api/auth/ws-ticket" -> """{"ticket":"T","ttl_seconds":30}"""
                    "/api/cron/jobs" -> jobs.also { reads.incrementAndGet() }
                    "/api/sessions" -> """{"sessions":[]}"""
                    else -> "{}"
                }
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
        val gateway = SavedGateway("http://127.0.0.1:${server.address.port}")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val koin = startKoin {
            modules(sharedModules + desktopModule + module {
                single<KeyValueStore> { InMemoryKeyValueStore() }
                single { scope }
                single { OfflineCache(InMemoryOfflineDao(), PlainSealer) { 0L } }
                single { WallpaperStore(InMemoryBlobFile(), scope) }
                single<VoiceRecorder> { NoVoiceRecorder }
                single<SpeechPlayer> { NoSpeechPlayer }
                single { GatewayConnection(get(), { _, _ -> Socket() }, scope) }
            })
        }.koin
        val store = ViewModelStore()
        val owner = object : ViewModelStoreOwner, LifecycleOwner {
            override val viewModelStore = store
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        lateinit var app: AppViewModel
        var shown by mutableStateOf(true)
        try {
            runBlocking {
                koin.get<GatewayRepository>().save(gateway)
                koin.get<NativeTokens>().set(gateway.gatewayUrl, NativeSession("access", "refresh", 4_000_000_000L))
            }
            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides owner) {
                    app = koinViewModel()
                    if (shown) App()
                }
            }
            waitUntil(timeoutMillis = 15_000) { onAllNodes(failing).fetchSemanticsNodes().isNotEmpty() }
            val connection = koin.get<GatewayConnection>()
            block(app) {
                runOnIdle { connection.stop() }
                waitForIdle()
                runOnIdle { connection.start(gateway.gatewayUrl) }
                waitUntil(timeoutMillis = 10_000) { connection.isConnectedTo(gateway.gatewayUrl.value) }
            }
        } finally {
            try {
                runOnIdle {
                    shown = false
                    store.clear()
                }
            } finally {
                koin.get<ChatHost>().close()
                scope.cancel()
                stopKoin()
                server.stop(0)
            }
        }
    }

    /** A gateway with one bot, `scribe`. */
    private class Socket : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        }
        override val incoming = inbound.receiveAsFlow()

        // Told apart as text: this module's tests have no JSON library.
        override suspend fun send(text: String) {
            val id = text.substringAfter("\"id\":\"").substringBefore('"')
            val result = when (text.substringAfter("\"method\":\"").substringBefore('"')) {
                "profiles.list" -> """{"profiles":[{"name":"default","is_default":true},{"name":"scribe"}],"bot_mode_protocol":true}"""
                "session.list" -> """{"sessions":[]}"""
                "setup.runtime_check" -> """{"ok":true}"""
                else -> "{}"
            }
            inbound.trySend("""{"jsonrpc":"2.0","id":"$id","result":$result}""")
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }
}
