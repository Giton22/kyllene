package dev.hermeskotlin.ui.sessions

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.chat.StoredChat
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SeenStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.threads.ThreadsApi
import dev.hermeskotlin.core.threads.ThreadsRepository
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.hermesTheme
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The open chat's options, and what they ask first, while another chat may open under them. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ChatMenuTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")

    /** The chats deleted on the gateway, each with the profile the call named. */
    private val deleted = mutableListOf<Pair<String, String?>>()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    /** [profile]'s list. Both have the chat "same", as one that was imported from the other's export. */
    private fun listOf(profile: String?): SessionsViewModel {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            when {
                request.url.encodedPath == "/api/sessions" ->
                    respond("""{"sessions":[{"id":"same","title":"Same"},{"id":"other","title":"Other"}],"total":2}""", HttpStatusCode.OK, json)
                request.url.encodedPath.endsWith("/mutation-snapshot") -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, json)
                else -> {
                    if (request.method == HttpMethod.Delete) deleted += request.url.encodedPath.substringAfterLast('/') to request.url.parameters["profile"]
                    respond("{}", HttpStatusCode.OK, json)
                }
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val auth = AuthApi(client, cookies)
        val scope = CoroutineScope(dispatcher)
        val connection = GatewayConnection(auth, { _, _ -> error("not connecting in tests") }, scope)
        val attention = AttentionTracker(connection, ChatHost(connection, SessionsApi(client), scope), ActiveSessions(connection, scope), scope)
        return SessionsViewModel(
            SessionsApi(client), auth, connection, LastChatStore(InMemoryKeyValueStore()), ProfilesApi(client),
            attention, SeenStore(InMemoryKeyValueStore()) { 0.0 }, DraftStore(InMemoryKeyValueStore()), ProjectsApi(connection, client),
            ThreadsRepository(ThreadsApi(connection), SessionsApi(client), ProfilesApi(client)),
        ).also { it.bind(gateway, profile) }
    }

    /** The menu of [chat] of the profile research, changed in that one's list, up to where it asks whether to delete it. */
    private fun askedToDelete(test: SkikoComposeUiTest.(open: (StoredChat, SessionsViewModel) -> Unit) -> Unit) =
        runSkikoComposeUiTest(size = Size(410f, 1000f), density = Density(1f)) {
            var open by mutableStateOf(StoredChat(gateway.gatewayUrl, "research", "same") to listOf("research"))
            var visible by mutableStateOf(true)
            setContent {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                        ChatMenu(
                            visible = visible, chat = open.first, title = "Same", messages = emptyList(),
                            onDismiss = { visible = false }, onRenamed = {}, onDeleted = {},
                            onFiles = {}, onUsage = {}, onProcesses = {}, onCheckpoints = {}, viewModel = open.second,
                        )
                    }
                }
            }
            tapDelete()
            onNode(hasText("Delete chat?")).assertIsDisplayed()
            assertEquals(emptyList(), deleted)
            test { chat, list ->
                open = chat to list
                waitForIdle()
            }
        }

    private fun SkikoComposeUiTest.tapDelete() {
        onNode(hasText("Delete") and hasClickAction()).performClick()
        waitForIdle()
    }

    @Test
    fun aChatIsDeletedInItsOwnProfile() = askedToDelete {
        tapDelete()
        assertEquals(listOf<Pair<String, String?>>("same" to "research"), deleted)
    }

    @Test
    fun whatItAsksGoesWhenAnotherChatOpensMeanwhile() {
        // A notification opens one of the profile in use, which has a chat with the same id as the one asked about.
        for (id in listOf("other", "same")) askedToDelete { open ->
            open(StoredChat(gateway.gatewayUrl, null, id), listOf(null))
            onNode(hasText("Delete chat?")).assertDoesNotExist()
            onNode(hasText("Delete") and hasClickAction()).assertDoesNotExist()
            assertEquals(emptyList(), deleted)
        }
    }
}
