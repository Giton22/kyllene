package dev.hermeskotlin.android.notify

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import dev.hermeskotlin.android.dispatchLinkedChatIntent
import dev.hermeskotlin.android.wear.WearCompanion
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ApprovalChoice
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.SessionWatcher
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.chat.WatchedTurnEnd
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.inbox.InboxLinks
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.rooms.RoomLinks
import dev.hermeskotlin.core.rooms.RoomsApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class NotificationTapRoutingTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val notifications = ChatNotifications(app)
    private val gatewayUrl = GatewayUrl.parse("https://fixture.example.test")
    private val otherGatewayUrl = GatewayUrl.parse("https://other.example.test")

    private fun approval(id: String) = InputRequest.Approval(
        id = id,
        command = "echo test",
        description = "Run a test command",
        toolName = "terminal",
        choices = listOf(ApprovalChoice.Once, ApprovalChoice.Deny),
    )

    private object NoOpWear : WearCompanion {
        override val ringer: ChatNotifications.AlsoRings? = null
        override fun start() = Unit
        override suspend fun publishCallDisplay(gateway: String?, target: CallTarget?, picture: ByteArray?, pictureKnown: Boolean) = Unit
    }

    private class FakeTransport(
        private val scope: CoroutineScope,
        private val authority: Boolean = true,
        private val handler: (String, JsonObject?) -> String = { _, _ -> "{}" },
    ) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            val payload = if (authority) """{"session_authority":true}""" else "{}"
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":$payload}}""")
        }
        override val incoming: Flow<String> = inbound.receiveAsFlow()

        fun push(frame: String) {
            inbound.trySend(frame)
        }

        override suspend fun send(text: String) {
            val frame = Json.parseToJsonElement(text).jsonObject
            val id = frame["id"] ?: return
            val method = frame["method"]?.jsonPrimitive?.content ?: return
            val params = frame["params"] as? JsonObject
            val reply = handler(method, params)
            scope.launch { inbound.send("""{"jsonrpc":"2.0","id":$id,"result":$reply}""") }
        }

        override suspend fun close(code: Short, reason: String) {
            inbound.close()
        }
    }

    private fun runWithMain(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun collidingSessionHashCodesKeepDistinctTapPendingIntents() {
        // "Aa" and "BB" both hash to 2112 in JVM String.hashCode().
        assertEquals("Aa".hashCode(), "BB".hashCode())
        notifications.postRequest("Aa", "Chat Aa", approval("req-aa"), gatewayUrl = gatewayUrl.value, profile = "work", profileKnown = true)
        notifications.postReply("BB", "Chat BB", "Finished BB", failed = false, gatewayUrl = otherGatewayUrl.value, profile = null, profileKnown = true)

        val requestIntent = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-aa" }.notification.contentIntent,
        ).savedIntent
        val replyIntent = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REPLY_ID && it.tag == "BB" }.notification.contentIntent,
        ).savedIntent

        assertEquals("Aa", requestIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION))
        assertEquals("work", requestIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
        assertTrue(requestIntent.getBooleanExtra(ChatNotifications.EXTRA_OPEN_PROFILE_KNOWN, false))
        assertEquals(gatewayUrl.value, requestIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))

        assertEquals("BB", replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION))
        assertNull(replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
        assertTrue(replyIntent.getBooleanExtra(ChatNotifications.EXTRA_OPEN_PROFILE_KNOWN, false))
        assertEquals(otherGatewayUrl.value, replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))
    }

    @Test
    fun sameSessionIdAcrossDifferentProfilesOrGatewaysKeepDistinctPendingIntents() {
        notifications.postRequest("shared-id", "Home Work", approval("req-1"), gatewayUrl = gatewayUrl.value, profile = "work", profileKnown = true)
        notifications.postRequest("shared-id", "Other Launch", approval("req-2"), gatewayUrl = otherGatewayUrl.value, profile = null, profileKnown = true)

        val first = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-1" }.notification.contentIntent,
        ).savedIntent
        val second = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-2" }.notification.contentIntent,
        ).savedIntent

        assertEquals(gatewayUrl.value, first.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))
        assertEquals("work", first.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
        assertEquals(otherGatewayUrl.value, second.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))
        assertNull(second.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
    }

    @Test
    fun callStyleApprovalPreservesProfileGatewayAndBotOnAnswerAndDeclineFallback() {
        val helper = Bot(name = "helper", displayName = "Helper")
        notifications.postRequest(
            storedSessionId = "bot-s1",
            title = "Helper",
            request = approval("req-call"),
            ring = true,
            talk = false,
            gatewayUrl = gatewayUrl.value,
            profile = "helper",
            profileKnown = true,
            bot = helper,
        )

        val answer = checkNotNull(notifications.answer("req-call"))
        assertEquals("bot-s1", answer.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION))
        assertEquals("helper", answer.getStringExtra(ChatNotifications.EXTRA_OPEN_BOT))
        assertEquals(gatewayUrl.value, answer.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))

        notifications.decline("req-call")
        val fallbackIntent = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-call" }.notification.contentIntent,
        ).savedIntent
        assertEquals("bot-s1", fallbackIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION))
        assertEquals("helper", fallbackIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_BOT))
        assertEquals(gatewayUrl.value, fallbackIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))
    }

    @Test
    fun coldAndWarmIntentDispatchPreservesRoutingMetadataAndClearsExtras() {
        val links = ChatLinks()
        val roomLinks = RoomLinks()
        val inboxLinks = InboxLinks()

        // Cold launch from a named-profile approval notification.
        notifications.postRequest("work-s1", "Work Chat", approval("req-w"), gatewayUrl = gatewayUrl.value, profile = "work", profileKnown = true)
        val coldIntent = Intent(
            shadowOf(
                manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-w" }.notification.contentIntent,
            ).savedIntent,
        )
        assertTrue(dispatchLinkedChatIntent(coldIntent, links, roomLinks, inboxLinks))
        val coldLink = checkNotNull(links.pending.value)
        assertEquals("work-s1", coldLink.storedSessionId)
        assertEquals("Work Chat", coldLink.title)
        assertEquals(gatewayUrl.value, coldLink.gatewayUrl)
        assertEquals("work", coldLink.profile)
        assertTrue(coldLink.profileKnown)
        // Re-running on a recreated activity must not re-open the consumed intent.
        assertFalse(dispatchLinkedChatIntent(coldIntent, links, roomLinks, inboxLinks))

        // Warm onNewIntent from a launch-profile reply notification.
        links.consume(coldLink)
        notifications.postReply("launch-s1", "Launch Chat", "All done.", failed = false, gatewayUrl = otherGatewayUrl.value, profile = null, profileKnown = true)
        val warmIntent = Intent(
            shadowOf(
                manager.activeNotifications.single { it.id == ChatNotifications.REPLY_ID && it.tag == "launch-s1" }.notification.contentIntent,
            ).savedIntent,
        )
        assertTrue(dispatchLinkedChatIntent(warmIntent, links, roomLinks, inboxLinks))
        val warmLink = checkNotNull(links.pending.value)
        assertEquals("launch-s1", warmLink.storedSessionId)
        assertEquals(otherGatewayUrl.value, warmLink.gatewayUrl)
        assertNull(warmLink.profile)
        assertTrue(warmLink.profileKnown)
    }

    @Test
    fun watchNotifierApprovalAndCompletionCarryNamedProfileAndGateway() = runWithMain {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val client = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        if (request.url.encodedPath == "/api/auth/ws-ticket") {
                            respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        } else {
                            respond("""{"messages":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        }
                    }
                },
            ),
            cookies,
        )
        val transport = FakeTransport(backgroundScope, authority = true) { method, params ->
            when (method) {
                "session.active_list" -> when (params?.get("profile")?.jsonPrimitive?.content) {
                    "work" -> """{"sessions":[{"id":"rt-w","session_key":"work-s1","status":"working","title":"Work Chat"}]}"""
                    else -> """{"sessions":[]}"""
                }
                "session.resume" -> """{"session_id":"rt-w","running":true,"open_requests":[]}"""
                else -> "{}"
            }
        }
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> transport }, backgroundScope)
        connection.start(gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val settings = SettingsStore(store, backgroundScope)
        settings.settings.filterNotNull().first()
        val profiles = ProfileStore(store).apply { set(gatewayUrl, "work") }
        val visibility = AppVisibility(app)
        val sessions = SessionsApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val clock = { testScheduler.currentTime + 1 }
        val active = ActiveSessions(connection, backgroundScope, clock = clock, profiles = profiles)
        val attention = AttentionTracker(connection, host, active, backgroundScope, clock = clock)
        val watcher = SessionWatcher(connection, host, active, attention, backgroundScope, clock = clock)
        val bots = BotNotifier(app, BotsApi(connection), connection, visibility, host, sessions, GatewayRepository(store), settings, notifications, NoOpWear)
        val rooms = RoomNotifier(RoomsApi(connection), connection, visibility, settings, notifications, bots, scope = backgroundScope)
        val watchNotifier = WatchNotifier(
            watcher, host, active, settings, visibility, notifications, bots, rooms,
            scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        )
        watchNotifier.start()
        advanceTimeBy(16_000)
        runCurrent()
        watcher.chats.first { "work-s1" in it }

        // Approval request arrives for the watched chat in profile "work".
        transport.push(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"approval.request","session_id":"rt-w","payload":{"prompt_id":"apr-w","command":"ls","description":"List files","choices":["once","deny"]}}}""",
        )
        runCurrent()

        val approvalIntent = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "apr-w" }.notification.contentIntent,
        ).savedIntent
        assertEquals("work-s1", approvalIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION))
        assertEquals("work", approvalIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
        assertTrue(approvalIntent.getBooleanExtra(ChatNotifications.EXTRA_OPEN_PROFILE_KNOWN, false))
        assertEquals(gatewayUrl.value, approvalIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))

        // Turn completes for the watched chat in profile "work".
        transport.push(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"rt-w","payload":{"text":"Build passed.","status":"complete"}}}""",
        )
        runCurrent()

        val replyIntent = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REPLY_ID && it.tag == "work-s1" }.notification.contentIntent,
        ).savedIntent
        assertEquals("work-s1", replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION))
        assertEquals("work", replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
        assertTrue(replyIntent.getBooleanExtra(ChatNotifications.EXTRA_OPEN_PROFILE_KNOWN, false))
        assertEquals(gatewayUrl.value, replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))
    }

    @Test
    fun deliverWatchedTurnEndPreservesExplicitLaunchScope() {
        val end = WatchedTurnEnd(
            storedId = "launch-s1",
            title = "Launch",
            text = "Done.",
            outcome = TurnOutcome.Complete,
            error = null,
            profile = null,
            gateway = gatewayUrl,
            launchScope = true,
        )
        deliverWatchedTurnEnd(
            end = end,
            visible = false,
            prefs = AppSettings(),
            openChat = null,
            sideChats = emptySet(),
            botChat = false,
            roomTurn = false,
            notifications = notifications,
        )
        val replyIntent = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REPLY_ID && it.tag == "launch-s1" }.notification.contentIntent,
        ).savedIntent
        assertNull(replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
        assertTrue(replyIntent.getBooleanExtra(ChatNotifications.EXTRA_OPEN_PROFILE_KNOWN, false))
        assertEquals(gatewayUrl.value, replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))
    }

    @Test
    fun chatNotifierApprovalAndReplyCarryOpenChatProfileAndGateway() = runWithMain {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = InMemoryKeyValueStore()
        val cookies = PersistentCookiesStorage(store)
        val client = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        if (request.url.encodedPath == "/api/auth/ws-ticket") {
                            respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        } else {
                            respond("""{"messages":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        }
                    }
                },
            ),
            cookies,
        )
        val transport = FakeTransport(backgroundScope, authority = true) { method, _ ->
            when (method) {
                "session.resume" -> """{"session_id":"rt-open","running":true,"open_requests":[]}"""
                else -> "{}"
            }
        }
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> transport }, backgroundScope)
        connection.start(gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
        val settings = SettingsStore(store, backgroundScope)
        settings.settings.filterNotNull().first()
        val visibility = AppVisibility(app)
        val sessions = SessionsApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val clock = { testScheduler.currentTime + 1 }
        val active = ActiveSessions(connection, backgroundScope, clock = clock)
        val attention = AttentionTracker(connection, host, active, backgroundScope, clock = clock)
        val bots = BotNotifier(app, BotsApi(connection), connection, visibility, host, sessions, GatewayRepository(store), settings, notifications, NoOpWear)
        val liveUpdates = LiveUpdateNotifier(settings, connection, attention, visibility, notifications, bots)
        val chatNotifier = ChatNotifier(
            ChatServiceKeeper(app), host, settings, visibility, notifications, connection, bots, liveUpdates,
            scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        )
        chatNotifier.start()
        runCurrent()

        val open = host.open(gatewayUrl, "work-open", "Work Open", profile = "work")
        open.state.first { it.runtimeSessionId == "rt-open" }

        transport.push(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"approval.request","session_id":"rt-open","payload":{"prompt_id":"apr-open","command":"ls","description":"List","choices":["once","deny"]}}}""",
        )
        runCurrent()

        val approvalIntent = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "apr-open" }.notification.contentIntent,
        ).savedIntent
        assertEquals("work-open", approvalIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION))
        assertEquals("work", approvalIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
        assertTrue(approvalIntent.getBooleanExtra(ChatNotifications.EXTRA_OPEN_PROFILE_KNOWN, false))
        assertEquals(gatewayUrl.value, approvalIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))

        transport.push(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"rt-open","payload":{"text":"Finished open turn.","status":"complete"}}}""",
        )
        runCurrent()

        val replyIntent = shadowOf(
            manager.activeNotifications.single { it.id == ChatNotifications.REPLY_ID && it.tag == "work-open" }.notification.contentIntent,
        ).savedIntent
        assertEquals("work-open", replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION))
        assertEquals("work", replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_PROFILE))
        assertTrue(replyIntent.getBooleanExtra(ChatNotifications.EXTRA_OPEN_PROFILE_KNOWN, false))
        assertEquals(gatewayUrl.value, replyIntent.getStringExtra(ChatNotifications.EXTRA_OPEN_GATEWAY))
    }
}
