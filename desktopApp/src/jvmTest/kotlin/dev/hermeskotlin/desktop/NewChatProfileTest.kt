package dev.hermeskotlin.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.isSelectable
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
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.sessions.AllProfilesGateway
import dev.hermeskotlin.core.sessions.AllProfilesPrefs
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.core.sessions.KnownProfile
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
import dev.hermeskotlin.ui.chat.ChatTarget
import dev.hermeskotlin.ui.di.sharedModules
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

/** Real App/Home on a gateway that answers nothing: whose a new chat is, picked on its greeting. */
@OptIn(ExperimentalTestApi::class)
class NewChatProfileTest {
    @Test
    fun everyNewChatCanBeGivenToAnotherProfileWhateverWasOpenBeforeIt() = runComposeUiTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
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
            })
        }.koin
        val store = ViewModelStore()
        val owner = object : ViewModelStoreOwner, LifecycleOwner {
            override val viewModelStore = store
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val listed = AllProfilesGateway(on = true, profiles = listOf(KnownProfile("default", "Home"), KnownProfile("research", "Research")), launch = "default")
        runBlocking {
            koin.get<GatewayRepository>().save(gateway)
            koin.get<NativeTokens>().set(gateway.gatewayUrl, NativeSession("test", "test", expiresAt = Long.MAX_VALUE))
            koin.get<ChatListPrefsStore>().edit { it.copy(allProfiles = AllProfilesPrefs(byGateway = mapOf(gateway.gatewayUrl.value to listed))) }
        }
        lateinit var app: AppViewModel
        fun open() = (app.route.value as Route.Chat).target
        fun give(from: String, to: String) {
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTextExactly(from) and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            onNode(hasTextExactly(from) and hasClickAction()).performClick()
            waitForIdle()
            onNode(hasTextExactly(to) and isSelectable()).performClick()
        }
        try {
            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides owner) {
                    app = koinViewModel()
                    App()
                }
            }
            waitUntil(timeoutMillis = 10_000) { app.route.value is Route.Chat }
            // After a stored chat of the same profile.
            runOnIdle { app.openOf(ChatTarget(gateway, "s1", "A stored one", profile = "default", launchByName = true)) }
            waitForIdle()
            runOnIdle { app.newChat() }
            give("Home", "Research")
            waitUntil(timeoutMillis = 10_000) { open().profile == "research" }
            // After another new one there, and after the one just given away.
            for ((from, to) in listOf("Research" to "default", "Home" to "research")) {
                runOnIdle { app.newChat() }
                waitForIdle()
                runOnIdle { app.newChat() }
                give(from, if (to == "default") "Home" else "Research")
                waitUntil(timeoutMillis = 10_000) { open().profile == to }
            }
            assertEquals(null, open().storedSessionId)
        } finally {
            try {
                runOnIdle { store.clear() }
            } finally {
                koin.get<ChatHost>().close()
                scope.cancel()
                stopKoin()
                server.stop(0)
            }
        }
    }
}
