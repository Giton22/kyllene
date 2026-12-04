package dev.hermeskotlin.desktop

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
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
 * Text typed and sent from the composer before a live call is up: the call doesn't open, and says why. Two moments,
 * each held open by the test: while the chat still asks the gateway whether it can call live, and while the call
 * connects. And a draft typed but not sent leaves a call on. The app's real graph (sharedModules, desktopModule) and
 * App/Home routing, with an in-memory account and a call that owns no audio or provider connection, as in
 * SessionTextEndsCallTest.
 */
@OptIn(ExperimentalTestApi::class)
class SessionTextEndsPendingCallTest {
    /** Sent while the gateway hasn't said yet whether it can call live: no call is made. */
    @Test fun textSentWhileCheckingForALiveCallStartsNoCall() = withChat(holdStatus = true) { h ->
        runOnIdle { h.chat.startVoiceChat() }
        assertTrue(h.statusAsked.await(10, TimeUnit.SECONDS), "The chat asks whether it can call live")
        waitForIdle()
        assertEquals(VoicePhase.Connecting, h.chat.voice.chat.value.phase)
        assertNull(h.calls.tryReceive().getOrNull(), "No call yet while the status is held")

        runOnIdle { h.sendTyped() }
        h.releaseStatus.countDown()

        waitUntil(timeoutMillis = 10_000) { h.chat.voice.chat.value.phase == VoicePhase.Off }
        waitForIdle()
        assertNull(h.calls.tryReceive().getOrNull(), "No call is made after text was sent")
        assertFalse(h.chat.voice.chat.value.live)
        assertNotNull(h.chat.voice.chat.value.error, "A call stopped by text says why")
    }

    /** Sent while the call connects: it stops connecting, so it never opens, and closes once. */
    @Test fun textSentWhileTheCallConnectsStopsIt() = withChat(holdConnect = true) { h ->
        runOnIdle { h.chat.startVoiceChat() }
        val call = nextCall(h)
        waitUntil(timeoutMillis = 10_000) { call.job != null }
        waitForIdle()
        assertEquals(VoicePhase.Connecting, h.chat.voice.chat.value.phase)
        assertTrue(h.chat.voice.chat.value.live)

        runOnIdle { h.sendTyped() }

        // Connecting is never let go here: only the text can end it.
        waitUntil(timeoutMillis = 10_000) { call.closes.get() > 0 && checkNotNull(call.job).isCompleted }
        waitUntil(timeoutMillis = 10_000) { h.chat.voice.chat.value.phase == VoicePhase.Off }
        waitForIdle()
        assertFalse(call.opened, "The call never opened")
        assertEquals(1, call.closes.get())
        assertFalse(h.chat.voice.chat.value.live)
        assertNotNull(h.chat.voice.chat.value.error, "A call stopped by text says why")
        assertNull(h.calls.tryReceive().getOrNull(), "No new call was started by the text")
    }

    /** A draft typed in the composer and not sent leaves the call on; sending it then ends the call. */
    @Test fun aDraftNotSentLeavesTheCallOn() = withChat { h ->
        runOnIdle { h.chat.startVoiceChat() }
        val call = nextCall(h)
        waitUntil(timeoutMillis = 10_000) { call.opened && h.chat.voice.chat.value.phase == VoicePhase.Listening }

        runOnIdle { h.chat.composer.setTextAndPlaceCursorAtEnd(DRAFT) }
        waitForIdle()
        Thread.sleep(1_000)
        waitForIdle()
        assertEquals(0, call.closes.get(), "A draft doesn't end the call")
        assertTrue(checkNotNull(call.job).isActive)
        assertTrue(h.chat.voice.chat.value.live)
        assertEquals(VoicePhase.Listening, h.chat.voice.chat.value.phase)
        assertEquals(DRAFT, h.chat.composer.text.toString())

        runOnIdle { h.chat.send(null) }
        waitUntil(timeoutMillis = 10_000) { call.closes.get() > 0 && h.chat.voice.chat.value.phase == VoicePhase.Off }
        waitForIdle()
        assertEquals(1, call.closes.get())
    }

    private class Harness(val chat: ChatViewModel, val calls: Channel<OwnedCall>, val statusAsked: CountDownLatch, val releaseStatus: CountDownLatch) {
        /** A message typed in the composer and sent, as its Send does. */
        fun sendTyped() {
            chat.composer.setTextAndPlaceCursorAtEnd(DRAFT)
            chat.send(null)
        }
    }

    /** The call the chat made, once it's made. */
    private fun ComposeUiTest.nextCall(h: Harness): OwnedCall {
        var call: OwnedCall? = null
        waitUntil(timeoutMillis = 10_000) {
            if (call == null) call = h.calls.tryReceive().getOrNull()
            call != null
        }
        return checkNotNull(call)
    }

    private fun withChat(holdStatus: Boolean = false, holdConnect: Boolean = false, body: ComposeUiTest.(Harness) -> Unit) = runComposeUiTest {
        val statusAsked = CountDownLatch(1)
        val releaseStatus = CountDownLatch(if (holdStatus) 1 else 0)
        val pool = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/") { exchange ->
                val status = exchange.requestURI.path == "/api/audio/voice-live/status"
                if (status) {
                    statusAsked.countDown()
                    releaseStatus.await(20, TimeUnit.SECONDS)
                }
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
                single { LiveCalls { OwnedCall(holdConnect).also { calls.trySend(it) } } }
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
            this.body(Harness(chat, calls, statusAsked, releaseStatus))
        } finally {
            try {
                releaseStatus.countDown()
                runOnIdle {
                    if (initialized) chat.voice.stopAll()
                    store.clear()
                }
            } finally {
                koin.get<ChatHost>().close()
                scope.cancel()
                stopKoin()
                server.stop(0)
                pool.shutdownNow()
            }
        }
    }

    private class OwnedCall(hold: Boolean) : LiveCall {
        override val events = Channel<String>(Channel.UNLIMITED)
        val closes = AtomicInteger()
        @Volatile var job: Job? = null
        /** Connected: from here the call would have the microphone. */
        @Volatile var opened = false
        private val connecting = CompletableDeferred<Unit>().apply { if (!hold) complete(Unit) }
        override suspend fun connect(answer: suspend (String) -> String) {
            job = currentCoroutineContext().job
            connecting.await()
            opened = true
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

    private companion object {
        const val DRAFT = "Never mind, I'll type it"
    }
}
