package dev.hermeskotlin.android.notify

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.hermeskotlin.android.wear.WearCompanion
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatOrigin
import dev.hermeskotlin.core.chat.SessionWatcher
import dev.hermeskotlin.core.chat.StoredChat
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LiveUpdateNotifierTest {

    private val app = RuntimeEnvironment.getApplication()
    private val url = GatewayUrl.parse("https://fixture.test")
    private lateinit var bots: BotNotifier

    /** A gateway with one chat running: its launch profile's on the session authority, another's on an older one. */
    private class Gateway(private val scope: CoroutineScope, authority: Boolean) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":$authority}}}""")
        }
        override val incoming: Flow<String> = inbound.receiveAsFlow()

        override suspend fun send(text: String) {
            val frame = Json.parseToJsonElement(text).jsonObject
            val id = frame["id"] ?: return
            val result = when (frame["method"]?.jsonPrimitive?.content) {
                "session.active_list" -> """{"sessions":[{"id":"chat","session_key":"chat","status":"working","title":"Report"}]}"""
                "session.resume" -> """{"session_id":"chat","running":true,"open_requests":[],"info":{"profile_name":"default"}}"""
                "session.status" -> """{"output":"Path: ~/.hermes/profiles/work"}"""
                else -> "{}"
            }
            scope.launch { inbound.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""") }
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    private object NoWear : WearCompanion {
        override val ringer: ChatNotifications.AlsoRings? = null
        override fun start() = Unit
        override suspend fun publishCallDisplay(gateway: String?, target: CallTarget?, picture: ByteArray?, pictureKnown: Boolean) = Unit
    }

    /**
     * Leaves a phone with Live Updates on, connected to a gateway where a chat runs, and returns what attaches to that chat.
     * With [rosterKnown] it goes by the gateway's profiles as last kept.
     */
    private suspend fun TestScope.leave(authority: Boolean, rosterKnown: Boolean = true): SessionWatcher {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val http = MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(http), cookies)
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> Gateway(backgroundScope, authority) }, backgroundScope)
        connection.start(url)
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.settings.filterNotNull().first()
        settings.update { it.copy(notifyReplies = true, pushAnywhere = true, liveUpdates = true) }
        val visibility = AppVisibility(app)
        val notifications = ChatNotifications(app)
        val sessions = SessionsApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val active = ActiveSessions(connection, backgroundScope)
        val attention = AttentionTracker(connection, host, active, backgroundScope)
        val watcher = SessionWatcher(connection, host, active, attention, backgroundScope)
        // The roster as it was last kept, which is what it goes by until the gateway answers.
        app.getSharedPreferences("bot_roster", Context.MODE_PRIVATE).edit().putString("roster", """[{"name":"default"},{"name":"work"}]""").commit()
        bots = BotNotifier(app, BotsApi(connection), connection, visibility, host, sessions, GatewayRepository(InMemoryKeyValueStore()), settings, notifications, NoWear)
        if (rosterKnown) bots.knownBot("work")

        val notifier = LiveUpdateNotifier(settings, connection, active, attention, watcher, visibility, notifications, bots)
        // It starts on Android 16 alone, and is told there as any notification is on the older one the tests run on.
        val sdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 36)
        notifier.start(backgroundScope)
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        attention.liveAttention.first { it.running["chat"] == true }
        runCurrent()
        return watcher
    }

    /** What a tap on the Live Update or any of its buttons starts. */
    private fun starts(): List<Intent> {
        val live = app.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
        return (live.actions.map { it.actionIntent } + live.contentIntent).map { shadowOf(it).savedIntent }
    }

    /** Whose chat that opens. */
    private fun opens(): List<ChatOrigin?> = starts().map(ChatNotifications::originIn).distinct()

    @Test
    fun itOpensTheChatInItsProfileFromTheFirst() = runTest {
        val watcher = leave(authority = true)
        // Out of sight for a moment only, so nothing is attached yet: the gateway lists it as its launch profile's.
        assertEquals(listOf(ChatOrigin(StoredChat(url, null, "chat"), launch = true)), opens())

        // Attached, that one has a name.
        watcher.follow(true)
        runCurrent()
        assertEquals(listOf(ChatOrigin(StoredChat(url, "default", "chat"), launch = true)), opens())
    }

    @Test
    fun anOlderGatewayIsAskedWhoseTheChatIs() = runTest {
        leave(authority = false)
        assertEquals(listOf(ChatOrigin(StoredChat(url, "work", "chat"))), opens())
    }

    @Test
    fun untilAnOlderGatewaySaysWhoseTheChatIsNoChatIsOpened() = runTest {
        leave(authority = false, rosterKnown = false)
        assertEquals(listOf(null), starts().map { it.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION) }.distinct())

        // The gateway's profiles come in, and with them whose chat it is.
        bots.knownBot("work")
        runCurrent()
        assertEquals(listOf(ChatOrigin(StoredChat(url, "work", "chat"))), opens())
    }
}
