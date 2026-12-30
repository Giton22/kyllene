package dev.hermeskotlin.core.rpc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a gateway running its chats on the session authority gets from [JsonRpcClient], and what an older one gets. */
class AuthorityRequestsTest {

    /** A client on [transport], greeted by a gateway that says whether it runs on the session [authority]. */
    private suspend fun TestScope.connect(transport: FakeTransport, authority: Boolean, names: ChatNames = ChatNames()): JsonRpcClient {
        val client = JsonRpcClient(transport, chatNames = names)
        backgroundScope.launch { runCatching { client.run() } }
        transport.push(if (authority) AUTHORITY_READY else FakeGateway.QUIET_READY)
        client.ready.await()
        return client
    }

    /** Sends [method] with [params], answers it with [result] and returns the params as they went out. */
    private suspend fun CoroutineScope.call(
        client: JsonRpcClient,
        transport: FakeTransport,
        method: String,
        params: JsonObject,
        result: String = "{}",
    ): JsonObject {
        val before = transport.sent.value.size
        val reply = async { client.request(method, params) }
        val sent = transport.sent.first { list -> list.drop(before).any { it.method() == method } }
            .drop(before).first { it.method() == method }
        transport.push("""{"jsonrpc":"2.0","id":"${sent["id"]!!.jsonPrimitive.content}","result":$result}""")
        reply.await()
        return sent["params"]!!.jsonObject
    }

    private fun JsonObject.method() = this["method"]?.jsonPrimitive?.content
    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.content

