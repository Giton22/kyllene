package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.rpc.param
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatHostOwnershipTest {
    @Test
    fun ordinaryChatSwitchKeepsAccountOwnershipButCloseAndReopenCannotReviveOldSources() = runTest {
        val gateway = FakeGateway(backgroundScope)
        val host = ChatHost(gateway.connection, SessionsApi(gateway.client), backgroundScope)
        val first = host.open(FakeGateway.URL, null, "First", "work")
        val captured = first.ownerVersion
        val second = host.open(FakeGateway.URL, null, "Second", "work")
        assertNotSame(first, second)
        assertEquals(captured, second.ownerVersion)
        host.close()
        val reopened = host.open(FakeGateway.URL, null, "Again", "work")
        assertNotEquals(captured, host.ownerVersion.value)
        assertEquals(host.ownerVersion.value, reopened.ownerVersion)
        // A collector that missed the intermediate null still has the original immutable version.
        assertEquals(captured, first.ownerVersion)
        host.close()
        gateway.client.close()
    }

    @Test
    fun aChatInAWindowIsToldFromAnImportedOneByItsProfile() = runTest {
        val gateway = FakeGateway(backgroundScope)
        val host = ChatHost(gateway.connection, SessionsApi(gateway.client), backgroundScope)
        val ours = StoredChat(FakeGateway.URL, null, "same")
        val theirs = StoredChat(FakeGateway.URL, "research", "same")
        assertFalse(ours.isSame(theirs, launch = "default"))
        assertFalse(ours.isSame(theirs, launch = null))
        // The launch profile may be named or not.
        assertTrue(ours.isSame(theirs, launch = "research"))
        assertTrue(theirs.isSame(ours, launch = "research"))

        host.windowOpened(ours)
        host.windowOpened(theirs)
        host.windowClosed(theirs)
        assertEquals(setOf(ours), host.windows.value)
        assertEquals(setOf("same"), host.sideChats.value)
        host.windowClosed(ours)
        assertEquals(emptySet(), host.sideChats.value)
        gateway.client.close()
    }

    @Test
    fun aNewTitleIsForTheChatOfItsOwnProfile() = runTest {
        val gateway = FakeGateway(backgroundScope)
        val host = ChatHost(gateway.connection, SessionsApi(gateway.client), backgroundScope)
        val open = host.open(FakeGateway.URL, "same", "Ours")
        host.retitled(Retitled(StoredChat(FakeGateway.URL, "research", "same"), "Theirs", launch = "default"))
        assertEquals("Ours", open.state.value.title)
        host.retitled(Retitled(StoredChat(FakeGateway.URL, "default", "same"), "Renamed", launch = "default"))
        assertEquals("Renamed", open.state.value.title)
        host.close()
        gateway.client.close()
    }

    @Test
    fun aChatThatGoesByTheLaunchProfilesNameStaysItsWhenTheGatewayComesBackAsAnother() = runTest {
        val gateway = FakeGateway(backgroundScope)
        // Both have a chat of this id. A call that names no profile is about the one the gateway runs as.
        var runsAs = "default"
        val read = mutableListOf<String>()
        gateway.http = { request ->
            read += request.url.parameters["profile"] ?: runsAs
            json("""{"session_id":"same","messages":[{"id":1,"role":"user","content":"Hello","timestamp":1.0}]}""")
        }
        gateway.answer = { call ->
            if (call.method == "session.resume") """{"session_id":"rt-${call.param("profile") ?: runsAs}","running":false}""" else "{}"
        }
        gateway.ready = { FakeGateway.QUIET_READY }
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 1L }
        val host = ChatHost(gateway.connection, SessionsApi(gateway.client), backgroundScope, cache = cache)
        gateway.start()
        val chat = host.open(FakeGateway.URL, "same", "Ours", "default", keptIn = null)
        chat.state.first { it.historyRead && it.runtimeSessionId == "rt-default" }

        runsAs = "research"
        gateway.socket.close(1000, "restarted")
        gateway.connection.state.first { it !is ConnectionState.Connected }
        gateway.connection.state.first { it is ConnectionState.Connected }
        assertTrue(chat.send("For the first one"))
        assertEquals(listOf<String?>("rt-default"), gateway.sent("prompt.submit").map { it.param("session_id") })
        assertEquals(setOf("rt-default"), setOf(chat.state.value.runtimeSessionId))
        assertEquals(setOf("default"), read.toSet())

        // This device keeps it as the launch profile's, which goes by no name here.
        assertNotNull(cache.savedTranscript(FakeGateway.URL, null, "same"))
        assertNull(cache.savedTranscript(FakeGateway.URL, "default", "same"))
        host.close()
        // So that copy is what shows while the gateway hasn't answered.
        gateway.http = { awaitCancellation() }
        val again = host.open(FakeGateway.URL, "same", "Ours", "default", keptIn = null)
        assertEquals(1, again.state.first { it.savedCopyAt != null }.messages.size)
        host.close()
        gateway.client.close()
    }

    @Test
    fun aChatOpenedWithoutNamingItsProfileIsToldByTheNameTheGatewayGivesIt() = runTest {
        val gateway = FakeGateway(backgroundScope)
        var runsAs = "default"
        var held: FakeGateway.Call? = null
        fun opened() = """{"session_id":"rt-$runsAs","stored_session_id":"same","running":false,"info":{"profile_name":"$runsAs"}}"""
        gateway.http = { json("""{"session_id":"same","messages":[]}""") }
        gateway.answer = { call ->
            when (call.method) {
                "session.create" -> opened()
                "session.resume" -> if (runsAs == "default") opened() else null.also { held = call }
                else -> "{}"
            }
        }
        gateway.ready = { FakeGateway.QUIET_READY }
        val host = ChatHost(gateway.connection, SessionsApi(gateway.client), backgroundScope)
        gateway.start()
        fun told(profile: String?) = ChatOrigin(StoredChat(FakeGateway.URL, profile, "same"), launch = true)
        val chat = host.open(FakeGateway.URL, "same", "Ours")
        assertEquals(told(null), chat.originOf("same"))
        chat.state.first { it.runtimeSessionId == "rt-default" }
        assertEquals(told("default"), chat.originOf("same"))

        // Started again as another profile, which has a chat of this id. Until it's back, what is told is of the one before.
        runsAs = "research"
        gateway.socket.close(1000, "restarted")
        gateway.connection.state.first { it !is ConnectionState.Connected }
        assertEquals(told("default"), chat.originOf("same"))
        gateway.connection.state.first { it is ConnectionState.Connected }
        runCurrent()
        assertEquals(told(null), chat.originOf("same"))
        gateway.socket.push(assertNotNull(held).reply(opened()))
        chat.state.first { it.runtimeSessionId == "rt-research" }
        assertEquals(told("research"), chat.originOf("same"))

        // A new chat's too. A home that is no profile's is called "custom", which nothing can be asked for by.
        for ((name, known) in listOf("work" to "work", "custom" to null)) {
            runsAs = name
            val new = host.open(FakeGateway.URL, null, null)
            assertTrue(new.send("Hello"))
            assertEquals(told(known), new.originOf("same"))
        }
        host.close()
        gateway.client.close()
    }

    /**
     * The chats `same` of the profiles `research` and `default`, the launch profile, open at once in two windows on one
     * connection. On the session authority they go by their stored id, which only the epoch of their events tells apart.
     */
    private class ChatsOfOneId(scope: CoroutineScope) {
        val gateway = FakeGateway(scope)
        private val windows = List(2) { ChatHost(gateway.connection, SessionsApi(gateway.client), scope) }
        lateinit var research: ChatSession
        lateinit var home: ChatSession

        /** The profile whose chat isn't attached yet: the gateway is slow to answer. */
        var slow: String? = null

        /** The profile whose chat waits on [APPROVAL]. */
        var asking: String? = null

        suspend fun open() {
            gateway.http = { json("""{"session_id":"same","messages":[{"id":1,"role":"user","content":"Hello","timestamp":1.0}]}""") }
            gateway.ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            gateway.answer = { call ->
                val profile = call.param("profile") ?: "default"
                val stream = """"replay_epoch":"epoch-$profile","last_sequence":0"""
                when (call.method) {
                    "session.resume" -> """{"session_id":"same","stored_session_id":"same","running":false,$stream,""" +
                        """"subscription_id":"sub-$profile","info":{"profile_name":"$profile"}}"""
                    "session.events.since" -> """{"events":[],"latest_seq":0,$stream,"truncated":false,"snapshot_required":false,""" +
                        """"count":0,"open_requests":[${if (profile == asking) """{"id":"srq-1"}""" else ""}]}"""
                    else -> "{}"
                }.takeUnless { profile == slow }
            }
            gateway.start()
            research = windows[0].open(FakeGateway.URL, "same", "Theirs", "research")
            research.state.first { it.historyRead && it.runtimeSessionId != null }
            home = windows[1].open(FakeGateway.URL, "same", "Ours", null)
            home.state.first { it.historyRead && it.runtimeSessionId != null }
        }

        fun push(profile: String, type: String, seq: Int, payload: String = "{}") = gateway.socket.push(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"same","payload":$payload,""" +
                """"replay_epoch":"epoch-$profile","seq":$seq,"execution_generation":1}}""",
        )

        fun close() {
            windows.forEach { it.close() }
            gateway.client.close()
        }
    }

    private val ChatSession.said get() = state.value.messages.filterIsInstance<ChatMessage.Assistant>().map { it.text }

    @Test
    fun chatsOfOneIdOpenAtOnceEachGetTheirOwnTurnsAndSendToTheirOwnProfile() = runTest {
        val chats = ChatsOfOneId(backgroundScope).apply { open() }
        val (research, home) = chats.research to chats.home
        chats.push("research", "message.start", 1)
        chats.push("research", "message.delta", 2, """{"text":"Only in research"}""")
        research.state.first { it.running && research.said == listOf("Only in research") }
        assertFalse(home.state.value.running)
        assertEquals(emptyList(), home.said)
        chats.push("default", "message.start", 1)
        chats.push("default", "message.delta", 2, """{"text":"Only at home"}""")
        home.state.first { it.running && home.said == listOf("Only at home") }
        assertEquals(listOf("Only in research"), research.said)

        chats.push("research", "message.complete", 3, """{"text":"Only in research","status":"complete"}""")
        research.state.first { !it.running }
        assertTrue(home.state.value.running)
        chats.push("default", "message.complete", 3, """{"text":"Only at home","status":"complete"}""")
        home.state.first { !it.running }
        assertTrue(research.send("To research"))
        assertTrue(home.send("To home"))
        assertEquals(
            listOf(Triple("same", "research", "To research"), Triple("same", "default", "To home")),
            chats.gateway.sent("prompt.submit").map { Triple(it.param("session_id"), it.param("profile"), it.param("text")) },
        )
        // Its row is the one asked for, whatever it goes by here: what a plugin's card is read by.
        assertEquals("same", (home.state.value.attachment as Attachment.Attached).resumedFrom)
        chats.close()
    }

    @Test
    fun anApprovalAskedWhileChatsOfOneIdAreAttachedAgainShowsInItsOwnAlone() = runTest {
        val chats = ChatsOfOneId(backgroundScope).apply { open() }
        val before = (chats.gateway.connection.state.value as ConnectionState.Connected).client
        val id = chats.home.state.value.runtimeSessionId
        // The link drops, and the chat that was opened first is the last to be attached to the next.
        chats.slow = "research"
        chats.asking = "default"
        chats.gateway.socket.serverClose(1006, "gone")
        val client = chats.gateway.connection.state.filterIsInstance<ConnectionState.Connected>().first { it.client !== before }.client
        runCurrent()
        assertTrue(chats.home.isAttachedTo(client))
        assertFalse(chats.research.isAttachedTo(client))
        // Not by the other's id, which what followed that one on the last socket still knows it by.
        assertEquals(id, chats.home.state.value.runtimeSessionId)

        chats.gateway.socket.push(APPROVAL)
        chats.home.state.first { it.inputRequests.isNotEmpty() }
        assertEquals(emptyList(), chats.research.state.value.inputRequests)
        chats.close()
    }

    @Test
    fun profileInvalidationIsImmediateAndReturningToTheSameChatMakesAFreshSource() = runTest {
        val gateway = FakeGateway(backgroundScope)
        val host = ChatHost(gateway.connection, SessionsApi(gateway.client), backgroundScope)
        val first = host.open(FakeGateway.URL, "s1", "First", "work")
        assertSame(first, host.open(FakeGateway.URL, "s1", "First", "work"))
        val captured = first.ownerVersion
        host.invalidateOwner() // A completed selection leaves work, before its home screen can replace the source.
        host.invalidateOwner() // Another completed selection returns to work before a collector runs.
        assertSame(first, host.session.value)
        assertNotEquals(captured, host.ownerVersion.value)
        val reopened = host.open(FakeGateway.URL, "s1", "First", "work")
        assertNotSame(first, reopened)
        assertEquals(host.ownerVersion.value, reopened.ownerVersion)
        assertEquals(captured, first.ownerVersion)
        host.close()
        gateway.client.close()
    }

    @Test
    fun switchingChatsDoesNotEmitTransientNullSession() = runTest {
        val gateway = FakeGateway(backgroundScope)
        val host = ChatHost(gateway.connection, SessionsApi(gateway.client), backgroundScope)
        val first = host.open(FakeGateway.URL, "s1", "First", "work")
        val seen = mutableListOf<ChatSession?>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            host.session.collect { seen += it }
        }
        val second = host.open(FakeGateway.URL, "s2", "Second", "work")
        assertNotSame(first, second)
        assertFalse(seen.any { it == null }, "Switching chats must not emit a transient null session")
        assertEquals(listOf<ChatSession?>(first, second), seen)

        host.close()
        assertEquals(null, seen.last())
        collector.cancel()
        gateway.client.close()
    }

    private companion object {
        /** The owner asking whoever has a chat `same` open (gateway/session_server_requests.py `_ask`). */
        const val APPROVAL = """{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"same","command":"rm -r build"}}"""
    }
}
