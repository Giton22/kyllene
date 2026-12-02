package dev.hermeskotlin.android.phone

import android.app.Application
import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.SessionWatcher
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.wearlink.WatchScope
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CallMeToolTest {
    @Test
    fun aScopedCallOnlyUsesTheOpenLaunchChatWhenItsProfileMatches() = runTest {
        var launch: String? = "default"
        val memory = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(memory)
        val main = StandardTestDispatcher(testScheduler)
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = main
            addHandler { request ->
                val body = if (request.url.encodedPath == "/api/profiles/active") {
                    launch?.let { """{"current":"$it","active":"other"}""" } ?: "{}"
                } else {
                    """{"session_id":"chat","messages":[]}"""
                }
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        })
        val client = createHttpClient(engine, cookies)
        Dispatchers.setMain(main)
        try {
            val gateway = GatewayRepository(memory)
            val saved = gateway.save(SavedGateway("https://gateway.test"))
            val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> error("No socket expected") }, backgroundScope)
            val host = ChatHost(connection, SessionsApi(client), backgroundScope)
            val active = ActiveSessions(connection, backgroundScope)
            val attention = AttentionTracker(connection, host, active, backgroundScope)
            val watcher = SessionWatcher(connection, host, active, attention, backgroundScope)
            val chats = ChatTargets(host, watcher, gateway, ProfileStore(memory), ProfilesApi(client))
            val notifications = ChatNotifications(RuntimeEnvironment.getApplication())
            val callMe = CallMeTool(notifications, chats)
            val chat = host.open(saved.gatewayUrl, "chat", "Launch chat")

            suspend fun ring(profile: String): String? {
                val owner = WatchScope(saved.gatewayUrl.value, profile)
                val reason = buildJsonObject { put("reason", "Please answer") }
                val call = async { callMe.run(reason, "chat", owner) }
                val ring = notifications.ringing.first { it.isNotEmpty() }.values.single()
                assertEquals(owner, ring.scope)
                assertEquals("chat", ring.storedSessionId)
                notifications.decline(ring.id)
                call.await()
                return ring.title
            }

            chat.state.first { it.historyLoaded }
            assertEquals("Launch chat", ring("default"))
            launch = "work"
            assertEquals(null, ring("default"))
            assertEquals("Launch chat", ring("work"))
            launch = null
            assertEquals(null, ring("default"))
            launch = "custom"
            assertEquals("custom", ring("custom"))
        } finally {
            client.close()
            Dispatchers.resetMain()
        }
    }
}