    @Test
    fun anOlderGatewayGetsRequestsAsTheyAre() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = false)
        assertFalse(client.sessionAuthority)

        val create = call(client, transport, "session.create", kylleneCreate())
        assertEquals(kylleneCreate(), create)
        val submit = call(client, transport, "prompt.submit", buildJsonObject {
            put("session_id", "rt1")
            put("text", "hi")
        })
        assertNull(submit["submission_id"])
    }

    @Test
    fun theSessionAuthorityGetsACreateItsContractTakes() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        assertTrue(client.sessionAuthority)

        val create = call(client, transport, "session.create", kylleneCreate())

        // Every key is one tui_gateway/contracts/canonical_sessions.py CanonicalCreateParams declares.
        assertTrue(CANONICAL_CREATE_KEYS.containsAll(create.keys), "${create.keys - CANONICAL_CREATE_KEYS}")
        assertEquals("gui", create.text("source"))
        assertEquals("high", create.text("reasoning"))
        assertEquals("priority", create.text("service_tier"))
        assertNotNull(create.text("request_id"))
        // What it has the same names for goes as it is.
        assertEquals("/home/me/project", create.text("cwd"))
        assertEquals("test-model", create.text("model"))
        assertEquals("work", create.text("profile"))
    }

    @Test
    fun aFastPickTurnedOffAsksForTheNormalTier() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)

        val create = call(client, transport, "session.create", buildJsonObject {
            put("source", "desktop")
            put("fast", false)
        })

        assertEquals("normal", create.text("service_tier"))
        assertNull(create["fast"])
    }

    @Test
    fun aSendCarriesASubmissionIdAndKeepsOneItHas() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)

        val first = call(client, transport, "prompt.submit", buildJsonObject {
            put("session_id", "rt1")
            put("text", "hi")
        })
        val second = call(client, transport, "prompt.submit", buildJsonObject {
            put("session_id", "rt1")
            put("text", "again")
        })
        val given = call(client, transport, "prompt.submit", buildJsonObject {
            put("session_id", "rt1")
            put("text", "again")
            put("submission_id", "mine")
        })

        assertNotNull(first.text("submission_id"))
        // Each send is its own: the gateway answers a repeated id with the first one's receipt.
        assertTrue(first.text("submission_id") != second.text("submission_id"))
        assertEquals("mine", given.text("submission_id"))
    }

    @Test
    fun everyRequestAboutANamedProfilesChatCarriesThatProfile() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        call(client, transport, "session.resume", buildJsonObject {
            put("session_id", "stored-w")
            put("profile", "work")
            put("source", "desktop")
        }, result = """{"session_id":"rt-w","running":false}""")
        call(client, transport, "session.create", buildJsonObject { put("source", "desktop") }, result = """{"session_id":"rt-d"}""")

        // The gateway routed the named profile's chat to that profile's own connection; only it can take the send.
        val submit = call(client, transport, "prompt.submit", buildJsonObject {
            put("session_id", "rt-w")
            put("text", "hi")
        })
        val interrupt = call(client, transport, "session.interrupt", buildJsonObject { put("session_id", "rt-w") })
        val launchProfile = call(client, transport, "prompt.submit", buildJsonObject {
            put("session_id", "rt-d")
            put("text", "hi")
        })

        assertEquals("work", submit.text("profile"))
        assertEquals("work", interrupt.text("profile"))
        assertNull(launchProfile["profile"])
    }

    @Test
    fun anOlderGatewayGetsNoProfileItWasNotSent() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = false)
        call(client, transport, "session.resume", buildJsonObject {
            put("session_id", "stored-w")
            put("profile", "work")
        }, result = """{"session_id":"rt-w"}""")

        val submit = call(client, transport, "prompt.submit", buildJsonObject {
            put("session_id", "rt-w")
            put("text", "hi")
        })

        assertNull(submit["profile"])
    }

    @Test
    fun twoChatsOfOneIdAreToldApart() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val events = heard(client)
        val home = open(client, transport, "default")
        val work = open(client, transport, "work")
        assertEquals("same", home)
        assertNotEquals(home, work)

        // Each is asked about by its own id, in its own profile.
        for ((id, profile) in listOf(home to "default", work to "work")) {
            val submit = call(client, transport, "prompt.submit", chat(id))
            assertEquals("same" to profile, submit.text("session_id") to submit.text("profile"))
        }
        // What the gateway says about either names only that id, and the epoch its events count in.
        transport.push(event("message.delta", "work"))
        transport.push(event("session.info", "work", """{"session_id":"same","revision":3}"""))
        transport.push(event("message.delta", "default"))
        transport.push("""{"jsonrpc":"2.0","method":"event","params":{"type":"session.replay_gap","session_id":"same","payload":{"replay_epoch":"epoch-work"}}}""")
        runCurrent()
        assertEquals(listOf(work, work, home, work), events.map { it.sessionId })
        assertEquals(work, (events[1].payload as JsonObject).text("session_id"))
        for (id in listOf(home, work)) {
            val missed = answer(
                client, transport, "session.events.since", chat(id),
                """{"events":[{"session_id":"same","seq":2}],"open_requests":[{"id":"srq-1","params":{"session_id":"same"}}]}""",
            ).jsonObject
            assertEquals(id, missed["events"]!!.jsonArray.single().jsonObject.text("session_id"))
            assertEquals(id, missed["open_requests"]!!.jsonArray.single().jsonObject["params"]!!.jsonObject.text("session_id"))
        }

        // Each holds its own subscription, and letting go of one leaves the other's id and events alone.
        assertEquals("sub-default" to "sub-work", client.subscriptionOf(home) to client.subscriptionOf(work))
        val detach = call(client, transport, "session.detach", buildJsonObject {
            put("session_id", home)
            put("subscription_id", "sub-default")
        })
        assertEquals("same", detach.text("session_id"))
        assertEquals(setOf(work), client.subscribedSessions())
        events.clear()
        transport.push(event("message.delta", "work"))
        runCurrent()
        assertEquals(listOf(work), events.map { it.sessionId })
    }

    @Test
    fun aCallThatOpensAChatSaysItselfWhichProfilesItIs() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        assertEquals("same", open(client, transport, "work"))
        // Opened without a name it is the launch profile's, not that of the chat already open by this id.
        val resume = call(client, transport, "session.resume", chat("same"), resumed("default"))
        assertNull(resume["profile"])

        val home = "same\u001fdefault"
        assertEquals("sub-default", client.subscriptionOf(home))
        for ((id, profile) in listOf(home to "default", "same" to "work")) {
            val submit = call(client, transport, "prompt.submit", chat(id))
            assertEquals("same" to profile, submit.text("session_id") to submit.text("profile"))
        }
    }

    @Test
    fun aChatOpenedAgainIsTheSameOneWhateverNameItGoesBy() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val events = heard(client)
        call(client, transport, "session.resume", chat("same"), resumed("default"))
        // By its profile's name, and once nobody was attached to it, which starts its events anew.
        assertEquals("same", open(client, transport, "default", epoch = "later"))
        // Of a messaging app's chat the gateway doesn't say whose it is.
        assertEquals("same", open(client, transport, "default", epoch = "later", says = null))
        call(client, transport, "session.resume", chat("same"), resumed(null, "later", "sub-default"))
        transport.push(event("message.delta", "later", epoch = "later"))
        runCurrent()
        assertEquals(listOf<String?>("same"), events.map { it.sessionId })
        assertEquals(setOf("same"), client.subscribedSessions())
    }

    @Test
    fun aChatKeepsItsIdOnTheNextSocketWhicheverOpensFirst() = runTest {
        val names = ChatNames()
        val before = FakeTransport().let { it to connect(it, authority = true, names) }
        val home = open(before.second, before.first, "default")
        val work = open(before.second, before.first, "work")

        val transport = FakeTransport()
        val client = connect(transport, authority = true, names)
        val events = heard(client)
        // Asked about before it is attached again, as from its notification.
        val submit = call(client, transport, "prompt.submit", chat(work))
        assertEquals("same" to "work", submit.text("session_id") to submit.text("profile"))
        // Its events can come before the answer; until then they aren't taken for the other's, which had the id.
        val opening = async { client.request("session.resume", chat("same", "work")).jsonObject.text("session_id") }
        val sent = transport.awaitSent { it.method() == "session.resume" }
        transport.push(event("message.start", "work"))
        runCurrent()
        assertEquals(emptyList(), events.toList())
        transport.push(reply(sent, resumed("work")))
        assertEquals(work, opening.await())
        assertEquals(home, open(client, transport, "default"))
        runCurrent()
        assertEquals(listOf<String?>(work), events.map { it.sessionId })
    }

    @Test
    fun anEventThatMayBeOfAChatBeingOpenedWaitsForTheAnswer() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val events = heard(client)
        val home = open(client, transport, "default")

        // The gateway attaches the chat before it answers, so its events can come first.
        val opening = async { client.request("session.resume", chat("same", "work")).jsonObject.text("session_id") }
        val sent = transport.awaitSent { it.method() == "session.resume" && it["params"]!!.jsonObject.text("profile") == "work" }
        transport.push(event("message.start", "work"))
        transport.push(event("message.delta", "default"))
        runCurrent()
        assertEquals(listOf(home), events.map { it.sessionId })
        transport.push(reply(sent, resumed("work")))
        transport.push(event("message.delta", "work"))
        runCurrent()
        val work = opening.await()
        assertEquals(listOf(home, work, work), events.map { it.sessionId })
        assertEquals(listOf("message.delta", "message.start", "message.delta"), events.map { it.type })
    }

    @Test
    fun aCompressedChatIsToldFromTheOneOpenByItsNewestId() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val events = heard(client)
        val home = open(client, transport, "default")
        // Asked for by the id it had before.
        val opening = async { client.request("session.resume", chat("before", "work")).jsonObject.text("session_id") }
        val sent = transport.awaitSent { it["params"]?.jsonObject?.text("session_id") == "before" }
        transport.push(event("message.start", "work"))
        runCurrent()
        assertEquals(emptyList(), events.toList())
        transport.push(reply(sent, resumed("work")))
        runCurrent()
        assertEquals(listOf(opening.await()), events.map { it.sessionId })
        assertNotEquals(home, events.single().sessionId)
    }

    @Test
    fun noEventWaitsForAChatThatHasNothingToDoWithIt() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val events = heard(client)
        open(client, transport, "default")
        // One being opened by an id of its own, and an event of the open one that says it began anew.
        backgroundScope.launch { client.request("session.resume", chat("other", "default")) }
        transport.awaitSent { it["params"]?.jsonObject?.text("session_id") == "other" }
        transport.push(event("message.start", "default").replace("\"same\"", "\"other\""))
        transport.push(event("message.delta", "default", epoch = "anew"))
        runCurrent()
        assertEquals(listOf<String?>("other", "same"), events.map { it.sessionId })
    }

    @Test
    fun aChatLeftBeforeItOpenedIsStillToldApart() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val events = heard(client)
        val home = open(client, transport, "default")
        val opening = launch { client.request("session.resume", chat("same", "work")) }
        val sent = transport.awaitSent { it.method() == "session.resume" && it["params"]!!.jsonObject.text("profile") == "work" }
        opening.cancelAndJoin()

        // Attached all the same, so its events come.
        transport.push(reply(sent, resumed("work")))
        transport.push(event("message.delta", "work"))
        transport.push(event("message.delta", "default"))
        runCurrent()
        assertEquals(listOf("same\u001fwork", home), events.map { it.sessionId })
    }

    @Test
    fun anEventOfNoOpenChatIsLostRatherThanShownInAnothers() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val events = heard(client)
        open(client, transport, "default")
        val opening = async { runCatching { client.request("session.resume", chat("same", "work")) } }
        val sent = transport.awaitSent { it.method() == "session.resume" && it["params"]!!.jsonObject.text("profile") == "work" }
        transport.push(event("message.delta", "work"))
        transport.push("""{"jsonrpc":"2.0","id":"${sent["id"]!!.jsonPrimitive.content}","error":{"code":4001,"message":"profile_mismatch"}}""")
        assertTrue(opening.await().isFailure)
        transport.push(event("message.delta", "work"))
        runCurrent()
        assertEquals(emptyList(), events.toList())
    }

    @Test
    fun aServerRequestGoesToTheChatThatHasItOpen() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val requests = asked(client)
        val home = open(client, transport, "default")
        // The only chat of its id: nothing to find out.
        transport.push(SUDO)
        runCurrent()
        assertEquals(listOf<String?>(home), requests.map { it.sessionId })
        assertEquals(emptyList(), transport.probes())

        val work = open(client, transport, "work")
        requests.clear()
        transport.push(SUDO)
        assertEquals("default", says(transport, 0, """[{"id":"srq-0"}]"""))
        assertEquals("work", says(transport, 1, """[{"id":"srq-1"}]"""))
        runCurrent()
        assertEquals(listOf<String?>(work), requests.map { it.sessionId })
        assertEquals("srq-1", requests.single().id)
    }

    @Test
    fun aServerRequestThatComesBeforeItsChatIsOpenWaitsForIt() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val requests = asked(client)
        open(client, transport, "default")
        val opening = async { client.request("session.resume", chat("same", "work")).jsonObject.text("session_id") }
        val sent = transport.awaitSent { it.method() == "session.resume" && it["params"]!!.jsonObject.text("profile") == "work" }
        transport.push(SUDO)
        assertEquals("default", says(transport, 0, "[]"))
        runCurrent()
        assertEquals(emptyList(), requests.toList())
        transport.push(reply(sent, resumed("work")))
        assertEquals("work", says(transport, 1, """[{"id":"srq-1"}]"""))
        runCurrent()
        assertEquals(listOf<String?>(opening.await()), requests.map { it.sessionId })
    }

    @Test
    fun aServerRequestShowsInNoChatWhenTheGatewayCantSayWhose() = runTest {
        val transport = FakeTransport()
        val client = connect(transport, authority = true)
        val requests = asked(client)
        val home = open(client, transport, "default")
        open(client, transport, "work")
        transport.push(SUDO)
        // Up to v0.22.5 the answer has no `open_requests`.
        repeat(2) { says(transport, it, null) }
        runCurrent()
        assertEquals(emptyList(), requests.toList())

        // With the other closed there is no doubt.
        call(client, transport, "session.detach", buildJsonObject {
            put("session_id", "same\u001fwork")
            put("subscription_id", "sub-work")
        })
        transport.push(SUDO)
        says(transport, 2, null)
        runCurrent()
        assertEquals(listOf<String?>(home), requests.map { it.sessionId })
    }

    /** The server requests [client] hands the app, from now on. */
    private fun TestScope.asked(client: JsonRpcClient): MutableList<ServerRequest> = mutableListOf<ServerRequest>().also { requests ->
        backgroundScope.launch { client.serverRequests.collect { requests += it } }
        runCurrent()
    }

    private fun FakeTransport.probes() = sent.value.filter { it.method() == "session.events.since" }

    /** Answers the [nth] question of what a chat has open with [open] (null: not said), and returns whose it was about. */
    private suspend fun says(transport: FakeTransport, nth: Int, open: String?): String? {
        val sent = transport.sent.first { transport.probes().size > nth }.let { transport.probes()[nth] }
        transport.push(reply(sent, """{"events":[]${open?.let { ""","open_requests":$it""" }.orEmpty()}}"""))
        return sent["params"]!!.jsonObject.text("profile")
    }

    /** What [client] tells the app, from now on. */
    private fun TestScope.heard(client: JsonRpcClient): MutableList<GatewayEvent> = mutableListOf<GatewayEvent>().also { events ->
        backgroundScope.launch { client.events.collect { events += it } }
        runCurrent()
    }

    /** Opens [profile]'s chat `same` by its name; answers the id the app knows it by. [says] is whose the gateway says it is. */
    private suspend fun CoroutineScope.open(
        client: JsonRpcClient, transport: FakeTransport, profile: String, epoch: String = "epoch-$profile", says: String? = profile,
    ): String = answer(client, transport, "session.resume", chat("same", profile), resumed(says, epoch, "sub-$profile"))
        .jsonObject.text("session_id")!!

    /** [call], for what the app gets back. */
    private suspend fun CoroutineScope.answer(
        client: JsonRpcClient, transport: FakeTransport, method: String, params: JsonObject, result: String,
    ): JsonElement {
        val before = transport.sent.value.size
        val answer = async { client.request(method, params) }
        val sent = transport.sent.first { list -> list.drop(before).any { it.method() == method } }.drop(before).first { it.method() == method }
        transport.push(reply(sent, result))
        return answer.await()
    }

    private fun reply(sent: JsonObject, result: String) =
        """{"jsonrpc":"2.0","id":"${sent["id"]!!.jsonPrimitive.content}","result":$result}"""

    private fun chat(id: String, profile: String? = null) = buildJsonObject {
        put("session_id", id)
        profile?.let { put("profile", it) }
    }

    /** `session.resume`'s answer about the chat `same` (gateway/session_controls.py `resume`), trimmed. */
    private fun resumed(profile: String?, epoch: String = "epoch-$profile", subscription: String = "sub-$profile") =
        """{"session_id":"same","stored_session_id":"same","running":false,"replay_epoch":"$epoch","last_sequence":0,""" +
            """"subscription_id":"$subscription","info":{${profile?.let { """"profile_name":"$it"""" }.orEmpty()}},"open_requests":[]}"""

    /** An event of [profile]'s chat `same` (gateway/session_events.py `SessionEvents.publish`). */
    private fun event(type: String, profile: String, payload: String = "{}", epoch: String = "epoch-$profile") =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"same","payload":$payload,"replay_epoch":"$epoch","seq":1}}"""

    /** A new chat's `session.create` as [dev.hermeskotlin.core.chat.ChatSession] makes it. */
    private fun kylleneCreate() = buildJsonObject {
        put("profile", "work")
        put("source", "desktop")
        put("cols", 80)
        put("cwd", "/home/me/project")
        put("model", "test-model")
        put("provider", "custom")
        put("reasoning_effort", "high")
        put("fast", true)
        putJsonArray("messages") { addJsonObject { put("role", "user") } }
    }

    private companion object {
        /** The owner asking the viewers of a chat `same` for a password (gateway/session_server_requests.py `_ask`). */
        const val SUDO = """{"jsonrpc":"2.0","id":"srq-1","method":"sudo","params":{"session_id":"same"}}"""

        val AUTHORITY_READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""

        /** tui_gateway/contracts/canonical_sessions.py `CanonicalCreateParams` (with ProfileParams' `profile`). */
        val CANONICAL_CREATE_KEYS = setOf(
            "profile", "request_id", "source", "cwd", "row_cwd", "model", "provider", "base_url", "api_key", "toolsets",
            "reasoning", "max_turns", "ignore_rules", "yolo", "safe_mode", "ignore_user_config", "skills", "checkpoints",
            "accept_hooks", "pass_session_id", "editor", "title", "hidden", "follow_profile_config", "service_tier",
            "cwd_explicit", "run_budget", "verbose", "client_env", "client",
        )
    }
}
