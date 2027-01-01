package dev.hermeskotlin.android.notify

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.session.MediaSession
import androidx.core.app.NotificationCompat
import dev.hermeskotlin.android.wear.WearCompanion
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ApprovalChoice
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.SessionWatcher
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.inbox.InboxNotices
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.phone.CallReason
import dev.hermeskotlin.core.rooms.RoomsApi
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.ui.VisibleConversation
import dev.hermeskotlin.wearlink.WatchScope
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class NotificationClearingTest {

    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val gatewayUrl = GatewayUrl.parse("https://fixture.example.test")

    private class FakeTransport(
        private val scope: CoroutineScope,
        private val handler: (String, JsonObject?) -> String = { _, _ -> "{}" },
    ) : RpcTransport {
        private val inbound = Channel<String>(Channel.UNLIMITED).apply {
            trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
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

    private object NoOpWear : WearCompanion {
        override val ringer: ChatNotifications.AlsoRings? = null
        override fun start() = Unit
        override suspend fun publishCallDisplay(gateway: String?, target: CallTarget?, picture: ByteArray?, pictureKnown: Boolean) = Unit
    }

    private data class Harness(
        val connection: GatewayConnection,
        val transport: FakeTransport,
        val settings: SettingsStore,
        val visibility: AppVisibility,
        val notifications: ChatNotifications,
        val host: ChatHost,
        val active: ActiveSessions,
        val watcher: SessionWatcher,
        val chatNotifier: ChatNotifier,
        val watchNotifier: WatchNotifier,
        val bots: BotNotifier,
    )

    private suspend fun TestScope.harness(
        connect: Boolean = false,
        immediateNotifiers: Boolean = false,
        /** The stored messages of the chat `bot-chat`, as JSON. */
        botHistory: () -> String = { "[]" },
        handler: (String, JsonObject?) -> String = { _, _ -> "{}" },
    ): Harness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                when {
                    path == "/api/auth/ws-ticket" ->
                        respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    path == "/api/sessions/bot-chat/messages" ->
                        respond("""{"session_id":"bot-chat","messages":${botHistory()}}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    else ->
                        respond("""{"messages":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val transport = FakeTransport(backgroundScope, handler)
        val connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> transport }, backgroundScope)
        if (connect) {
            connection.start(gatewayUrl)
            connection.state.first { it is ConnectionState.Connected }
        }
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.settings.filterNotNull().first()
        val visibility = AppVisibility(app)
        val notifications = ChatNotifications(app)
        val sessions = SessionsApi(client)
        val host = ChatHost(connection, sessions, backgroundScope)
        val clock = { testScheduler.currentTime + 1 }
        val active = ActiveSessions(connection, backgroundScope, clock = clock)
        val attention = AttentionTracker(connection, host, active, backgroundScope, clock = clock)
        val watcher = SessionWatcher(connection, host, active, attention, backgroundScope, clock = clock)
        val bots = BotNotifier(app, BotsApi(connection), connection, visibility, host, sessions, GatewayRepository(InMemoryKeyValueStore()).apply { save(SavedGateway(gatewayUrl.value)) }, settings, notifications, NoOpWear)
        val rooms = RoomNotifier(RoomsApi(connection), connection, visibility, settings, notifications, bots, scope = backgroundScope)
        val liveUpdates = LiveUpdateNotifier(settings, connection, attention, visibility, notifications, bots)
        val notifierScope = if (immediateNotifiers) CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)) else backgroundScope
        val chatNotifier = ChatNotifier(ChatServiceKeeper(app), host, settings, visibility, notifications, connection, bots, liveUpdates, scope = notifierScope)
        val watchNotifier = WatchNotifier(watcher, host, active, settings, visibility, notifications, bots, rooms, scope = notifierScope)
        chatNotifier.start()
        watchNotifier.start()
        runCurrent()
        return Harness(connection, transport, settings, visibility, notifications, host, active, watcher, chatNotifier, watchNotifier, bots)
    }

    private fun approval(id: String) = InputRequest.Approval(
        id = id,
        command = "echo test",
        description = "Run a test command",
        toolName = "terminal",
        choices = listOf(ApprovalChoice.Once, ApprovalChoice.Deny),
    )

    private fun activeKeys(): Set<Pair<String?, Int>> =
        manager.activeNotifications.mapTo(mutableSetOf()) { it.tag to it.id }

    private fun runWithMain(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun unlockingIntoChatAClearsChatAAndLeavesOtherChatsBotsRoomsAndInboxIntact() = runWithMain {
        val h = harness()
        val helperBot = Bot("helper")
        h.notifications.postReply("chat-a", "Chat A", "Reply from A", failed = false)
        h.notifications.postRequest("chat-a", "Chat A", approval("req-a"))
        h.notifications.postReply("chat-b", "Chat B", "Reply from B", failed = false)
        h.notifications.postRequest("chat-b", "Chat B", approval("req-b"))
        h.notifications.postBotMessage(helperBot, null, "bot-chat-b", "First bot note")
        h.notifications.postBotMessage(helperBot, null, "bot-chat-b", "Second bot note")
        h.notifications.postRoomMessages("room-y", "Team Room", listOf(
            RoomNotice(helperBot, null, "Room note 1", 1_000L),
            RoomNotice(helperBot, null, "Room note 2", 2_000L),
        ))
        h.notifications.postCronRun(gatewayUrl.value, "run-1", "default", "job-1", "Daily check", "All clear", failed = false)
        h.notifications.postOngoing(h.connection.state.value)
        val endIntent = PendingIntent.getBroadcast(app, 1, Intent("test.end"), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(ChatNotifications.VOICE_ID, h.notifications.voiceCall(endIntent))
        val mediaSession = MediaSession(app, "test-read-aloud")
        try {
            manager.notify(ChatNotifications.READ_ALOUD_ID, h.notifications.readAloud(mediaSession.sessionToken, false, endIntent, endIntent))

            val controller = Robolectric.buildActivity(Activity::class.java).create().start()
            h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-a")))
            runCurrent()

            val active = activeKeys()
            assertFalse("Chat A reply should be cleared", ("chat-a" to ChatNotifications.REPLY_ID) in active)
            assertFalse("Chat A request should be cleared", ("req-a" to ChatNotifications.REQUEST_ID) in active)
            assertTrue("Chat B reply should remain", ("chat-b" to ChatNotifications.REPLY_ID) in active)
            assertTrue("Chat B request should remain", ("req-b" to ChatNotifications.REQUEST_ID) in active)
            assertTrue("Bot B notification should remain", ("helper" to ChatNotifications.BOT_ID) in active)
            assertTrue("Room Y notification should remain", ("room-y" to ChatNotifications.ROOM_ID) in active)
            assertTrue("Inbox notification should remain", (InboxNotices.tag("default", "job-1") to ChatNotifications.INBOX_ID) in active)
            assertTrue("Ongoing connection notice should remain", (null to ChatNotifications.WORKING_ID) in active)
            assertTrue("Voice notice should remain", (null to ChatNotifications.VOICE_ID) in active)
            assertTrue("Read-aloud notice should remain", (null to ChatNotifications.READ_ALOUD_ID) in active)

            // Unread stacks for untouched bots and rooms must survive unlock into another chat.
            h.notifications.postBotMessage(helperBot, null, "bot-chat-b", "Third bot note")
            val botNotice = manager.activeNotifications.single { it.id == ChatNotifications.BOT_ID && it.tag == "helper" }.notification
            assertEquals(3, NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(botNotice)!!.messages.size)

            controller.stop()
            runCurrent()
        } finally {
            mediaSession.release()
        }
    }

    @Test
    fun unlockingIntoBotChatClearsOnlyThatBotAndItsRequests() = runWithMain {
        val h = harness()
        h.notifications.postBotMessage(Bot("bot-a"), null, "bot-a-session", "Hi from Bot A")
        h.notifications.postRequest("bot-a-session", "Bot A", approval("req-bot-a"))
        h.notifications.postBotMessage(Bot("bot-b"), null, "bot-b-session", "Hi from Bot B")
        h.notifications.postReply("chat-c", "Chat C", "Reply from C", failed = false)
        h.notifications.postCronRun(gatewayUrl.value, "run-1", "default", "job-1", "Daily check", "All clear", failed = false)

        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.Chat(setOf("bot-a-session"), botName = "bot-a"))
        runCurrent()

        val active = activeKeys()
        assertFalse("Bot A notification should be cleared", ("bot-a" to ChatNotifications.BOT_ID) in active)
        assertFalse("Bot A request should be cleared", ("req-bot-a" to ChatNotifications.REQUEST_ID) in active)
        assertTrue("Bot B notification should remain", ("bot-b" to ChatNotifications.BOT_ID) in active)
        assertTrue("Chat C reply should remain", ("chat-c" to ChatNotifications.REPLY_ID) in active)
        assertTrue("Inbox notification should remain", (InboxNotices.tag("default", "job-1") to ChatNotifications.INBOX_ID) in active)

        controller.stop()
        runCurrent()
    }

    @Test
    fun navigatingFromChatAToChatBClearsChatBAndKeepsChatCAndInbox() = runWithMain {
        val h = harness()
        h.notifications.postReply("chat-b", "Chat B", "Reply from B", failed = false)
        h.notifications.postRequest("chat-b", "Chat B", approval("req-b"))
        h.notifications.postReply("chat-c", "Chat C", "Reply from C", failed = false)
        h.notifications.postRequest("chat-c", "Chat C", approval("req-c"))
        h.notifications.postCronRun(gatewayUrl.value, "run-1", "default", "job-1", "Daily check", "All clear", failed = false)

        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-a")))
        runCurrent()
        assertTrue(("chat-b" to ChatNotifications.REPLY_ID) in activeKeys())
        assertTrue(("req-b" to ChatNotifications.REQUEST_ID) in activeKeys())

        // Navigate from Chat A to Chat B while visible.
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-b")))
        runCurrent()

        val active = activeKeys()
        assertFalse("Chat B reply should be cleared", ("chat-b" to ChatNotifications.REPLY_ID) in active)
        assertFalse("Chat B request should be cleared", ("req-b" to ChatNotifications.REQUEST_ID) in active)
        assertTrue("Chat C reply should remain", ("chat-c" to ChatNotifications.REPLY_ID) in active)
        assertTrue("Chat C request should remain", ("req-c" to ChatNotifications.REQUEST_ID) in active)
        assertTrue("Inbox notification should remain", (InboxNotices.tag("default", "job-1") to ChatNotifications.INBOX_ID) in active)

        controller.stop()
        runCurrent()
    }

    @Test
    fun openingInboxRunClearsOnlyThatInboxNotificationWithoutClearingChats() = runWithMain {
        val h = harness()
        h.notifications.postCronRun(gatewayUrl.value, "run-1", "default", "job-1", "Job 1", "Report 1", failed = false)
        h.notifications.postCronRun(gatewayUrl.value, "run-2", "default", "job-2", "Job 2", "Report 2", failed = true)
        h.notifications.postReply("chat-b", "Chat B", "Reply from B", failed = false)
        h.notifications.postRequest("chat-b", "Chat B", approval("req-b"))
        h.notifications.postBotMessage(Bot("helper"), null, "bot-chat-b", "Bot note")

        // User opens the app on the sidebar/Inbox and opens run-1 (InboxViewModel marks it read via InboxNotices).
        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.None)
        runCurrent()
        h.notifications.runsRead(gatewayUrl.value, listOf("run-1"))
        runCurrent()

        val active = activeKeys()
        assertFalse("Opened Inbox run should be cleared", (InboxNotices.tag("default", "job-1") to ChatNotifications.INBOX_ID) in active)
        assertTrue("Other Inbox run should remain", (InboxNotices.tag("default", "job-2") to ChatNotifications.INBOX_ID) in active)
        assertTrue("Chat B reply should remain", ("chat-b" to ChatNotifications.REPLY_ID) in active)
        assertTrue("Chat B request should remain", ("req-b" to ChatNotifications.REQUEST_ID) in active)
        assertTrue("Bot notification should remain", ("helper" to ChatNotifications.BOT_ID) in active)

        controller.stop()
        runCurrent()
    }

    @Test
    fun openingHostedRoomClearsOnlyThatRoomAndKeepsOtherRoomsChatsAndInbox() = runWithMain {
        val h = harness()
        val bot = Bot("helper")
        h.notifications.postRoomMessages("room-x", "Room X", listOf(RoomNotice(bot, null, "Hello X", 1_000L)))
        h.notifications.postRoomMessages("room-y", "Room Y", listOf(RoomNotice(bot, null, "Hello Y", 1_000L)))
        h.notifications.postReply("chat-b", "Chat B", "Reply from B", failed = false)
        h.notifications.postCronRun(gatewayUrl.value, "run-1", "default", "job-1", "Job 1", "Report 1", failed = false)

        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.Room("room-x"))
        runCurrent()

        val active = activeKeys()
        assertFalse("Room X should be cleared", ("room-x" to ChatNotifications.ROOM_ID) in active)
        assertTrue("Room Y should remain", ("room-y" to ChatNotifications.ROOM_ID) in active)
        assertTrue("Chat B reply should remain", ("chat-b" to ChatNotifications.REPLY_ID) in active)
        assertTrue("Inbox notification should remain", (InboxNotices.tag("default", "job-1") to ChatNotifications.INBOX_ID) in active)

        controller.stop()
        runCurrent()
    }

    @Test
    fun unlockingWhileOnChatListDoesNotClearOtherChatsOrInboxNotifications() = runWithMain {
        val h = harness()
        h.notifications.postReply("chat-a", "Chat A", "Reply from A", failed = false)
        h.notifications.postReply("chat-b", "Chat B", "Reply from B", failed = false)
        h.notifications.postRequest("chat-b", "Chat B", approval("req-b"))
        h.notifications.postBotMessage(Bot("helper"), null, "bot-chat-b", "Bot message")
        h.notifications.postRoomMessages("room-y", "Team Room", listOf(RoomNotice(Bot("helper"), null, "Room note", 1_000L)))
        h.notifications.postCronRun(gatewayUrl.value, "run-1", "default", "job-1", "Daily check", "All clear", failed = false)
        h.notifications.postOngoing(h.connection.state.value)
        val endIntent = PendingIntent.getBroadcast(app, 1, Intent("test.end"), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(ChatNotifications.VOICE_ID, h.notifications.voiceCall(endIntent))
        val mediaSession = MediaSession(app, "test-read-aloud")
        try {
            manager.notify(ChatNotifications.READ_ALOUD_ID, h.notifications.readAloud(mediaSession.sessionToken, false, endIntent, endIntent))

            // App becomes visible on the chat list (no conversation on screen).
            val controller = Robolectric.buildActivity(Activity::class.java).create().start()
            h.visibility.setConversation(VisibleConversation.None)
            runCurrent()

            val activeNow = activeKeys()
            assertTrue("Chat A reply should remain", ("chat-a" to ChatNotifications.REPLY_ID) in activeNow)
            assertTrue("Chat B reply should remain", ("chat-b" to ChatNotifications.REPLY_ID) in activeNow)
            assertTrue("Chat B request should remain", ("req-b" to ChatNotifications.REQUEST_ID) in activeNow)
            assertTrue("Bot message should remain", ("helper" to ChatNotifications.BOT_ID) in activeNow)
            assertTrue("Room message should remain", ("room-y" to ChatNotifications.ROOM_ID) in activeNow)
            assertTrue("Inbox notice should remain", (InboxNotices.tag("default", "job-1") to ChatNotifications.INBOX_ID) in activeNow)
            assertTrue("Ongoing connection notice should remain", (null to ChatNotifications.WORKING_ID) in activeNow)
            assertTrue("Voice notice should remain", (null to ChatNotifications.VOICE_ID) in activeNow)
            assertTrue("Read-aloud notice should remain", (null to ChatNotifications.READ_ALOUD_ID) in activeNow)

            controller.stop()
            runCurrent()
        } finally {
            mediaSession.release()
        }
    }

    @Test
    fun watchedRequestStaysAcrossUnlockIntoChatAAndDoesNotDoubleAlertOnRelock() = runWithMain {
        val h = harness(connect = true) { method, _ ->
            when (method) {
                "session.active_list" ->
                    """{"sessions":[{"id":"rt-b","session_key":"chat-b","title":"Chat B","status":"waiting"}]}"""
                "session.activate", "session.resume" ->
                    """{"session_id":"rt-b","running":true,"open_requests":[{"id":"req-b","method":"approval","params":{"command":"echo hi","description":"Run echo","tool_name":"terminal","choices":["once","deny"]}}]}"""
                else -> "{}"
            }
        }
        // Wait past WatchNotifier's 15s background follow delay so SessionWatcher attaches to Chat B.
        advanceTimeBy(16_000)
        runCurrent()

        val initial = manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-b" }
        val firstNotification = initial.notification

        // Unlock into Chat A (notifyOtherChatsInApp is false by default).
        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-a")))
        runCurrent()

        // Chat B's request notification must stay posted and not be replaced.
        val whileOnA = manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-b" }
        assertTrue("Chat B request should stay untouched while viewing Chat A", whileOnA.notification === firstNotification)

        // Lock again without ever opening Chat B: must NOT re-post / double-alert req-b.
        controller.stop()
        runCurrent()
        advanceTimeBy(16_000)
        runCurrent()

        val afterRelock = manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-b" }
        assertTrue("Chat B request must not be re-posted on relock", afterRelock.notification === firstNotification)

        // Now unlock and open Chat B: req-b should finally be dismissed.
        val secondController = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-b")))
        runCurrent()
        assertFalse("Chat B request should be cleared once Chat B is opened", ("req-b" to ChatNotifications.REQUEST_ID) in activeKeys())

        secondController.stop()
        runCurrent()
    }

    @Test
    fun openChatRequestStaysOnChatListAndDoesNotDoubleAlertOnRelock() = runWithMain {
        val h = harness(connect = true) { method, _ ->
            when (method) {
                "session.activate", "session.resume", "session.create" ->
                    """{"session_id":"rt-a","stored_session_id":"chat-a","running":true,"open_requests":[{"id":"req-a","method":"approval","params":{"command":"ls","description":"List files","tool_name":"terminal","choices":["once","deny"]}}]}"""
                else -> "{}"
            }
        }
        // Open Chat A in ChatHost while app is out of sight.
        h.host.open(gatewayUrl, "chat-a", "Chat A")
        runCurrent()

        val posted = manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-a" }
        val firstNotification = posted.notification

        // Unlock onto the chat list (Chat A is behind the drawer, not on screen).
        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.None)
        runCurrent()
        val whileOnList = manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-a" }
        assertTrue("Chat A request should stay posted while on the chat list", whileOnList.notification === firstNotification)

        // Lock again without viewing Chat A: must not re-post / double-alert.
        controller.stop()
        runCurrent()
        val afterRelock = manager.activeNotifications.single { it.id == ChatNotifications.REQUEST_ID && it.tag == "req-a" }
        assertTrue("Chat A request must not re-post after leaving the chat list", afterRelock.notification === firstNotification)

        // Unlock directly into Chat A: now req-a is cleared.
        val secondController = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-a")))
        runCurrent()
        assertFalse("Chat A request should clear when Chat A is on screen", ("req-a" to ChatNotifications.REQUEST_ID) in activeKeys())

        secondController.stop()
        runCurrent()
    }

    @Test
    fun switchingFromChatAToChatBLeavesChatARequestIntactWhileSignOutClearsIt() = runWithMain {
        val h = harness(connect = true) { method, params ->
            val sid = params?.get("session_id")?.jsonPrimitive?.content
            when {
                method in setOf("session.activate", "session.resume", "session.create") && sid == "chat-a" ->
                    """{"session_id":"rt-a","stored_session_id":"chat-a","running":true,"open_requests":[{"id":"req-a","method":"approval","params":{"command":"ls","description":"List files","tool_name":"terminal","choices":["once","deny"]}}]}"""
                method in setOf("session.activate", "session.resume", "session.create") && sid == "chat-b" ->
                    """{"session_id":"rt-b","stored_session_id":"chat-b","running":false}"""
                else -> "{}"
            }
        }
        // Chat A posts req-a while locked, and Chat B also has a reply notification waiting.
        h.host.open(gatewayUrl, "chat-a", "Chat A")
        runCurrent()
        h.notifications.postReply("chat-b", "Chat B", "Reply from B", failed = false)
        assertTrue(("req-a" to ChatNotifications.REQUEST_ID) in activeKeys())

        // User taps Chat B's notification: host switches to Chat B and Chat B becomes visible on screen.
        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.host.open(gatewayUrl, "chat-b", "Chat B")
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-b")))
        runCurrent()

        val activeAfterSwitch = activeKeys()
        assertFalse("Chat B reply should be cleared", ("chat-b" to ChatNotifications.REPLY_ID) in activeAfterSwitch)
        assertTrue("Chat A request should remain when opening Chat B", ("req-a" to ChatNotifications.REQUEST_ID) in activeAfterSwitch)

        // Switching back to Chat A clears req-a; if instead the user signs out while a request is active, sign-out clears it.
        h.host.open(gatewayUrl, "chat-a", "Chat A")
        controller.stop()
        runCurrent()
        assertTrue(("req-a" to ChatNotifications.REQUEST_ID) in activeKeys())
        h.host.close()
        runCurrent()
        assertFalse("Sign-out should clear open chat's request notification", ("req-a" to ChatNotifications.REQUEST_ID) in activeKeys())
    }

    @Test
    fun switchingFromChatAToChatBWithImmediateNotifierLeavesChatARequestIntactWhileSignOutClearsIt() = runWithMain {
        val h = harness(connect = true, immediateNotifiers = true) { method, params ->
            val sid = params?.get("session_id")?.jsonPrimitive?.content
            when {
                method in setOf("session.activate", "session.resume", "session.create") && sid == "chat-a" ->
                    """{"session_id":"rt-a","stored_session_id":"chat-a","running":true,"open_requests":[{"id":"req-a","method":"approval","params":{"command":"ls","description":"List files","tool_name":"terminal","choices":["once","deny"]}}]}"""
                method in setOf("session.activate", "session.resume", "session.create") && sid == "chat-b" ->
                    """{"session_id":"rt-b","stored_session_id":"chat-b","running":false}"""
                else -> "{}"
            }
        }
        h.host.open(gatewayUrl, "chat-a", "Chat A")
        runCurrent()
        assertTrue(("req-a" to ChatNotifications.REQUEST_ID) in activeKeys())

        // Mirrors Dispatchers.Main.immediate: switching chats must not emit a transient null session that cancels req-a.
        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.host.open(gatewayUrl, "chat-b", "Chat B")
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-b")))
        runCurrent()

        assertTrue("Chat A request must survive immediate-dispatcher switch to Chat B", ("req-a" to ChatNotifications.REQUEST_ID) in activeKeys())

        // Sign-out (host.close()) must still clear the open chat's active request notification.
        h.host.open(gatewayUrl, "chat-a", "Chat A")
        controller.stop()
        runCurrent()
        h.host.close()
        runCurrent()
        assertFalse("Sign-out should clear open chat's request notification", ("req-a" to ChatNotifications.REQUEST_ID) in activeKeys())
    }

    @Test
    fun ringingRequestForOtherChatAndAgentCallStayIntactOnUnlockWhileVisibleChatCallClears() = runWithMain {
        val h = harness()
        assertTrue(h.notifications.postRequest("chat-a", "Chat A", approval("req-a"), ring = true))
        assertTrue(h.notifications.postRequest("chat-b", "Chat B", approval("req-b"), ring = true))
        val agentCall = backgroundScope.launch {
            h.notifications.ringForAgent("chat-a", "Chat A", CallReason("Checking in"), WatchScope(gatewayUrl.value, "default"))
        }
        runCurrent()
        val agentId = h.notifications.ringing.value.values.single { it.agent != null }.id

        // Foregrounding onto the chat list leaves all ringing calls untouched.
        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.None)
        runCurrent()
        assertTrue(("req-a" to ChatNotifications.CALL_ID) in activeKeys())
        assertTrue(("req-b" to ChatNotifications.CALL_ID) in activeKeys())
        assertTrue((agentId to ChatNotifications.CALL_ID) in activeKeys())

        // Showing Chat A stops only Chat A's ringing request (without posting a fallback REQUEST_ID),
        // leaving Chat B's ringing request and the agent-placed call intact.
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-a")))
        runCurrent()
        val afterA = activeKeys()
        assertFalse("Chat A ringing request should stop when Chat A is on screen", ("req-a" to ChatNotifications.CALL_ID) in afterA)
        assertFalse("Chat A should not post a fallback request notification", ("req-a" to ChatNotifications.REQUEST_ID) in afterA)
        assertTrue("Chat B ringing request should stay while viewing Chat A", ("req-b" to ChatNotifications.CALL_ID) in afterA)
        assertTrue("Agent call should remain unaffected", (agentId to ChatNotifications.CALL_ID) in afterA)

        // Navigating to Chat B stops Chat B's ringing request.
        h.visibility.setConversation(VisibleConversation.Chat(setOf("chat-b")))
        runCurrent()
        val afterB = activeKeys()
        assertFalse("Chat B ringing request should stop when Chat B opens", ("req-b" to ChatNotifications.CALL_ID) in afterB)
        assertFalse("Chat B should not post a fallback request notification", ("req-b" to ChatNotifications.REQUEST_ID) in afterB)
        assertTrue("Agent call should still remain unaffected", (agentId to ChatNotifications.CALL_ID) in afterB)

        agentCall.cancel()
        controller.stop()
        runCurrent()
    }

    /** Pushes `sessions.changed`, as a gateway with a working agent does. */
    private fun Harness.change() =
        transport.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"sessions.changed","payload":{}}}""")

    /**
     * A turn of 4 s in another chat while an agent keeps changing the lists, out of sight and followed. Its end
     * reaches this phone only if the chat was attached while it ran.
     */
    @Test
    fun aShortTurnInAnotherChatStillNotifiesDuringARunOfChanges() = runWithMain {
        var running = false
        var attached = false
        val h = harness(connect = true) { method, _ ->
            when (method) {
                "session.active_list" ->
                    if (running) """{"sessions":[{"id":"rt-b","session_key":"b","title":"Other","status":"working"}]}""" else """{"sessions":[]}"""
                "session.activate" -> """{"session_id":"rt-b","running":true}""".also { attached = true }
                else -> "{}"
            }
        }
        h.connection.setIdle(true)
        advanceTimeBy(21_000)
        h.change()
        advanceTimeBy(2_000)
        running = true
        repeat(2) {
            h.change()
            advanceTimeBy(2_000)
        }
        running = false
        if (attached) h.transport.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"rt-b","payload":{"text":"Done.","status":"complete"}}}""")
        h.change()
        advanceTimeBy(1_000)
        assertTrue("active keys: ${activeKeys()}", ("b" to ChatNotifications.REPLY_ID) in activeKeys())
    }

    private var botSays = "Nothing yet"
    private var botMessages = 2

    private fun botReplies(text: String) {
        botSays = text
        botMessages += 2
    }

    private suspend fun TestScope.withBot(): Harness {
        val h = harness(
            connect = true,
            botHistory = { """[{"id":1,"role":"user","content":"Begin"},{"id":2,"role":"assistant","content":"$botSays"}]""" },
        ) { method, _ ->
            when (method) {
                "profiles.list" -> """{"profiles":[{"name":"helper","canonical_session":{"id":"bot-chat","message_count":$botMessages,"preview":"$botSays"}}],"bot_mode_protocol":true}"""
                "session.resume" -> """{"session_id":"rt-bot","running":false}"""
                else -> "{}"
            }
        }
        h.bots.start()
        advanceTimeBy(5_000)
        // The first check publishes the shortcuts on a real thread, which the test clock doesn't wait for.
        val checking = BotNotifier::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(h.bots) as Mutex
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (checking.isLocked) { delay(10); testScheduler.runCurrent() } } }
        assertEquals("Nothing yet", h.bots.botWithChat("bot-chat")?.canonicalSession?.preview)
        return h
    }

    private fun botStack(): List<String> = manager.activeNotifications.firstOrNull { it.tag == "helper" && it.id == ChatNotifications.BOT_ID }
        ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }
        ?.messages?.map { it.text.toString() }.orEmpty()

    @Test
    fun eachReplyABotGivesOutOfSightIsInItsNotification() = runWithMain {
        val h = withBot()
        for (text in listOf("First", "Second", "Third")) {
            botReplies(text)
            h.change()
            advanceTimeBy(2_000)
        }
        assertEquals(listOf("First", "Second", "Third"), botStack())
    }

    @Test
    fun aBotsReplyFromOutOfSightNotifiesThoughTheUserComesBackToAnotherChat() = runWithMain {
        val h = withBot()
        h.change()
        advanceTimeBy(2_000)
        botReplies("First")
        h.change()
        advanceTimeBy(3_000)
        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.visibility.setConversation(VisibleConversation.Chat(setOf("other-chat")))
        advanceTimeBy(12_000)
        assertEquals(listOf("First"), botStack())
        controller.stop()
    }

    @Test
    fun aBotsReplyReadInItsChatDoesNotNotifyOnceTheUserLeavesIt() = runWithMain {
        val h = withBot()
        val controller = Robolectric.buildActivity(Activity::class.java).create().start()
        h.settings.update { it.copy(notifyOtherChatsInApp = true) }
        h.host.open(gatewayUrl, "bot-chat", "Helper", "helper")
        h.visibility.setConversation(VisibleConversation.Chat(setOf("bot-chat"), "helper"))
        advanceTimeBy(2_000)
        h.change()
        advanceTimeBy(2_000)
        botReplies("First")
        h.change()
        advanceTimeBy(3_000)
        h.host.open(gatewayUrl, "other-chat", "Other")
        h.visibility.setConversation(VisibleConversation.Chat(setOf("other-chat")))
        advanceTimeBy(700)
        controller.stop()
        advanceTimeBy(15_000)
        assertEquals("First", h.bots.botWithChat("bot-chat")?.canonicalSession?.preview)
        assertEquals(emptyList<String>(), botStack())
    }
}
