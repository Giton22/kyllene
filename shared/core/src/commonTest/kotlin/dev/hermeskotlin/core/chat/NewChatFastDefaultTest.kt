package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.isCall
import dev.hermeskotlin.core.rpc.param
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A new chat on a profile with Fast on by default (`agent.service_tier: priority`) shows Fast as on before its first
 * send (#603): it reads the profile's tier the way it reads its thinking level, and keeps it apart from the chat's
 * own pick so the first `session.create` still leaves the tier to the profile.
 */
class NewChatFastDefaultTest {

    private val url = FakeGateway.URL

    private val authorityReady =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""

    /**
     * A gateway whose profile has the tier [tier]. `config.get` answers per key as tui_gateway/methods_config.py
     * (`_cfg_get_fast`) and gateway/session_config.py (`_fast`) do without a session: `fast`, `ultrafast` or
     * `normal`. [tier] null leaves the read unanswered; a value starting `error:` turns it down.
     */
    private suspend fun gateway(scope: CoroutineScope, tier: String? = "fast", authority: Boolean = false) =
        FakeGateway(scope, reconnects = false).apply {
            if (authority) ready = { authorityReady }
            answer = { call ->
                when (call.method) {
                    "config.get" -> when (call.param("key")) {
                        "fast" -> tier?.let { if (it.startsWith("error:")) it else """{"value":"$it"}""" }
                        "reasoning" -> """{"value":"medium","display":"hide"}"""
                        else -> "{}"
                    }
                    // The session runs on the tier it was given, else the profile's (Fast here).
                    "session.create" -> {
                        val fast = call.param("fast")?.toBoolean() ?: call.param("service_tier")?.let { it == "priority" } ?: true
                        """{"session_id":"rt9","stored_session_id":"stored-9","info":{"model":"m1","provider":"p1","fast":$fast}}"""
                    }
                    "prompt.submit" -> """{"status":"streaming"}"""
                    else -> "{}"
                }
            }
            http = { error("unexpected ${it.url}") }
            start(awaitConnected = false)
        }

    private fun TestScope.chat(gateway: FakeGateway) =
        ChatSession(url, null, null, gateway.connection, SessionsApi(gateway.client), backgroundScope, profile = "work")

    private fun JsonObject.params() = getValue("params").jsonObject

    /**
     * Lets the reads a new chat makes on connecting land: the reasoning one (which every supported gateway answers)
     * and whatever came in with it, so a missing `fast` read fails at once rather than hanging the test.
     */
    private suspend fun TestScope.settled(chat: ChatSession): ChatState {
        chat.state.first { it.profileReasoningEffort != null }
        testScheduler.runCurrent()
        return chat.state.value
    }

    private fun FakeGateway.fastRead() = sent("config.get").singleOrNull { it.param("key") == "fast" }
        ?: error("no session-less config.get fast; config.get keys sent: ${sent("config.get").map { it.param("key") }}")

    private suspend fun showsTheProfilesFastBeforeTheFirstSend(scope: TestScope, authority: Boolean) = with(scope) {
        val gateway = gateway(backgroundScope, authority = authority)
        val chat = chat(gateway)
        chat.start()

        val state = settled(chat)
        assertEquals(true, state.profileFast)
        // The profile's default, not the chat's own pick.
        assertNull(state.fast)
        val read = gateway.fastRead()
        assertEquals("work", read.param("profile"))
        assertNull(read.param("session_id"))

        assertTrue(chat.send("hi"))
        val create = gateway.socket.awaitSent { it.isCall("session.create") }.params()
        // Omitted, the session inherits the profile's tier (and keeps following it); sent, it would be pinned.
        assertTrue("fast" !in create, "session.create params: $create")
        assertTrue("service_tier" !in create, "session.create params: $create")
        assertEquals(true, chat.state.first { it.fast != null }.fast)
    }

    @Test
    fun aNewChatShowsTheProfilesFastBeforeItsFirstSend() = runTest { showsTheProfilesFastBeforeTheFirstSend(this, authority = false) }

    @Test
    fun onTheSessionAuthorityANewChatShowsTheProfilesFastBeforeItsFirstSend() =
        runTest { showsTheProfilesFastBeforeTheFirstSend(this, authority = true) }

    @Test
    fun theReasoningReadStillGoesFirst() = runTest {
        val gateway = gateway(backgroundScope)
        val chat = chat(gateway)
        chat.start()
        settled(chat)
        gateway.fastRead()

        assertEquals(listOf("reasoning", "fast"), gateway.sent("config.get").map { it.param("key") })
    }

    @Test
    fun aNormalTierShowsFastOff() = runTest {
        val gateway = gateway(backgroundScope, tier = "normal")
        val chat = chat(gateway)
        chat.start()

        val state = settled(chat)
        gateway.fastRead()
        assertEquals(false, state.profileFast)
        assertNull(state.fast)
    }

    @Test
    fun anUltrafastTierShowsFastOn() = runTest {
        val gateway = gateway(backgroundScope, tier = "ultrafast")
        val chat = chat(gateway)
        chat.start()

        assertEquals(true, settled(chat).profileFast)
    }

    @Test
    fun aFailedReadLeavesItUnknownAndTheChatStillSends() = runTest {
        val gateway = gateway(backgroundScope, tier = "error:5000")
        gateway.connection.state.first { it is ConnectionState.Connected }
        val chat = chat(gateway)
        chat.start()
        settled(chat)
        gateway.fastRead()

        assertNull(chat.state.value.profileFast)
        assertNull(chat.state.value.error)
        assertTrue(chat.send("hi"))
        val create = gateway.socket.awaitSent { it.isCall("session.create") }.params()
        assertTrue("fast" !in create, "session.create params: $create")
    }

    private suspend fun aPickBeforeTheReadLandsWins(scope: TestScope, authority: Boolean) = with(scope) {
        val gateway = gateway(backgroundScope, tier = null, authority = authority)
        val chat = chat(gateway)
        chat.start()
        settled(chat)
        val read = gateway.fastRead()

        chat.setFast(false)
        assertTrue(chat.send("hi"))
        val create = gateway.socket.awaitSent { it.isCall("session.create") }
        if (authority) assertEquals("normal", create.param("service_tier")) else assertEquals("false", create.param("fast"))

        // The profile's answer comes in late: it is still only the default, and the chat's pick stands.
        gateway.socket.push("""{"jsonrpc":"2.0","id":${read.getValue("id")},"result":{"value":"fast"}}""")
        chat.state.first { it.profileFast != null }
        assertEquals(false, chat.state.value.fast)
    }

    @Test
    fun turningFastOffBeforeTheReadLandsPinsNormal() = runTest { aPickBeforeTheReadLandsWins(this, authority = false) }

    @Test
    fun onTheSessionAuthorityTurningFastOffBeforeTheReadLandsPinsNormal() =
        runTest { aPickBeforeTheReadLandsWins(this, authority = true) }
}
