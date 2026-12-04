package dev.hermeskotlin.desktop

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.sun.net.httpserver.HttpServer
import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.settings.InMemoryBlobFile
import dev.hermeskotlin.core.settings.WallpaperStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.core.voice.LiveCall
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.NoSpeechPlayer
import dev.hermeskotlin.core.voice.NoVoiceRecorder
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.VoiceRecorder
import dev.hermeskotlin.ui.App
import dev.hermeskotlin.ui.AppViewModel
import dev.hermeskotlin.ui.Route
import dev.hermeskotlin.ui.chat.ChatViewModel
import dev.hermeskotlin.ui.di.sharedModules
import dev.hermeskotlin.ui.voice.VoicePhase
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

/**
 * Text sent in a chat while its live call is on hangs the call up, saying why. The app's real graph
 * (sharedModules, desktopModule) and App/Home routing, with an in-memory account and a call that owns no audio or
 * provider connection, as in SessionVoiceTest.
 */
@OptIn(ExperimentalTestApi::class)
class SessionTextEndsCallTest {
    /** A message typed in the composer and sent. */
    @Test fun sendingTypedTextEndsTheLiveCall() = textEndsCall { chat ->
        chat.composer.setTextAndPlaceCursorAtEnd("Never mind, I'll type it")
        chat.send(null)
    }

    /** A prompt picked and sent. */
    @Test fun sendingAPromptEndsTheLiveCall() = textEndsCall { chat -> chat.sendPrompt("Never mind, I'll type it") }

    private fun textEndsCall(sendText: (ChatViewModel) -> Unit) = runComposeUiTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val status = exchange.requestURI.path == "/api/audio/voice-live/status"
                val body = if (status) """{"mode":"gpt-live","available":true}""" else "{}"
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(if (status) 200 else 503, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
        val gateway = SavedGateway("http://127.0.0.1:${server.address.port}")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val calls = Channel<OwnedCall>(Channel.UNLIMITED)
        val koin = startKoin {
            modules(sharedModules + desktopModule + module {
                single<KeyValueStore> { InMemoryKeyValueStore() }
                single { scope }
                single { OfflineCache(InMemoryOfflineDao(), PlainSealer) { 0L } }
                single { WallpaperStore(InMemoryBlobFile(), scope) }
                single<VoiceRecorder> { NoVoiceRecorder }
                single<SpeechPlayer> { NoSpeechPlayer }
                single { LiveCalls { OwnedCall().also { calls.trySend(it) } } }
            })
        }.koin
        val store = ViewModelStore()
        val owner = object : ViewModelStoreOwner, LifecycleOwner {
            override val viewModelStore = store
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        lateinit var app: AppViewModel
        lateinit var chat: ChatViewModel
        var initialized = false
        try {
            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides owner) {
                    app = koinViewModel()
                    chat = koinViewModel()
                    initialized = true
                    App(onSessionEnded = {})
                }
            }
            waitUntil(timeoutMillis = 10_000) { initialized && app.route.value !is Route.Loading }
            runOnIdle { app.onSignedIn(gateway) }
            waitUntil(timeoutMillis = 10_000) { app.route.value is Route.Chat && koin.get<ChatHost>().session.value != null }
            runOnIdle { chat.startVoiceChat() }
            var call: OwnedCall? = null
            waitUntil(timeoutMillis = 10_000) {
                if (call == null) call = calls.tryReceive().getOrNull()
                call?.job != null
            }
            val owned = checkNotNull(call)
            waitUntil(timeoutMillis = 10_000) { chat.voice.chat.value.phase == VoicePhase.Listening }
            waitForIdle()
            // Before: the call is on and listening.
            assertEquals(0, owned.closes.get())
            assertTrue(checkNotNull(owned.job).isActive)
            assertTrue(chat.voice.chat.value.live)
            assertEquals(VoicePhase.Listening, chat.voice.chat.value.phase)

            runOnIdle { sendText(chat) }

            // After: the call is hung up once, the panel is off, and it says why.
            waitUntil(timeoutMillis = 10_000) { owned.closes.get() > 0 && checkNotNull(owned.job).isCompleted }
            waitUntil(timeoutMillis = 10_000) { chat.voice.chat.value.phase == VoicePhase.Off }
            waitForIdle()
            assertEquals(1, owned.closes.get())
            assertFalse(chat.voice.chat.value.live)
            assertNotNull(chat.voice.chat.value.error, "A call ended by text says why")
            // No new call was started by the text.
            assertEquals(null, calls.tryReceive().getOrNull())
        } finally {
            try {
                runOnIdle {
                    if (initialized) chat.voice.stopAll()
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

    private class OwnedCall : LiveCall {
        override val events = Channel<String>(Channel.UNLIMITED)
        val closes = AtomicInteger()
        @Volatile var job: Job? = null
        override suspend fun connect(answer: suspend (String) -> String) {
            job = currentCoroutineContext().job
            events.send("""{"type":"session.started"}""")
        }
        override fun send(event: String) = true
        override fun speaking() = false
        override fun micLevel() = 0f
        override fun setMuted(muted: Boolean) = Unit
        override fun close() {
            closes.incrementAndGet()
            events.cancel()
        }
    }
}
