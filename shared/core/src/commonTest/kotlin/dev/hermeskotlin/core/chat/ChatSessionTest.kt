package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.cache.InMemoryOfflineDao
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.PlainSealer
import dev.hermeskotlin.core.cache.SavedTranscript
import dev.hermeskotlin.core.cache.Sealer
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.event
import dev.hermeskotlin.core.rpc.isCall
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.rpc.param
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.slash.SlashCommand
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatSessionTest {
    @Test
    fun pluginResultCannotTransferAnOldOfferToANewOwner() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"assistant","tool_calls":[{"id":"c","function":{"name":"stops","arguments":"{}"}}]},
            {"id":2,"role":"tool","tool_call_id":"c","content":"{\"kyllene_result_v1\":\"same\",\"kyllene_owner_v1\":\"original\"}"},
            {"id":3,"role":"assistant","content":"Done"}]}"""
        val method = "plugin.replacement.chat_result.v1"
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"stored-1","running":false}""",
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[{"key":"replacement","name":"replacement","status":"enabled","tools":["stops"]}]}""",
            method to """{"id":"same","revision":1,"text":"Other","final":true,
                "chat_action_v1":{"id":"a","expires":4102444800,"choice":"Stop","options":["North","West"],"field":"Time"}}""",
        ), AUTHORITY_READY)
        val chat = ChatSession(url, "stored-1", null, connection, SessionsApi(client()), backgroundScope, profile = "work")
        chat.start()
        val tool = chat.state.first { it.historyLoaded && it.runtimeSessionId == "stored-1" }
            .messages.filterIsInstance<ChatMessage.Assistant>().flatMap { it.tools }.single()
        backgroundScope.launch { chat.pluginResults(tool, StandardTestDispatcher(testScheduler)).collect { error("Rebound") } }
        testScheduler.runCurrent()
        assertFalse(transport.sent.value.any { it.isCall(method) || it.isCall("plugin.original.chat_result.v1") })
    }

    @Test
    fun pluginResultReusedCallIdKeepsEachRoundsJob() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"assistant","tool_calls":[{"id":"c","function":{"name":"stops","arguments":"{}"}}]},
            {"id":2,"role":"tool","tool_call_id":"c","content":"{\"kyllene_result_v1\":\"first\",\"kyllene_owner_v1\":\"routes\"}"},
            {"id":3,"role":"assistant","content":"First"},
            {"id":4,"role":"user","content":"Again"},
            {"id":5,"role":"assistant","tool_calls":[{"id":"c","function":{"name":"stops","arguments":"{}"}}]},
            {"id":6,"role":"tool","tool_call_id":"c","content":"{\"kyllene_result_v1\":\"second\",\"kyllene_owner_v1\":\"routes\"}"},
            {"id":7,"role":"assistant","content":"Second"}]}"""
        val read = "plugin.routes.chat_result.v1"
        val write = "plugin.routes.chat_action.v1"
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"stored-1","running":false}""",
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[{"key":"routes","name":"routes","status":"enabled","tools":["stops"]}]}""",
            read to """{"id":"first","revision":1,"text":"First","final":true,
                "chat_action_v1":{"id":"a","expires":4102444800,"choice":"Stop","options":["North","West"],"field":"Time"}}""",
            write to """{"id":"first","revision":1,"action":"a","accepted":true}""",
        ), AUTHORITY_READY)
        val chat = ChatSession(url, "stored-1", null, connection, SessionsApi(client()), backgroundScope, profile = "work")
        chat.start()
        val tools = chat.state.first { it.historyLoaded && it.runtimeSessionId == "stored-1" }
            .messages.filterIsInstance<ChatMessage.Assistant>().flatMap { it.tools }
        assertEquals(listOf("first", "second"), tools.map { it.pluginResult?.id })
        // Observe only the older card, as when the newer one is off screen.
        val first = chat.pluginResults(tools.first(), StandardTestDispatcher(testScheduler)).first()
        assertTrue(assertNotNull(first.action).submit("North", "12") { true })
        assertEquals("first", transport.sent.value.single { it.isCall(write) }.param("id"))
        assertTrue(transport.sent.value.filter { it.isCall(read) }.all { it.param("id") == "first" })
    }

    @Test
    fun pluginResultReopenedOffersWithSameJobKeepSeparateOwners() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"assistant","content":"","tool_calls":[{"id":"c1","function":{"name":"departures","arguments":"{}"}}]},
            {"id":2,"role":"tool","tool_call_id":"c1","content":"{\"kyllene_result_v1\":\"same\",\"kyllene_owner_v1\":\"routes\"}"},
            {"id":3,"role":"assistant","content":"Route ready"},
            {"id":4,"role":"user","content":"Books"},
            {"id":5,"role":"assistant","content":"","tool_calls":[{"id":"c2","function":{"name":"books","arguments":"{}"}}]},
            {"id":6,"role":"tool","tool_call_id":"c2","content":"{\"kyllene_result_v1\":\"same\",\"kyllene_owner_v1\":\"digest\"}"},
            {"id":7,"role":"assistant","content":"Digest ready"}]}"""
        fun offer(action: String) = """{"id":"same","revision":1,"text":"Sample","final":true,
            "chat_action_v1":{"id":"$action","expires":4102444800,"choice":"Choose","options":["One","Two"],"field":"Note"}}"""
        fun receipt(action: String) = """{"id":"same","revision":1,"action":"$action","accepted":true}"""
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"stored-1","running":false}""",
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[
                {"key":"routes","name":"routes","status":"enabled","tools":["departures"]},
                {"key":"digest","name":"digest","status":"enabled","tools":["books"]}]}""",
            "plugin.routes.chat_result.v1" to offer("a"),
            "plugin.digest.chat_result.v1" to offer("b"),
            "plugin.routes.chat_action.v1" to receipt("a"),
            "plugin.digest.chat_action.v1" to receipt("b"),
        ), AUTHORITY_READY)
        val chat = ChatSession(url, "stored-1", null, connection, SessionsApi(client()), backgroundScope, profile = "work")
        chat.start()
        val tools = chat.state.first { it.historyLoaded && it.runtimeSessionId == "stored-1" }
            .messages.filterIsInstance<ChatMessage.Assistant>().flatMap { it.tools }
        val snapshots = tools.map { chat.pluginResults(it, StandardTestDispatcher(testScheduler)).first() }
        assertEquals(listOf("routes", "digest"), snapshots.map { it.owner })
        assertFalse(transport.sent.value.any { it.isCall("plugin.digest.chat_action.v1") || it.isCall("plugin.routes.chat_action.v1") })
        assertTrue(assertNotNull(snapshots[1].action).submit("Two", "reading") { true })
        assertTrue(assertNotNull(snapshots[0].action).submit("One", "travel") { true })
        val sent = transport.sent.value.filter { it.isCall("plugin.digest.chat_action.v1") || it.isCall("plugin.routes.chat_action.v1") }
        assertEquals(2, sent.size)
        assertTrue(sent[0].isCall("plugin.digest.chat_action.v1"))
        assertEquals("b", sent[0].param("action"))
        assertEquals("reading", sent[0].param("value"))
        assertTrue(sent[1].isCall("plugin.routes.chat_action.v1"))
        assertEquals("a", sent[1].param("action"))
        assertEquals("travel", sent[1].param("value"))
    }

    @Test
    fun pluginResultActionsRecheckRecipientAndNeverRetry() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"stored-1","running":false}""",
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[{"key":"routes","name":"routes","status":"enabled","tools":["stops"]}]}""",
            "plugin.routes.chat_result.v1" to """{"id":"same","revision":1,"text":"Route","final":true,
                "chat_action_v1":{"id":"a","expires":4102444800,"choice":"Stop","options":["North","West"],"field":"Time"}}""",
            "plugin.routes.chat_action.v1" to """{"id":"same","revision":1,"action":"a","accepted":true}""",
        ), AUTHORITY_READY)
        val chat = ChatSession(url, "stored-1", null, connection, SessionsApi(client()), backgroundScope, profile = "work")
        chat.start()
        chat.state.first { it.historyLoaded && it.runtimeSessionId == "stored-1" }
        val tool = ToolActivity("c", "stops", completed = true, pluginResult = PluginResultRef("stops", "same", "routes"))
        val legacy = tool.copy(pluginResult = PluginResultRef("stops", "same"))
        assertNull(chat.pluginResults(legacy, StandardTestDispatcher(testScheduler)).first().action)
        suspend fun open() = assertNotNull(chat.pluginResults(tool, StandardTestDispatcher(testScheduler)).first().action)
        val action = open()
        val method = "plugin.routes.chat_action.v1"
        assertFalse(action.submit("unknown", "12") { true })
        assertFalse(action.submit("North", "12") { false })
        assertFalse(transport.sent.value.any { it.isCall(method) })
        assertTrue(action.submit("North", "12") { true })
        assertFalse(action.submit("North", "12") { true })
        val sent = transport.sent.value.single { it.isCall(method) }
        assertEquals("stored-1", sent.param("session_id"))
        assertEquals("work", sent.param("profile"))
        assertEquals("same", sent.param("id"))
        assertEquals("North", sent.param("choice"))
        assertEquals("12", sent.param("value"))
        val stale = open()
        val canned = gateway.answer
        gateway.answer = { call -> if (call.method == "plugins.manage")
            """{"plugins":[{"key":"other","name":"other","status":"enabled","tools":["stops"]}]}""" else canned(call) }
        assertFalse(stale.submit("West", "15") { true })
        assertFalse(transport.sent.value.any { it.isCall("plugin.other.chat_action.v1") })
        assertEquals(1, transport.sent.value.count { it.isCall(method) })
        gateway.answer = canned
        val outdated = open()
        gateway.answer = { call -> if (call.method == "plugin.routes.chat_result.v1")
            """{"id":"same","revision":2,"text":"Updated","final":true}""" else canned(call) }
        assertFalse(outdated.submit("North", "18") { true })
        gateway.answer = canned
        val unsupported = open()
        gateway.answer = { call -> if (call.method == "runtime.describe") """{"capabilities":[]}""" else canned(call) }
        assertFalse(unsupported.submit("North", "18") { true })
        gateway.answer = canned
        val uncertain = open()
        gateway.answer = { call -> if (call.method == method)
            """{"accepted":true,"revision":1,"id":"different","action":"a"}""" else canned(call) }
        assertFalse(uncertain.submit("North", "18") { true })
        assertFalse(uncertain.submit("North", "18") { true })
        val offline = open()
        gateway.connection.stop()
        testScheduler.runCurrent()
        assertFalse(offline.submit("North", "18") { true })
        assertEquals(2, transport.sent.value.count { it.isCall(method) })
        assertFalse(transport.sent.value.any { it.isCall("prompt.submit") || it.isCall("clarify.respond") })
    }

    @Test
    fun pluginResultUsesOnlyTheCanonicalConversationConfirmedByResume() = runTest {
        val method = "plugin.studio.chat_result.v1"
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"root","stored_session_id":"root","running":false}""",
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[{"key":"studio","name":"studio","status":"enabled","tools":["paint"]}]}""",
            method to """{"id":"job","revision":1,"text":"Lake"}""",
        ), AUTHORITY_READY)
        val chat = ChatSession(url, "stored-1", null, connection, SessionsApi(client()), backgroundScope, profile = "work")
        chat.start()
        chat.state.first { it.historyLoaded && it.runtimeSessionId == "root" }
        val tool = ToolActivity("c", "paint", completed = true, pluginResult = PluginResultRef("paint", "job"))
        val seen = mutableListOf<String>()
        for (row in listOf(tool.copy(earlier = true), tool.copy(failed = true),
            tool.copy(completed = false), tool.copy(risk = ToolRisk(listOf("warning"))), tool)) {
            backgroundScope.launch { chat.pluginResults(row, StandardTestDispatcher(testScheduler)).collect { seen.add(it.text) } }
        }
        testScheduler.runCurrent()
        assertEquals("stored-1", chat.state.value.storedSessionId)
        assertEquals("stored-1", transport.sent.value.single { it.isCall("session.resume") }.param("session_id"))
        assertEquals(listOf("Lake"), seen)
        val read = transport.sent.value.single { it.isCall(method) }
        assertEquals("root", read.param("session_id"))
        assertEquals("work", read.param("profile"))
    }

    @Test
    fun pluginResultRejectsUnconfirmedResumeAndAmbiguousOwner() = runTest {
        val tool = ToolActivity("c", "paint", completed = true, pluginResult = PluginResultRef("paint", "job"))
        val owner = """{"key":"studio","name":"studio","status":"enabled","tools":["paint"]}"""
        val other = owner.replace("studio", "other")
        for (id in listOf("unconfirmed", "stored-1")) {
            val (connection, transport) = setup(backgroundScope, mapOf(
                "session.resume" to """{"session_id":"$id","stored_session_id":"stored-1","running":false}""",
                "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
                "plugins.manage" to """{"plugins":[$owner,$other]}""",
            ), AUTHORITY_READY)
            val chat = ChatSession(url, "stored-1", null, connection, SessionsApi(client()), backgroundScope)
            chat.start()
            chat.state.first { it.historyLoaded && it.runtimeSessionId == id }
            backgroundScope.launch { chat.pluginResults(tool).collect { error("Unowned result") } }
            testScheduler.runCurrent()
            assertEquals(id == "stored-1", transport.sent.value.any { it.isCall("plugins.manage") })
            assertFalse(transport.sent.value.any { it.isCall("plugin.studio.chat_result.v1") || it.isCall("plugin.other.chat_result.v1") })
            connection.stop()
        }
    }

    @Test
    fun pluginResultDropsAReadThatLostItsConnectionDuringParsing() = runTest {
        val method = "plugin.studio.chat_result.v1"
        val (chat, transport) = authorityChat(backgroundScope, mapOf(
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[{"key":"studio","name":"studio","status":"enabled","tools":["paint"]}]}""",
            method to """{"id":"job","revision":1,"text":"Late"}""",
        )) { null }
        val tool = ToolActivity("c", "paint", completed = true, pluginResult = PluginResultRef("paint", "job"))
        var pending: Runnable? = null
        val parsing = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { pending = block }
        }
        val seen = mutableListOf<PluginResult>()
        backgroundScope.launch { chat.pluginResults(tool, parsing).collect { seen.add(it) } }
        testScheduler.runCurrent()
        assertEquals(1, transport.sent.value.count { it.isCall(method) })
        assertTrue(seen.isEmpty())
        val parse = assertNotNull(pending)
        gateway.connection.stop()
        parse.run()
        testScheduler.runCurrent()
        assertTrue(seen.isEmpty())
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun pluginResultEmptyFinalClearsProgressAndEndsReads() = runTest {
        val method = "plugin.studio.chat_result.v1"
        val (chat, transport) = authorityChat(backgroundScope, mapOf(
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[{"key":"studio","name":"studio","status":"enabled","tools":["paint"]}]}""",
            method to """{"id":"job","revision":1,"text":"Rendering"}""",
        )) { null }
        val tool = ToolActivity("c", "paint", completed = true, pluginResult = PluginResultRef("paint", "job"))
        val seen = mutableListOf<PluginResult>()
        backgroundScope.launch { chat.pluginResults(tool, StandardTestDispatcher(testScheduler)).collect { seen.add(it) } }
        testScheduler.runCurrent()
        val canned = gateway.answer
        for (revision in 2..4) {
            gateway.answer = { call -> if (call.method != method) canned(call) else
                """{"id":"job","revision":$revision,"final":${revision == 3},"files":[{"name":"../bad","base64":"YQ=="}]}""" }
            transport.push(authorityEvent(method, "a", """{"id":"job","revision":$revision}"""))
            testScheduler.advanceTimeBy(300)
        }
        assertEquals(listOf(1L, 3L), seen.map { it.revision })
        assertTrue(seen.last().final && seen.last().media.isEmpty() && seen.last().text.isEmpty())
        assertEquals(3, transport.sent.value.count { it.isCall(method) })
        fun parse(fields: String) = HermesJson.parseToJsonElement("""{"id":"job",$fields}""").jsonObject.snapshot("studio", "job")
        assertTrue(assertNotNull(parse(""""revision":1,"final":true""")).final)
        assertNull(parse(""""revision":0,"final":true"""))
        assertNull(parse(""""revision":1,"final":"true""""))
    }

    @Test
    fun pluginResultReopensFromStoredToolOnlyWithRegisteredOwnership() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"assistant","content":"","tool_calls":[{"id":"c","function":{"name":"tool_call","arguments":"{\"calls\":[{\"name\":\"paint\",\"arguments\":{}}]}"}}]},
            {"id":2,"role":"tool","tool_call_id":"c","content":"{\"kyllene_result_v1\":\"job\"}"},
            {"id":3,"role":"assistant","content":"Finished"}]}"""
        val (chat, transport) = authorityChat(backgroundScope) { null }
        val tool = chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().single().tools.single()
        assertEquals(PluginResultRef("paint", "job"), tool.pluginResult)
        val seen = mutableListOf<PluginResult>()
        fun observe() = backgroundScope.launch { chat.pluginResults(tool, StandardTestDispatcher(testScheduler)).collect { seen.add(it) } }
        val unsupported = observe()
        testScheduler.runCurrent()
        unsupported.cancel()
        assertFalse(transport.sent.value.any { it.isCall("plugins.manage") })
        var registered = "other"
        val canned = gateway.answer
        gateway.answer = { call ->
            when (call.method) {
                "runtime.describe" -> """{"capabilities":["plugin-rpc-v1"]}"""
                "plugins.manage" -> """{"plugins":[{"key":"studio","name":"studio","status":"enabled","tools":["$registered"]}]}"""
                "plugin.studio.chat_result.v1" -> """{"id":"job","revision":4,"text":"Finished","final":true,
                    "view":{"v":1,"kind":"facts","rows":[{"label":"Swatches","value":"2"}]}}"""
                else -> canned(call)
            }
        }
        val unowned = observe()
        testScheduler.runCurrent()
        unowned.cancel()
        assertTrue(seen.isEmpty())
        registered = "paint"
        observe()
        testScheduler.runCurrent()
        assertEquals("Finished", seen.single().text)
        assertEquals(listOf(PluginFact("Swatches", "2")), seen.single().facts)
        assertEquals(1, transport.sent.value.count { it.isCall("plugin.studio.chat_result.v1") })
        assertFalse(transport.sent.value.any { it.isCall("prompt.submit") })
    }

    @Test
    fun pluginResultKeepsDifferentNamesForIdenticalBytesInOrder() {
        val snapshot = HermesJson.parseToJsonElement("""{"id":"job","revision":1,"files":[
            {"name":"primary.txt","base64":"SGk="},
            {"name":"secondary.txt","base64":"SGk="},
            {"name":"primary.txt","base64":"SGk="},
            {"name":"status.txt","base64":"T0s="}
        ]}""").jsonObject.snapshot("studio", "job")
        val files = assertNotNull(snapshot).media
        assertEquals(listOf("primary.txt", "secondary.txt", "status.txt"), files.map { it.name })
        assertEquals(listOf("SGk=", "SGk=", "T0s="), files.map { it.source.substringAfter("base64,") })
    }

    @Test
    fun pluginResultRejectsUnknownOrUnsafeContentWithoutLosingOrdinaryText() {
        fun snapshot(fields: String) =
            HermesJson.parseToJsonElement("""{"id":"job","revision":1,$fields}""").jsonObject.snapshot("studio", "job")
        assertNull(pluginResultRef("paint", JsonPrimitive("""{"kyllene_result_v2":"job"}""")))
        assertNull(pluginResultRef("paint", JsonPrimitive("""{"kyllene_result_v1":"../../other"}""")))
        assertNull(snapshot(""""files":[{"name":"path","url":"https://example.org"},{"name":"bad.png","base64":"???"}]"""))
        val literal = """MEDIA:/private ::preview{file="demo.html"}"""
        val result = assertNotNull(snapshot(""""text":${JsonPrimitive(literal)},"files":[{"name":"movie.mp4","base64":"YQ=="},{"name":"recording.wav","base64":"Yg=="}]"""))
        assertEquals(literal, result.text)
        assertTrue(result.media.all { !it.isImage && !it.preview && !it.onGateway })
        assertEquals(listOf("movie.mp4", "recording.wav"), result.media.map { it.name })
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun pluginResultUpdatesAfterToolCompletionOnlyFromItsOwner() = runTest {
        val method = "plugin.studio.chat_result.v1"
        val (chat, transport) = authorityChat(backgroundScope, mapOf(
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[{"key":"studio","name":"studio","status":"enabled","tools":["paint"]}]}""",
            method to """{"id":"job","revision":1,"text":"Rendering",
                "view":{"v":1,"kind":"facts","rows":[{"label":"Swatches","value":"1"}]}}""",
        )) { null }
        transport.push(authorityEvent("tool.start", "a", """{"tool_id":"c","name":"paint"}"""))
        transport.push(authorityEvent("tool.complete", "a", """{"tool_id":"c","result":{"kyllene_result_v1":"job"}}"""))
        transport.push(authorityEvent("message.complete", "a", """{"text":"Done"}"""))
        testScheduler.runCurrent()
        val reply = chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().last()
        val tool = reply.tools.single()
        val seen = mutableListOf<PluginResult>()
        backgroundScope.launch { chat.pluginResults(tool, StandardTestDispatcher(testScheduler)).collect { seen.add(it) } }
        testScheduler.runCurrent()
        assertEquals("Rendering", seen.single().text)
        assertEquals(listOf(PluginFact("Swatches", "1")), seen.single().facts)
        assertEquals("stored-1", transport.sent.value.single { it.isCall(method) }.param("session_id"))
        val canned = gateway.answer
        var failRead = true
        gateway.answer = { call ->
            if (call.method != method) canned(call) else if (failRead) call.error(4001, "plugin_rpc_failed") else
                """{"id":"job","revision":3,"final":true,"files":[{"name":"a.png","base64":"YQ=="},{"name":"../bad","base64":"Yg=="},{"name":"b.png","base64":"Yw=="},{"name":"report.pdf","base64":"ZA=="}]}"""
        }
        fun hint(owner: String = "studio", session: String = "stored-1", revision: Int = 2) {
            transport.push(authorityEvent("plugin.$owner.chat_result.v1", "a", """{"id":"job","revision":$revision}""").replace("stored-1", session))
        }
        hint("other")
        hint(session = "another")
        hint(revision = 1)
        testScheduler.advanceTimeBy(300)
        assertEquals(1, transport.sent.value.count { it.isCall(method) })
        hint()
        testScheduler.advanceTimeBy(50)
        assertEquals("Rendering", seen.single().text)
        failRead = false
        hint(revision = 3)
        hint(revision = 1) // Replay arrives while the read is throttled.
        testScheduler.advanceTimeBy(300)
        assertEquals(listOf(1L, 3L), seen.map { it.revision })
        hint(revision = 4)
        testScheduler.advanceTimeBy(300)
        assertEquals(listOf(1L, 3L), seen.map { it.revision })
        assertTrue(seen.last().facts.isEmpty())
        assertEquals(listOf("a.png", "b.png", "report.pdf"), seen.last().media.map { it.name })
        assertEquals(listOf(true, true, false), seen.last().media.map { it.isImage })
        assertEquals(3, transport.sent.value.count { it.isCall(method) })
        assertEquals("Done", reply.text)
        assertFalse(chat.state.value.running)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun pluginResultKeepsNewestHintDuringInitialAndSubsequentReads() = runTest {
        val method = "plugin.studio.chat_result.v1"
        val (chat, transport) = authorityChat(backgroundScope, mapOf(
            "runtime.describe" to """{"capabilities":["plugin-rpc-v1"]}""",
            "plugins.manage" to """{"plugins":[{"key":"studio","name":"studio","status":"enabled","tools":["paint"]}]}""",
        )) { null }
        val reads = mutableListOf<FakeGateway.Call>()
        val canned = gateway.answer
        gateway.answer = { call -> if (call.method == method) { reads.add(call); null } else canned(call) }
        transport.push(authorityEvent("tool.start", "a", """{"tool_id":"c","name":"paint"}"""))
        transport.push(authorityEvent("tool.complete", "a", """{"tool_id":"c","result":{"kyllene_result_v1":"job"}}"""))
        testScheduler.runCurrent()
        val tool = chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().last().tools.single()
        val seen = mutableListOf<Long>()
        backgroundScope.launch { chat.pluginResults(tool, StandardTestDispatcher(testScheduler)).collect { seen.add(it.revision) } }
        testScheduler.runCurrent()
        fun hint(revision: Int) {
            transport.push(authorityEvent(method, "a", """{"id":"job","revision":$revision}"""))
        }
        fun answer(revision: Int) {
            transport.push(reads.last().reply("""{"id":"job","revision":$revision,"text":"Ready"}"""))
            testScheduler.advanceTimeBy(300)
        }
        assertEquals(1, reads.size)
        hint(3)
        hint(1)
        answer(1)
        assertEquals(2, reads.size)
        hint(5)
        hint(3)
        answer(3)
        assertEquals(3, reads.size)
        answer(5)
        assertEquals(listOf(1L, 3L, 5L), seen)
        assertEquals(3, reads.size)
    }

    private val url = FakeGateway.URL

    private var history = """{"session_id":"stored-1","messages":[
        {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"}]}"""

    /** The transcript can't be read while this is set. */
    private var historyFails = false

    /** The stored row doesn't exist yet while this is set, as for a new chat before its first prompt. */
    private var historyMissing = false

    /** Other stored sessions' transcripts by id, such as a `/bg` task's. */
    private val storedSessions = mutableMapOf<String, String>()

    /** The gateway of the latest [setup]; its client reads [history]. */
    private lateinit var gateway: FakeGateway

    private fun client() = gateway.client

    /**
     * A gateway answering each call with the canned result for its method (`{}` otherwise, [SILENT] never answers;
     * see [FakeGateway.answer]). Started but not waited on: a chat started next sees the link come up.
     */
    private suspend fun gateway(scope: CoroutineScope, results: Map<String, String>, reconnects: Boolean, ready: String? = null) =
        FakeGateway(scope, reconnects).also { gateway = it }.apply {
            ready?.let { frame -> this.ready = { frame } }
            answer = { call -> (results[call.method] ?: "{}").takeIf { it != SILENT } }
            http = { request ->
                val other = storedSessions.entries.firstOrNull { request.url.encodedPath == "/api/sessions/${it.key}/messages" }
                when {
                    other != null -> json(other.value)
                    request.url.encodedPath != "/api/sessions/stored-1/messages" -> error("unexpected ${request.url}")
                    historyFails -> json("{}", HttpStatusCode.InternalServerError)
                    historyMissing -> json("{}", HttpStatusCode.NotFound)
                    else -> json(history)
                }
            }
            start(awaitConnected = false)
        }

    private suspend fun setup(scope: CoroutineScope, results: Map<String, String>, ready: String? = null): Pair<GatewayConnection, FakeTransport> =
        gateway(scope, results, reconnects = false, ready).let { it.connection to it.socket }

    /** Like [setup], but every connect opens a fresh transport, so a dropped link comes back; the latest is last. */
    private suspend fun reconnectingSetup(
        scope: CoroutineScope,
        results: Map<String, String>,
        ready: String? = null,
    ): Pair<GatewayConnection, List<FakeTransport>> =
        gateway(scope, results, reconnects = true, ready).let { it.connection to it.sockets }

    private fun ChatMessage.textOf() = when (this) {
        is ChatMessage.User -> text
        is ChatMessage.Assistant -> text
        is ChatMessage.Command -> output
        is ChatMessage.Notice -> text
        is ChatMessage.Event -> event.toString()
    }

    @Test
    fun thumbsUpSavesTheReactionAndSubmitsTheAcknowledgmentPrompt() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"👍"}]}""",
            "prompt.submit" to """{"status":"started"}""",
        ))

        chat.react("row-2", ReplyReaction.Acknowledge) { true }

        val call = transport.awaitSent { it.isCall("message.react") }
        assertEquals("rt1", call.param("session_id"))
        assertEquals("2", call.param("row_id"))
        assertEquals("👍", call.param("emoji"))
        val reply = chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().single { it.key == "row-2" }
        assertEquals("👍", reply.userReaction)
        val prompt = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals(
            "I’ve read this. If we already agreed on a next step and it’s still pending, carry it out. " +
                "Otherwise, end the turn silently with a no-op.\n\n" +
                "The reply ends: \"Hi! What next?\"\u2063\u2063",
            prompt.param("text"),
        )
    }

    @Test
    fun everyEmojiReactionSubmitsItsPromptAsHidden() = runTest {
        for (reaction in ReplyReaction.entries) {
            val (chat, transport) = resumedChat(backgroundScope, mapOf(
                "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"${reaction.emoji}"}]}""",
                "prompt.submit" to """{"status":"started"}""",
            ))

            chat.react("row-2", reaction) { true }

            val prompt = transport.sent.value.single { it.isCall("prompt.submit") }
            assertEquals("hidden", prompt.param("display_kind"))
            assertEquals(reaction.prompt("Hi! What next?"), prompt.param("text"))
            assertTrue(chat.state.value.messages.filterIsInstance<ChatMessage.User>().last().hidden)
        }
    }

    @Test
    fun aReactionQueuedOnTheSessionAuthorityIsHidden() = runTest {
        checkDurablyQueuedReaction(ready = AUTHORITY_READY)
    }

    @Test
    fun aForwardedReactionStaysQueuedWhenStoppingTheLocalTurn() = runTest {
        checkDurablyQueuedReaction(ready = null)
    }

    private suspend fun TestScope.checkDurablyQueuedReaction(ready: String?) {
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":true,"execution_generation":1}""",
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"🔍"}]}""",
            "prompt.submit" to """{"status":"queued","admission_id":"admission","forwarded":${ready == null}}""",
            "session.interrupt" to """{"status":"interrupted"}""",
        ), ready = ready)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        chat.react("row-2", ReplyReaction.Verify) { true }

        val prompt = transport.awaitSent { it.isCall("prompt.submit") }
        assertEquals("hidden", prompt.param("display_kind"))
        assertEquals("true", prompt.param("queued"))
        if (ready != null) assertNotNull(prompt.param("submission_id"))

        assertEquals(emptyList(), chat.interrupt())
        val queued = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.hidden }
        assertTrue(queued.queued)
        assertNull(queued.check)
    }

    @Test
    fun anOlderGatewayHidesReactionsAfterTheFirstUnsupportedRequest() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf("message.react" to "error:-32601"))

        chat.react("row-2", ReplyReaction.Acknowledge) { true }
        chat.react("row-2", ReplyReaction.Verify) { true }
        val otherChat = ChatSession(url, "stored-1", "Greeting", gateway.connection, SessionsApi(client()), backgroundScope)
        otherChat.start()
        testScheduler.runCurrent()

        assertFalse(chat.state.value.replyReactionsSupported)
        assertFalse(otherChat.state.value.replyReactionsSupported)
        // Said once, so the emoji going away isn't a mystery.
        assertTrue(chat.state.value.error.orEmpty().contains("doesn't support reactions"), chat.state.value.error)
        assertEquals(1, transport.sent.value.count { it.isCall("message.react") })
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
    }

    @Test
    fun removingAReactionDoesNotSubmitAPrompt() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[]}""",
        ))

        chat.react("row-2", ReplyReaction.Acknowledge) { true }

        transport.awaitSent { it.isCall("message.react") }
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
    }

    @Test
    fun agentReactionBeforeThePromptRowIsShownReloadsOnlyItsOwnChat() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, emptyMap())
        history = """{"session_id":"stored-1","messages":[
            {"id":3,"role":"user","content":"New prompt","display_metadata":{
            "reactions":[{"author":"agent","emoji":"👍"}]}}]}"""
        val reaction = """{"row_id":3,"role":"user","reactions":[{"author":"agent","emoji":"👍"}]}"""

        transport.push(event("message.reaction", "other-chat", reaction))
        testScheduler.runCurrent()
        assertTrue(chat.state.value.messages.none { it.key == "row-3" })

        transport.push(event("message.reaction", "stored-1", reaction, seq = 42))
        testScheduler.runCurrent()
        val prompt = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.key == "row-3" }
        assertEquals("👍", prompt.agentReaction)
    }

    @Test
    fun liveAgentReactionUpdatesAnAlreadySavedPromptInTheOfflineCopy() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":false}""",
        ))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        testScheduler.runCurrent()

        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reply = gateway.http
        gateway.http = { request ->
            if (started.complete(Unit)) release.await()
            reply(this, request)
        }
        history = history.removeSuffix("]}") + """,{"id":3,"role":"user","content":"New prompt"},
            {"id":4,"role":"assistant","content":"New reply"}]}"""
        transport.push(event("message.complete", "rt1", """{"text":"New reply","status":"complete"}"""))
        started.await()

        transport.push(event("message.reaction", "stored-1",
            """{"row_id":1,"role":"user","reactions":[{"author":"agent","emoji":"👍"}]}"""))
        testScheduler.runCurrent()
        assertEquals("👍", chat.state.value.messages.filterIsInstance<ChatMessage.User>().first().agentReaction)
        release.complete(Unit)
        testScheduler.runCurrent()
        val saved = assertNotNull(cache.savedTranscript(url, null, "stored-1"))
        assertEquals("👍", saved.rows.first().agentReaction)
        assertEquals(listOf(1L, 2L, 3L, 4L), saved.rows.map { it.id })

        transport.push(event("message.reaction", "stored-1", """{"row_id":1,"role":"user","reactions":[]}"""))
        testScheduler.runCurrent()
        assertNull(cache.savedTranscript(url, null, "stored-1")?.rows?.first()?.agentReaction)
    }

    @Test
    fun legacyAgentReactionSequenceDoesNotConsumeRuntimeFrames() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, emptyMap())
        transport.push(event("message.start", "rt1", seq = 1))
        testScheduler.runCurrent()
        transport.push(event("message.reaction", "stored-1",
            """{"row_id":1,"role":"user","reactions":[{"author":"agent","emoji":"👍"}]}""", seq = 42))
        transport.push(event("message.delta", "rt1", """{"text":"Still answering"}""", seq = 2))
        testScheduler.runCurrent()
        assertEquals("👍", chat.state.value.messages.filterIsInstance<ChatMessage.User>().first().agentReaction)
        assertTrue(chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().any { it.text == "Still answering" })
    }

    @Test
    fun reactionToAnOlderUnloadedPromptDoesNotReloadTheNewestPage() = runTest {
        history = """{"session_id":"stored-1","messages":[{"id":8,"role":"user","content":"Recent prompt"}]}"""
        val (chat, transport) = authorityChat(backgroundScope) { null }
        testScheduler.runCurrent()
        val reply = gateway.http
        var reads = 0
        gateway.http = { request ->
            reads++
            reply(this, request)
        }
        transport.push(authorityEvent("message.reaction", "turn",
            """{"row_id":1,"role":"user","reactions":[{"author":"agent","emoji":"👍"}]}"""))
        testScheduler.runCurrent()
        assertEquals(0, reads)
        assertNull(chat.state.value.messages.filterIsInstance<ChatMessage.User>().single().agentReaction)

        transport.push(authorityEvent("message.reaction", "turn",
            """{"row_id":8,"role":"user","reactions":[{"author":"agent","emoji":"👍"}]}"""))
        testScheduler.runCurrent()
        assertEquals("👍", chat.state.value.messages.filterIsInstance<ChatMessage.User>().single().agentReaction)
    }

    @Test
    fun earlyAgentReactionRefreshesAPromptUncoveredByAnInFlightHistoryRead() = runTest {
        val (chat, transport) = authorityChat(backgroundScope) { null }
        testScheduler.runCurrent()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reply = gateway.http
        gateway.http = { request ->
            val snapshot = reply(this, request)
            if (started.complete(Unit)) release.await()
            snapshot
        }
        history = """{"session_id":"stored-1","messages":[{"id":8,"role":"user","content":"New prompt"}]}"""
        transport.push(authorityEvent("message.start", "turn"))
        started.await()
        transport.push(authorityEvent("message.reaction", "turn",
            """{"row_id":8,"role":"user","reactions":[{"author":"agent","emoji":"👍"}]}"""))
        testScheduler.runCurrent()
        history = """{"session_id":"stored-1","messages":[{"id":8,"role":"user","content":"New prompt",
            "display_metadata":{"reactions":[{"author":"agent","emoji":"👍"}]}}]}"""
        release.complete(Unit)
        testScheduler.runCurrent()
        assertEquals("👍", chat.state.value.messages.filterIsInstance<ChatMessage.User>().single().agentReaction)
    }

    @Test
    fun agentReactionToTheRunningPromptWaitsForItsReceiptInsteadOfReadingMidTurn() = runTest {
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a1","status":"queued"}""")) { null }
        testScheduler.runCurrent()
        val replies = chat.state.value.messages.count { it is ChatMessage.Assistant }
        assertTrue(chat.send("react to this"))
        val submission = assertNotNull(transport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id"))
        val key = chat.state.value.messages.last().key
        val reply = gateway.http
        var reads = 0
        gateway.http = { request ->
            reads++
            reply(this, request)
        }
        transport.push(event("message.start", "stored-1"))
        transport.push(event("tool.complete", "stored-1", """{"tool_id":"t1","name":"react_to_message"}"""))
        transport.push(event("message.reaction", "stored-1",
            """{"row_id":9,"role":"user","reactions":[{"author":"agent","emoji":"👍"}]}"""))
        testScheduler.runCurrent()
        // A read now would lay the turn's saved tool step beside the live reply.
        assertEquals(0, reads)
        assertTrue(chat.state.value.running)
        // A newer reaction to the same prompt replaces the held one.
        transport.push(event("message.reaction", "stored-1",
            """{"row_id":9,"role":"user","reactions":[{"author":"agent","emoji":"🚀"}]}"""))
        testScheduler.runCurrent()

        transport.push(event("message.complete", "stored-1",
            """{"text":"Done","status":"complete","persisted_turn":{"row_ids":[9,10],"complete":true,"user_row_id":9,"submission_id":"$submission"}}"""))
        val done = chat.state.first { !it.running }
        assertEquals("🚀", assertIs<ChatMessage.User>(done.messages.first { it.key == key }).agentReaction)
        testScheduler.runCurrent()
        assertEquals(0, reads)
        assertEquals(replies + 1, chat.state.value.messages.count { it is ChatMessage.Assistant })
    }

    @Test
    fun aHeldAgentReactionDoesNotOverwriteTheNewerOneAReadBrings() = runTest {
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"Old prompt"}]}"""
        val (chat, transport) = authorityChat(backgroundScope) { null }
        testScheduler.runCurrent()
        // Another client's turn: its prompt isn't shown yet, so the reaction is held while the turn's read runs.
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"Old prompt"},
            {"id":8,"role":"user","content":"New prompt","display_metadata":{"reactions":[{"author":"agent","emoji":"🚀"}]}}]}"""
        transport.push(authorityEvent("message.start", "turn"))
        transport.push(authorityEvent("message.reaction", "turn",
            """{"row_id":8,"role":"user","reactions":[{"author":"agent","emoji":"👍"}]}"""))
        testScheduler.runCurrent()
        fun shown() = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.text == "New prompt" }
        assertEquals("🚀", shown().agentReaction)

        transport.push(authorityEvent("message.complete", "turn", """{"text":"Done","status":"complete"}"""))
        testScheduler.runCurrent()
        assertEquals("🚀", shown().agentReaction)
    }

    @Test
    fun clearingAReactionSurvivesLoadingEarlierHistory() = runTest {
        val rows = (3 until HISTORY_PAGE + 3).joinToString(",") { id ->
            val role = if (id % 2 != 0) "user" else "assistant"
            val reaction = if (id == 4) ""","display_metadata":{"reactions":[{"author":"user","emoji":"👍"}]}""" else ""
            """{"id":$id,"role":"$role","content":"Message $id"$reaction}"""
        }
        history = """{"session_id":"stored-1","messages":[$rows]}"""
        val (chat, _) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":4,"reactions":[]}""",
        ))
        fun reaction() = chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>()
            .single { it.key == "row-4" }.userReaction

        assertEquals("👍", reaction())
        chat.react("row-4", ReplyReaction.Acknowledge) { true }
        assertNull(reaction())

        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"Earlier question"},{"id":2,"role":"assistant","content":"Earlier reply"}]}"""
        chat.loadOlder()

        assertTrue(chat.state.value.messages.any { it.key == "row-2" })
        assertNull(reaction())
    }

    @Test
    fun clearingAReactionUpdatesTheOfflineCopyWithoutAddingARow() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val unchangedRows = history
        history = history.replace(
            """"content":"Hi! What next?"""",
            """"content":"Hi! What next?","display_metadata":{"reactions":[{"author":"user","emoji":"👍"}]}""",
        )
        val (connection, _) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":false}""",
            "message.react" to """{"row_id":2,"reactions":[]}""",
        ))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        testScheduler.runCurrent()
        assertEquals("👍", cache.savedTranscript(url, null, "stored-1")?.rows?.last()?.userReaction)

        history = unchangedRows
        chat.react("row-2", ReplyReaction.Acknowledge) { true }
        testScheduler.runCurrent()

        val saved = assertNotNull(cache.savedTranscript(url, null, "stored-1"))
        assertEquals(listOf(1L, 2L), saved.rows.map { it.id })
        assertNull(saved.rows.last().userReaction)
    }

    @Test
    fun aSlowSavedCopyRefreshDoesNotBlockAnotherReaction() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, _) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":false}""",
            "message.react" to """{"row_id":2,"reactions":[]}""",
        ))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        testScheduler.runCurrent()

        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reply = gateway.http
        gateway.http = { request ->
            if (started.complete(Unit)) release.await()
            reply(this, request)
        }

        chat.react("row-2", ReplyReaction.Acknowledge) { true }
        started.await()
        val reacting = async { chat.react("row-2", ReplyReaction.Verify) { true } }
        testScheduler.runCurrent()
        try {
            assertTrue(reacting.isCompleted, "A cache refresh should not hold up a reaction")
        } finally {
            release.complete(Unit)
        }
        reacting.await()
    }

    @Test
    fun aRejectedReactionFollowUpCanBeResentWithoutTogglingTheEmoji() = runTest {
        // A previous application of the same reaction submitted the identical prompt.
        val earlier = checkNotNull(ReplyReaction.Acknowledge.prompt("Hi! What next?"))
        history = history.removeSuffix("]}") + """,{"id":3,"role":"user","content":${JsonPrimitive(earlier)}}]}"""
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"👍"}]}""",
            "prompt.submit" to "error:4000",
        ))
        chat.react("row-2", ReplyReaction.Acknowledge) { true }

        val failed = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.check == SendCheck.NotReceived }
        val firstPrompt = transport.sent.value.single { it.isCall("prompt.submit") }.param("text")
        assertEquals(firstPrompt, failed.text)
        assertEquals(earlier, failed.text)
        assertNull(chat.takeBack(failed.key))
        chat.retry()
        testScheduler.runCurrent()
        assertTrue(chat.state.value.messages.any { it.key == "row-3" })
        assertTrue(chat.state.value.messages.any { it.key == failed.key && it is ChatMessage.User && it.check == SendCheck.NotReceived })

        gateway.answer = { """{"status":"started"}""" }
        assertNull(chat.resend(failed.key))
        assertEquals(listOf(firstPrompt, firstPrompt), transport.sent.value.filter { it.isCall("prompt.submit") }.map { it.param("text") })
        assertEquals(1, transport.sent.value.count { it.isCall("message.react") })
    }

    @Test
    fun anEarlierIdenticalPromptDoesNotHideAnUnconfirmedReactionFollowUp() = runTest {
        val earlier = checkNotNull(ReplyReaction.Acknowledge.prompt("Hi! What next?"))
        history = history.removeSuffix("]}") + """,{"id":3,"role":"user","content":${JsonPrimitive(earlier)}}]}"""
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"👍"}]}""",
            "prompt.submit" to SILENT,
        ))
        historyFails = true
        val reacting = backgroundScope.async { chat.react("row-2", ReplyReaction.Acknowledge) { true } }
        transport.awaitSent { it.isCall("prompt.submit") }
        transport.serverClose(1006)
        reacting.await()
        val uncertain = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.check == SendCheck.Unknown }

        historyFails = false
        chat.retry()
        testScheduler.runCurrent()

        assertTrue(chat.state.value.messages.any { it.key == "row-3" })
        assertTrue(chat.state.value.messages.any { it.key == uncertain.key && it is ChatMessage.User && it.check == SendCheck.Unknown })
    }

    @Test
    fun aLocallySentReactionDoesNotSettleTheNextIdenticalReaction() = runTest {
        checkEarlierReactionDelivery(queued = false)
    }

    @Test
    fun anEarlierQueuedReactionDoesNotSettleTheNextIdenticalReaction() = runTest {
        checkEarlierReactionDelivery(queued = true)
    }

    private suspend fun TestScope.checkEarlierReactionDelivery(queued: Boolean) {
        val prompt = checkNotNull(ReplyReaction.Acknowledge.prompt("Hi! What next?"))
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"👍"}]}""",
            "prompt.submit" to if (queued) """{"status":"queued"}""" else """{"status":"started","user_row_id":3}""",
        ))
        if (queued) {
            transport.push(event("message.start", "rt1"))
            chat.state.first { it.running }
        }
        chat.react("row-2", ReplyReaction.Acknowledge) { true }
        if (!queued) {
            transport.push(event("message.complete", "rt1", """{"text":"First reply","status":"complete"}"""))
            testScheduler.runCurrent()
        }

        gateway.answer = { request ->
            when {
                request.method == "message.react" -> """{"row_id":2,"reactions":[]}"""
                else -> null
            }
        }
        chat.react("row-2", ReplyReaction.Acknowledge) { true }
        gateway.answer = { request ->
            when {
                request.method == "message.react" -> """{"row_id":2,"reactions":[{"author":"user","emoji":"👍"}]}"""
                else -> null
            }
        }
        historyFails = true
        val reacting = backgroundScope.async { chat.react("row-2", ReplyReaction.Acknowledge) { true } }
        testScheduler.runCurrent()
        assertEquals(2, transport.sent.value.count { it.isCall("prompt.submit") })
        transport.serverClose(1006)
        reacting.await()

        history = history.removeSuffix("]}") + """,{"id":3,"role":"user","display_kind":"hidden","content":${JsonPrimitive(prompt)}}]}"""
        historyFails = false
        chat.retry()
        testScheduler.runCurrent()

        assertTrue(chat.state.value.messages.any { it is ChatMessage.User && it.check == SendCheck.Unknown })
    }

    @Test
    fun anUnconfirmedReactionFollowUpSettlesOnceTheTranscriptHasIt() = runTest {
        checkSavedReactionDelivery(""" "display_kind":"hidden","display_content":"Withheld by the gateway" """)
    }

    @Test
    fun anUnconfirmedForwardedReactionSettlesFromItsSavedRow() = runTest {
        checkSavedReactionDelivery(""" "display_metadata":{"submission_id":"desktop-forward-44cd3aed3d174cca8ee32203aae36ab8"} """)
    }

    @Test
    fun aForwardingTimeoutLeavesReactionDeliveryUnknown() = runTest {
        val (chat, _) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"▶️"}]}""",
            "prompt.submit" to "error:4090:SESSION_OWNER_UNCONFIRMED",
        ))

        chat.react("row-2", ReplyReaction.Continue) { true }

        val reaction = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.hidden }
        assertEquals(SendCheck.Unknown, reaction.check)

        chat.checkDelivery(reaction.key)
        val checked = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.key == reaction.key }
        assertEquals(SendCheck.Unknown, checked.check)
    }

    private suspend fun TestScope.checkSavedReactionDelivery(metadata: String) {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"▶️"}]}""",
            "prompt.submit" to SILENT,
        ))
        historyFails = true
        val reacting = backgroundScope.async { chat.react("row-2", ReplyReaction.Continue) { true } }
        transport.awaitSent { it.isCall("prompt.submit") }
        transport.serverClose(1006)
        reacting.await()
        val uncertain = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.check == SendCheck.Unknown }

        // It did arrive: the transcript now holds it, and the uncertain copy, with its Resend, goes.
        history = history.removeSuffix("]}") + """,{"id":3,"role":"user",$metadata,"content":${JsonPrimitive(uncertain.text)}}]}"""
        historyFails = false
        chat.retry()
        testScheduler.runCurrent()

        val prompts = chat.state.value.messages.filterIsInstance<ChatMessage.User>().filter { it.text == uncertain.text }
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun aRefusedReactionFollowUpSaysWhyAndKeepsItsBubble() = runTest {
        val (chat, _) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"▶️"}]}""",
            "prompt.submit" to "error:4090:SESSION_NOT_OWNED",
        ))

        chat.react("row-2", ReplyReaction.Continue) { true }

        assertEquals(SessionRefusal.OpenElsewhere, chat.state.value.refused)
        assertNull(chat.state.value.error)
        val failed = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.check == SendCheck.NotReceived }
        gateway.answer = { """{"row_id":2,"reactions":[]}""" }
        chat.react("row-2", ReplyReaction.Continue) { true }
        assertTrue(chat.state.value.messages.none { it.key == failed.key })
    }

    @Test
    fun aReactionAlreadySetElsewhereIsSetAgainRatherThanCleared() = runTest {
        // The screen shows none, but another client set 👍 meanwhile: the first call clears it on the gateway.
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to SILENT,
            "prompt.submit" to """{"status":"started"}""",
        ))
        val reacting = async { chat.react("row-2", ReplyReaction.Acknowledge) { true } }
        val first = transport.awaitSent { it.isCall("message.react") }
        transport.push("""{"jsonrpc":"2.0","id":${first["id"]},"result":{"row_id":2,"reactions":[]}}""")
        val second = transport.awaitSent { it.isCall("message.react") && it["id"] != first["id"] }
        transport.push("""{"jsonrpc":"2.0","id":${second["id"]},"result":{"row_id":2,"reactions":[{"author":"user","emoji":"👍"}]}}""")
        reacting.await()
        testScheduler.runCurrent()

        assertEquals("👍", chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().single { it.key == "row-2" }.userReaction)
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
    }

    @Test
    fun aSecondTapOnTheSameReplyWhileItsReactionSavesIsIgnored() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to SILENT,
            "prompt.submit" to """{"status":"started"}""",
        ))
        val first = async { chat.react("row-2", ReplyReaction.Verify) { true } }
        val firstCall = transport.awaitSent { it.isCall("message.react") }
        // A double tap: the same emoji again would take it off once the first had sent its follow-up.
        chat.react("row-2", ReplyReaction.Verify) { true }
        testScheduler.runCurrent()

        transport.push("""{"jsonrpc":"2.0","id":${firstCall["id"]},"result":{"row_id":2,"reactions":[{"author":"user","emoji":"🔍"}]}}""")
        first.await()
        testScheduler.runCurrent()

        assertEquals(1, transport.sent.value.count { it.isCall("message.react") })
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
        assertEquals("🔍", chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().single { it.key == "row-2" }.userReaction)
    }

    @Test
    fun aSecondReplyReactionWaitsForTheFirstToSettle() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"First question"},{"id":2,"role":"assistant","content":"First reply"},
            {"id":3,"role":"user","content":"Second question"},{"id":4,"role":"assistant","content":"Second reply"}]}"""
        val (chat, transport) = resumedChat(backgroundScope, mapOf("message.react" to SILENT))
        val first = async { chat.react("row-2", ReplyReaction.Acknowledge) { true } }
        val firstCall = transport.awaitSent { it.isCall("message.react") }
        val second = async { chat.react("row-4", ReplyReaction.Verify) { true } }
        testScheduler.runCurrent()

        gateway.answer = { """{"row_id":4,"reactions":[{"author":"user","emoji":"🔍"}]}""" }
        transport.push("""{"jsonrpc":"2.0","id":${firstCall["id"]},"result":{"row_id":2,"reactions":[{"author":"user","emoji":"👍"}]}}""")
        first.await()
        second.await()

        assertEquals(listOf("2", "4"), transport.sent.value.filter { it.isCall("message.react") }.map { it.param("row_id") })
    }

    @Test
    fun verifySubmitsAVisiblePromptAboutTheReactedReply() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"🔍"}]}""",
            "prompt.submit" to """{"status":"started"}""",
        ))

        chat.react("row-2", ReplyReaction.Verify) { true }

        val call = transport.awaitSent { it.isCall("prompt.submit") }
        assertTrue(call.param("text").orEmpty().contains("Verify the claims"))
        assertTrue(call.param("text").orEmpty().contains("Hi! What next?"))
        // The bubble shows what was sent: no stored row id in it.
        assertFalse(call.param("text").orEmpty().contains("#2"))
        val bubble = chat.state.value.messages.filterIsInstance<ChatMessage.User>().last()
        assertFalse(bubble.text.contains("#2"), bubble.text)
    }

    @Test
    fun activeSubagentRosterRetainsActivityAndDropsFinishedAgents() = runTest {
        val live = """{"subagents":[{"subagent_id":"child-1","goal":"Read fixture","status":"running","last_tool":"read_file"}]}"""
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "subagent.list" to live,
            "process.list" to """{"processes":[]}""",
        ))
        chat.state.first { it.subagents.any { agent -> agent.id == "child-1" } }
        assertEquals(emptyList<BackgroundProcess>(), chat.processes())
        val row = assertNotNull(chat.activeSubagents()).single()
        assertEquals("Read fixture", row.goal)
        assertEquals(listOf("read_file"), row.activity)
        assertEquals("rt1", transport.awaitSent { it.isCall("subagent.list") }.param("session_id"))

        gateway.answer = { """{"subagents":[]}""" }
        assertEquals(emptyList<SubagentRow>(), chat.activeSubagents())
        assertTrue(chat.state.value.subagents.any { it.id == "child-1" })

        // An answer that fails says nothing about what runs.
        gateway.answer = { "error:4001" }
        assertNull(chat.activeSubagents())
    }

    @Test
    fun childTranscriptUsesTheAttachedParentAndOpaqueCursor() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "session.transcript" to """{"session_id":"rt1","subagent_id":"child","available":true,"running":true,"reset":false,"next_cursor":"next","rows":[{"role":"assistant","row_id":15,"text":"Still working"}]}""",
        ))

        val page = assertIs<SubagentTranscriptPage>(chat.subagentTranscript("child", "cursor"))
        assertEquals("next", page.nextCursor)
        assertEquals(15L, page.rows.single().id)
        assertEquals("Still working", page.rows.single().text)
        val request = transport.awaitSent { it.isCall("session.transcript") }
        assertEquals("rt1", request.param("session_id"))
        assertEquals("child", request.param("subagent_id"))
        assertEquals("cursor", request.param("cursor"))
    }

    @Test
    fun oldGatewayAndTransientChildTranscriptErrorsAreDistinguishable() = runTest {
        val (chat, _) = resumedChat(backgroundScope, mapOf("session.transcript" to "error:-32601"))
        assertEquals(SubagentTranscriptRead.Unsupported, chat.subagentTranscript("child", null))

        gateway.answer = { "error:4001" }
        assertEquals(SubagentTranscriptRead.Retryable, chat.subagentTranscript("child", null))
    }

    @Test
    fun childTranscriptReadFromThePreviousRuntimeIsDiscarded() = runTest {
        val (connection, transports) = reconnectingSetup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":false}""",
            "session.transcript" to SILENT,
        ))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        val firstTransport = transports.last()
        val oldRead = backgroundScope.async { chat.subagentTranscript("child", null) }
        firstTransport.awaitSent { it.isCall("session.transcript") }

        gateway.answer = { call ->
            if (call.method == "session.resume") """{"session_id":"rt2","running":false}""" else "{}"
        }
        firstTransport.serverClose(1006)
        chat.state.first { it.runtimeSessionId == "rt2" }
        assertNull(oldRead.await())
    }

    @Test
    fun openingAChatSkipsStructuredTextPartsWithoutLosingTheTranscript() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":[{"text":"Hello"},{"text":{"value":"unsupported"}}]},
            {"id":2,"role":"assistant","content":"Raw","display_content":[{"text":[]},{"text":"Welcome"}]}
        ]}"""
        val (connection, _) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":false}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()

        val opened = chat.state.first { it.historyLoaded && it.runtimeSessionId == "rt1" }
        assertNull(opened.historyError)
        assertEquals(listOf("Hello", "Welcome"), opened.messages.map { it.textOf() })
    }

    @Test
    fun resumesStoredSessionAndStreamsItsTurn() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false,"info":{"model":"m1"}}"""))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()

        val resume = transport.awaitSent { it.isCall("session.resume") }
        assertEquals("stored-1", resume.param("session_id"))
        assertEquals("true", resume.param("omit_messages"))
        assertEquals("desktop", resume.param("source"))
        val attached = chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        assertEquals(2, attached.messages.size)
        assertEquals("m1", attached.model)

        transport.push(event("message.delta", "someone-else", """{"text":"not ours"}"""))
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Streaming"}"""))
        // No prompt of ours started this turn, so the stored rows replace the live copy when it ends.
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"user","content":"go on"},{"id":4,"role":"assistant","content":"Streaming"}]}"""
        transport.push(event("message.complete", "rt1", """{"text":"Streaming","status":"complete"}"""))

        val done = chat.state.first { s -> !s.running && (s.messages.last() as? ChatMessage.Assistant)?.key == "row-4" }
        assertEquals("Streaming", (done.messages.last() as ChatMessage.Assistant).text)
    }

    @Test
    fun aHistoryReloadCoalescesIdenticalNoticesGroupedAfterSavedReplies() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, emptyMap())
        val refresh = event("notice", "rt1", """{"message":"Capabilities updated."}""")
        transport.push(refresh)
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"An image delivery"}"""))
        transport.push(refresh)
        testScheduler.runCurrent()
        assertEquals(2, chat.state.value.messages.filterIsInstance<ChatMessage.Notice>().size)

        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"assistant","content":"An image delivery"}]}"""
        transport.push(event("message.complete", "rt1", """{"text":"An image delivery","status":"complete"}"""))
        testScheduler.runCurrent()

        assertEquals(
            listOf("hello", "Hi! What next?\n\nAn image delivery", "Capabilities updated."),
            chat.state.value.messages.map { it.textOf() },
        )
    }

    @Test
    fun aReconnectDroppingAStaleReplyCoalescesAdjacentIdenticalNotices() = runTest {
        val results = mutableMapOf("session.resume" to """{"session_id":"rt1","running":false}""")
        val (connection, transports) = reconnectingSetup(backgroundScope, results)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        val first = transports.last()
        val refresh = event("notice", "rt1", """{"message":"Capabilities updated."}""")
        first.push(refresh)
        first.push(event("message.start", "rt1"))
        first.push(event("message.delta", "rt1", """{"text":"An image delivery"}"""))
        first.push(refresh)
        testScheduler.runCurrent()
        assertEquals(2, chat.state.value.messages.filterIsInstance<ChatMessage.Notice>().size)

        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"assistant","content":"An image delivery"}]}"""
        first.serverClose(1006)
        chat.state.first { !it.running && it.runtimeSessionId == "rt1" && transports.last() !== first }

        assertEquals(
            listOf("hello", "Hi! What next?\n\nAn image delivery", "Capabilities updated."),
            chat.state.value.messages.map { it.textOf() },
        )
    }

    @Test
    fun dismissingASideCardCoalescesAdjacentIdenticalNotices() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, emptyMap())
        val refresh = event("notice", "rt1", """{"message":"Capabilities updated."}""")
        transport.push(refresh)
        transport.push(event("btw.complete", "rt1", """{"task_id":"t1","question":"status","text":"All good."}"""))
        transport.push(refresh)
        testScheduler.runCurrent()
        assertEquals(2, chat.state.value.messages.filterIsInstance<ChatMessage.Notice>().size)

        val card = chat.state.value.messages.filterIsInstance<ChatMessage.Command>().single()
        chat.dismissSideCard(card)

        assertEquals(
            listOf("hello", "Hi! What next?", "Capabilities updated."),
            chat.state.value.messages.map { it.textOf() },
        )
    }

    @Test
    fun aChatOpenedWhileItsSessionRunsElsewhereShowsAndStreamsThatTurn() = runTest {
        // A smoke of the feature's premise: opening the chat mid-turn streams the turn in. The attach here is
        // the connection's own resume (the pre-existing path); the live list's attach is covered by the
        // aRefusedLiveAttach… tests.
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""),
        )
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        val running = chat.state.first { it.running && it.attachment is Attachment.Attached }
        // The turn was started on another client: the reply shows as far as it got.
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)

        transport.push(event("message.delta", "rt1", """{"text":" and still going"}"""))
        val streamed = chat.state.first { it.messages.filterIsInstance<ChatMessage.Assistant>().last().text == "Half done and still going" }
        assertTrue(streamed.running)

        // The turn ends: the stored rows replace the live copy.
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"user","content":"go on"},{"id":4,"role":"assistant","content":"Half done and still going"}]}"""
        transport.push(event("message.complete", "rt1", """{"text":"Half done and still going","status":"complete"}"""))

        val done = chat.state.first { s -> !s.running && (s.messages.last() as? ChatMessage.Assistant)?.key == "row-4" }
        assertEquals("Half done and still going", (done.messages.last() as ChatMessage.Assistant).text)
    }

    @Test
    fun anOpenChatThatFailedToAttachRetriesWhileTheSessionRunsElsewhere() = runTest {
        var resumeCalls = 0
        var liveRunning = false
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" -> if (resumeCalls++ == 0) call.error(4009, "session disconnect interrupt settling")
                    else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""
                    call.method == "session.active_list" ->
                        if (liveRunning) """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
                        else """{"sessions":[]}"""
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // The first attach is turned down: the chat shows it and stays detached.
        chat.state.first { it.attachment is Attachment.Failed }
        assertEquals(1, gateway.sent("session.resume").size)

        // The session is now running on another client: the next live list attaches it, and the turn streams.
        liveRunning = true
        advanceTimeBy(10_001)
        runCurrent()
        val running = chat.state.first { it.running && it.attachment is Attachment.Attached }
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(2, gateway.sent("session.resume").size)
    }

    @Test
    fun aLiveListArrivingDuringTheFirstAttachDoesNotResumeAgain() = runTest {
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" ->
                        null.also {
                            backgroundScope.launch {
                                delay(200)
                                call.socket.push(call.reply("""{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""))
                            }
                        }
                    call.method == "session.active_list" ->
                        """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // The live list names the running session while the first attach is still waiting on its resume.
        advanceTimeBy(200)
        runCurrent()
        val attached = chat.state.first { it.attachment is Attachment.Attached && it.running }
        assertEquals(1, gateway.sent("session.resume").size, "the racing attach must keep the connection's, not resume again")
    }

    @Test
    fun aLiveRowThatNamesAnotherSessionDoesNotAttach() = runTest {
        var resumes = 0
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" -> {
                        resumes++
                        call.error(4009, "session disconnect interrupt settling")
                    }
                    call.method == "session.active_list" ->
                        """{"sessions":[{"id":"rt9","session_key":"stored-9","status":"working"}]}"""
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // The connection's attach is turned down, so the chat is not attached when the live list arrives:
        // the row names another session (a different stored id, no runtime the chat ever attached to), so
        // the live list must not resume this chat over it.
        chat.state.first { it.attachment is Attachment.Failed }
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(1, resumes)
    }

    @Test
    fun aRefusedLiveAttachRetriesOnlyWhenTheStatusChanges() = runTest {
        var resumes = 0
        var liveStatus = "working"
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" ->
                        if (resumes++ < 2) call.error(4009, "session disconnect interrupt settling")
                        else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""
                    call.method == "session.active_list" ->
                        """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"$liveStatus"}]}"""
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // The connection's attach and the live list's are both refused; the same status is then left alone.
        chat.state.first { it.attachment is Attachment.Failed }
        runCurrent()
        assertEquals(2, gateway.sent("session.resume").size)
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(2, gateway.sent("session.resume").size)

        // The status changes (a question now holds the turn): one retry, which attaches.
        liveStatus = "waiting"
        advanceTimeBy(10_001)
        runCurrent()
        val running = chat.state.first { it.running && it.attachment is Attachment.Attached }
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(3, gateway.sent("session.resume").size)
    }

    @Test
    fun aRefusedLiveAttachRetriesOnceTheTurnEnds() = runTest {
        var resumes = 0
        var liveStatus = "working"
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" ->
                        if (resumes++ < 3) call.error(4009, "session disconnect interrupt settling")
                        else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""
                    call.method == "session.active_list" ->
                        """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"$liveStatus"}]}"""
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        chat.state.first { it.attachment is Attachment.Failed }
        runCurrent()
        assertEquals(2, gateway.sent("session.resume").size)

        // The turn ends: the refusal's scope is over, so the live list attaches once more — and is refused
        // again at idle. That idle refusal is also remembered.
        liveStatus = "idle"
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(3, gateway.sent("session.resume").size)

        // The same idle status is left alone; a new turn (the refusal's scope) is retried and attaches.
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(3, gateway.sent("session.resume").size)
        liveStatus = "working"
        advanceTimeBy(10_001)
        runCurrent()
        val running = chat.state.first { it.running && it.attachment is Attachment.Attached }
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(4, gateway.sent("session.resume").size)
    }

    @Test
    fun aRefusedLiveAttachRetriesAfterTheRowGoesAndComesBack() = runTest {
        var resumes = 0
        var liveSessions = """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" ->
                        if (resumes++ < 2) call.error(4009, "session disconnect interrupt settling")
                        else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""
                    call.method == "session.active_list" -> liveSessions
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        chat.state.first { it.attachment is Attachment.Failed }
        runCurrent()
        assertEquals(2, gateway.sent("session.resume").size)

        // The row goes (the session unloads): the refusal's scope is gone, and nothing is retried while absent.
        liveSessions = """{"sessions":[]}"""
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(2, gateway.sent("session.resume").size)

        // The row returns under the same status: the live list attaches, and the turn streams.
        liveSessions = """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
        advanceTimeBy(10_001)
        runCurrent()
        val running = chat.state.first { it.running && it.attachment is Attachment.Attached }
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(3, gateway.sent("session.resume").size)
    }

    @Test
    fun aPermanentlyRefusedLiveAttachStopsRetryingUntilTheRowUnloads() = runTest {
        var resumes = 0
        var liveSessions = """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" -> {
                        resumes++
                        call.error(4007, "session not found")
                    }
                    call.method == "session.active_list" -> liveSessions
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // Refused with "session not found": nothing a status transition would change, so the live list stops trying
        // without sending a redundant back-to-back resume on open.
        chat.state.first { it.attachment is Attachment.Failed }
        runCurrent()
        assertEquals(1, resumes)
        for (status in listOf("waiting", "idle", "working")) {
            liveSessions = """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"$status"}]}"""
            advanceTimeBy(10_001)
            runCurrent()
            assertEquals(1, resumes, "no retry for $status")
        }

        // The row unloads (the session went away): the refusal's scope is gone, so a later row gets one fresh try.
        liveSessions = """{"sessions":[]}"""
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(1, resumes)
        liveSessions = """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(2, resumes)
    }

    /** Refused for good on open while no row was listed: a row that appears later is a new scope, so it gets one try. */
    @Test
    fun aPermanentRefusalOnOpenWithoutALiveRowStillTriesARowThatAppears() = runTest {
        var resumes = 0
        var liveSessions = """{"sessions":[]}"""
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" -> if (resumes++ == 0) call.error(4007, "session not found")
                    else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""
                    call.method == "session.active_list" -> liveSessions
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        // The list (the sidebar's, say) has answered without the session before the chat opens.
        backgroundScope.launch { active.live.collect {} }
        active.live.first { it.askedAtMillis > 0 }
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")
        chat.state.first { it.attachment is Attachment.Failed }
        runCurrent()
        assertEquals(1, resumes)

        // Another client starts a turn in it: the row is new since the refusal, so the turn streams in.
        liveSessions = """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(2, resumes)
        val running = chat.state.first { it.running && it.attachment is Attachment.Attached }
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
    }

    @Test
    fun aLiveResumeRaceRetriesWhileTheSameTurnKeepsWorking() = runTest {
        var resumes = 0
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" ->
                        if (resumes++ < 2) call.error(4007, "session no longer live; retry resume")
                        else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""
                    call.method == "session.active_list" ->
                        """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope, clock = { testScheduler.currentTime })
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        chat.state.first { it.attachment is Attachment.Failed }
        runCurrent()
        assertEquals(2, gateway.sent("session.resume").size)

        // The live runtime can change between locate and resume without an observed status change.
        advanceTimeBy(10_001)
        runCurrent()
        val running = chat.state.value
        assertIs<Attachment.Attached>(running.attachment)
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(3, gateway.sent("session.resume").size)
    }

    @Test
    fun aLiveAttachTimeoutRecoversWhileTheSameTurnKeepsWorking() = runTest {
        var resumes = 0
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> when (++resumes) {
                        1 -> null
                        else -> """{"session_id":"rt1","running":true,"inflight":{"assistant":"Recovered"}}"""
                    }
                    "session.active_list" -> """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
                    else -> "{}"
                }
            }
        }
        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope,
            active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime }))
        val chat = host.open(url, "stored-1", "Greeting")
        advanceTimeBy(45_001)
        runCurrent()
        assertIs<Attachment.Attached>(chat.state.value.attachment)
        assertEquals("Recovered", chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(2, resumes)
    }

    @Test
    fun aSilentGatewayGetsOnlyTwoMoreLiveAttachAttempts() = runTest {
        var resumes = 0
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> {
                        resumes++
                        null
                    }
                    "session.active_list" -> """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
                    else -> "{}"
                }
            }
        }
        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope,
            active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime }))
        val chat = host.open(url, "stored-1", "Greeting")
        advanceTimeBy(31_000)
        assertIs<Attachment.Failed>(chat.state.value.attachment)
        advanceTimeBy(180_001)
        runCurrent()
        assertIs<Attachment.Failed>(chat.state.value.attachment)
        assertEquals(3, resumes, "one connection attach and two live-list retries")
    }

    @Test
    fun aLinkDroppedMidAttachEndsReattachedAndStreamingNotStuckOnFailed() = runTest {
        var resumes = 0
        gateway(backgroundScope, emptyMap(), reconnects = true).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" -> {
                        resumes++
                        if (resumes == 1) null // silent: the answer is lost, not refused
                        else null.also {
                            backgroundScope.launch {
                                delay(1_000)
                                call.socket.push(call.reply("""{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""))
                            }
                        }
                    }
                    call.method == "session.active_list" ->
                        """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope, clock = { testScheduler.currentTime })
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // The connection's resume goes unanswered and times out; on the next poll the live attach is in flight.
        advanceTimeBy(40_001)
        runCurrent()
        // The link drops mid-attach. The stale attach fails on the closed socket (before or just after the
        // connection's state flips — the race the guard defends), the connection reconnects, and the chat
        // re-attaches: however the race falls, it must end attached to the running turn, never stuck on Failed.
        assertEquals(2, gateway.sent("session.resume").size, "the live list's retry attach is in flight")
        gateway.sockets.last().serverClose(1006, "abnormal")
        advanceTimeBy(61_000)
        runCurrent()
        assertTrue(gateway.sent("session.resume").size >= 3, "the reconnect must have resumed again")
        val healed = chat.state.value
        assertTrue(healed.attachment is Attachment.Attached)
        assertTrue(healed.running)
        assertEquals("Half done", healed.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
    }

    @Test
    fun anOldLiveRetryCannotOverwriteANewLinkAttachment() = runTest {
        val oldRetryReading = CompletableDeferred<Unit>()
        val finishOldRead = CompletableDeferred<Unit>()
        var resumes = 0
        var liveStatus = "working"
        gateway(backgroundScope, emptyMap(), reconnects = true).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> if (++resumes == 1) call.error(5000, "temporarily unavailable")
                        else """{"session_id":"rt1","running":false}"""
                    "session.active_list" -> null.also {
                        val status = liveStatus
                        backgroundScope.launch {
                            delay(200)
                            call.socket.push(call.reply("""{"sessions":[{"id":"rt1","session_key":"stored-1","status":"$status"}]}"""))
                        }
                    }
                    else -> "{}"
                }
            }
            http = {
                when (resumes) {
                    0 -> json("{}", HttpStatusCode.InternalServerError)
                    else -> {
                        oldRetryReading.complete(Unit)
                        finishOldRead.await()
                        json(history)
                    }
                }
            }
        }
        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope,
            active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime }))
        val chat = host.open(url, "stored-1", "Greeting")
        oldRetryReading.await()
        assertEquals(1, resumes)
        liveStatus = "idle"
        gateway.sockets.last().serverClose(1006, "abnormal")
        chat.state.first { it.attachment is Attachment.Attached }
        assertEquals(2, resumes)
        finishOldRead.complete(Unit)
        runCurrent()
        assertIs<Attachment.Attached>(chat.state.value.attachment)
    }

    @Test
    fun aLiveRetrySkipsAChatThatUnloadedWhileHistoryWasRead() = runTest {
        val historyRequested = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        var resumes = 0
        var working = false
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> if (++resumes == 1) call.error(5000, "temporarily unavailable")
                        else """{"session_id":"rt1","running":false}"""
                    "session.active_list" -> if (working) {
                        """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
                    } else """{"sessions":[]}"""
                    else -> "{}"
                }
            }
            http = {
                if (!working) json("{}", HttpStatusCode.InternalServerError)
                else {
                    historyRequested.complete(Unit)
                    releaseHistory.await()
                    json(history)
                }
            }
        }
        val active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime })
        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")
        chat.state.first { it.attachment is Attachment.Failed }

        working = true
        historyRequested.await()
        working = false
        active.live.first { it.rows.isEmpty() && it.askedAtMillis > 0 }
        releaseHistory.complete(Unit)
        runCurrent()

        assertTrue(chat.state.value.historyRead)
        assertIs<Attachment.Failed>(chat.state.value.attachment)
        assertEquals(1, resumes, "the newer live list no longer permits a background resume")
    }

    @Test
    fun aCompressedChatsRunningTurnStillRetriesByItsRuntime() = runTest {
        var resumes = 0
        gateway(backgroundScope, emptyMap(), reconnects = true).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" ->
                        if (resumes++ == 0) """{"session_id":"rt1","running":false}"""
                        else call.error(4009, "session disconnect interrupt settling")
                    call.method == "session.active_list" ->
                        """{"sessions":[{"id":"rt1","session_key":"stored-9","status":"working"}]}"""
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")
        chat.state.first { it.attachment is Attachment.Attached }

        // Compression moved the chat to a new stored id on the same runtime; the link drops before the
        // reconnect learns that. Its resume by the old stored id is refused, and the live list names the
        // same runtime under the new key: it retries there once, then leaves the status alone.
        gateway.sockets.last().serverClose(1006, "abnormal")
        chat.state.first { it.attachment is Attachment.Failed }
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(3, gateway.sent("session.resume").size)
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(3, gateway.sent("session.resume").size)
    }

    @Test
    fun aLiveAttachLoadsTheHistoryThatCouldNotBeReadBefore() = runTest {
        var resumes = 0
        historyFails = true
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" ->
                        if (resumes++ == 0) call.error(4009, "session disconnect interrupt settling")
                        else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""
                    call.method == "session.active_list" ->
                        null.also {
                            backgroundScope.launch {
                                delay(20_000)
                                call.socket.push(call.reply("""{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""))
                            }
                        }
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // The transcript couldn't be read and the first attach was refused; by the time the live list
        // answers, the transcript can be read again: the live attach fetches what the chat is missing.
        chat.state.first { it.attachment is Attachment.Failed }
        historyFails = false
        advanceTimeBy(20_001)
        runCurrent()
        val running = chat.state.first { it.running && it.attachment is Attachment.Attached }
        assertTrue(running.historyRead)
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(2, gateway.sent("session.resume").size)
    }

    @Test
    fun aLiveAttachStreamsEvenWhenTheHistoryStillCannotBeRead() = runTest {
        var resumes = 0
        historyFails = true
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when {
                    call.method == "session.resume" ->
                        if (resumes++ == 0) call.error(4009, "session disconnect interrupt settling")
                        else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Half done"}}"""
                    call.method == "session.active_list" ->
                        null.also {
                            backgroundScope.launch {
                                delay(20_000)
                                call.socket.push(call.reply("""{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""))
                            }
                        }
                    else -> "{}"
                }
            }
            start(awaitConnected = false)
        }
        val connection = gateway.connection
        val active = ActiveSessions(connection, backgroundScope)
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // The transcript stays unreadable: the live attach's reload fails, and the attach still goes ahead —
        // the resume replays the turn itself, so the stream comes through without the history.
        chat.state.first { it.attachment is Attachment.Failed }
        advanceTimeBy(20_001)
        runCurrent()
        val running = chat.state.first { it.running && it.attachment is Attachment.Attached }
        assertFalse(running.historyRead)
        assertEquals("Half done", running.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(2, gateway.sent("session.resume").size)
    }

    @Test
    fun anExhaustedTransientLiveRetryStillRetriesANewTurnOnTheSameRuntime() = runTest {
        var resumes = 0
        var liveStatus = "working"
        var allowAttach = false
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> {
                        resumes++
                        if (!allowAttach) call.error(4007, "session no longer live; retry resume")
                        else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Turn 2 live"}}"""
                    }
                    "session.active_list" -> """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"$liveStatus"}]}"""
                    else -> "{}"
                }
            }
        }
        val active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime })
        active.live.first { it.rows["stored-1"]?.status?.running == true }
        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        // Exhaust the per-turn transient retry budget on Turn 1 (1 initial + 2 retries = 3).
        advanceTimeBy(60_001)
        runCurrent()
        assertIs<Attachment.Failed>(chat.state.value.attachment)
        assertEquals(3, resumes)

        // Turn 1 ends, then Turn 2 starts on the same runtime on the same socket.
        liveStatus = "idle"
        advanceTimeBy(10_001)
        runCurrent()
        allowAttach = true
        liveStatus = "working"
        advanceTimeBy(10_001)
        runCurrent()

        assertTrue(resumes > 3, "a new turn on the same runtime must get fresh retries")
        assertIs<Attachment.Attached>(chat.state.value.attachment)
        assertEquals("Turn 2 live", chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
    }

    @Test
    fun openingAChatAlreadyListedAsWorkingDoesNotSendBackToBackResumes() = runTest {
        var liveStatus = "working"
        var resumes = 0
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> {
                        resumes++
                        if (liveStatus == "working") call.error(4009, "session disconnect interrupt settling")
                        else """{"session_id":"rt1","running":true,"inflight":{"assistant":"Recovered"}}"""
                    }
                    "session.active_list" -> """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"$liveStatus"}]}"""
                    else -> "{}"
                }
            }
        }
        val active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime })
        // Sidebar already populated ActiveSessions before the user tapped the chat.
        active.live.first { it.rows["stored-1"]?.status?.running == true }

        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")

        chat.state.first { it.attachment is Attachment.Failed }
        runCurrent()
        assertEquals(1, resumes, "opening the chat must not send a second resume back-to-back")

        // Later status transition still triggers the live retry and attaches.
        liveStatus = "waiting"
        advanceTimeBy(10_001)
        runCurrent()
        assertIs<Attachment.Attached>(chat.state.value.attachment)
        assertEquals("Recovered", chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
        assertEquals(2, resumes)
    }

    @Test
    fun aLiveRetryWaitsForConnectionAttachAndDoesNotFlickerOnOpenFailure() = runTest {
        val resumeStarted = CompletableDeferred<Unit>()
        val releaseResume = CompletableDeferred<Unit>()
        var resumes = 0
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> {
                        resumes++
                        resumeStarted.complete(Unit)
                        null.also {
                            backgroundScope.launch {
                                releaseResume.await()
                                call.socket.push(call.error(4009, "session disconnect interrupt settling"))
                            }
                        }
                    }
                    "session.active_list" -> """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
                    else -> "{}"
                }
            }
        }
        val active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime })
        active.live.first { it.rows["stored-1"]?.status?.running == true }

        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")
        resumeStarted.await()
        assertIs<Attachment.Attaching>(chat.state.value.attachment)

        // Even if another active_list poll lands while followConnection is attaching, no second resume queues behind it.
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(1, resumes)

        releaseResume.complete(Unit)
        chat.state.first { it.attachment is Attachment.Failed }
        runCurrent()
        assertEquals(1, resumes)
    }

    @Test
    fun aLiveAttachReconnectingToANewRuntimePreservesCompletionDuringHistoryLoad() = runTest {
        val historyRequested = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        var resumes = 0
        var liveRow = """{"sessions":[]}"""
        gateway(backgroundScope, emptyMap(), reconnects = true).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> when (++resumes) {
                        1 -> """{"session_id":"rt1","running":false}"""
                        2 -> call.error(4009, "session disconnect interrupt settling")
                        else -> """{"session_id":"rt2","running":true,"inflight":{"assistant":"Partial..."}}"""
                    }
                    "session.active_list" -> liveRow
                    else -> "{}"
                }
            }
            http = {
                if (resumes < 3) json(history)
                else {
                    historyRequested.complete(Unit)
                    releaseHistory.await()
                    json(history)
                }
            }
        }
        val active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime })
        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")
        chat.state.first { it.attachment is Attachment.Attached }

        // Drop the link; reconnect's first resume is refused.
        gateway.sockets.last().serverClose(1006, "abnormal")
        chat.state.first { it.attachment is Attachment.Failed }

        // Live list reports a new runtime running; live retry resumes rt2 and starts loading history.
        liveRow = """{"sessions":[{"id":"rt2","session_key":"stored-1","status":"working"}]}"""
        advanceTimeBy(10_001)
        historyRequested.await()

        // Turn completes while the transcript request is still in flight.
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"user","content":"go on"},{"id":4,"role":"assistant","content":"Final stored reply"}]}"""
        gateway.sockets.last().push(event("message.complete", "rt2", """{"text":"Final stored reply","status":"complete"}"""))
        releaseHistory.complete(Unit)
        advanceTimeBy(500)
        runCurrent()

        val state = chat.state.value
        assertIs<Attachment.Attached>(state.attachment)
        assertFalse(state.running, "completion arriving during history load must end the turn")
        assertEquals("Final stored reply", state.messages.filterIsInstance<ChatMessage.Assistant>().last().text)
    }

    @Test
    fun aPermanentLiveRefusalUpdatesAStaleTransientErrorBanner() = runTest {
        var resumes = 0
        var liveSessions = """{"sessions":[]}"""
        gateway(backgroundScope, emptyMap(), reconnects = false).apply {
            answer = { call ->
                when (call.method) {
                    "session.resume" -> when (++resumes) {
                        1 -> call.error(5000, "temporarily unavailable")
                        else -> call.error(4007, "session not found")
                    }
                    "session.active_list" -> liveSessions
                    else -> "{}"
                }
            }
        }
        val active = ActiveSessions(gateway.connection, backgroundScope, clock = { testScheduler.currentTime })
        val host = ChatHost(gateway.connection, SessionsApi(client()), backgroundScope, active = active)
        val chat = host.open(url, "stored-1", "Greeting")
        val initial = chat.state.first { it.attachment is Attachment.Failed }.attachment as Attachment.Failed
        assertEquals("temporarily unavailable", initial.message)

        liveSessions = """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}"""
        advanceTimeBy(10_001)
        runCurrent()
        val updated = chat.state.value.attachment as Attachment.Failed
        assertEquals("session not found", updated.message)
    }

    @Test
    fun aTimedNoticeGoesByItselfAndAStickyOneStays() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false}"""))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        transport.push(event("notification.show", "rt1", """{"text":"✕ Credit access paused","level":"error","kind":"sticky","key":"credits.depleted"}"""))
        transport.push(event("notification.show", "rt1", """{"text":"✓ Credit access restored","level":"success","kind":"ttl","ttl_ms":8000,"key":"credits.restored"}"""))
        assertEquals(2, chat.state.first { it.notices.size == 2 }.notices.size)

        // Nothing on screen runs the timer: the session does.
        val after = chat.state.first { it.notices.none { n -> n.key == "credits.restored" } }
        assertEquals(listOf("credits.depleted"), after.notices.map { it.key })
        assertTrue(testScheduler.currentTime >= 8_000)
    }

    @Test
    fun aTurnStartedByAnotherClientPullsItsPromptFromTheTranscript() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false}"""))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        // Desktop sends "nice": the gateway stores it, but only the reply streams to us.
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"user","content":"nice"}]}"""
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Glad"}"""))

        val live = chat.state.first { s -> s.messages.any { it is ChatMessage.User && it.text == "nice" } }
        val reply = assertIs<ChatMessage.Assistant>(live.messages.last())
        assertTrue(reply.streaming)

        history = history.replace("""{"id":3,"role":"user","content":"nice"}]""", """{"id":3,"role":"user","content":"nice"},{"id":4,"role":"assistant","content":"Glad you like it"}]""")
        transport.push(event("message.complete", "rt1", """{"text":"Glad you like it","status":"complete"}"""))

        val done = chat.state.first { s -> !s.running && (s.messages.last() as? ChatMessage.Assistant)?.key == "row-4" }
        assertEquals(listOf("hello", "Hi! What next?", "nice", "Glad you like it"), done.messages.map { it.textOf() })
    }

    @Test
    fun aScheduledJobsMessageToAnOpenChatShowsFromTheTranscript() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false}"""))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        // The gateway writes the cron result as a note, then reports it as a turn with no words of its own.
        history = history.replace("]}", """,{"id":3,"role":"user","content":"Test notification",
            "display_kind":"internal_notification","display_metadata":{"completion_note":["[\"cron\",\"route-1\",\"ab\"]"]}}]}""")
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.complete", "rt1", """{"text":"","status":"complete"}"""))

        val done = chat.state.first { s -> !s.running && s.messages.any { it is ChatMessage.Event } }
        assertEquals(3, done.messages.size, "no empty reply is left behind: ${done.messages}")
        val note = assertIs<TranscriptEvent.Routine>(assertIs<ChatMessage.Event>(done.messages.last()).event)
        assertEquals("Test notification", note.body)
    }

    @Test
    fun firstSendOnANewChatCreatesTheSessionThenSubmits() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val sentAt = Instant.fromEpochSeconds(1_700_000_000)
        val clock = object : Clock { override fun now() = sentAt }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope, clock = clock)
        chat.start()

        assertTrue(chat.send("  write a haiku "))

        val submit = transport.awaitSent { it.isCall("prompt.submit") }
        assertEquals("rt9", submit.param("session_id"))
        assertEquals("write a haiku", submit.param("text"))
        val state = chat.state.value
        assertEquals("stored-9", state.storedSessionId)
        assertTrue(state.running)
        val user = assertIs<ChatMessage.User>(state.messages.single())
        assertFalse(user.pending)
        // Dated when this device sent it.
        assertEquals(1_700_000_000.0, user.timestamp)
    }

    @Test
    fun aNewChatStartsWithTheStartingInstructionAsAHiddenRow() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        var instruction: String? = "Keep replies short."
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope, startInstruction = { instruction })
        chat.start()
        // Read when the chat is created, not when it opens.
        instruction = "I'm on my phone: keep replies short."

        assertTrue(chat.send("hi"))

        val create = transport.awaitSent { it.isCall("session.create") }
        val seeded = create["params"]!!.jsonObject["messages"]!!.jsonArray.single().jsonObject
        assertEquals("user", seeded["role"]?.jsonPrimitive?.content)
        assertEquals("hidden", seeded["display_kind"]?.jsonPrimitive?.content)
        val content = seeded["content"]!!.jsonPrimitive.content
        assertTrue(content.endsWith("\n\nI'm on my phone: keep replies short."), content)
        // The prompt itself goes as usual; the instruction isn't in it or on screen.
        assertEquals("hi", transport.awaitSent { it.isCall("prompt.submit") }.param("text"))
        assertEquals(listOf("hi"), chat.state.value.messages.map { it.textOf() })
    }

    @Test
    fun aNewChatOnTheSessionAuthorityIsCreatedAsItTakesIt() = runTest {
        // The gateway-hosted Webapp runs its chats on the session authority, whose create has no `messages` and
        // whose prompt.submit needs a submission id (gateway/session_controls.py).
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"local-1","stored_session_id":"local-1","info":{}}""",
                "prompt.submit" to """{"status":"queued"}""",
            ),
            ready = AUTHORITY_READY,
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope, startInstruction = { "Keep replies short." })
        chat.start()

        assertTrue(chat.send("hi"))

        val create = transport.awaitSent { it.isCall("session.create") }["params"]!!.jsonObject
        assertEquals("gui", create["source"]?.jsonPrimitive?.content)
        assertEquals("kyllene", create["client"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
        assertNull(create["cols"])
        assertNull(create["messages"])
        val submit = transport.awaitSent { it.isCall("prompt.submit") }
        assertEquals("local-1", submit.param("session_id"))
        assertNotNull(submit.param("submission_id"))
        assertEquals(listOf("hi"), chat.state.value.messages.map { it.textOf() })
    }

    @Test
    fun aNewChatWithoutAStartingInstructionSeedsNothing() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope, startInstruction = { null })
        chat.start()

        assertTrue(chat.send("hi"))

        val create = transport.awaitSent { it.isCall("session.create") }
        assertNull(create["params"]!!.jsonObject["messages"])
    }

    @Test
    fun aChatSeededWithAStartingInstructionResumesItsRowOnReconnect() = runTest {
        val (connection, transports) = reconnectingSetup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-1","info":{}}""",
                "session.resume" to """{"session_id":"rt9","running":false}""",
                "prompt.submit" to SILENT,
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope, startInstruction = { "Keep replies short." })
        chat.start()
        historyFails = true
        val sending = backgroundScope.async { chat.submit("deploy it") }
        transports.last().awaitSent { it.isCall("prompt.submit") }
        val dropped = transports.last()
        dropped.serverClose(1006)
        assertEquals(SendOutcome.Unsettled, sending.await())

        // The seeded row was stored on create, so the next link resumes it instead of making a second chat.
        chat.state.first { it.runtimeSessionId != null && transports.last() !== dropped }
        assertTrue(transports.last().sent.value.any { it.isCall("session.resume") })
        assertEquals(1, transports.sumOf { socket -> socket.sent.value.count { it.isCall("session.create") } })
    }

    @Test
    fun aNewChatOnTheSessionAuthorityResumesItsRowOnReconnect() = runTest {
        val (connection, transports) = reconnectingSetup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-1","info":{}}""",
                "session.resume" to """{"session_id":"rt9","running":false}""",
                "prompt.submit" to SILENT,
            ),
            ready = AUTHORITY_READY,
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope, startInstruction = { null })
        chat.start()
        historyFails = true
        val sending = backgroundScope.async { chat.submit("deploy it") }
        transports.last().awaitSent { it.isCall("prompt.submit") }
        val dropped = transports.last()
        dropped.serverClose(1006)
        assertEquals(SendOutcome.Unsettled, sending.await())

        // The authority stored the row on create (hermes_state_local.py commit_local_session), so the next link
        // resumes it instead of leaving it empty and making a second chat.
        chat.state.first { it.runtimeSessionId != null && transports.last() !== dropped }
        assertTrue(transports.last().sent.value.any { it.isCall("session.resume") })
        assertEquals(1, transports.sumOf { socket -> socket.sent.value.count { it.isCall("session.create") } })
    }

    @Test
    fun aVoiceLiveDelegationTellsTheGatewayItWasSpoken() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertEquals(SendOutcome.Sent, chat.submit("Thursday, not Friday.", voiceLive = VoiceLiveTurn("User: Book it for Friday.\nUser: Thursday, not Friday.")))

        val submit = transport.awaitSent { it.isCall("prompt.submit") }
        assertEquals("Thursday, not Friday.", submit.param("text"))
        assertEquals("voice-live", submit.param("surface"))
        assertEquals("User: Book it for Friday.\nUser: Thursday, not Friday.", submit.param("voice_context"))
        // A typed prompt carries neither.
        chat.send("typed")
        val typed = transport.sent.first { sent -> sent.count { it.isCall("prompt.submit") } == 2 }.last { it.isCall("prompt.submit") }
        assertNull(typed.param("surface"))
        assertNull(typed.param("voice_context"))
    }

    @Test
    fun aCorrectionMidTurnSplitsTheReplyAroundIt() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "prompt.submit" to """{"status":"redirected","text":"in French"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Hello there"}"""))
        chat.state.first { s -> (s.messages.last() as? ChatMessage.Assistant)?.text == "Hello there" }

        assertTrue(chat.send("in French"))
        transport.push(event("message.delta", "rt1", """{"text":"Bonjour"}"""))

        val live = chat.state.first { s -> (s.messages.last() as? ChatMessage.Assistant)?.text == "Bonjour" }
        assertEquals(listOf("hello", "Hi! What next?", "Hello there", "in French", "Bonjour"), live.messages.map { it.textOf() })
        assertFalse(assertIs<ChatMessage.Assistant>(live.messages[2]).streaming)
        assertFalse(assertIs<ChatMessage.User>(live.messages[3]).queued)
    }

    @Test
    fun queueingMidTurnAsksForTheNextTurn() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "prompt.submit" to """{"status":"queued"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Working"}"""))
        chat.state.first { s -> (s.messages.last() as? ChatMessage.Assistant)?.text == "Working" }

        assertTrue(chat.send("then the tests", queue = true))

        val submit = transport.sent.value.first { it.isCall("prompt.submit") }
        assertEquals("true", submit.param("queued"))
        val state = chat.state.value
        assertTrue(assertIs<ChatMessage.User>(state.messages.last()).queued)
        // The reply keeps streaming above the queued prompt.
        assertTrue(assertIs<ChatMessage.Assistant>(state.messages[state.messages.lastIndex - 1]).streaming)
    }

    @Test
    fun stoppingDropsTheQueuedPromptsAndHandsThemBack() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "prompt.submit" to """{"status":"queued"}""",
                "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"❓"}]}""",
                "session.interrupt" to """{"status":"interrupted"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Working"}"""))
        chat.state.first { s -> (s.messages.last() as? ChatMessage.Assistant)?.text == "Working" }
        assertTrue(chat.send("then the tests", queue = true))
        chat.react("row-2", ReplyReaction.Explain) { true }
        assertTrue(chat.state.value.messages.filterIsInstance<ChatMessage.User>().any { it.hidden && it.queued })
        assertTrue(chat.send("and the docs", queue = true))

        // The gateway clears its queue on interrupt, so nothing would ever send these.
        assertEquals(listOf("then the tests", "and the docs"), chat.interrupt())
        assertTrue(transport.sent.value.any { it.isCall("session.interrupt") })
        val after = chat.state.value.messages
        val reaction = after.filterIsInstance<ChatMessage.User>().single { it.hidden }
        assertEquals(SendCheck.NotReceived, reaction.check)
        assertFalse(reaction.queued)
        assertEquals(listOf("hello", "Hi! What next?", "Working"), after.filterNot { it == reaction }.map { it.textOf() })
        assertNull(chat.resend(reaction.key))
        val resent = transport.sent.value.last { it.isCall("prompt.submit") }
        assertEquals("hidden", resent.param("display_kind"))
    }

    /** A chat attached as rt1 whose turn is streaming "Working". */
    private suspend fun runningChat(scope: CoroutineScope, results: Map<String, String>): Pair<ChatSession, FakeTransport> {
        val (connection, transport) = setup(scope, mapOf("session.resume" to """{"session_id":"rt1","running":false}""") + results)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), scope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Working"}"""))
        chat.state.first { s -> (s.messages.last() as? ChatMessage.Assistant)?.text == "Working" }
        return chat to transport
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aShorterSteerDoesNotHideALaterMatchOnTheNewestPage() = runTest {
        val (chat, transport) = runningChat(backgroundScope, mapOf("session.steer" to """{"status":"queued"}"""))
        assertEquals(SendOutcome.Sent, chat.steer("go"))
        assertEquals(SendOutcome.Sent, chat.steer("go now"))
        history = """{"session_id":"stored-1","messages":[{"id":70,"role":"user","display_kind":"steer","content":"go now"}]}"""
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        runCurrent()
        val users = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(70L, users.single { it.text == "go now" }.rowId)
        assertEquals(1, users.count { it.text == "go" })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSteerWhoseRowIsOlderThanTheNewestPageStillFindsIt() = runTest {
        // 600 rows loaded, the steer's row lands at 601, and the rest of the turn takes 900: the newest page
        // (HISTORY_PAGE rows) no longer holds the steer's row.
        var total = 600
        fun row(id: Int): String = when (id) {
            1 -> """{"id":1,"role":"user","content":"hello"}"""
            2 -> """{"id":2,"role":"assistant","content":"Hi! What next?"}"""
            601 -> """{"id":601,"role":"user","display_kind":"steer","content":"use tabs"}"""
            else -> """{"id":$id,"role":"assistant","content":""}"""
        }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "session.steer" to """{"status":"queued"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        gateway.http = { request ->
            val limit = request.url.parameters["limit"]?.toIntOrNull() ?: HISTORY_PAGE
            val offset = request.url.parameters["offset"]?.toIntOrNull() ?: 0
            val end = (total - offset).coerceIn(0, total)
            val start = (end - limit).coerceAtLeast(0)
            json("""{"session_id":"stored-1","messages":[${(start + 1..end).joinToString(",") { row(it) }}]}""")
        }
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Working"}"""))
        chat.state.first { s -> s.messages.any { it is ChatMessage.Assistant && it.text == "Working" } }
        assertEquals(SendOutcome.Sent, chat.steer("use tabs"))
        total = 900
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        runCurrent()
        val users = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(601L, users.single { it.text == "use tabs" }.rowId)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aPendingSteerNewerThanLoadedRowsDoesNotFetchOlderPages() = runTest {
        var total = 5000
        fun row(id: Int): String = when (id) {
            1 -> """{"id":1,"role":"user","content":"hello"}"""
            5000 -> """{"id":5000,"role":"assistant","content":"Working"}"""
            5100 -> """{"id":5100,"role":"assistant","content":"Done"}"""
            else -> """{"id":$id,"role":"assistant","content":""}"""
        }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":true}""",
                "session.steer" to """{"status":"queued"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        val offsets = mutableListOf<Int>()
        gateway.http = { request ->
            val limit = request.url.parameters["limit"]?.toIntOrNull() ?: HISTORY_PAGE
            val offset = request.url.parameters["offset"]?.toIntOrNull() ?: 0
            offsets += offset
            val end = (total - offset).coerceIn(0, total)
            val start = (end - limit).coerceAtLeast(0)
            json("""{"session_id":"stored-1","messages":[${(start + 1..end).joinToString(",") { row(it) }}]}""")
        }
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        // Steer queued at row 5000 while rows 4941..5000 are already loaded: older pages cannot hold id > 5000.
        assertEquals(SendOutcome.Sent, chat.steer("still queued"))
        offsets.clear()
        transport.push(event("message.start", "rt1"))
        runCurrent()
        assertEquals(listOf(0), offsets)

        // If the turn grows past 5000 without ever persisting the steer, paging back stops once oldestId <= 5000.
        total = 5100
        offsets.clear()
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        runCurrent()
        assertEquals(listOf(0, HISTORY_PAGE), offsets)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aFailedOlderPageReadForAPendingSteerDoesNotSetAnErrorBanner() = runTest {
        var total = 600
        fun row(id: Int): String = when (id) {
            1 -> """{"id":1,"role":"user","content":"hello"}"""
            600 -> """{"id":600,"role":"assistant","content":"Ready"}"""
            601 -> """{"id":601,"role":"user","display_kind":"steer","content":"use tabs"}"""
            900 -> """{"id":900,"role":"assistant","content":"Done"}"""
            else -> """{"id":$id,"role":"assistant","content":""}"""
        }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "session.steer" to """{"status":"queued"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        var olderReadAttempted = false
        gateway.http = { request ->
            val limit = request.url.parameters["limit"]?.toIntOrNull() ?: HISTORY_PAGE
            val offset = request.url.parameters["offset"]?.toIntOrNull() ?: 0
            if (offset > 0) {
                olderReadAttempted = true
                json("{}", HttpStatusCode.InternalServerError)
            } else {
                val end = (total - offset).coerceIn(0, total)
                val start = (end - limit).coerceAtLeast(0)
                json("""{"session_id":"stored-1","messages":[${(start + 1..end).joinToString(",") { row(it) }}]}""")
            }
        }
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Working"}"""))
        chat.state.first { s -> s.messages.any { it is ChatMessage.Assistant && it.text == "Working" } }
        assertEquals(SendOutcome.Sent, chat.steer("use tabs"))
        total = 900
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        runCurrent()
        assertTrue(olderReadAttempted)
        assertTrue(chat.state.value.olderMessages)
        assertTrue(chat.state.value.historyLoaded)
        assertNull(chat.state.value.historyError)
        assertNull(chat.state.value.error)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun repeatedSteersSplitAcrossNewestAndOlderPagesBothMatch() = runTest {
        var total = 600
        fun row(id: Int): String = when (id) {
            1 -> """{"id":1,"role":"user","content":"hello"}"""
            2 -> """{"id":2,"role":"assistant","content":"Hi!"}"""
            601 -> """{"id":601,"role":"user","display_kind":"steer","content":"again"}"""
            850 -> """{"id":850,"role":"user","display_kind":"steer","content":"again"}"""
            else -> """{"id":$id,"role":"assistant","content":""}"""
        }
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "session.steer" to """{"status":"queued"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        gateway.http = { request ->
            val limit = request.url.parameters["limit"]?.toIntOrNull() ?: HISTORY_PAGE
            val offset = request.url.parameters["offset"]?.toIntOrNull() ?: 0
            val end = (total - offset).coerceIn(0, total)
            val start = (end - limit).coerceAtLeast(0)
            json("""{"session_id":"stored-1","messages":[${(start + 1..end).joinToString(",") { row(it) }}]}""")
        }
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Working"}"""))
        chat.state.first { s -> s.messages.any { it is ChatMessage.Assistant && it.text == "Working" } }
        repeat(2) { assertEquals(SendOutcome.Sent, chat.steer("again")) }
        total = 900
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        runCurrent()
        val againRows = chat.state.value.messages.filterIsInstance<ChatMessage.User>().filter { it.text == "again" }
        assertEquals(listOf(601L, 850L), againRows.map { it.rowId })
        assertTrue(againRows.all { it.steerAfter == null })
        assertTrue(cache.savedTranscript(url, null, "stored-1")?.steers.orEmpty().isEmpty())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun matchingASteerOnAnOlderPageUpdatesOfflineCacheTimestampAndClearsSavedSteers() = runTest {
        var total = 600
        fun row(id: Int): String = when (id) {
            1 -> """{"id":1,"role":"user","content":"hello"}"""
            2 -> """{"id":2,"role":"assistant","content":"Hi!"}"""
            601 -> """{"id":601,"role":"user","display_kind":"steer","content":"use tabs"}"""
            else -> """{"id":$id,"role":"assistant","content":""}"""
        }
        var now = 5_000L
        val yieldingSealer = object : Sealer {
            override suspend fun seal(plain: String): ByteArray {
                yield()
                return plain.encodeToByteArray()
            }

            override suspend fun open(sealed: ByteArray): String = sealed.decodeToString()
        }
        val cache = OfflineCache(InMemoryOfflineDao(), yieldingSealer, EmptyCoroutineContext) { now }
        val (connection, _) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":true}""",
                "session.steer" to """{"status":"queued"}""",
            ),
        )
        gateway.http = { request ->
            val limit = request.url.parameters["limit"]?.toIntOrNull() ?: HISTORY_PAGE
            val offset = request.url.parameters["offset"]?.toIntOrNull() ?: 0
            val end = (total - offset).coerceIn(0, total)
            val start = (end - limit).coerceAtLeast(0)
            json("""{"session_id":"stored-1","messages":[${(start + 1..end).joinToString(",") { row(it) }}]}""")
        }
        val first = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        first.start()
        first.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        assertEquals(SendOutcome.Sent, first.steer("use tabs"))
        runCurrent()
        assertEquals(5_000L, cache.savedTranscript(url, null, "stored-1")?.savedAt)
        assertEquals(1, cache.savedTranscript(url, null, "stored-1")?.steers?.size)
        first.stop()

        now = 10_000L
        total = 900
        val reopened = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        reopened.start()
        reopened.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded && it.savedCopyAt == null }
        runCurrent()
        val saved = cache.savedTranscript(url, null, "stored-1")
        assertNotNull(saved)
        assertTrue(saved.steers.isEmpty())
        assertEquals(10_000L, saved.savedAt)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun loadOlderDuringLiveGrowthKeepsRowsInOrderWithoutPrependingNewerRows() = runTest {
        var total = 900
        fun row(id: Int): String = when (id) {
            1 -> """{"id":1,"role":"user","content":"hello"}"""
            835 -> """{"id":835,"role":"user","content":"earlier"}"""
            850 -> """{"id":850,"role":"user","content":"mid"}"""
            920 -> """{"id":920,"role":"user","content":"newer"}"""
            else -> """{"id":$id,"role":"assistant","content":""}"""
        }
        val (connection, _) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":true}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        gateway.http = { request ->
            val limit = request.url.parameters["limit"]?.toIntOrNull() ?: HISTORY_PAGE
            val offset = request.url.parameters["offset"]?.toIntOrNull() ?: 0
            val end = (total - offset).coerceIn(0, total)
            val start = (end - limit).coerceAtLeast(0)
            json("""{"session_id":"stored-1","messages":[${(start + 1..end).joinToString(",") { row(it) }}]}""")
        }
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        // Transcript grows by 100 rows before loading the older page: offset=51, limit=60 returns 890..949 including 920.
        total = 1000
        chat.loadOlder()
        runCurrent()
        val afterFirst = chat.state.value.messages.filterIsInstance<ChatMessage.User>().mapNotNull { it.rowId }
        assertEquals(listOf(850L), afterFirst)
        assertFalse(920L in afterFirst)
        // olderSkew advanced past all 60 rows >= oldestId (850), so the next page reaches earlier prompt 835.
        chat.loadOlder()
        runCurrent()
        val afterSecond = chat.state.value.messages.filterIsInstance<ChatMessage.User>().mapNotNull { it.rowId }
        assertEquals(listOf(835L, 850L), afterSecond)
        assertFalse(920L in afterSecond)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSettledQueuedPromptDoesNotBlockReadingPastSilentWakes() = runTest {
        var resumeRunning = false
        var submitCount = 0
        val (connection, transports) = reconnectingSetup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"stored-1","running":false,"revision":4,"execution_generation":2}""",
                "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"🔍"}]}""",
            ),
            ready = AUTHORITY_READY,
        )
        val canned = gateway.answer
        gateway.answer = { call ->
            when {
                call.method == "prompt.submit" -> {
                    submitCount++
                    val admission = if (submitCount == 1) "a2" else "a3"
                    """{"admission_id":"$admission","status":"queued"}"""
                }
                call.method == "session.resume" && resumeRunning ->
                    """{"session_id":"stored-1","running":true,"revision":5,"execution_generation":2,"pending":[{"admission_id":"a3","status":"started"}]}"""
                else -> canned(call)
            }
        }
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded }
        val firstTransport = transports.last()
        firstTransport.push(authorityEvent("message.start", "a1"))
        runCurrent()
        assertTrue(chat.send("next", queue = true))
        val id = firstTransport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id")
        val release = CompletableDeferred<Unit>()
        gateway.http = { release.await(); json(history) }
        firstTransport.push(authorityEvent("message.complete", "a1", """{"text":"Hi!"}"""))
        runCurrent()
        firstTransport.push(authorityEvent("message.start", "a2"))
        // Queue a hidden reaction follow-up so reconnect releases it with running=true before loadHistory().
        chat.react("row-2", ReplyReaction.Verify) { true }
        runCurrent()
        firstTransport.push(
            authorityEvent(
                "message.complete",
                "a2",
                """{"text":"Ok","persisted_turn":{"submission_id":"$id","user_row_id":3}}""",
            ),
        )
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertTrue(chat.state.value.messages.any { it is ChatMessage.User && it.rowId == 3L && it.queuedAfter != null })
        assertTrue(chat.state.value.messages.any { it is ChatMessage.User && it.hidden && it.queued && it.admissionId == "a3" })

        val stored = listOf(
            """{"id":1,"role":"user","content":"hello"}""",
            """{"id":2,"role":"assistant","content":"Hi!"}""",
            """{"id":3,"role":"user","content":"next"}""",
            """{"id":4,"role":"assistant","content":"Ok"}""",
        ) + (5..124).map { rowId ->
            if (rowId % 2 == 1) """{"id":$rowId,"role":"user","display_kind":"internal_notification","content":"Wake"}"""
            else """{"id":$rowId,"role":"assistant","content":"[SILENT]"}"""
        }
        gateway.http = { request ->
            val limit = request.url.parameters["limit"]?.toIntOrNull() ?: HISTORY_PAGE
            val offset = request.url.parameters["offset"]?.toIntOrNull() ?: 0
            val end = (stored.size - offset).coerceIn(0, stored.size)
            val start = (end - limit).coerceAtLeast(0)
            json("""{"session_id":"stored-1","messages":[${stored.subList(start, end).joinToString(",")}]}""")
        }
        resumeRunning = true
        firstTransport.serverClose(1006)
        chat.state.first { it.running && transports.last() !== firstTransport }
        runCurrent()
        val storedKeys = chat.state.value.messages.map { it.key }.filter { it.startsWith("row-") }
        assertEquals(listOf("row-1", "row-2", "row-3", "row-4"), storedKeys)
        assertFalse(chat.state.value.olderMessages)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun combinedMultilineSteersSplitAcrossPagesBothMatch() = runTest {
        var total = 600
        var failOlder = false
        fun row(id: Int): String = when (id) {
            1 -> """{"id":1,"role":"user","content":"hello"}"""
            600 -> """{"id":600,"role":"user","content":"turn 1"}"""
            601 -> """{"id":601,"role":"user","display_kind":"steer","content":"foo\nbar"}"""
            845 -> """{"id":845,"role":"user","content":"turn 2"}"""
            850 -> """{"id":850,"role":"user","display_kind":"steer","content":"foo\nbar"}"""
            else -> """{"id":$id,"role":"assistant","content":""}"""
        }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":true}""",
                "session.steer" to """{"status":"queued"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        gateway.http = { request ->
            val limit = request.url.parameters["limit"]?.toIntOrNull() ?: HISTORY_PAGE
            val offset = request.url.parameters["offset"]?.toIntOrNull() ?: 0
            if (failOlder && offset > 0) {
                json("{}", HttpStatusCode.InternalServerError)
            } else {
                val end = (total - offset).coerceIn(0, total)
                val start = (end - limit).coerceAtLeast(0)
                json("""{"session_id":"stored-1","messages":[${(start + 1..end).joinToString(",") { row(it) }}]}""")
            }
        }
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        assertEquals(SendOutcome.Sent, chat.steer("foo"))
        assertEquals(SendOutcome.Sent, chat.steer("bar"))
        // Advance rows to 845 while older-page read fails once so foo/bar stay pending with steerAfter=600.
        failOlder = true
        total = 845
        transport.push(event("message.start", "rt1"))
        runCurrent()
        // Queue a single multiline steer after prompt 845.
        assertEquals(SendOutcome.Sent, chat.steer("foo\nbar"))
        failOlder = false
        total = 900
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        runCurrent()
        val steers = chat.state.value.messages.filterIsInstance<ChatMessage.User>().filter { it.text == "foo\nbar" }
        assertEquals(listOf(601L, 850L), steers.map { it.rowId })
        assertTrue(chat.state.value.messages.filterIsInstance<ChatMessage.User>().none { it.steerAfter != null })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aQueuedImageHandsOffToHistoryWithoutSubmissionMetadata() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope,
            mapOf(
                "image.attach_bytes" to """{"attached":true,"path":"/staged/cat.png","mime":"image/png"}""",
                "prompt.submit" to """{"admission_id":"a2","status":"queued"}""",
            ),
        ) { null }
        transport.push(authorityEvent("message.start", "a1"))
        runCurrent()
        val image = OutgoingAttachment("photo", "cat.png", "image/png", byteArrayOf(1))
        assertEquals(SendOutcome.Sent, chat.submit("Describe", listOf(image), queue = true))
        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals(1, submit["params"]!!.jsonObject["attachments"]!!.jsonArray.size)
        val release = CompletableDeferred<Unit>()
        gateway.http = {
            release.await()
            json("""{"session_id":"stored-1","messages":[{"id":3,"role":"user","content":[
                {"type":"text","text":"Describe"},{"type":"image_url","image_url":{"url":"data:image/png;base64,AQ=="}}
            ]}]}""")
        }
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Done"}"""))
        runCurrent()
        transport.push(authorityEvent("message.start", "a2"))
        runCurrent()
        release.complete(Unit)
        runCurrent()
        val users = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf(3L), users.map { it.rowId })
        assertEquals(AttachmentKind.Image, users.single().attachments.single().kind)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aLaterTurnCannotBringBackAQueuedPromptOutsideThePage() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a2","status":"queued"}"""),
        ) { null }
        transport.push(authorityEvent("message.start", "a1"))
        runCurrent()
        assertTrue(chat.send("next", queue = true))
        val id = transport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id")
        val release = CompletableDeferred<Unit>()
        gateway.http = { release.await(); json(history) }
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Hi!"}"""))
        runCurrent()
        transport.push(authorityEvent("message.start", "a2"))
        transport.push(authorityEvent("message.complete", "a2",
            """{"text":"Ok","persisted_turn":{"submission_id":"$id","user_row_id":3}}"""))
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertTrue(chat.state.value.messages.any { it is ChatMessage.User && it.rowId == 3L })
        history = """{"session_id":"stored-1","messages":[{"id":8,"role":"user","content":"replacement"}]}"""
        transport.push(authorityEvent("message.start", "a3"))
        runCurrent()
        assertEquals(listOf("replacement"), chat.state.value.messages.filterIsInstance<ChatMessage.User>().map { it.text })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun anotherViewerCanCancelALocalQueuedPrompt() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a2","status":"queued"}"""),
        ) { null }
        transport.push(authorityEvent("message.start", "a1"))
        runCurrent()
        assertTrue(chat.send("next", queue = true))
        assertTrue(chat.state.value.messages.any { it is ChatMessage.User && it.queued })
        transport.push(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"stored-1",""" +
                """"authority_epoch":1,"admission_id":"a2","payload":{"outcome":"cancelled"}}}""",
        )
        runCurrent()
        assertTrue(chat.state.value.running)
        assertTrue(chat.state.value.messages.none { it is ChatMessage.User && it.text == "next" })
    }

    @Test
    fun reconnectReconcilesRestoredPromptsWithTheCurrentQueue() = runTest {
        fun resume(vararg ids: String): String {
            val rows = ids.joinToString(",") { id ->
                """{"admission_id":"$id","input_id":"input-$id","status":"queued","text":"$id","controls":["steer","replace"]}"""
            }
            return """{"session_id":"stored-1","running":true,"revision":4,"execution_generation":2,"pending":[$rows]}"""
        }
        val results = mutableMapOf("session.resume" to resume("cancelled", "original", "waiting"))
        val (connection, sockets) = reconnectingSetup(backgroundScope, results, ready = AUTHORITY_READY)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        fun queued() = chat.state.value.messages.filterIsInstance<ChatMessage.User>().filter { it.queued }.map { it.text }
        chat.state.first { it.runtimeSessionId != null && it.historyLoaded }
        assertEquals(listOf("cancelled", "original", "waiting"), queued())

        // No replay. Another viewer cancelled one, replaced another at the tail, and queued a new prompt.
        suspend fun reconnect(vararg ids: String, snapshot: String = resume(*ids)) {
            val dropped = sockets.last()
            results["session.resume"] = snapshot
            dropped.serverClose(1006)
            chat.state.first { sockets.last() !== dropped && it.runtimeSessionId != null && it.replaceableAdmissions == ids.toSet() }
            assertEquals(ids.toList(), queued())
            assertTrue(chat.state.value.running)
        }
        reconnect("waiting", "edited", "new")
        history = """{"session_id":"stored-1","messages":[{"id":3,"role":"user","content":"waiting",
            "display_metadata":{"submission_id":"input-waiting"}}]}"""
        reconnect("edited", "new", snapshot = resume("waiting", "edited", "new").replaceFirst("queued", "started"))
        assertEquals(1, chat.state.value.messages.count { it is ChatMessage.User && it.text == "waiting" })
        sockets.last().push(authorityEvent("message.complete", "waiting", """{"text":"Done"}"""))
        chat.state.first { !it.running }
        // The next start was missed, and history still ends at the previous turn.
        reconnect("new", snapshot = resume("edited", "new").replaceFirst("queued", "started"))
        assertEquals(1, chat.state.value.messages.count { it is ChatMessage.User && it.text == "edited" && !it.queued })
        reconnect()
        assertTrue(sockets.all { socket -> socket.sent.value.none { it.isCall("prompt.submit") } })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun anOlderIdenticalPromptFirstSeenAfterQueueReleaseDoesNotConsumeIt() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"stored-1","running":true,"revision":4,"execution_generation":2,
                "pending":[{"admission_id":"a2","input_id":"i2","status":"queued","text":"hello","controls":["replace"]}]}"""),
        ) { null }
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Hi!"}"""))
        runCurrent()
        // The previous prompt was not yet stored at release.
        history = """{"session_id":"stored-1","messages":[{"id":3,"role":"user","content":"hello"},
            {"id":4,"role":"assistant","content":"Hi!","tool_calls":[]}]}"""
        transport.push(authorityEvent("message.start", "a2"))
        runCurrent()
        val users = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf(3L, null), users.map { it.rowId })
        assertEquals("a2", users.last().admissionId)
        assertFalse(users.last().queued)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun theFirstStoredPromptCanBeTheJustReleasedQueueEntry() = runTest {
        history = """{"session_id":"stored-1","messages":[]}"""
        val (chat, transport) = authorityChat(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"stored-1","running":true,"revision":4,"execution_generation":2,
                "pending":[{"admission_id":"a2","input_id":"i2","status":"queued","text":"hello","controls":["replace"]}]}"""),
        ) { null }
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gateway.http = {
            reading.complete(Unit)
            release.await()
            json(history)
        }
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Done"}"""))
        reading.await()
        transport.push(authorityEvent("message.start", "a2"))
        runCurrent()
        // The server takes the snapshot after the new turn writes its prompt.
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"hello"}]}"""
        release.complete(Unit)
        runCurrent()
        val users = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf(1L), users.map { it.rowId })
        assertEquals("hello", users.single().text)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun anEarlierIdenticalPromptFromTheFirstReadDoesNotConsumeTheNextQueuedPrompt() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"stored-1","running":true,"revision":4,"execution_generation":2,"pending":[
                {"admission_id":"a2","input_id":"i2","status":"queued","text":"hello","controls":["replace"]}]}"""
        ), ready = AUTHORITY_READY)
        val release = CompletableDeferred<Unit>()
        val reading = CompletableDeferred<Unit>()
        gateway.http = {
            val snapshot = history
            reading.complete(Unit)
            release.await()
            json(snapshot)
        }
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        reading.await()
        chat.state.first { it.runtimeSessionId != null && it.running }
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Hi!"}"""))
        transport.push(authorityEvent("message.start", "a2"))
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("hello", "hello"), chat.state.value.messages.filterIsInstance<ChatMessage.User>().map { it.text })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aRestoredFilePromptHandsOffToHistoryWithoutSubmissionMetadata() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"stored-1","running":true,"revision":4,"execution_generation":2,"pending":[
                {"admission_id":"a2","input_id":"i2","status":"queued","text":"@file:doc.pdf\n\nRead","controls":["replace"]}
            ]}"""),
        ) { null }
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Done"}"""))
        runCurrent()
        history = """{"session_id":"stored-1","messages":[{"id":3,"role":"user","content":"@file:doc.pdf\n\nRead"}]}"""
        transport.push(authorityEvent("message.start", "a2"))
        runCurrent()
        val users = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf(3L), users.map { it.rowId })
        assertEquals("doc.pdf", users.single().attachments.single().name)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aRestoredFilePromptCanBeCancelledElsewhereWithoutEndingTheRunningReply() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"stored-1","running":true,"revision":4,"execution_generation":2,"pending":[
                {"admission_id":"a2","input_id":"i2","status":"queued","text":"ignore","controls":[]},
                {"admission_id":"a2","input_id":"i2","status":"queued","text":"@file:doc.pdf\n\nRead","controls":["replace"]}
            ]}"""),
        ) { null }
        val prompt = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.queued }
        assertEquals("Read", prompt.text)
        assertEquals("doc.pdf", prompt.attachments.single().name)
        assertFalse(chat.state.value.canEditQueued(prompt.key))
        transport.push(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"stored-1",""" +
                """"authority_epoch":1,"admission_id":"a2","payload":{"outcome":"cancelled"}}}""",
        )
        runCurrent()
        assertTrue(chat.state.value.running)
        assertTrue(chat.state.value.messages.none { it.key == prompt.key })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aQuickQueuedStartKeepsItsOwnCopyUntilTheMatchingRowArrives() = runTest {
        val (chat, transport) = authorityChat(backgroundScope) { null }
        val canned = gateway.answer
        gateway.answer = { call -> if (call.method == "prompt.submit") null else canned(call) }
        transport.push(authorityEvent("message.start", "a1"))
        runCurrent()
        val send = backgroundScope.async { chat.submit("again", queue = true) }
        val submit = transport.awaitSent { it.isCall("prompt.submit") }
        val id = submit.param("submission_id")
        val release = CompletableDeferred<Unit>()
        val reading = CompletableDeferred<Unit>()
        gateway.http = {
            val snapshot = history
            reading.complete(Unit)
            release.await()
            json(snapshot)
        }
        history = """{"session_id":"stored-1","messages":[
            {"id":3,"role":"user","content":"again","display_metadata":{"submission_id":"other"}}]}"""
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Done"}"""))
        reading.await()
        transport.push(authorityEvent("message.start", "a2"))
        runCurrent()
        transport.push("""{"jsonrpc":"2.0","id":${submit["id"]},"result":{"admission_id":"a2","status":"queued"}}""")
        assertEquals(SendOutcome.Sent, send.await())
        release.complete(Unit)
        runCurrent()
        fun prompts() = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf("again", "again"), prompts().map { it.text })
        history = """{"session_id":"stored-1","messages":[
            {"id":3,"role":"user","content":"again","display_metadata":{"submission_id":"other"}},
            {"id":4,"role":"user","content":"again","active":false,"display_metadata":{"submission_id":"$id"}}]}"""
        transport.push(authorityEvent("message.start", "a2"))
        runCurrent()
        assertEquals(listOf(3L, 4L), prompts().map { it.agentReactionRowId })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun reopeningRestoresOnlyWaitingPlainPromptsUntilTheirTurnsStart() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"stored-1","running":true,"revision":4,"execution_generation":2,"pending":[
                {"admission_id":"a1","input_id":"i1","status":"started","text":"hello"},
                {"admission_id":"a2","input_id":"i2","status":"queued","text":"hello","controls":["replace"]},
                {"admission_id":"bad","input_id":"bad","status":"queued","text":{},"controls":["replace"]},
                {"admission_id":"hidden","input_id":"r","status":"queued","text":"private","controls":[]},
                {"admission_id":"a3","input_id":"i3","status":"queued","text":"hello","controls":["replace"]}
            ]}"""),
        ) { null }
        fun prompts() = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf(null, "a2", "a3"), prompts().map { it.admissionId })
        assertTrue(chat.state.value.canEditQueued(prompts()[1].key))
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Hi!"}"""))
        runCurrent()
        transport.push(authorityEvent("message.start", "a2"))
        runCurrent()
        assertEquals(listOf(false, false, true), prompts().map { it.queued })
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"hello"},
            {"id":2,"role":"assistant","content":"Hi!"},{"id":3,"role":"user","content":"hello"}]}"""
        transport.push(authorityEvent("message.complete", "a2", """{"text":"Ok","persisted_turn":{"submission_id":"i2","user_row_id":3}}"""))
        runCurrent()
        assertEquals(listOf(1L, 3L, null), prompts().map { it.rowId })
        assertEquals("a3", prompts().last().admissionId)
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun queuedPromptSurvivesThePreviousTurnsLateHistory() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a2","status":"queued"}"""),
        ) { null }
        transport.push(authorityEvent("message.start", "a1"))
        runCurrent()
        assertEquals(SendOutcome.Sent, chat.submit("hello", queue = true))
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gateway.http = {
            val snapshot = history
            reading.complete(Unit)
            release.await()
            json(snapshot)
        }
        transport.push(authorityEvent("message.complete", "a1", """{"text":"Hi!"}"""))
        reading.await()
        transport.push(authorityEvent("message.start", "a2"))
        transport.push(authorityEvent("message.delta", "a2", """{"text":"Next"}"""))
        runCurrent()
        release.complete(Unit)
        runCurrent()
        val users = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf("hello", "hello"), users.map { it.text })
        assertFalse(users.last().queued)
        assertEquals("Next", chat.state.value.messages.last().textOf())
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aPartialHistoryReadDoesNotConsumeTheSameSteerTwice() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        history = """{"session_id":"stored-1","messages":[]}"""
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":true}""", "session.steer" to """{"status":"queued"}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        chat.state.first { it.historyLoaded && it.running }
        repeat(2) { assertEquals(SendOutcome.Sent, chat.steer("again")) }
        assertEquals(2, cache.savedTranscript(url, null, "stored-1")?.steers?.size)
        assertNull(cache.savedTranscript(url, "other", "stored-1"))
        history = """{"session_id":"stored-1","messages":[{"id":3,"role":"user","display_kind":"steer","content":"again"}]}"""
        repeat(2) {
            transport.push(event("message.start", "rt1"))
            runCurrent()
            assertEquals(2, chat.state.value.messages.filterIsInstance<ChatMessage.User>().size)
            assertEquals(1, cache.savedTranscript(url, null, "stored-1")?.steers?.size)
        }
        historyMissing = true
        transport.push(event("message.start", "rt1"))
        runCurrent()
        assertNull(cache.savedTranscript(url, null, "stored-1"))
        assertEquals(1, chat.state.value.messages.filterIsInstance<ChatMessage.User>().size)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun steerSurvivesAStartReadThatReturnsAfterAcceptance() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":false}""", "session.steer" to """{"status":"queued"}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.historyLoaded && it.runtimeSessionId != null }
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gateway.http = {
            val snapshot = history
            reading.complete(Unit)
            release.await()
            json(snapshot)
        }
        transport.push(event("message.start", "rt1"))
        reading.await()
        assertEquals(SendOutcome.Sent, chat.steer("use tabs"))
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("hello", "use tabs"), chat.state.value.messages.filterIsInstance<ChatMessage.User>().map { it.text })
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        runCurrent()
        assertEquals("use tabs", chat.state.value.messages.last().textOf())
        history = """{"session_id":"stored-1","messages":[
            {"id":3,"role":"user","content":"use tabs","display_kind":"steer"},{"id":4,"role":"assistant","content":"Done"}]}"""
        transport.push(event("message.start", "rt1"))
        runCurrent()
        assertEquals(3L, chat.state.value.messages.filterIsInstance<ChatMessage.User>().single().rowId)
        assertEquals(1, transport.sent.value.count { it.isCall("session.steer") })
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun reopeningKeepsRepeatedSteersUntilTheCombinedRowArrives() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":true}""", "session.steer" to """{"status":"queued"}"""),
        )
        fun open() = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        val first = open()
        first.start()
        first.state.first { it.historyLoaded && it.running }
        repeat(2) { assertEquals(SendOutcome.Sent, first.steer("hello")) }
        first.stop()
        val again = open()
        again.start()
        again.state.first { it.historyLoaded && it.running && it.savedCopyAt == null }
        assertEquals(listOf("hello", "hello", "hello"), again.state.value.messages.filterIsInstance<ChatMessage.User>().map { it.text })
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"hello"},
            {"id":2,"role":"assistant","content":"Hi!"},{"id":3,"role":"user","display_kind":"steer","content":"hello\nhello"}]}"""
        transport.push(event("message.start", "rt1"))
        runCurrent()
        assertEquals(listOf("hello", "hello\nhello"), again.state.value.messages.filterIsInstance<ChatMessage.User>().map { it.text })
        assertEquals(2, transport.sent.value.count { it.isCall("session.steer") })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSteerSentDuringTheFirstReadCannotMatchTheRunningPrompt() = runTest {
        val release = CompletableDeferred<Unit>()
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, _) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":true}""",
                "session.steer" to """{"status":"queued"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        gateway.http = {
            release.await()
            json(history)
        }
        chat.start()
        runCurrent()
        assertTrue(chat.state.value.running)
        assertFalse(chat.state.value.historyLoaded)
        assertEquals(SendOutcome.Sent, chat.steer("hello"))
        release.complete(Unit)
        runCurrent()
        assertEquals(2, chat.state.value.messages.filterIsInstance<ChatMessage.User>().count { it.text == "hello" })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun pagingWithAnUnmatchedSteerKeepsTheNewerOfflineTurn() = runTest {
        val page = (3..62).joinToString(",") { """{"id":$it,"role":"user","content":"Message $it"}""" }
        history = """{"session_id":"stored-1","messages":[$page]}"""
        var now = 5_000L
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { now }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "session.steer" to """{"status":"queued"}""",
                "prompt.submit" to """{"status":"streaming","user_row_id":63}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        runCurrent()
        assertTrue(chat.send("go on"))
        transport.push(event("message.start", "rt1"))
        runCurrent()
        assertTrue(chat.state.value.running)
        now = 9_000L
        assertEquals(SendOutcome.Sent, chat.steer("pending"))
        assertEquals(5_000L, cache.savedTranscript(url, null, "stored-1")?.savedAt)
        history = """{"session_id":"stored-1","messages":[$page,
            {"id":63,"role":"user","content":"go on"},{"id":64,"role":"assistant","content":"Done"}]}"""
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        runCurrent()
        assertEquals(64L, cache.savedTranscript(url, null, "stored-1")?.rows?.last()?.id)
        assertTrue(chat.state.value.olderMessages)
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"Earlier"}]}"""
        chat.loadOlder()
        runCurrent()
        assertTrue(chat.state.value.messages.any { it.key == "row-1" })
        assertEquals(64L, cache.savedTranscript(url, null, "stored-1")?.rows?.last()?.id)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun stoppingOnlyDropsUnstoredSteersFromTheInterruptedTurn() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":true}""",
                "session.interrupt" to """{"status":"interrupted"}""",
                "session.steer" to """{"status":"queued"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        runCurrent()
        assertTrue(chat.state.value.running)
        assertEquals(SendOutcome.Sent, chat.steer("earlier"))
        transport.push(event("message.complete", "rt1", """{"text":"Done"}"""))
        transport.push(event("message.start", "rt1"))
        runCurrent()
        assertEquals(SendOutcome.Sent, chat.steer("pending"))
        chat.interrupt()
        transport.push(event("message.complete", "rt1", """{"status":"interrupted","text":""}"""))
        runCurrent()
        assertFalse(chat.state.value.running)
        assertEquals(listOf("earlier"), cache.savedTranscript(url, null, "stored-1")?.steers?.map { it.text })
        assertFalse(chat.state.value.messages.any { it.textOf() == "pending" })
    }

    @Test
    fun steeringGoesThroughSessionSteerIntoTheRunningTurn() = runTest {
        val (chat, transport) = runningChat(backgroundScope, mapOf("session.steer" to """{"status":"queued","text":"use tabs"}"""))

        assertEquals(SendOutcome.Sent, chat.steer(" use tabs "))

        val steer = transport.sent.value.single { it.isCall("session.steer") }
        assertEquals("rt1", steer.param("session_id"))
        assertEquals("use tabs", steer.param("text"))
        // tui_gateway's contract forbids any other key, so no execution_generation goes off the session authority.
        assertEquals(setOf("session_id", "text"), steer["params"]?.jsonObject?.keys)
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") || it.isCall("slash.exec") })
        transport.push(event("message.delta", "rt1", """{"text":"Switching to tabs"}"""))
        val live = chat.state.first { s -> (s.messages.last() as? ChatMessage.Assistant)?.text == "Switching to tabs" }
        // What streamed before it stays above the steer; the turn goes on below it.
        assertEquals(listOf("hello", "Hi! What next?", "Working", "use tabs", "Switching to tabs"), live.messages.map { it.textOf() })
        val bubble = assertIs<ChatMessage.User>(live.messages[3])
        assertFalse(bubble.pending)
        assertFalse(bubble.queued)
        assertTrue(live.running)
    }

    @Test
    fun aRefusedCardSteerDoesNotBecomeTheNextPrompt() = runTest {
        val (chat, transport) = runningChat(
            backgroundScope,
            mapOf("session.steer" to """{"status":"rejected"}""", "prompt.submit" to """{"status":"queued"}"""),
        )

        assertEquals(SendOutcome.NotSent, chat.steer("Tapped salad", fallbackToPrompt = false))
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertTrue(chat.state.value.error != null)
    }

    @Test
    fun aCardSteerKeepsItsGenerationAndAnAmbiguousRefusalIsNotRetried() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"stored-1","running":true,"execution_generation":4}""",
                "session.steer" to """{"status":"rejected"}""",
            ),
            ready = AUTHORITY_READY,
        )
        val chat = ChatSession(url, "stored-1", "Chat", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "stored-1" && it.running }

        assertEquals(SendOutcome.Unsettled, chat.steer("Tapped salad", fallbackToPrompt = false))
        val steer = transport.sent.value.single { it.isCall("session.steer") }
        assertEquals("4", steer.param("execution_generation"))
        assertEquals("Tapped salad", steer.param("text"))
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertEquals(SendCheck.Unknown, chat.state.value.messages.filterIsInstance<ChatMessage.User>().last().check)
    }

    @Test
    fun aRejectedSteerRunsAsTheNextPrompt() = runTest {
        val (chat, transport) = runningChat(
            backgroundScope,
            mapOf("session.steer" to """{"status":"rejected","text":"use tabs"}""", "prompt.submit" to """{"status":"queued"}"""),
        )

        assertEquals(SendOutcome.Sent, chat.steer("use tabs"))

        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals("use tabs", submit.param("text"))
        assertEquals("true", submit.param("queued"))
        val prompts = chat.state.value.messages.filterIsInstance<ChatMessage.User>().filter { it.text == "use tabs" }
        assertTrue(prompts.single().queued)
    }

    @Test
    fun anAgentThatCannotSteerGetsAPlainPrompt() = runTest {
        val (chat, transport) = runningChat(
            backgroundScope,
            mapOf("session.steer" to "error:4010", "prompt.submit" to """{"status":"steered"}"""),
        )

        assertEquals(SendOutcome.Sent, chat.steer("use tabs"))

        // No queued flag: the gateway's own busy mode folds it into the turn, as before session.steer.
        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertNull(submit.param("queued"))
        assertEquals(1, chat.state.value.messages.count { it is ChatMessage.User && it.text == "use tabs" })
    }

    @Test
    fun aSteerTheGatewayRefusesComesBack() = runTest {
        val (chat, transport) = runningChat(backgroundScope, mapOf("session.steer" to "error:5000"))

        assertEquals(SendOutcome.NotSent, chat.steer("use tabs"))

        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertTrue(chat.state.value.messages.none { it is ChatMessage.User && it.text == "use tabs" })
        assertTrue(chat.state.value.error != null)
    }

    @Test
    fun aSteerThatWentOutWithoutAReplyStaysAsUnknown() = runTest {
        val (chat, transport) = runningChat(backgroundScope, mapOf("session.steer" to SILENT))

        val steering = backgroundScope.async { chat.steer("use tabs") }
        transport.awaitSent { it.isCall("session.steer") }
        transport.serverClose(1006)

        // The agent may have read it: not handed back to send twice, but kept, marked, to check or resend.
        assertEquals(SendOutcome.Unsettled, steering.await())
        val bubble = assertIs<ChatMessage.User>(chat.state.value.messages.single { it is ChatMessage.User && it.text == "use tabs" })
        assertEquals(SendCheck.Unknown, bubble.check)
        assertFalse(bubble.pending)

        // Its check can't call it missing either: a steer the agent read leaves no user row in the transcript.
        chat.checkDelivery(bubble.key)
        assertEquals(SendCheck.Unknown, assertIs<ChatMessage.User>(chat.state.value.messages.single { it.key == bubble.key }).check)
        assertEquals("A steer isn't saved in the conversation, so it can't be checked. See whether the reply followed it.", chat.state.value.error)
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
    }

    @Test
    fun steeringWithNothingRunningJustSends() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":false}""", "prompt.submit" to """{"status":"streaming"}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        assertEquals(SendOutcome.Sent, chat.steer("use tabs"))

        assertTrue(transport.sent.value.none { it.isCall("session.steer") })
        assertEquals("use tabs", transport.sent.value.single { it.isCall("prompt.submit") }.param("text"))
    }

    @Test
    fun stopAndSendStopsTheTurnWaitsForItThenSends() = runTest {
        val (chat, transport) = runningChat(
            backgroundScope,
            mapOf("session.interrupt" to """{"status":"interrupted"}""", "prompt.submit" to """{"status":"streaming"}"""),
        )

        val result = async { chat.stopAndSubmit("do the docs instead") }
        transport.awaitSent { it.isCall("session.interrupt") }
        // Nothing goes out until the stopped turn has ended.
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        transport.push(event("message.complete", "rt1", """{"text":"Working","status":"interrupted"}"""))

        assertEquals(SendOutcome.Sent, result.await().outcome)
        val methods = transport.sent.value.mapNotNull { it["method"]?.jsonPrimitive?.contentOrNull }
        assertTrue(methods.indexOf("session.interrupt") < methods.indexOf("prompt.submit"))
        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals("do the docs instead", submit.param("text"))
        // A fresh turn, not a follow-up held behind the stopped one.
        assertNull(submit.param("queued"))
        assertTrue(chat.state.value.running)
    }

    @Test
    fun stopAndSendHandsBackWhatTheStopDropped() = runTest {
        val (chat, transport) = runningChat(
            backgroundScope,
            mapOf("session.interrupt" to """{"status":"interrupted"}""", "prompt.submit" to """{"status":"queued"}"""),
        )
        assertTrue(chat.send("then the tests", queue = true))

        val result = async { chat.stopAndSubmit("do the docs instead") }
        transport.awaitSent { it.isCall("session.interrupt") }
        transport.push(event("message.complete", "rt1", """{"text":"Working","status":"interrupted"}"""))

        assertEquals(listOf("then the tests"), result.await().dropped)
    }

    @Test
    fun stopAndSendQueuesBehindATurnThatWontEnd() = runTest {
        val (chat, transport) = runningChat(
            backgroundScope,
            mapOf("session.interrupt" to """{"status":"interrupted"}""", "prompt.submit" to """{"status":"queued"}"""),
        )

        // No message.complete ever comes: it still goes, held for after the turn rather than folded into it.
        assertEquals(SendOutcome.Sent, chat.stopAndSubmit("do the docs instead").outcome)

        assertEquals("true", transport.sent.value.single { it.isCall("prompt.submit") }.param("queued"))
    }

    @Test
    fun stopAndSendThatCannotStopSendsNothing() = runTest {
        val (chat, transport) = runningChat(backgroundScope, mapOf("session.interrupt" to "error:5019"))

        assertEquals(SendOutcome.NotSent, chat.stopAndSubmit("do the docs instead").outcome)

        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertTrue(chat.state.value.error != null)
    }

    @Test
    fun sendWhileOfflineReportsAndLeavesNoBubble() = runTest {
        // Never started, so never connected.
        gateway = FakeGateway(backgroundScope)
        val chat = ChatSession(url, null, null, gateway.connection, SessionsApi(client()), backgroundScope)

        assertFalse(chat.send("hello?"))

        assertTrue(chat.state.value.messages.isEmpty())
        assertTrue(chat.state.value.error != null)
    }

    @Test
    fun aChatOpenElsewhereIsSaidAsSuchNotAsAnError() = runTest {
        history = threeTurns
        val (chat, _) = resumedChat(backgroundScope, mapOf("prompt.submit" to "error:4090:SESSION_NOT_OWNED"))
        val before = chat.state.value.messages

        assertFalse(chat.send("are you there?"))

        assertEquals(SessionRefusal.OpenElsewhere, chat.state.value.refused)
        assertNull(chat.state.value.error)
        // Nothing went: no bubble left behind; the caller hands the text back to the composer.
        assertEquals(before, chat.state.value.messages)
    }

    @Test
    fun aRefusalWithoutAKnownReasonStaysAnOrdinaryError() = runTest {
        history = threeTurns
        val (chat, _) = resumedChat(backgroundScope, mapOf("prompt.submit" to "error:4090"))

        assertFalse(chat.send("are you there?"))

        assertNull(chat.state.value.refused)
        assertEquals("nope", chat.state.value.error)
    }

    @Test
    fun theNextSendClearsARefusal() = runTest {
        history = threeTurns
        // Passed to setup as is, so the answer can change mid-test.
        val results = mutableMapOf(
            "session.resume" to """{"session_id":"rt1","running":false}""",
            "prompt.submit" to "error:4090:MAX_CONCURRENT_SESSIONS",
        )
        val (connection, _) = setup(backgroundScope, results)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        assertFalse(chat.send("first try"))
        assertEquals(SessionRefusal.TooManyChats, chat.state.value.refused)

        results["prompt.submit"] = """{"status":"started"}"""
        assertTrue(chat.send("second try"))

        assertNull(chat.state.value.refused)
    }

    @Test
    fun approvalRequestIsShownAnsweredAndWithdrawn() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":true}"""))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" }

        transport.push("""{"jsonrpc":"2.0","id":"srq-other","method":"approval","params":{"session_id":"rt9","command":"ls"}}""")
        transport.push("""{"jsonrpc":"2.0","id":"srq-1","method":"approval","params":{"session_id":"rt1","command":"rm -rf build","choices":["once","session","deny"]}}""")
        transport.push("""{"jsonrpc":"2.0","id":"srq-2","method":"sudo","params":{"session_id":"rt1","command":"apt install jq"}}""")

        val asked = chat.state.first { it.inputRequests.size == 2 }
        val approval = assertIs<InputRequest.Approval>(asked.inputRequests.first())
        assertEquals("srq-1", approval.id)

        assertTrue(chat.answer(approval, InputAnswers.approval(ApprovalChoice.Session)))
        val reply = transport.awaitSent { it["id"]?.jsonPrimitive?.contentOrNull == "srq-1" }
        assertEquals("session", reply["result"]!!.jsonObject["choice"]!!.jsonPrimitive.contentOrNull)

        // Desktop typed the password first: the gateway withdraws the request everywhere.
        transport.push(event("request.cancel", "rt1", """{"id":"srq-2","method":"sudo","reason":"resolved"}"""))
        chat.state.first { it.inputRequests.isEmpty() }
    }

    @Test
    fun vaultPromptsAreShownSkippedAndSavedAndWithdrawnOnTimeout() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":true}"""))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" }

        transport.push("""{"jsonrpc":"2.0","id":"srq-1","method":"vault.code","params":{"session_id":"rt1","site":"github.com","hint":""}}""")
        transport.push("""{"jsonrpc":"2.0","id":"srq-2","method":"vault.save_login","params":{"session_id":"rt1","origin":"https://github.com","site":"github.com"}}""")
        transport.push("""{"jsonrpc":"2.0","id":"srq-3","method":"vault.unlock_prompt","params":{"session_id":"rt1","backend":"bitwarden","display_name":"Bitwarden"}}""")

        val asked = chat.state.first { it.inputRequests.size == 3 }
        val code = assertIs<InputRequest.Secret>(asked.inputRequests[0])
        assertEquals(InputRequest.Secret.Kind.VaultCode, code.kind)

        // Skip: an empty value, and the turn goes on without the code.
        assertTrue(chat.answer(code, InputAnswers.value("")))
        val skipped = transport.awaitSent { it["id"]?.jsonPrimitive?.contentOrNull == "srq-1" }
        assertEquals("", skipped["result"]!!.jsonObject["value"]!!.jsonPrimitive.contentOrNull)

        val save = assertIs<InputRequest.VaultSaveLogin>(chat.state.value.inputRequests.first())
        assertTrue(chat.answer(save, InputAnswers.saveLogin("ada@example.com", "hunter2")))
        val saved = transport.awaitSent { it["id"]?.jsonPrimitive?.contentOrNull == "srq-2" }
        val login = HermesJson.parseToJsonElement(saved["result"]!!.jsonObject["value"]!!.jsonPrimitive.content).jsonObject
        assertEquals("hunter2", login["password"]!!.jsonPrimitive.contentOrNull)

        // The gateway's 120 s wait ran out: it withdraws the request, and the panel goes.
        transport.push(event("request.cancel", "rt1", """{"id":"srq-3","method":"vault.unlock_prompt","reason":"timeout"}"""))
        chat.state.first { it.inputRequests.isEmpty() }
    }

    @Test
    fun resumeRestoresQuestionsAskedWhileAway() = runTest {
        val (connection, _) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":true,"open_requests":[{"id":"srq-7","method":"clarify","params":{"session_id":"rt1","question":"Which branch?","choices":["main","dev"]}},{"id":"srq-8","method":"terminal.read","params":{"session_id":"rt1"}}]}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()

        val attached = chat.state.first { it.runtimeSessionId == "rt1" }
        val clarify = assertIs<InputRequest.Clarify>(attached.inputRequests.single())
        assertEquals("Which branch?", clarify.questions.single().question)
    }

    @Test
    fun resumeRestoresAVaultPromptAskedWhileAway() = runTest {
        val (connection, _) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":true,"open_requests":[{"id":"srq-9","method":"vault.unlock_prompt","params":{"session_id":"rt1","backend":"bitwarden","display_name":"Bitwarden"}}]}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()

        val attached = chat.state.first { it.runtimeSessionId == "rt1" }
        val unlock = assertIs<InputRequest.Secret>(attached.inputRequests.single())
        assertEquals(InputRequest.Secret.Kind.VaultUnlock, unlock.kind)
    }

    @Test
    fun hostReusesTheOpenStoredChatAndReplacesEverythingElse() = runTest {
        val (connection, _) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false}"""))
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope)

        val first = host.open(url, "stored-1", "Greeting")
        assertTrue(first === host.open(url, "stored-1", null))
        assertTrue(first === host.session.value)

        val fresh = host.open(url, null, null)
        assertFalse(fresh === first)
        assertFalse(fresh === host.open(url, null, null))

        host.close()
        assertEquals(null, host.session.value)
    }

    @Test
    fun picksOnANewChatGoIntoSessionCreate() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{"model":"m2","provider":"p2","reasoning_effort":"high","fast":true}}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertEquals(ModelSwitch.Done, chat.setModel("m2", "p2"))
        chat.setReasoningEffort("high")
        chat.setFast(true)
        assertTrue(chat.send("hi"))

        val create = transport.awaitSent { it.isCall("session.create") }
        assertEquals("desktop", create.param("source"))
        assertEquals("m2", create.param("model"))
        assertEquals("p2", create.param("provider"))
        assertEquals("high", create.param("reasoning_effort"))
        assertEquals("true", create.param("fast"))
        assertTrue(transport.sent.value.none { it.isCall("config.set") })
        val state = chat.state.value
        assertEquals("high", state.reasoningEffort)
        assertEquals(true, state.fast)
    }

    @Test
    fun aLiveChatSwitchesOverConfigSetAndRollsBackWhenAskedToConfirm() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false,"info":{"model":"m1","provider":"p1","reasoning_effort":""}}""",
                "config.set" to """{"key":"model","confirm_required":true,"confirm_message":"Costs a lot"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        val attached = chat.state.first { it.runtimeSessionId == "rt1" }
        assertEquals("p1", attached.provider)
        assertEquals(null, attached.reasoningEffort)

        assertEquals(ModelSwitch.NeedsConfirmation("Costs a lot"), chat.setModel("big", "p1"))
        val set = transport.awaitSent { it.isCall("config.set") }
        assertEquals("rt1", set.param("session_id"))
        assertEquals("big --provider p1 --session", set.param("value"))
        assertEquals("m1", chat.state.value.model)

        chat.setReasoningEffort("low")
        transport.awaitSent { it.isCall("config.set") && it.param("key") == "reasoning" && it.param("value") == "low" }
        transport.push(event("session.info", "rt1", """{"model":"m1","reasoning_effort":"low","fast":false}"""))
        chat.state.first { it.reasoningEffort == "low" && it.fast == false }
    }

    @Test
    fun aResumedChatReadsItsReasoningEffortFromTheGateway() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false,"info":{"model":"m1","provider":"p1"}}""",
                "config.get" to """{"value":"max","display":"hide"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertEquals("max", chat.state.first { it.reasoningEffort != null }.reasoningEffort)
        val get = transport.awaitSent { it.isCall("config.get") }
        assertEquals("reasoning", get.param("key"))
        assertEquals("rt1", get.param("session_id"))
    }

    @Test
    fun aNewChatReadsItsReasoningEffortOnceCreated() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{"model":"m1","provider":"p1"}}""",
                "config.get" to """{"value":"max","display":"hide"}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertTrue(chat.send("hi"))

        assertEquals("max", chat.state.first { it.reasoningEffort != null }.reasoningEffort)
        val get = transport.awaitSent { it.isCall("config.get") && it.param("session_id") != null }
        assertEquals("reasoning", get.param("key"))
        assertEquals("rt9", get.param("session_id"))
    }

    @Test
    fun anEmptyOrFailedReasoningReadLeavesTheEffortUnset() = runTest {
        val results = mutableMapOf(
            "session.resume" to """{"session_id":"rt1","running":false,"info":{"model":"m1"}}""",
            "config.get" to "{}",
        )
        val (connection, transport) = setup(backgroundScope, results)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()

        transport.awaitSent { it.isCall("config.get") }
        testScheduler.runCurrent()
        assertNull(chat.state.value.reasoningEffort)

        results["config.get"] = "error:5000"
        chat.refreshReasoning()
        assertNull(chat.state.value.reasoningEffort)
    }

    @Test
    fun aLateFastFailureKeepsTheLatestAcceptedPick() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","info":{"fast":false}}""",
        ))
        gateway.answer = { call -> if (call.method == "config.set") null else "{}" }
        val change = async { chat.setFast(true) }
        val request = transport.awaitSent { it.isCall("config.set") }
        gateway.answer = { "{}" }
        chat.setFast(false)
        chat.setFast(true)
        transport.push("""{"jsonrpc":"2.0","id":${request["id"]},"error":{"code":4001,"message":"Unavailable"}}""")
        change.await()
        assertEquals(true, chat.state.value.fast)
    }

    @Test
    fun aLateReasoningFailureKeepsTheAcceptedFastSetting() = runTest {
        val results = mapOf(
            "session.resume" to """{"session_id":"rt1","info":{"reasoning_effort":"low","fast":false}}""",
        )
        val (chat, transport) = resumedChat(backgroundScope, results)
        gateway.answer = { call -> if (call.method == "config.set" && call.param("key") == "reasoning") null else "{}" }
        val change = async { chat.setReasoningEffort("high") }
        val request = transport.awaitSent { it.isCall("config.set") }
        chat.setFast(true)
        transport.push("""{"jsonrpc":"2.0","id":${request["id"]},"error":{"code":4001,"message":"Unavailable"}}""")
        change.await()
        assertEquals("low", chat.state.value.reasoningEffort)
        assertEquals(true, chat.state.value.fast)
    }

    @Test
    fun aReasoningReadYieldsToAPickThatLandedWhileItWasOut() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false,"info":{"model":"m1"}}""",
                "config.get" to SILENT,
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        val read = transport.awaitSent { it.isCall("config.get") }

        chat.setReasoningEffort("high")
        chat.setReasoningEffort("low")
        chat.setReasoningEffort("high")
        transport.push("""{"jsonrpc":"2.0","id":${read["id"]},"result":{"value":"max","display":"hide"}}""")
        testScheduler.runCurrent()

        assertEquals("high", chat.state.value.reasoningEffort)
    }

    @Test
    fun aReasoningReadYieldsToASessionInfoThatLandedWhileItWasOut() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false,"info":{"model":"m1"}}""",
                "config.get" to SILENT,
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        val read = transport.awaitSent { it.isCall("config.get") }

        // The agent's build reports the chat's own level while the profile's is still on its way.
        transport.push(event("session.info", "rt1", """{"model":"m1","reasoning_effort":"high"}"""))
        chat.state.first { it.reasoningEffort == "high" }
        transport.push("""{"jsonrpc":"2.0","id":${read["id"]},"result":{"value":"max","display":"hide"}}""")
        testScheduler.runCurrent()

        assertEquals("high", chat.state.value.reasoningEffort)
    }

    @Test
    fun aResumeThatAlreadyNamesTheEffortDoesntReadItAgain() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                // A live or eager session reports its level; "" is the provider default and stays shown as such.
                "session.resume" to """{"session_id":"rt1","running":false,"info":{"model":"m1","reasoning_effort":""}}""",
                "session.control.read" to "{}",
                "config.get" to """{"value":"medium","display":"hide"}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" }
        transport.awaitSent { it.isCall("session.control.read") }
        testScheduler.runCurrent()

        assertNull(chat.state.value.reasoningEffort)
        assertEquals(0, transport.sent.value.count { it.isCall("config.get") })
    }

    @Test
    fun aNewChatShowsTheProfilesLevelBeforeItsFirstSend() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "config.get" to """{"value":"max","display":"hide"}""",
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{"model":"m1","provider":"p1"}}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope, profile = "work")
        chat.start()

        assertEquals("max", chat.state.first { it.profileReasoningEffort != null }.profileReasoningEffort)
        assertNull(chat.state.value.reasoningEffort)
        val get = transport.awaitSent { it.isCall("config.get") && it.param("key") == "reasoning" }
        assertEquals("work", get.param("profile"))
        assertNull(get.param("session_id"))

        // Not the chat's own pick: session.create leaves the level to the profile.
        assertTrue(chat.send("hi"))
        assertNull(transport.sent.value.first { it.isCall("session.create") }.param("reasoning_effort"))
    }

    @Test
    fun aNewChatWithAPickedEffortDoesntReadIt() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{"model":"m1","provider":"p1"}}""",
                "config.get" to """{"value":"max","display":"hide"}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.setReasoningEffort("low")

        assertTrue(chat.send("hi"))
        testScheduler.runCurrent()

        assertEquals("low", transport.sent.value.first { it.isCall("session.create") }.param("reasoning_effort"))
        assertEquals("low", chat.state.value.reasoningEffort)
        assertEquals(0, transport.sent.value.count { it.isCall("config.get") && it.param("session_id") != null })
    }

    @Test
    fun attachmentsAreUploadedBeforeThePromptAndFilesBecomeReferences() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                "image.attach_bytes" to """{"attached":true,"path":"/tmp/upload_1.jpg"}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        val answer = gateway.answer
        gateway.answer = { call ->
            if (call.method == "file.attach") """{"attached":true,"ref_text":"@file:attachments/${call.param("name")}"}"""
            else answer(call)
        }
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        val image = OutgoingAttachment("a1", "cat.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
        val pdf = OutgoingAttachment("a2", "spec.pdf", "application/pdf", byteArrayOf(4))
        val file = OutgoingAttachment("a3", "notes.txt", "text/plain", "hi".encodeToByteArray())
        assertTrue(chat.send("  summarise  ", listOf(image, pdf, file)))

        val sent = transport.sent.value.mapNotNull { it["method"]?.jsonPrimitive?.contentOrNull }.filter { it != "client.capabilities" && it != "ping" && it != "config.get" }
        assertEquals(listOf("session.create", "image.attach_bytes", "file.attach", "file.attach", "prompt.submit"), sent)
        val upload = transport.sent.value.first { it.isCall("image.attach_bytes") }
        assertEquals("AQID", upload.param("content_base64"))
        assertEquals("rt9", upload.param("session_id"))
        assertEquals("data:application/pdf;base64,BA==", transport.sent.value.first { it.isCall("file.attach") }.param("data_url"))
        val submit = transport.sent.value.first { it.isCall("prompt.submit") }
        assertEquals("@file:attachments/spec.pdf\n\n@file:attachments/notes.txt\n\nsummarise", submit.param("text"))
        val user = assertIs<ChatMessage.User>(chat.state.value.messages.single())
        assertEquals(listOf("cat.jpg", "spec.pdf", "notes.txt"), user.attachments.map { it.name })
    }

    @Test
    fun aPdfWithoutTextUploadsTheOriginalAndSubmitsOnlyItsFileReference() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
            "file.attach" to """{"attached":true,"ref_text":"@file:attachments/report.pdf"}""",
            "prompt.submit" to """{"status":"streaming"}""",
        ))
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertTrue(chat.send("", listOf(
            OutgoingAttachment("pdf", "report.pdf", "application/pdf", byteArrayOf(4)),
        )))

        val upload = assertNotNull(transport.sent.value.singleOrNull { it.isCall("file.attach") })
        assertEquals("rt9", upload.param("session_id"))
        assertEquals("report.pdf", upload.param("name"))
        assertEquals("data:application/pdf;base64,BA==", upload.param("data_url"))
        assertFalse(transport.sent.value.any { it.isCall("pdf.attach") })
        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals("@file:attachments/report.pdf", submit.param("text"))
        val user = assertIs<ChatMessage.User>(chat.state.value.messages.single())
        assertEquals(AttachmentKind.Pdf, user.attachments.single().kind)
        assertEquals("", user.text)
    }

    @Test
    fun aRejectedPdfUploadDoesNotSubmitAPrompt() = runTest {
        for (response in listOf("error:5028", "error:-32601", """{"attached":false}""", """{"attached":true}""")) {
            val (connection, transport) = setup(backgroundScope, mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                "file.attach" to response,
                "prompt.submit" to """{"status":"streaming"}""",
            ))
            connection.state.first { it is ConnectionState.Connected }
            val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
            chat.start()

            assertFalse(chat.send("Read this", listOf(
                OutgoingAttachment("pdf", "report.pdf", "application/pdf", byteArrayOf(4)),
            )), response)
            assertFalse(transport.sent.value.any { it.isCall("prompt.submit") }, response)
            assertTrue(chat.state.value.messages.isEmpty(), response)
        }
    }

    @Test
    fun aFileOverWhatTheGatewayTakesIsTurnedDownAndTheLinkStaysUp() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}"""),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        val image = OutgoingAttachment("a1", "cat.jpg", "image/jpeg", byteArrayOf(1))
        val huge = streamed("dump.bin", "application/octet-stream", OutgoingAttachment.MAX_BYTES + 1L)
        assertFalse(chat.send("summarise", listOf(image, huge)))

        assertEquals("dump.bin is larger than 100 MB, too large to send.", chat.state.value.error)
        // Turned down before anything went, the image beside it included.
        val uploads = listOf("image.attach_bytes", "pdf.attach", "file.attach", "prompt.submit", "session.create")
        assertTrue(transport.sent.value.none { frame -> uploads.any { frame.isCall(it) } })
        assertTrue(chat.state.value.messages.isEmpty())
        assertIs<ConnectionState.Connected>(connection.state.value)
    }

    /** A file of [size] bytes read as it's sent, in chunks, each byte its offset mod 251. */
    private fun streamed(name: String, mime: String, size: Long, opened: MutableList<Unit>? = null) =
        OutgoingAttachment("s-$name", name, mime, ByteArray(0), source = AttachmentSource(size) {
            opened?.add(Unit)
            object : AttachmentReader {
                var offset = 0L
                override suspend fun read(buffer: ByteArray): Int {
                    if (offset >= size) return -1
                    val n = minOf(buffer.size.toLong(), size - offset, 70_000L).toInt()
                    for (i in 0 until n) buffer[i] = ((offset + i) % 251).toByte()
                    offset += n
                    return n
                }
                override fun close() {}
            }
        })

    /** What the gateway's file routes got: the upload's form and body length, and each delete. */
    private class FileRoutes {
        var uploadPath: String? = null
        var uploadLength = 0L
        var uploadBody = ByteArray(0)
        val deleted = mutableListOf<String>()
        /** Runs once the upload's body has been read whole, before the gateway answers it. */
        var uploaded: () -> Unit = {}
        /** What the upload is answered with. */
        var uploadStatus = HttpStatusCode.OK
        /** The `detail` a failed upload answers with. */
        var uploadDetail = "Upload failed"
        /** The folders listed (the uploads folder, to clear old ones). */
        val listed = mutableListOf<String>()
    }

    /**
     * Answers the managed-file routes the way hermes_cli/web_routers/files.py does, with [home] as the
     * default folder and [uploads] as the listing of its uploads folder. [listingHtml]: a proxy in front of
     * the gateway that answers the listing with a page of its own.
     */
    private fun answerFileRoutes(
        routes: FileRoutes,
        listing: HttpStatusCode = HttpStatusCode.OK,
        home: String = "/home/u",
        uploads: String = """{"entries":[]}""",
        listingHtml: Boolean = false,
    ) {
        gateway.http = { request ->
            when {
                request.url.encodedPath == "/api/files" && request.method.value == "GET" && listingHtml ->
                    respond("<!doctype html><html></html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
                request.url.encodedPath == "/api/files" && request.method.value == "GET" && request.url.parameters["path"] != null -> {
                    routes.listed += request.url.parameters["path"]!!
                    json(uploads)
                }
                request.url.encodedPath == "/api/files" && request.method.value == "GET" ->
                    if (listing == HttpStatusCode.OK) json("""{"path":${HermesJson.encodeToString(home)},"parent":null,"entries":[],"root":null,"locked_root":null,"can_change_path":true}""")
                    else json("""{"detail":"No such API endpoint: /api/files"}""", listing)
                request.url.encodedPath == "/api/files/upload-stream" -> {
                    val body = (request.body as io.ktor.http.content.OutgoingContent).toByteArray()
                    routes.uploadBody = body
                    routes.uploadLength = request.body.contentLength ?: -1
                    val text = body.decodeToString(0, minOf(body.size, 2_000))
                    routes.uploadPath = Regex("name=\"path\"\r\n\r\n([^\r]+)\r\n").find(text)?.groupValues?.get(1)
                    routes.uploaded()
                    if (routes.uploadStatus != HttpStatusCode.OK) json("""{"detail":"${routes.uploadDetail}"}""", routes.uploadStatus)
                    else json("""{"ok":true,"entry":{},"path":${HermesJson.encodeToString(routes.uploadPath)},"root":null,"locked_root":null,"can_change_path":true}""")
                }
                request.url.encodedPath == "/api/files" && request.method.value == "DELETE" -> {
                    val body = HermesJson.parseToJsonElement((request.body as io.ktor.http.content.OutgoingContent).toByteArray().decodeToString()).jsonObject
                    routes.deleted += body["path"]!!.jsonPrimitive.content
                    json("""{"ok":true}""")
                }
                else -> error("unexpected ${request.method.value} ${request.url}")
            }
        }
    }

    @Test
    fun aLargePdfGoesUpOverHttpAndIsAttachedByItsPath() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                "file.attach" to """{"attached":true,"name":"report.pdf","path":"/work/attachments/report.pdf","ref_path":"attachments/report.pdf","ref_text":"@file:attachments/report.pdf","uploaded":true}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        val routes = FileRoutes()
        answerFileRoutes(routes)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        // #340: the reporter's 12.8 MB PDF, 17 MB base64, past what one socket message carries.
        val pdf = OutgoingAttachment("a1", "report.pdf", "application/pdf", ByteArray(12_806_962) { 7 })
        assertTrue(chat.send("summarise", listOf(pdf)))

        val staged = assertNotNull(routes.uploadPath)
        assertTrue(Regex("""/home/u/\.kyllene-uploads/[0-9a-f]+/report\.pdf""").matches(staged), staged)
        assertTrue(routes.uploadLength > 12_806_962)
        assertEquals(routes.uploadLength, routes.uploadBody.size.toLong())
        // The whole PDF is attached as a file, not rendered to its first pages.
        assertFalse(transport.sent.value.any { it.isCall("pdf.attach") })
        val attach = transport.sent.value.single { it.isCall("file.attach") }
        assertEquals(staged, attach.param("path"))
        assertNull(attach.param("data_url"))
        // Copied into the workspace, so the upload goes; nothing went inline.
        assertEquals(listOf(staged.substringBeforeLast('/')), routes.deleted)
        assertEquals("@file:attachments/report.pdf\n\nsummarise", transport.sent.value.single { it.isCall("prompt.submit") }.param("text"))
        assertIs<ConnectionState.Connected>(connection.state.value)
    }

    @Test
    fun aLargeFileIsStreamedUpAndBecomesAReference() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                "file.attach" to """{"attached":true,"name":"logs.tar","path":"/work/attachments/logs.tar","ref_path":"attachments/logs.tar","ref_text":"@file:attachments/logs.tar","uploaded":true}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        val routes = FileRoutes()
        answerFileRoutes(routes)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()
        // The bubble says how far the upload has gone, and every whole percent of it is shown on the way.
        val percents = mutableListOf<Int>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            chat.state.collect { state ->
                state.messages.filterIsInstance<ChatMessage.User>().lastOrNull()?.upload?.let {
                    if (percents.lastOrNull() != it.percent) percents += it.percent
                }
            }
        }
        var whileUploading: UploadProgress? = null
        routes.uploaded = { whileUploading = chat.state.value.messages.filterIsInstance<ChatMessage.User>().last().upload }

        val size = 30_000_000L
        assertTrue(chat.send("look", listOf(streamed("logs.tar", "application/x-tar", size))))
        assertEquals(UploadProgress("logs.tar", size, size), whileUploading)
        // Seen from another thread some steps may merge, but it only goes up, from 0 to 100.
        assertEquals(0, percents.first())
        assertEquals(100, percents.last())
        assertEquals(percents.sorted().distinct(), percents)
        // Once it's up, the line goes.
        assertNull(chat.state.value.messages.filterIsInstance<ChatMessage.User>().last().upload)

        // The whole file went, byte for byte, between the form's head and tail.
        val body = routes.uploadBody
        val start = body.indexOfSequence("\r\n\r\n".encodeToByteArray(), body.indexOfSequence("filename=".encodeToByteArray())) + 4
        assertEquals(0.toByte(), body[start])
        assertEquals((size - 1).rem(251).toByte(), body[(start + size - 1).toInt()])
        val file = transport.sent.value.single { it.isCall("file.attach") }
        assertEquals(routes.uploadPath, file.param("path"))
        assertEquals("logs.tar", file.param("name"))
        assertNull(file.param("data_url"))
        assertEquals("@file:attachments/logs.tar\n\nlook", transport.sent.value.single { it.isCall("prompt.submit") }.param("text"))
        // Copied into the workspace, so the upload goes.
        assertEquals(1, routes.deleted.size)
    }

    @Test
    fun aNewChatMovesToAnotherFolderOnlyUntilItsFirstSendIsUnderWay() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.create" to SILENT, "prompt.submit" to """{"status":"streaming"}"""),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        // Before anything is sent it moves, as often as it's asked, and starts in the last folder picked.
        assertTrue(chat.unstarted)
        assertTrue(chat.startIn("/srv/site"))
        assertTrue(chat.startIn("/srv/other"))
        val sending = backgroundScope.async { chat.send("hi") }
        val create = transport.awaitSent { it.isCall("session.create") }
        assertEquals("/srv/other", create.param("cwd"))

        // While session.create is on its way, the chat stays where it is going.
        assertFalse(chat.unstarted)
        assertFalse(chat.startIn("/srv/site"))

        transport.push("""{"jsonrpc":"2.0","id":${create["id"]},"result":{"session_id":"rt9","stored_session_id":"stored-9","info":{}}}""")
        assertTrue(sending.await())

        // And once it has begun, for good.
        assertFalse(chat.unstarted)
        assertFalse(chat.startIn("/srv/site"))
        assertEquals(1, transport.sent.value.count { it.isCall("session.create") })
    }

    @Test
    fun aLargeFileTheGatewayUsesInPlaceStays() = runTest {
        val routes = FileRoutes()
        val (connection, _) = setup(
            backgroundScope,
            mapOf("session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""", "prompt.submit" to """{"status":"streaming"}"""),
        )
        // The gateway user's home is the session's workspace: file.attach takes the upload where it is,
        // and says so. Its resolved path needn't be spelled as the one sent (a symlink, a short name).
        gateway.answer = { call ->
            when (call.method) {
                "session.create" -> """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}"""
                "file.attach" -> """{"attached":true,"name":"logs.tar","path":"/real${call.param("path")}","ref_path":"x","ref_text":"@file:x","uploaded":false}"""
                else -> "{}"
            }
        }
        answerFileRoutes(routes)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertTrue(chat.send("look", listOf(streamed("logs.tar", "application/x-tar", 13_000_000L))))

        assertEquals(emptyList(), routes.deleted)
    }

    @Test
    fun aListingTheGatewayTurnsDownSaysWhatItSaid() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}"""),
        )
        answerFileRoutes(FileRoutes(), listing = HttpStatusCode.NotFound)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertFalse(chat.send("summarise", listOf(streamed("report.pdf", "application/pdf", 12_806_962L))))

        assertEquals("Couldn't reach the gateway's files: No such API endpoint: /api/files", chat.state.value.error)
        assertTrue(transport.sent.value.none { it.isCall("pdf.attach") || it.isCall("file.attach") || it.isCall("prompt.submit") })
        assertIs<ConnectionState.Connected>(connection.state.value)
    }

    @Test
    fun aFailureAfterTheUploadRemovesItAndTakesBackTheImagesQueued() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                "image.attach_bytes" to """{"attached":true,"path":"/tmp/upload_1.jpg"}""",
                "file.attach" to "error:5000",
            ),
        )
        val routes = FileRoutes()
        answerFileRoutes(routes)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        val photo = OutgoingAttachment("a1", "cat.jpg", "image/jpeg", byteArrayOf(1))
        assertFalse(chat.send("look", listOf(photo, streamed("logs.tar", "application/x-tar", 13_000_000L))))

        assertEquals(listOf(routes.uploadPath!!.substringBeforeLast('/')), routes.deleted)
        assertEquals("/tmp/upload_1.jpg", transport.awaitSent { it.isCall("image.detach") }.param("path"))
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
    }

    @Test
    fun anUploadTheGatewayTurnsDownIsRemovedToo() = runTest {
        val (connection, _) = setup(backgroundScope, mapOf("session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}"""))
        // It may have kept the file before failing; the folder made for it goes either way.
        val routes = FileRoutes().apply { uploadStatus = HttpStatusCode.Conflict }
        answerFileRoutes(routes)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertFalse(chat.send("look", listOf(streamed("logs.tar", "application/x-tar", 13_000_000L))))

        assertEquals("Couldn't upload logs.tar: Upload failed", chat.state.value.error)
        assertEquals(listOf(routes.uploadPath!!.substringBeforeLast('/')), routes.deleted)
    }

    @Test
    fun anUploadToAFolderTheGatewayCantFindSaysSo() = runTest {
        val (connection, _) = setup(backgroundScope, mapOf("session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}"""))
        // The route's own 404 (hermes_cli/web_routers/files.py) is about the path, not a missing upload.
        val routes = FileRoutes().apply {
            uploadStatus = HttpStatusCode.NotFound
            uploadDetail = "Path not found"
        }
        answerFileRoutes(routes)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertFalse(chat.send("look", listOf(streamed("logs.tar", "application/x-tar", 13_000_000L))))

        assertEquals("Couldn't upload logs.tar: Path not found", chat.state.value.error)
        assertEquals(listOf(routes.uploadPath!!.substringBeforeLast('/')), routes.deleted)
    }

    @Test
    fun aFileThatChangesAsItsSentIsTurnedDown() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf("session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}"""))
        val routes = FileRoutes()
        answerFileRoutes(routes)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        // Picked at 13 MB; only 12.5 MB is there by the time it's read.
        val shrunk = OutgoingAttachment("s", "logs.tar", "application/x-tar", ByteArray(0), source = AttachmentSource(13_000_000L) {
            streamed("logs.tar", "application/x-tar", 12_500_000L).source!!.open()
        })
        assertFalse(chat.send("look", listOf(shrunk)))

        assertEquals("logs.tar changed while it was being sent. Attach it again.", chat.state.value.error)
        assertEquals(1, routes.deleted.size)
        assertTrue(transport.sent.value.none { it.isCall("file.attach") || it.isCall("prompt.submit") })
    }

    @Test
    fun aProxyAnsweringTheListingWithItsPageSaysToCheckIt() = runTest {
        val (connection, _) = setup(backgroundScope, mapOf("session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}"""))
        answerFileRoutes(FileRoutes(), listingHtml = true)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertFalse(chat.send("look", listOf(streamed("logs.tar", "application/x-tar", 13_000_000L))))

        assertEquals("Couldn't read the gateway's files. Check that the proxy forwards /api/files.", chat.state.value.error)
    }

    @Test
    fun aWindowsGatewaysUploadGoesUnderItsOwnSeparators() = runTest {
        val (connection, _) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                "file.attach" to """{"attached":true,"name":"logs.tar","path":"C:\\w\\attachments\\logs.tar","ref_path":"attachments/logs.tar","ref_text":"@file:attachments/logs.tar","uploaded":true}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        val routes = FileRoutes()
        answerFileRoutes(routes, home = "C:\\Users\\u\\")
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertTrue(chat.send("look", listOf(streamed("logs.tar", "application/x-tar", 13_000_000L))))

        val staged = assertNotNull(routes.uploadPath)
        assertTrue(Regex("""C:\\Users\\u\\\.kyllene-uploads\\[0-9a-f]+\\logs\.tar""").matches(staged), staged)
        assertEquals(listOf(staged.substringBeforeLast('\\')), routes.deleted)
    }

    @Test
    fun uploadsOlderThanAWeekAreClearedOnceARun() = runTest {
        val now = kotlin.time.Clock.System.now().epochSeconds
        val (connection, _) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                // Used in place, so neither upload is removed once attached.
                "file.attach" to """{"attached":true,"name":"logs.tar","path":"/home/u/x","ref_path":"x","ref_text":"@file:x","uploaded":false}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        val routes = FileRoutes()
        answerFileRoutes(
            routes,
            uploads = """{"entries":[
                {"name":"old","path":"/home/u/.kyllene-uploads/old","is_directory":true,"size":null,"mtime":${now - 8 * 86_400}},
                {"name":"new","path":"/home/u/.kyllene-uploads/new","is_directory":true,"size":null,"mtime":${now - 86_400}},
                {"name":"stray.txt","path":"/home/u/.kyllene-uploads/stray.txt","is_directory":false,"size":1,"mtime":1}
            ]}""",
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertTrue(chat.send("one", listOf(streamed("a.tar", "application/x-tar", 13_000_000L))))
        assertTrue(chat.send("two", listOf(streamed("b.tar", "application/x-tar", 13_000_000L))))

        assertEquals(listOf("/home/u/.kyllene-uploads"), routes.listed)
        assertEquals(listOf("/home/u/.kyllene-uploads/old"), routes.deleted)
    }

    @Test
    fun aSecondSendWaitsForTheFirstsUpload() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                "file.attach" to """{"attached":true,"name":"logs.tar","path":"/w/logs.tar","ref_path":"logs.tar","ref_text":"@file:logs.tar","uploaded":true}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )
        val routes = FileRoutes()
        answerFileRoutes(routes)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()
        // Sent while the file is going up: it would otherwise go first, and take what the first queued.
        var second: kotlinx.coroutines.Deferred<Boolean>? = null
        routes.uploaded = {
            if (second == null) second = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) { chat.send("meanwhile") }
        }

        assertTrue(chat.send("look", listOf(streamed("logs.tar", "application/x-tar", 13_000_000L))))
        assertTrue(assertNotNull(second).await())

        val submits = transport.sent.value.filter { it.isCall("prompt.submit") }
        assertEquals(listOf("@file:logs.tar\n\nlook", "meanwhile"), submits.map { it.param("text") })
        // Sent while nothing ran, it waits for the turn the first one started instead of steering it.
        assertNull(submits[0].param("queued"))
        assertEquals("true", submits[1].param("queued"))
    }

    private fun ByteArray.indexOfSequence(needle: ByteArray, from: Int = 0): Int {
        outer@ for (i in from..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    @Test
    fun aPromptTooLargeForTheSocketIsHandedBackAndTheLinkStaysUp() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, emptyMap())

        // Nothing went out, so there's no transcript to check: the text comes straight back.
        val huge = "a".repeat(JsonRpcClient.MAX_FRAME_BYTES)
        assertEquals(SendOutcome.NotSent, chat.submit(huge))

        assertEquals("That's too large to send to the gateway.", chat.state.value.error)
        assertEquals(emptyList(), transport.sent.value.filter { it.isCall("prompt.submit") })
        // Only the history it opened with: no bubble left for the prompt that didn't go.
        assertEquals(listOf("row-1", "row-2"), chat.state.value.messages.map { it.key })
    }

    @Test
    fun aFailedSendTakesBackTheImagesItQueued() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-9","info":{}}""",
                "image.attach_bytes" to """{"attached":true,"path":"/tmp/upload_1.jpg"}""",
                "prompt.submit" to "error:5000",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()

        assertFalse(chat.send("", listOf(OutgoingAttachment("a1", "cat.jpg", "image/jpeg", byteArrayOf(1)))))

        val detach = transport.awaitSent { it.isCall("image.detach") }
        assertEquals("/tmp/upload_1.jpg", detach.param("path"))
        assertTrue(chat.state.value.messages.isEmpty())
    }

    private suspend fun resumedChat(scope: CoroutineScope, results: Map<String, String>): Pair<ChatSession, FakeTransport> {
        val (connection, transport) = setup(scope, mapOf("session.resume" to """{"session_id":"rt1","running":false}""") + results)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), scope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        return chat to transport
    }

    @Test
    fun aSubmitNeverAnsweredAndMissingFromTheTranscriptIsHandedBack() = runTest {
        val (chat, _) = resumedChat(backgroundScope, mapOf("prompt.submit" to SILENT))

        val outcome = runCatching { chat.send("hello again") }

        assertEquals(false, outcome.getOrNull(), "send threw ${outcome.exceptionOrNull()} instead of returning false")
        assertEquals(listOf("hello", "Hi! What next?"), chat.state.value.messages.map { it.textOf() })
        assertTrue(chat.state.value.error!!.contains("composer"))
    }

    @Test
    fun aDropAfterTheSubmitWentOutIsSentWhenTheTranscriptHasIt() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to SILENT))

        val sending = backgroundScope.async { chat.send("deploy it") }
        transport.awaitSent { it.isCall("prompt.submit") }
        // The gateway has the prompt and is running it; only its reply is lost.
        history = history.replace("]}", """,{"id":3,"role":"user","content":"deploy it"}]}""")
        transport.serverClose(1006)

        assertTrue(sending.await(), "the prompt reached the gateway, but send reported it unsent and handed the text back to resend")
        val messages = chat.state.value.messages
        assertEquals(listOf("hello", "Hi! What next?", "deploy it"), messages.map { it.textOf() })
        assertEquals("row-3", messages.last().key)
    }

    @Test
    fun aDroppedFileWithoutWordsIsNotTakenForAnotherPrompt() = runTest {
        val stored = history
        for (arrives in listOf(false, true)) {
            history = stored
            val (chat, transport) = resumedChat(backgroundScope, mapOf(
                "file.attach" to """{"attached":true,"ref_text":"@file:attachments/report.pdf"}""",
                "prompt.submit" to SILENT,
            ))
            val pdf = OutgoingAttachment("pdf", "report.pdf", "application/pdf", byteArrayOf(4))
            val sending = backgroundScope.async { chat.send("", listOf(pdf)) }
            transport.awaitSent { it.isCall("prompt.submit") }
            // Another client's prompt lands either way; the file's own only when it arrived.
            val own = if (arrives) """,{"id":4,"role":"user","content":"@file:attachments/report.pdf"}""" else ""
            history = history.replace("]}", """,{"id":3,"role":"user","content":"something else"}$own]}""")
            transport.serverClose(1006)

            assertEquals(arrives, sending.await(), "arrives=$arrives")
        }
    }

    @Test
    fun aLostResendOfTheLastPromptIsNotTakenForTheEarlierOne() = runTest {
        // Read on every call, so the gateway can stop answering partway through.
        val results = mutableMapOf(
            "session.resume" to """{"session_id":"rt1","running":false}""",
            "prompt.submit" to """{"status":"streaming"}""",
        )
        val (connection, transport) = setup(backgroundScope, results)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }

        // An own turn: its bubble keeps its local key, as the transcript isn't reloaded after it.
        assertTrue(chat.send("continue"))
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.complete", "rt1", """{"text":"Done.","status":"complete"}"""))
        chat.state.first { !it.running }
        history = history.replace("]}", """,{"id":3,"role":"user","content":"continue"},{"id":4,"role":"assistant","content":"Done."}]}""")

        // The same text again; it never reaches the gateway, so the transcript is unchanged.
        results["prompt.submit"] = SILENT
        val sending = backgroundScope.async { chat.send("continue") }
        transport.sent.first { sent -> sent.count { it.isCall("prompt.submit") } == 2 }
        transport.serverClose(1006)

        assertFalse(sending.await(), "the resend never arrived, but the earlier \"continue\" was taken for it")
        assertTrue(chat.state.value.error!!.contains("composer"))
    }

    @Test
    fun aDropTheTranscriptCantSettleKeepsAMarkedBubble() = runTest {
        // A new chat without a stored id yet: there's no transcript to look in.
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.submit" to SILENT))

        val sending = backgroundScope.async { chat.send("deploy it") }
        transport.awaitSent { it.isCall("prompt.submit") }
        transport.serverClose(1006)

        assertFalse(sending.await())
        val bubble = assertIs<ChatMessage.User>(chat.state.value.messages.single())
        assertEquals(SendCheck.Unknown, bubble.check)
        assertFalse(bubble.pending)
    }

    /** A resumed chat whose prompt went out and lost its reply while the transcript couldn't be read. */
    private suspend fun unsettledSend(scope: CoroutineScope, text: String): ChatSession {
        val (chat, transport) = resumedChat(scope, mapOf("prompt.submit" to SILENT))
        historyFails = true
        val sending = scope.async { chat.send(text) }
        transport.awaitSent { it.isCall("prompt.submit") }
        transport.serverClose(1006)
        assertFalse(sending.await())
        assertEquals(SendCheck.Unknown, (chat.state.value.messages.last() as ChatMessage.User).check)
        historyFails = false
        return chat
    }

    @Test
    fun aTranscriptReadIsSavedAndShownWhenTheGatewayCantBeRead() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, _) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false}"""))
        val first = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        first.start()
        first.state.first { it.historyLoaded && it.messages.size == 2 }
        testScheduler.runCurrent() // the copy is written after the rows show
        assertNotNull(cache.savedTranscript(url, null, "stored-1"))
        first.stop()

        historyFails = true
        val again = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        again.start()

        val saved = again.state.first { it.historyError != null }
        assertEquals(listOf("hello", "Hi! What next?"), saved.messages.map { it.textOf() })
        assertEquals(5_000L, saved.savedCopyAt)
        assertNotNull(saved.historyError)
        assertFalse(saved.olderMessages)
    }

    @Test
    fun theGatewaysTranscriptReplacesTheSavedCopyOnceItCanBeRead() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        cache.saveTranscript(url, null, "stored-1", listOf(SessionMessage(id = 1, role = "user", content = JsonPrimitive("old"))), "stored-1")
        historyFails = true
        val (connection, _) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false}"""))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        assertEquals(listOf("old"), chat.state.first { it.savedCopyAt != null }.messages.map { it.textOf() })

        historyFails = false
        chat.retry()

        val fresh = chat.state.first { it.savedCopyAt == null && it.historyError == null }
        assertEquals(listOf("hello", "Hi! What next?"), fresh.messages.map { it.textOf() })
        testScheduler.runCurrent() // the copy is written after the rows show
        assertEquals(listOf(1L, 2L), cache.savedTranscript(url, null, "stored-1")?.rows?.map { it.id })
    }

    @Test
    fun aTurnOfOursEndingBringsTheSavedCopyUpToDate() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":false}""", "prompt.submit" to """{"status":"streaming"}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        assertTrue(chat.send("go on"))
        transport.push(event("message.start", "rt1"))
        history = history.replace("]}", """,{"id":3,"role":"user","content":"go on"},{"id":4,"role":"assistant","content":"Done."}]}""")

        transport.push(event("message.complete", "rt1", """{"text":"Done.","status":"complete"}"""))

        var saved: SavedTranscript? = null
        repeat(100) {
            if (saved == null) {
                testScheduler.advanceTimeBy(10)
                testScheduler.runCurrent()
                saved = cache.savedTranscript(url, null, "stored-1")?.takeIf { it.rows.size == 4 }
            }
        }
        assertEquals(listOf(1L, 2L, 3L, 4L), saved?.rows?.map { it.id })
    }

    @Test
    fun observedToolTimingSurvivesReplacingLiveReplyWithHistoryAndReopening() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":false}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyRead }

        // A turn sent from another client reloads the authoritative transcript at completion.
        transport.push(event("message.start", "rt1"))
        transport.push(event("tool.start", "rt1", """{"tool_id":"call-1","name":"terminal"}"""))
        transport.push(event("tool.complete", "rt1", """{"tool_id":"call-1","name":"terminal","duration_s":1.4,"result":"ok"}"""))
        fun ChatState.oneTool(): ToolActivity? = messages.filterIsInstance<ChatMessage.Assistant>()
            .flatMap { it.tools }.singleOrNull()
        val observed = chat.state.first { it.oneTool()?.durationSeconds == 1.4 }.oneTool()!!
        assertNotNull(observed.startedAt)

        history = """{"session_id":"stored-1","messages":[
          {"id":1,"role":"user","content":"Check it"},
          {"id":2,"role":"assistant","content":"","tool_calls":[{"id":"call-1","type":"function","function":{"name":"terminal","arguments":"{}"}}]},
          {"id":3,"role":"tool","tool_call_id":"call-1","content":"ok"},
          {"id":4,"role":"assistant","content":"Finished"}
        ]}"""
        transport.push(event("message.complete", "rt1", """{"text":"Finished","status":"complete"}"""))
        val stored = chat.state.first { state ->
            !state.running && state.oneTool() != null &&
                state.messages.any { it.key == "row-2" && it is ChatMessage.Assistant && it.tools.isNotEmpty() }
        }
        assertEquals(observed.startedAt, stored.oneTool()?.startedAt)
        assertEquals(1.4, stored.oneTool()?.durationSeconds)
        var savedTiming: ToolTiming? = null
        repeat(100) {
            if (savedTiming == null) {
                testScheduler.advanceTimeBy(10)
                testScheduler.runCurrent()
                savedTiming = cache.savedTranscript(url, null, "stored-1")?.toolTimings?.get("call-1")
            }
        }
        assertEquals(ToolTiming(observed.startedAt, 1.4), savedTiming)
        chat.stop()

        val reopened = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        reopened.start()
        val fresh = reopened.state.first { it.historyRead && it.oneTool() != null }
        assertEquals(observed.startedAt, fresh.oneTool()?.startedAt)
        assertEquals(1.4, fresh.oneTool()?.durationSeconds)
    }

    @Test
    fun attachingWhileTheSavedCopyShowsReadsTheTranscriptOnce() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        cache.saveTranscript(url, null, "stored-1", listOf(SessionMessage(id = 1, role = "user", content = JsonPrimitive("old"))), "stored-1")
        var reads = 0
        val (connection, _) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false}"""))
        val answer = gateway.http
        gateway.http = { request -> reads++; answer(request) }
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()

        chat.state.first { it.runtimeSessionId == "rt1" && it.historyRead && it.messages.size == 2 }
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(1, reads)
    }

    @Test
    fun aChatTheGatewayNoLongerHasIsDroppedFromTheDevice() = runTest {
        val cache = OfflineCache(InMemoryOfflineDao(), PlainSealer, EmptyCoroutineContext) { 5_000L }
        cache.saveTranscript(url, null, "stored-1", listOf(SessionMessage(id = 1, role = "user", content = JsonPrimitive("old"))), "stored-1")
        historyMissing = true
        val (connection, _) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false}"""))
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, cache = cache)
        chat.start()

        val gone = chat.state.first { it.historyError != null }
        assertTrue(gone.messages.isEmpty())
        assertNull(gone.savedCopyAt)
        assertNull(cache.savedTranscript(url, null, "stored-1"))
    }

    @Test
    fun checkingDeliveryLaterSettlesAPromptTheTranscriptHas() = runTest {
        val chat = unsettledSend(backgroundScope, "deploy it")
        history = history.replace("]}", """,{"id":3,"role":"user","content":"deploy it"}]}""")

        chat.checkDelivery(chat.state.value.messages.last().key)

        val messages = chat.state.value.messages
        assertEquals(listOf("hello", "Hi! What next?", "deploy it"), messages.map { it.textOf() })
        assertEquals("row-3", messages.last().key)
    }

    @Test
    fun dismissingAFailedSendLeavesHistoryAndDoesNotResend() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to "error:4000"))
        val historyBefore = chat.state.value.messages
        assertEquals(SendOutcome.Unsettled, chat.submitCardAnswer("hello"))
        val failed = assertIs<ChatMessage.User>(chat.state.value.messages.last())
        assertEquals(SendCheck.NotReceived, failed.check)

        chat.dismissFailedSend(failed)
        chat.dismissFailedSend(failed)
        assertNull(chat.resend(failed.key))
        assertEquals(historyBefore, chat.state.value.messages)
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
        chat.retry()
        testScheduler.runCurrent()
        assertEquals(historyBefore, chat.state.value.messages)
    }

    @Test
    fun dismissingAFailedSendRequiresTheCurrentFailedCopy() = runTest {
        val chat = unsettledSend(backgroundScope, "deploy it")
        val unknown = assertIs<ChatMessage.User>(chat.state.value.messages.last())
        chat.dismissFailedSend(unknown)
        assertEquals(unknown, chat.state.value.messages.last())

        chat.checkDelivery(unknown.key)
        val failed = assertIs<ChatMessage.User>(chat.state.value.messages.last())
        assertEquals(SendCheck.NotReceived, failed.check)
        val other = unsettledSend(backgroundScope, "deploy it")
        other.checkDelivery(unknown.key)
        val otherCopy = assertIs<ChatMessage.User>(other.state.value.messages.last())
        assertEquals(failed.key, otherCopy.key)
        other.dismissFailedSend(failed)
        assertEquals(otherCopy, other.state.value.messages.last())

        chat.dismissFailedSend(failed)
        assertEquals(listOf("row-1", "row-2"), chat.state.value.messages.map { it.key })
        assertEquals(otherCopy, other.state.value.messages.last())
    }

    @Test
    fun dismissingAFailedSendAfterLateDeliveryKeepsTheStoredPrompt() = runTest {
        val chat = unsettledSend(backgroundScope, "deploy it")
        chat.checkDelivery(chat.state.value.messages.last().key)
        val failed = assertIs<ChatMessage.User>(chat.state.value.messages.last())
        history = history.replace("]}", """,{"id":3,"role":"user","content":"deploy it"}]}""")
        chat.checkDelivery(failed.key)

        chat.dismissFailedSend(failed)
        assertEquals(listOf("row-1", "row-2", "row-3"), chat.state.value.messages.map { it.key })
    }

    @Test
    fun checkingDeliveryLaterMarksAMissingPromptSafeToResend() = runTest {
        val chat = unsettledSend(backgroundScope, "deploy it")
        val key = chat.state.value.messages.last().key

        chat.checkDelivery(key)

        assertEquals(SendCheck.NotReceived, (chat.state.value.messages.last() as ChatMessage.User).check)
        assertEquals("deploy it", chat.takeBack(key))
        assertEquals(listOf("hello", "Hi! What next?"), chat.state.value.messages.map { it.textOf() })
    }

    @Test
    fun checkingDeliveryWithoutATranscriptKeepsItUnknown() = runTest {
        val chat = unsettledSend(backgroundScope, "deploy it")
        historyFails = true

        chat.checkDelivery(chat.state.value.messages.last().key)

        assertEquals(SendCheck.Unknown, (chat.state.value.messages.last() as ChatMessage.User).check)
        assertTrue(chat.state.value.error!!.contains("check"))
    }

    @Test
    fun aCheckDoesNotTakeAnEarlierPromptWithTheSameTextForAMissingOne() = runTest {
        // "hello" is already the transcript's first prompt; this one never arrived.
        val chat = unsettledSend(backgroundScope, "hello")
        val key = chat.state.value.messages.last().key

        chat.checkDelivery(key)

        val bubble = assertIs<ChatMessage.User>(chat.state.value.messages.last(), "the missing prompt's bubble was settled away by the earlier one")
        assertEquals(key, bubble.key)
        assertEquals(SendCheck.NotReceived, bubble.check)
    }

    @Test
    fun aMissingCorrectionStaysUnknownWhileItsTurnRuns() = runTest {
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":true}""", "prompt.submit" to SILENT),
        )
        val sending = backgroundScope.async { chat.submit("also check the logs") }
        transport.awaitSent { it.isCall("prompt.submit") }
        transport.serverClose(1006)
        assertEquals(SendOutcome.Unsettled, sending.await())

        chat.checkDelivery(chat.state.value.messages.last().key)

        // Folded into the running turn, it's only written once the turn takes it in.
        assertEquals(SendCheck.Unknown, (chat.state.value.messages.last() as ChatMessage.User).check)
        assertTrue(chat.state.value.error!!.contains("turn ends"))
    }

    @Test
    fun aNewChatsLostFirstPromptIsFoundMissing() = runTest {
        val (chat, transport) = newChat(
            backgroundScope,
            mapOf("session.create" to """{"session_id":"rt9","stored_session_id":"stored-1","info":{}}""", "prompt.submit" to SILENT),
        )
        historyFails = true
        val sending = backgroundScope.async { chat.submit("deploy it") }
        transport.awaitSent { it.isCall("prompt.submit") }
        transport.serverClose(1006)
        assertEquals(SendOutcome.Unsettled, sending.await())
        // The row only appears with a first prompt that arrived.
        historyFails = false
        historyMissing = true

        chat.checkDelivery(chat.state.value.messages.single().key)

        assertEquals(SendCheck.NotReceived, (chat.state.value.messages.single() as ChatMessage.User).check)
    }

    @Test
    fun aNewChatsFirstPromptFoundLaterResumesItsRowOnReconnect() = runTest {
        val (connection, transports) = reconnectingSetup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"rt9","stored_session_id":"stored-1","info":{}}""",
                "session.resume" to """{"session_id":"rt9","running":false}""",
                "prompt.submit" to SILENT,
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()
        historyFails = true
        val sending = backgroundScope.async { chat.submit("deploy it") }
        transports.last().awaitSent { it.isCall("prompt.submit") }
        transports.last().serverClose(1006)
        assertEquals(SendOutcome.Unsettled, sending.await())
        historyFails = false
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"deploy it"}]}"""

        chat.checkDelivery(chat.state.value.messages.single().key)
        assertEquals("row-1", chat.state.value.messages.single().key)
        val dropped = transports.last()
        dropped.serverClose(1006)

        // The row exists now, so the next link resumes it rather than waiting to create one.
        chat.state.first { it.runtimeSessionId != null && transports.last() !== dropped }
        assertTrue(transports.last().sent.value.any { it.isCall("session.resume") })
    }

    @Test
    fun aSendRacingTheReconnectWaitsForItsResumeInsteadOfResumingAgain() = runTest {
        val (connection, transports) = reconnectingSetup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":false}""", "prompt.submit" to """{"status":"streaming"}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        val first = transports.last()
        // The next link's first resume hangs until the test answers it, so the send comes while it's out; a second
        // resume would get another runtime.
        val canned = gateway.answer
        var held = false
        gateway.answer = { call ->
            when {
                call.method != "session.resume" || call.socket === first -> canned(call)
                !held -> null.also { held = true }
                else -> """{"session_id":"rt-again","running":false}"""
            }
        }
        first.serverClose(1006)
        connection.state.first { it is ConnectionState.Connected && transports.last() !== first }
        val second = transports.last()
        val resume = second.awaitSent { it.isCall("session.resume") }

        val sending = backgroundScope.async { chat.submit("deploy it") }
        testScheduler.runCurrent()
        second.push("""{"jsonrpc":"2.0","id":${resume["id"]},"result":{"session_id":"rt2","running":false}}""")

        assertEquals(SendOutcome.Sent, sending.await())
        // The send went with the new link's id, and the link was resumed once, not again for the send.
        assertEquals("rt2", second.awaitSent { it.isCall("prompt.submit") }.param("session_id"))
        assertEquals(1, second.sent.value.count { it.isCall("session.resume") })
    }

    @Test
    fun aStopDuringTheReconnectWaitsForTheResumeAndNamesTheNewRuntime() = runTest {
        val (connection, transports) = reconnectingSetup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"rt1","running":true}"""),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        val first = transports.last()
        val canned = gateway.answer
        gateway.answer = { call -> if (call.method == "session.resume" && call.socket !== first) null else canned(call) }
        first.serverClose(1006)
        connection.state.first { it is ConnectionState.Connected && transports.last() !== first }
        val second = transports.last()
        val resume = second.awaitSent { it.isCall("session.resume") }

        val stopping = backgroundScope.async { chat.interrupt() }
        testScheduler.runCurrent()
        second.push("""{"jsonrpc":"2.0","id":${resume["id"]},"result":{"session_id":"rt2","running":true}}""")

        stopping.await()
        assertEquals(listOf("rt2"), second.sent.value.filter { it.isCall("session.interrupt") }.map { it.param("session_id") })
        assertTrue(first.sent.value.none { it.isCall("session.interrupt") })
    }

    @Test
    fun resendingASkillSendsItsBodyAgainShowingTheCommand() = runTest {
        val results = mutableMapOf(
            "session.resume" to """{"session_id":"rt1","running":false}""",
            "prompt.submit" to SILENT,
        )
        val (connection, transports) = reconnectingSetup(backgroundScope, results)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        historyFails = true
        val sending = backgroundScope.async { chat.submit("[IMPORTANT: skill body]", display = "/spike go") }
        transports.last().awaitSent { it.isCall("prompt.submit") }
        val first = transports.last()
        first.serverClose(1006)
        assertEquals(SendOutcome.Unsettled, sending.await())
        historyFails = false
        results["prompt.submit"] = """{"status":"streaming"}"""
        chat.state.first { it.runtimeSessionId == "rt1" && transports.last() !== first }

        assertNull(chat.resend(chat.state.value.messages.last().key))

        val resent = transports.last { it !== first }.awaitSent { it.isCall("prompt.submit") }
        assertEquals("[IMPORTANT: skill body]", resent.param("text"))
        assertEquals("/spike go", chat.state.value.messages.last().textOf())
    }

    @Test
    fun resendingAFileSendsItsReferenceAgainWithItsCard() = runTest {
        val results = mutableMapOf(
            "session.resume" to """{"session_id":"rt1","running":false}""",
            "file.attach" to """{"attached":true,"ref_text":"@file:attachments/report.pdf"}""",
            "prompt.submit" to SILENT,
        )
        val (connection, transports) = reconnectingSetup(backgroundScope, results)
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" && it.historyLoaded }
        historyFails = true
        val pdf = OutgoingAttachment("pdf", "report.pdf", "application/pdf", byteArrayOf(4))
        val sending = backgroundScope.async { chat.submit("", listOf(pdf)) }
        transports.last().awaitSent { it.isCall("prompt.submit") }
        val first = transports.last()
        first.serverClose(1006)
        assertEquals(SendOutcome.Unsettled, sending.await())
        historyFails = false
        results["prompt.submit"] = """{"status":"streaming"}"""
        chat.state.first { it.runtimeSessionId == "rt1" && transports.last() !== first }

        assertNull(chat.resend(chat.state.value.messages.last().key))

        // The file is in the workspace already: only its reference goes again, and its card stays on the bubble.
        val again = transports.last { it !== first }
        val resent = again.awaitSent { it.isCall("prompt.submit") }
        assertEquals("@file:attachments/report.pdf", resent.param("text"))
        assertTrue(again.sent.value.none { it.isCall("file.attach") })
        val bubble = assertIs<ChatMessage.User>(chat.state.value.messages.last())
        assertEquals(listOf("report.pdf"), bubble.attachments.map { it.name })
    }

    @Test
    fun aResendThatNeverArrivesHandsItsTextBack() = runTest {
        val chat = unsettledSend(backgroundScope, "deploy it")
        val key = chat.state.value.messages.last().key

        // The link is gone, so it doesn't go out at all.
        assertEquals("deploy it", chat.resend(key))
        assertEquals(listOf("hello", "Hi! What next?"), chat.state.value.messages.map { it.textOf() })
    }

    @Test
    fun onlyAnUnsettledPromptCanBeTakenBack() = runTest {
        val (chat, _) = resumedChat(backgroundScope, emptyMap())

        assertNull(chat.takeBack(chat.state.value.messages.first().key))
        assertEquals(2, chat.state.value.messages.size)
    }

    private suspend fun newChat(scope: CoroutineScope, results: Map<String, String>): Pair<ChatSession, FakeTransport> {
        val (connection, transport) = setup(scope, mapOf("session.create" to """{"session_id":"rt9","info":{}}""") + results)
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), scope)
        chat.start()
        return chat to transport
    }

    @Test
    fun aCommandShowsWhatTheSlashWorkerPrinted() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("slash.exec" to """{"output":"Context: 12% used\n"}"""))

        assertEquals(null, chat.runCommand(SlashCommand("context", "")))

        assertEquals("context", transport.sent.value.first { it.isCall("slash.exec") }.param("command"))
        val shown = assertIs<ChatMessage.Command>(chat.state.value.messages.single())
        assertEquals("/context", shown.command)
        assertEquals("Context: 12% used", shown.output)
        assertFalse(shown.running)
        // Output alone doesn't make a conversation worth reopening.
        assertFalse(chat.state.value.hasConversation)
    }

    @Test
    fun aSkillTheWorkerRefusesIsDispatchedAndSentShowingTheInvocation() = runTest {
        val (chat, transport) = newChat(
            backgroundScope,
            mapOf(
                "slash.exec" to "error:4018",
                "command.dispatch" to """{"type":"skill","name":"work","message":"[IMPORTANT: skill body]","display":"/work fix the leak"}""",
                "prompt.submit" to """{"status":"streaming"}""",
            ),
        )

        chat.runCommand(SlashCommand("work", "fix the leak"))

        val dispatch = transport.sent.value.first { it.isCall("command.dispatch") }
        assertEquals("work", dispatch.param("name"))
        assertEquals("fix the leak", dispatch.param("arg"))
        assertEquals("[IMPORTANT: skill body]", transport.sent.value.first { it.isCall("prompt.submit") }.param("text"))
        val user = assertIs<ChatMessage.User>(chat.state.value.messages.single())
        assertEquals("/work fix the leak", user.text)
    }

    @Test
    fun anUndoShowsTheTranscriptWithoutTheUndoneTurn() = runTest {
        val (chat, _) = resumedChat(backgroundScope, mapOf("slash.exec" to """{"type":"prefill","message":"hello"}"""))
        // The gateway took the last turn off the stored transcript.
        history = """{"session_id":"stored-1","messages":[]}"""

        assertEquals("hello", chat.runCommand(SlashCommand("undo", "")))

        assertTrue(chat.state.value.messages.isEmpty(), "still showing ${chat.state.value.messages}")
    }

    @Test
    fun aPrefillHandsTheTextBackAndAFailureExplainsItself() = runTest {
        val (chat, _) = newChat(backgroundScope, mapOf("slash.exec" to """{"type":"prefill","message":"my last prompt"}"""))
        assertEquals("my last prompt", chat.runCommand(SlashCommand("undo", "")))
        assertTrue(chat.state.value.messages.isEmpty())

        val (failing, _) = newChat(backgroundScope, mapOf("slash.exec" to "error:5030", "command.dispatch" to "error:4018"))
        failing.runCommand(SlashCommand("usage", ""))
        val shown = assertIs<ChatMessage.Command>(failing.state.value.messages.single())
        assertTrue(shown.failed)
    }

    @Test
    fun aSideAnswerBeforeTheReceiptSettlesTheOriginalCard() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.btw" to SILENT))
        val start = async { chat.askAside("status") }
        val request = transport.awaitSent { it.isCall("prompt.btw") }
        val original = chat.state.value.messages.single().key
        transport.push(event("btw.complete", "rt9", """{"task_id":"t1","question":"status","text":"Ready"}"""))
        chat.state.first { state -> state.messages.any { it is ChatMessage.Command && it.output == "Ready" } }
        transport.push("""{"jsonrpc":"2.0","id":${request["id"]},"result":{"task_id":"t1"}}""")
        start.await()

        val card = assertIs<ChatMessage.Command>(chat.state.value.messages.single())
        assertEquals(original, card.key)
        assertEquals("Ready", card.output)
        assertFalse(card.running)
    }

    @Test
    fun aSideQuestionIsAnsweredIntoItsOwnCard() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.btw" to """{"task_id":"t1"}"""))

        chat.askAside("what was the file?")

        assertEquals("what was the file?", transport.sent.value.first { it.isCall("prompt.btw") }.param("text"))
        chat.state.first { (it.messages.singleOrNull() as? ChatMessage.Command)?.taskId == "t1" }
        transport.push(event("btw.complete", "rt9", """{"task_id":"t1","question":"what was the file?","text":"notes.txt"}"""))
        val card = chat.state.first { (it.messages.single() as ChatMessage.Command).output.isNotEmpty() }.messages.single() as ChatMessage.Command
        assertEquals("/btw what was the file?", card.command)
        assertEquals("notes.txt", card.output)
        assertFalse(card.running)
    }

    @Test
    fun aBackgroundPromptRunsBesideTheChatAndAnswersIntoItsCard() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.background" to """{"task_id":"bg_1a2b3c"}"""))

        chat.runInBackground("  summarize the logs  ")

        val call = transport.sent.value.first { it.isCall("prompt.background") }
        assertEquals("summarize the logs", call.param("text"))
        // Not the slash worker, which prints the answer after its output was collected.
        assertTrue(transport.sent.value.none { it.isCall("slash.exec") })
        val waiting = chat.state.first { (it.messages.singleOrNull() as? ChatMessage.Command)?.taskId == "bg_1a2b3c" }
        assertTrue((waiting.messages.single() as ChatMessage.Command).running)

        transport.push(event("background.complete", "rt9", """{"task_id":"bg_1a2b3c","text":"Three errors, all from cron."}"""))
        val card = chat.state.first { (it.messages.single() as ChatMessage.Command).output.isNotEmpty() }.messages.single() as ChatMessage.Command
        assertEquals("/bg summarize the logs", card.command)
        assertEquals("Three errors, all from cron.", card.output)
        assertFalse(card.running)
        assertFalse(card.failed)
    }

    @Test
    fun aBackgroundTaskThatCrashedShowsAsFailed() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.background" to """{"task_id":"bg_x"}"""))

        chat.runInBackground("do it")
        chat.state.first { (it.messages.singleOrNull() as? ChatMessage.Command)?.taskId == "bg_x" }
        transport.push(event("background.complete", "rt9", """{"task_id":"bg_x","text":"error: no credentials"}"""))

        val card = chat.state.first { (it.messages.single() as ChatMessage.Command).output.isNotEmpty() }.messages.single() as ChatMessage.Command
        assertTrue(card.failed)
        assertFalse(card.running)
    }

    @Test
    fun aBackgroundAnswerStartedElsewhereGetsItsOwnCard() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.background" to """{"task_id":"bg_mine"}"""))
        chat.runInBackground("mine")
        chat.state.first { (it.messages.singleOrNull() as? ChatMessage.Command)?.taskId == "bg_mine" }

        // Desktop or the TUI started this one on the same session.
        transport.push(event("background.complete", "rt9", """{"task_id":"bg_theirs","text":"done"}"""))

        val messages = chat.state.first { it.messages.size == 2 }.messages
        assertTrue((messages[0] as ChatMessage.Command).running)
        val card = messages[1] as ChatMessage.Command
        assertEquals("/bg", card.command)
        assertEquals("done", card.output)
        assertFalse(card.running)
    }

    @Test
    fun aBackgroundPromptTheGatewayRefusesFailsItsCard() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.background" to "error:5000"))

        chat.runInBackground("do it")

        val card = chat.state.value.messages.single() as ChatMessage.Command
        assertEquals("/bg do it", card.command)
        assertTrue(card.failed)
        assertTrue(transport.sent.value.none { it.isCall("slash.exec") })
    }

    @Test
    fun aBackgroundAnswerWhoseEventWasLostIsReadFromTheTasksSession() = runTest {
        val (chat, _) = newChat(backgroundScope, mapOf("prompt.background" to """{"task_id":"bg_lost"}"""))
        // Still working: the last row is a tool call.
        storedSessions["bg_lost"] = """{"session_id":"bg_lost","messages":[{"id":1,"role":"user","content":"count"},
            {"id":2,"role":"assistant","content":"","tool_calls":[{"id":"c1","function":{"name":"terminal","arguments":"{}"}}]}]}"""

        chat.runInBackground("count")
        chat.state.first { (it.messages.singleOrNull() as? ChatMessage.Command)?.taskId == "bg_lost" }
        // Two looks, 15 s apart, find it still working.
        delay(31_000)
        assertTrue((chat.state.value.messages.single() as ChatMessage.Command).running)

        storedSessions["bg_lost"] = """{"session_id":"bg_lost","messages":[{"id":3,"role":"assistant","content":"error: 42 is the count"}]}"""
        val card = chat.state.first { !(it.messages.single() as ChatMessage.Command).running }.messages.single() as ChatMessage.Command
        assertEquals("error: 42 is the count", card.output)
        // A stored answer is the agent's reply, whatever it starts with.
        assertFalse(card.failed)
    }

    @Test
    fun aGatewayThatCantAttachDoesntRunBgOnTheSlashWorker() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("session.create" to "error:-32601"))

        chat.runInBackground("do it")

        val card = chat.state.value.messages.single() as ChatMessage.Command
        assertTrue(card.failed)
        assertEquals("/bg do it", card.command)
        assertTrue(transport.sent.value.none { it.isCall("prompt.background") || it.isCall("slash.exec") })
    }

    @Test
    fun theHostKeepsABackgroundCardAcrossAChatSwitchButNotASignOut() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false,"info":{}}""",
                "prompt.background" to """{"task_id":"bg_host"}""",
            ),
        )
        connection.state.first { it is ConnectionState.Connected }
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope)
        val first = host.open(url, "stored-1", "Greeting")
        first.state.first { it.historyLoaded }
        first.runInBackground("tidy up")
        transport.push(event("background.complete", "rt1", """{"task_id":"bg_host","text":"Tidied."}"""))
        first.state.first { s -> s.messages.count { it is ChatMessage.Command } == 1 && !(s.messages.last() as ChatMessage.Command).running }

        host.open(url, null, null)
        val back = host.open(url, "stored-1", "Greeting").state.first { it.historyLoaded }.messages
        val card = back.filterIsInstance<ChatMessage.Command>().single()
        assertEquals("Tidied.", card.output)

        host.close()
        assertTrue(host.open(url, "stored-1", "Greeting").state.first { it.historyLoaded }.messages.none { it is ChatMessage.Command })
    }

    @Test
    fun dismissedSideCardsStayGoneWhenTheChatReopens() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":false,"info":{}}""",
            "prompt.btw" to SILENT,
            "prompt.background" to """{"task_id":"bg_host"}""",
        ))
        connection.state.first { it is ConnectionState.Connected }
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope)
        fun openChat() = host.open(url, "stored-1", "Greeting")
        fun ChatSession.cards() = state.value.messages.filterIsInstance<ChatMessage.Command>()

        val first = openChat()
        first.state.first { it.historyLoaded }
        val btw = event("btw.complete", "rt1", """{"task_id":"btw_host","question":"which file?","text":"notes.txt"}""")
        val bg = event("background.complete", "rt1", """{"task_id":"bg_host","text":"Tidied."}""")
        val start = async { first.askAside("which file?") }
        val request = transport.awaitSent { it.isCall("prompt.btw") }
        first.runInBackground("tidy up")
        first.dismissSideCard(first.cards().first())
        assertEquals(2, first.cards().count { it.running })
        transport.push(btw)
        transport.push(bg)
        first.state.first { state -> state.messages.filterIsInstance<ChatMessage.Command>().count { !it.running } == 2 }

        val sideQuestion = first.cards().first { it.taskId == "btw_host" }
        first.dismissSideCard(sideQuestion)
        first.dismissSideCard(sideQuestion)
        transport.push("""{"jsonrpc":"2.0","id":${request["id"]},"result":{"task_id":"btw_host"}}""")
        start.await()
        transport.push(btw)
        testScheduler.runCurrent()
        assertEquals(listOf("bg_host"), first.cards().map { it.taskId })

        host.open(url, null, null)
        val back = openChat()
        back.state.first { it.historyLoaded }
        assertEquals(listOf("bg_host"), back.cards().map { it.taskId })
        back.dismissSideCard(back.cards().single())
        host.open(url, null, null)
        val empty = openChat()
        empty.state.first { it.historyLoaded && it.runtimeSessionId == "rt1" }
        assertTrue(empty.cards().isEmpty())
        transport.push(btw)
        transport.push(bg)
        transport.push(event("background.complete", "rt1", """{"task_id":"bg_other","text":"A new result."}"""))
        empty.state.first { state -> state.messages.filterIsInstance<ChatMessage.Command>().any { it.taskId == "bg_other" } }
        assertEquals(listOf("bg_other"), empty.cards().map { it.taskId })
    }

    @Test
    fun aTapStillDismissesTheCardAfterItsAnswerIsUpdated() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.background" to """{"task_id":"bg_copy"}"""))
        chat.runInBackground("tidy up")
        transport.push(event("background.complete", "rt9", """{"task_id":"bg_copy","text":"First result."}"""))
        val tapped = chat.state.first { state ->
            state.messages.filterIsInstance<ChatMessage.Command>().any { it.output == "First result." }
        }.messages.filterIsInstance<ChatMessage.Command>().single()
        transport.push(event("background.complete", "rt9", """{"task_id":"bg_copy","text":"Updated result."}"""))
        chat.state.first { state ->
            state.messages.filterIsInstance<ChatMessage.Command>().any { it.output == "Updated result." }
        }

        chat.dismissSideCard(tapped)
        assertTrue(chat.state.value.messages.none { it is ChatMessage.Command })
    }

    @Test
    fun dismissingCardsInOtherChatsDoesNotEvictAStashedRunningCard() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":false,"info":{}}""",
            "prompt.background" to """{"task_id":"bg_kept"}""",
        ))
        connection.state.first { it is ConnectionState.Connected }
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope)
        val first = host.open(url, "stored-1", "Greeting")
        first.state.first { it.historyLoaded }
        first.runInBackground("keep running")

        repeat(21) { index ->
            val id = "other-$index"
            storedSessions[id] = """{"session_id":"$id","messages":[]}"""
            val other = host.open(url, id, "Another chat")
            other.state.first { it.historyLoaded && it.runtimeSessionId == "rt1" }
            transport.push(event("btw.complete", "rt1", """{"task_id":"btw_$index","text":"Done."}"""))
            val card = other.state.first { state -> state.messages.any { it is ChatMessage.Command } }
                .messages.filterIsInstance<ChatMessage.Command>().single()
            other.dismissSideCard(card)
        }

        val back = host.open(url, "stored-1", "Greeting")
        back.state.first { it.historyLoaded }
        val kept = back.state.value.messages.filterIsInstance<ChatMessage.Command>().singleOrNull()
        assertEquals("bg_kept", kept?.taskId)
        assertTrue(kept?.running == true)
    }

    @Test
    fun finishedCommandsAndSideTasksWithoutIdsDismissIndependently() = runTest {
        val (connection, transport) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":false,"info":{}}""",
        ))
        connection.state.first { it is ConnectionState.Connected }
        val host = ChatHost(connection, SessionsApi(client()), backgroundScope)
        val chat = host.open(url, "stored-1", "Greeting")
        chat.state.first { it.historyLoaded && it.runtimeSessionId == "rt1" }

        chat.askAside("")
        val usage = chat.state.value.messages.filterIsInstance<ChatMessage.Command>().single()
        chat.showCommandOutput("/goal", "Goal set")
        chat.showCommandOutput("/goal", "Goal set")
        val goals = chat.state.value.messages.filterIsInstance<ChatMessage.Command>().drop(1)
        assertTrue(goals.first().canDismiss)
        chat.dismissSideCard(goals.first())
        chat.dismissSideCard(goals.first())
        assertEquals(listOf(usage, goals.last()), chat.state.value.messages.filterIsInstance<ChatMessage.Command>())
        chat.dismissSideCard(goals.last())

        transport.push(event("background.complete", "rt1", """{"text":"Finished without an id."}"""))
        val card = chat.state.first { state ->
            state.messages.filterIsInstance<ChatMessage.Command>().any { it.output == "Finished without an id." }
        }.messages.filterIsInstance<ChatMessage.Command>().last()
        assertTrue(card.canDismiss)
        chat.dismissSideCard(card)
        assertEquals(listOf(usage), chat.state.value.messages.filterIsInstance<ChatMessage.Command>())
        chat.dismissSideCard(usage)
        assertTrue(chat.state.value.messages.none { it is ChatMessage.Command })
    }

    @Test
    fun sideTaskCardsComeBackWithTheirChat() = runTest {
        val (connection, _) = setup(backgroundScope, mapOf("session.resume" to """{"session_id":"rt1","running":false,"info":{}}"""))
        storedSessions["bg_away"] = """{"session_id":"bg_away","messages":[{"id":1,"role":"assistant","content":"Finished while away."}]}"""
        val cards = listOf(
            ChatMessage.Command("cmd-0", "/btw what was that?", running = true, taskId = "btw_1"),
            ChatMessage.Command("cmd-1", "/bg tidy up", running = true, taskId = "bg_away"),
            ChatMessage.Command("cmd-2", "/bg earlier", "Earlier answer", running = false, taskId = "bg_old"),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope, sideTasks = cards)
        chat.start()

        val loaded = chat.state.first { it.historyLoaded }.messages
        // After the transcript, keyed apart from this session's own cards.
        assertEquals(listOf("task-btw_1", "task-bg_away", "task-bg_old"), loaded.drop(2).map { it.key })
        val btw = loaded[2] as ChatMessage.Command
        assertFalse(btw.running)
        assertEquals("Its answer may have come while another chat was open.", btw.output)

        val done = chat.state.first { s -> s.messages.none { it is ChatMessage.Command && it.running } }.messages
        assertEquals("Finished while away.", (done[3] as ChatMessage.Command).output)
        assertEquals("Earlier answer", (done[4] as ChatMessage.Command).output)
    }

    @Test
    fun backgroundTaskPollPausesWhileIdleAndChecksImmediatelyOnReturn() = runTest {
        val (connection, _) = setup(backgroundScope, mapOf(
            "session.resume" to """{"session_id":"rt1","running":false,"info":{}}""",
            "prompt.background" to """{"task_id":"bg_idle"}""",
        ))
        storedSessions["bg_idle"] = """{"session_id":"bg_idle","messages":[]}"""
        var bgPolls = 0
        val baseHttp = gateway.http
        gateway.http = { request ->
            if (request.url.encodedPath == "/api/sessions/bg_idle/messages") bgPolls++
            baseHttp(request)
        }
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.historyLoaded && it.runtimeSessionId == "rt1" }

        chat.runInBackground("long job")
        connection.setIdle(true)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(0, bgPolls)

        // The task finishes while idle: returning from idle checks immediately without waiting 15 s.
        storedSessions["bg_idle"] = """{"session_id":"bg_idle","messages":[{"id":1,"role":"assistant","content":"Done while idle."}]}"""
        connection.setIdle(false)
        runCurrent()
        val card = chat.state.first { s ->
            s.messages.filterIsInstance<ChatMessage.Command>().any { it.taskId == "bg_idle" && !it.running }
        }.messages.filterIsInstance<ChatMessage.Command>().single { it.taskId == "bg_idle" }
        assertEquals("Done while idle.", card.output)
        assertEquals(1, bgPolls)
    }

    @Test
    fun yoloTogglesForThisChatOnly() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("config.set" to """{"key":"yolo","value":"1"}"""))

        chat.toggleYolo()

        val set = transport.sent.value.first { it.isCall("config.set") }
        assertEquals("yolo", set.param("key"))
        assertEquals("1", set.param("value"))
        assertEquals(null, set.param("scope"))
        assertEquals(true, chat.state.value.yolo)
    }

    @Test
    fun branchingReturnsTheNewChatToOpen() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "session.branch_whole" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2","message_count":2}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "rt1" }

        assertEquals("stored-2" to "Greeting #2", chat.branch(null))
        assertEquals("rt1", transport.sent.value.first { it.isCall("session.branch_whole") }.param("session_id"))
        // Only the session authority branches with a mutation.
        assertTrue(transport.sent.value.none { it.isCall("session.mutate") })
    }

    @Test
    fun branchingCountsTheHiddenRowsTheGatewayCountsToo() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"[A standing instruction…]\n\nKeep replies short.","display_kind":"hidden"},
            {"id":2,"role":"user","content":"one"},{"id":3,"role":"assistant","content":"First"},
            {"id":4,"role":"user","content":"two"},{"id":5,"role":"assistant","content":"Second"}]}"""
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf("session.branch" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2"}"""),
        )
        assertEquals(listOf("one", "First", "two", "Second"), chat.state.value.messages.map { it.textOf() })

        // Up to "First": two shown, three stored with the instruction.
        assertEquals("stored-2" to "Greeting #2", chat.branch(2))
        assertEquals("3", transport.sent.value.first { it.isCall("session.branch") }.param("count"))
    }

    @Test
    fun branchingCountsACompactionReminderTheChatLeavesOut() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
            {"id":3,"role":"user","content":"[Your active task list was preserved across context compression]\n- [>] 1. Draft (in_progress)"},
            {"id":4,"role":"assistant","content":"Drafted"},
            {"id":5,"role":"user","content":"two"},{"id":6,"role":"assistant","content":"Second"}]}"""
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf("session.branch" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2"}"""),
        )
        assertEquals(listOf("one", "First\n\nDrafted", "two", "Second"), chat.state.value.messages.map { it.textOf() })

        // Up to "First": two shown, four stored with the task list and the step that adds to "First".
        assertEquals("stored-2" to "Greeting #2", chat.branch(2))
        assertEquals("4", transport.sent.value.first { it.isCall("session.branch") }.param("count"))
    }

    @Test
    fun branchingCountsAReplyThatStartsWithAToolCall() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},
            {"id":2,"role":"assistant","content":"","tool_calls":[{"id":"c1","function":{"name":"terminal","arguments":"{}"}}]},
            {"id":3,"role":"tool","tool_call_id":"c1","content":"ok"},
            {"id":4,"role":"assistant","content":"First"},
            {"id":5,"role":"user","content":"two"},{"id":6,"role":"assistant","content":"Second"}]}"""
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf("session.branch" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2"}"""),
        )
        assertEquals(listOf("one", "First", "two", "Second"), chat.state.value.messages.map { it.textOf() })

        // Up to "First": its call step has no text, so the gateway counts "one" and "First" only.
        assertEquals("stored-2" to "Greeting #2", chat.branch(2))
        assertEquals("2", transport.sent.value.first { it.isCall("session.branch") }.param("count"))
    }

    @Test
    fun branchingCountsEachMessageOfARowShownAsSeveral() = runTest {
        val batch = "[IMPORTANT: 2 background processes completed. Review below.]\\n\\n" +
            "[IMPORTANT: Background process a exited (exit code 2).\\nCommand: scan\\nOutput:\\nx]\\n\\n" +
            "[IMPORTANT: Background process b exited (exit code 2).\\nCommand: lint\\nOutput:\\ny]"
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
            {"id":3,"role":"user","content":"$batch","display_kind":"process_complete"},
            {"id":4,"role":"user","content":"two"},{"id":5,"role":"assistant","content":"Second"}]}"""
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf("session.branch" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2"}"""),
        )
        assertEquals(6, chat.state.value.messages.size)

        // Up to the second finished process: four shown, three stored, since both come from one row.
        assertEquals("stored-2" to "Greeting #2", chat.branch(4))
        assertEquals("3", transport.sent.value.first { it.isCall("session.branch") }.param("count"))
    }

    @Test
    fun branchingStopsBeforeARunningTurnAndItsHiddenPrompt() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one","timestamp":10},{"id":2,"role":"assistant","content":"First","timestamp":11},
            {"id":3,"role":"user","content":"Keep going toward the goal.","display_kind":"hidden","timestamp":100},
            {"id":4,"role":"assistant","content":"Working","timestamp":101}]}"""
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":true,"turn_started_at":100}""",
                "session.branch" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2"}""",
            ),
        )
        // The running turn's saved step is a reply of its own, not a step of "First" (then its live reply, empty yet).
        assertEquals(listOf("one", "First", "Working"), chat.state.value.messages.map { it.textOf() }.filter { it.isNotEmpty() })

        // Up to "First": the hidden prompt after it starts the next turn.
        assertEquals("stored-2" to "Greeting #2", chat.branch(2))
        assertEquals("2", transport.sent.value.first { it.isCall("session.branch") }.param("count"))
    }

    @Test
    fun branchingSkipsARestatedRequestWhoseOriginalIsLoaded() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
            {"id":3,"role":"user","content":"Draft them"},{"id":4,"role":"assistant","content":"Drafted"},
            {"id":5,"role":"user","content":"[STILL IN PROGRESS — this is the active request, restated after the compaction boundary because it was not finished yet. Continue it; do not start over.]\nDraft them",
             "display_metadata":{"compaction_inflight_task_restatement":true}},
            {"id":6,"role":"assistant","content":"Done"},
            {"id":7,"role":"user","content":"two"},{"id":8,"role":"assistant","content":"Second"}]}"""
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf("session.branch" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2"}"""),
        )
        val shown = chat.state.value.messages.map { it.textOf() }
        assertEquals(listOf("one", "First", "Draft them", "Drafted\n\nDone", "two", "Second"), shown)

        // Up to the reply to "Draft them": four shown, six stored with the restatement and the step after it.
        assertEquals("stored-2" to "Greeting #2", chat.branch(4))
        assertEquals("6", transport.sent.value.first { it.isCall("session.branch") }.param("count"))
    }

    @Test
    fun branchingFromAReplyKeepsEveryStepOfIt() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"Keep replies short.","display_kind":"hidden"},
            {"id":2,"role":"user","content":"one","timestamp":10},
            {"id":3,"role":"assistant","content":"Checking.","timestamp":11,"tool_calls":[{"id":"c1","function":{"name":"terminal","arguments":"{}"}}]},
            {"id":4,"role":"tool","tool_call_id":"c1","content":"ok","timestamp":12},
            {"id":5,"role":"assistant","content":"Done.","timestamp":13},
            {"id":6,"role":"user","content":"two","timestamp":20},{"id":7,"role":"assistant","content":"Second","timestamp":21}]}"""
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf("session.branch" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2"}"""),
        )
        // The first reply shows as one message, from its first step's row.
        assertEquals(listOf("row-2", "row-3", "row-6", "row-7"), chat.state.value.messages.map { it.key })

        // Up to the next prompt: the instruction, "one" and both steps of the reply.
        assertEquals("stored-2" to "Greeting #2", chat.branchFrom("row-3"))
        assertEquals("4", transport.sent.value.last { it.isCall("session.branch") }.param("count"))
        // From a prompt: the instruction and the prompt.
        chat.branchFrom("row-2")
        assertEquals("2", transport.sent.value.last { it.isCall("session.branch") }.param("count"))
    }

    @Test
    fun branchingBeforeFoldedSystemMessagesStopsWhereTheyStart() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
            {"id":3,"role":"user","content":"[Cron delivery: Monitor]\nAll quiet"},
            {"id":4,"role":"user","content":"[Cron delivery: Monitor]\nStill quiet"},
            {"id":5,"role":"user","content":"two"},{"id":6,"role":"assistant","content":"Second"}]}"""
        val (chat, transport) = resumedChat(
            backgroundScope,
            mapOf("session.branch" to """{"session_id":"rt2","stored_session_id":"stored-2","title":"Greeting #2"}"""),
        )
        // The group is keyed by its newest row, so an earlier page doesn't move it.
        assertEquals(listOf("row-1", "row-2", "row-4", "row-5", "row-6"), chat.state.value.messages.map { it.key })

        // Up to "First": the routine rows after it stay out.
        chat.branchFrom("row-2")
        assertEquals("2", transport.sent.value.last { it.isCall("session.branch") }.param("count"))
    }

    /**
     * A chat resumed on the session authority (the gateway-hosted Webapp listener) at revision 4 and execution
     * generation 2, whose `session.mutate` calls [mutate] answers.
     */
    private suspend fun authorityChat(
        scope: CoroutineScope,
        results: Map<String, String> = emptyMap(),
        journal: BotReplyThreadJournal? = null,
        mutate: (FakeGateway.Call) -> String?,
    ): Pair<ChatSession, FakeTransport> {
        val (connection, transport) = setup(
            scope,
            mapOf("session.resume" to """{"session_id":"stored-1","running":false,"revision":4,"execution_generation":2}""") + results,
            ready = AUTHORITY_READY,
        )
        val canned = gateway.answer
        gateway.answer = { call -> if (call.method == "session.mutate") mutate(call) else canned(call) }
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), scope, replyThreadJournal = journal)
        chat.start()
        chat.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded }
        return chat to transport
    }

    /** An event of the session authority's turn for [admission]: it stamps the turn's admission beside the payload. */
    private fun authorityEvent(type: String, admission: String, payload: String = "{}") =
        """{"jsonrpc":"2.0","method":"event","params":{"authority_epoch":"e1","execution_generation":2,"admission_id":"$admission","type":"$type","session_id":"stored-1","payload":$payload}}"""

    private fun FakeGateway.Call.branched(child: String = "local-2") =
        reply("""{"session_id":"stored-1","revision":5,"execution_generation":2,"operation":"branch","branched_session_id":"$child","copied_messages":2}""")

    private fun FakeGateway.Call.fenceRefusal(revision: Int, generation: Int) =
        """{"jsonrpc":"2.0","id":$id,"error":{"code":4001,"message":"revision_conflict","data":{"reason":"revision_conflict","revision":$revision,"execution_generation":$generation}}}"""

    private fun JsonObject.mutatePayload() = this["params"]!!.jsonObject["payload"]!!.jsonObject

    @Test
    fun theSessionAuthorityBranchesTheWholeChatWithAMutation() = runTest {
        // It has no session.branch (#467): Desktop branches with a fenced `session.mutate` (gateway/session_mutations.py).
        val (chat, transport) = authorityChat(backgroundScope) { it.branched() }

        assertEquals("local-2" to null, chat.branch(null))

        val mutate = transport.sent.value.single { it.isCall("session.mutate") }
        assertEquals("stored-1", mutate.param("session_id"))
        assertEquals("branch", mutate.param("operation"))
        assertEquals("4", mutate.param("expected_revision"))
        assertEquals("2", mutate.param("expected_generation"))
        assertNotNull(mutate.param("request_id"))
        assertEquals(JsonObject(emptyMap()), mutate.mutatePayload())
        assertTrue(transport.sent.value.none { it.isCall("session.branch") || it.isCall("session.branch_whole") })
        assertEquals("Branched into a new chat.", chat.state.value.messages.last().textOf())
    }

    @Test
    fun theSessionAuthorityBranchesFromAMessageThroughItsNewestRow() = runTest {
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"Keep replies short.","display_kind":"hidden"},
            {"id":2,"role":"user","content":"one","timestamp":10},
            {"id":3,"role":"assistant","content":"Checking.","timestamp":11,"tool_calls":[{"id":"c1","function":{"name":"terminal","arguments":"{}"}}]},
            {"id":4,"role":"tool","tool_call_id":"c1","content":"ok","timestamp":12},
            {"id":5,"role":"assistant","content":"Done.","timestamp":13},
            {"id":6,"role":"user","content":"two","timestamp":20},{"id":7,"role":"assistant","content":"Second","timestamp":21}]}"""
        val (chat, transport) = authorityChat(backgroundScope) { it.branched() }

        // A reply split by its tool call: through its last step.
        assertEquals("local-2" to null, chat.branchFrom("row-3"))
        assertEquals("5", transport.sent.value.last { it.isCall("session.mutate") }.mutatePayload()["through_message_id"].toString())
        // A prompt: through the prompt.
        chat.branchFrom("row-2")
        assertEquals("2", transport.sent.value.last { it.isCall("session.mutate") }.mutatePayload()["through_message_id"].toString())
        // `/branch 1`: the instruction and "one", as session.branch's count of 2 keeps.
        chat.branch(1)
        assertEquals("2", transport.sent.value.last { it.isCall("session.mutate") }.mutatePayload()["through_message_id"].toString())
        assertTrue(transport.sent.value.none { it.isCall("session.branch") })
    }

    @Test
    fun aNewChatsLiveTurnBranchesThroughItsStoredRows() = runTest {
        // A new chat shows its turn from the live stream; its rows are stored but were never read.
        storedSessions["local-1"] = """{"session_id":"local-1","messages":[
            {"id":21,"role":"user","content":"Keep replies short.","display_kind":"hidden"},
            {"id":22,"role":"user","content":"hi"},{"id":23,"role":"assistant","content":"Done."}]}"""
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"local-1","stored_session_id":"local-1","revision":0,"execution_generation":0,"info":{}}""",
                "prompt.submit" to """{"status":"queued"}""",
                "session.mutate" to """{"session_id":"local-1","operation":"branch","revision":2,"branched_session_id":"local-2","copied_messages":2}""",
            ),
            ready = AUTHORITY_READY,
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()
        assertTrue(chat.send("hi"))
        transport.push(event("message.start", "local-1"))
        transport.push(event("message.complete", "local-1", """{"text":"Done.","status":"complete"}"""))
        chat.state.first { s -> !s.running && s.messages.any { it is ChatMessage.Assistant } }

        assertEquals("local-2" to null, chat.branchFrom(chat.state.value.messages.last { it is ChatMessage.Assistant }.key))
        assertEquals("23", transport.sent.value.last { it.isCall("session.mutate") }.mutatePayload()["through_message_id"].toString())
        // A background turn can land before the next history refresh. Branch only through our reply.
        storedSessions["local-1"] = """{"session_id":"local-1","messages":[
            {"id":21,"role":"user","content":"Keep replies short.","display_kind":"hidden"},
            {"id":22,"role":"user","content":"hi"},{"id":23,"role":"assistant","content":"Done."},
            {"id":24,"role":"user","content":"background","display_kind":"hidden","display_metadata":{"submission_id":"notice"}},
            {"id":25,"role":"assistant","content":"Update."}]}"""
        assertEquals("local-2" to null, chat.branchFrom(chat.state.value.messages.last { it is ChatMessage.Assistant }.key))
        assertEquals("23", transport.sent.value.last { it.isCall("session.mutate") }.mutatePayload()["through_message_id"].toString())
        // Its prompt, which the authority's submit names no row for: the newest prompt shown, not its reply.
        chat.branchFrom(chat.state.value.messages.first { it is ChatMessage.User }.key)
        assertEquals("22", transport.sent.value.last { it.isCall("session.mutate") }.mutatePayload()["through_message_id"].toString())

        // The background reply itself is selectable if its completion arrives before history catches up.
        val saved = gateway.http
        gateway.http = { json("{}", HttpStatusCode.ServiceUnavailable) }
        transport.push(event("message.start", "local-1"))
        transport.push(event("message.complete", "local-1",
            """{"text":"Update.","status":"complete","persisted_turn":{"final_assistant_row_id":25}}"""))
        runCurrent()
        gateway.http = saved
        val update = chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().single { it.text == "Update." }
        assertEquals("local-2" to null, chat.branchFrom(update.key))
        assertEquals("25", transport.sent.value.last { it.isCall("session.mutate") }.mutatePayload()["through_message_id"].toString())
    }

    @Test
    fun anEarlierLiveTurnBranchesThroughItsOwnRows() = runTest {
        // Two turns sent in one view: neither is in the loaded rows, and the first isn't the newest stored row.
        storedSessions["local-1"] = """{"session_id":"local-1","messages":[
            {"id":21,"role":"user","content":"Keep replies short.","display_kind":"hidden"},
            {"id":22,"role":"user","content":"one"},
            {"id":23,"role":"assistant","content":"Checking.","tool_calls":[{"id":"c1","function":{"name":"terminal","arguments":"{}"}}]},
            {"id":24,"role":"tool","tool_call_id":"c1","content":"ok"},{"id":25,"role":"assistant","content":"First"},
            {"id":26,"role":"user","content":"Model switched.","display_kind":"model_switch"},
            {"id":27,"role":"user","content":"two"},{"id":28,"role":"assistant","content":"Second"}]}"""
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.create" to """{"session_id":"local-1","stored_session_id":"local-1","revision":0,"execution_generation":0,"info":{}}""",
                "prompt.submit" to """{"status":"queued"}""",
                "session.mutate" to """{"session_id":"local-1","operation":"branch","revision":2,"branched_session_id":"local-2","copied_messages":2}""",
            ),
            ready = AUTHORITY_READY,
        )
        connection.state.first { it is ConnectionState.Connected }
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        chat.start()
        for (reply in listOf("First", "Second")) {
            assertTrue(chat.send(if (reply == "First") "one" else "two"))
            transport.push(event("message.start", "local-1"))
            transport.push(event("message.complete", "local-1", """{"text":"$reply","status":"complete"}"""))
            chat.state.first { s -> !s.running && s.messages.any { it is ChatMessage.Assistant && it.text == reply } }
        }
        val through = { transport.sent.value.last { it.isCall("session.mutate") }.mutatePayload()["through_message_id"].toString() }
        val messages = chat.state.value.messages

        // The first reply: up to the row before the second prompt's, which a `user` row that is a note isn't.
        assertEquals("local-2" to null, chat.branchFrom(messages.first { it is ChatMessage.Assistant }.key))
        assertEquals("26", through())
        chat.branchFrom(messages.first { it is ChatMessage.User }.key)
        assertEquals("22", through())
        chat.branchFrom(messages.last { it is ChatMessage.User }.key)
        assertEquals("27", through())
        // `/branch 1` counts on the rows as stored now: the instruction and "one".
        chat.branch(1)
        assertEquals("22", through())
    }

    @Test
    fun aChatOpenedWithoutATitleTakesTheOneItsResumeNames() = runTest {
        // A branch on the session authority: `session.mutate` names the new chat, not its title.
        val (connection, _) = setup(
            backgroundScope,
            mapOf("session.resume" to """{"session_id":"stored-1","running":false,"info":{"title":"Greeting #2"}}"""),
            ready = AUTHORITY_READY,
        )
        val untitled = ChatSession(url, "stored-1", null, connection, SessionsApi(client()), backgroundScope)
        untitled.start()
        assertEquals("Greeting #2", untitled.state.first { it.runtimeSessionId == "stored-1" }.title)

        // The title it was opened with stays.
        val titled = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        titled.start()
        assertEquals("Greeting", titled.state.first { it.runtimeSessionId == "stored-1" }.title)
    }

    @Test
    fun aBranchPresentsTheRevisionTheGatewayLastAnnounced() = runTest {
        val (chat, transport) = authorityChat(backgroundScope) { it.branched() }

        transport.push(event("session.info", "stored-1", """{"session_id":"stored-1","revision":7}"""))
        transport.push(event("session.updated", "stored-1", """{"session_id":"local-9","revision":12}"""))
        transport.push(event("session.updated", "stored-1", """{"session_id":"stored-1","revision":6}"""))
        // Applied in order, so once this one shows the others have been.
        transport.push(event("session.info", "stored-1", """{"title":"Renamed"}"""))
        chat.state.first { it.title == "Renamed" }
        chat.branch(null)

        // Another chat's receipt and an older one of this chat's leave it at 7.
        assertEquals("7", transport.sent.value.single { it.isCall("session.mutate") }.param("expected_revision"))
    }

    @Test
    fun aStaleBranchIsSentOnceMoreWithTheFencesTheRefusalGives() = runTest {
        var calls = 0
        val (chat, transport) = authorityChat(backgroundScope) { call ->
            if (++calls == 1) call.fenceRefusal(revision = 9, generation = 3) else call.branched()
        }

        assertEquals("local-2" to null, chat.branch(null))

        val (first, second) = transport.sent.value.filter { it.isCall("session.mutate") }
        assertEquals("4", first.param("expected_revision"))
        assertEquals("9", second.param("expected_revision"))
        assertEquals("3", second.param("expected_generation"))
        assertTrue(first.param("request_id") != second.param("request_id"))
    }

    @Test
    fun aBranchStaleTwiceSaysTheChatChanged() = runTest {
        var revision = 8
        val (chat, transport) = authorityChat(backgroundScope) { call -> call.fenceRefusal(revision = ++revision, generation = 2) }

        assertNull(chat.branch(null))

        assertEquals(2, transport.sent.value.count { it.isCall("session.mutate") })
        val shown = chat.state.value.messages.last() as ChatMessage.Command
        assertTrue(shown.failed)
        assertEquals("The chat changed on the gateway while branching. Try again.", shown.output)
    }

    private val threeTurns = """{"session_id":"stored-1","messages":[
        {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
        {"id":3,"role":"user","content":"two"},{"id":4,"role":"assistant","content":"Second"},
        {"id":5,"role":"user","content":"three"},{"id":6,"role":"assistant","content":"Third"}]}"""

    @Test
    fun regeneratingCutsAtThePromptsRowAndEndsOnTheStoredTranscript() = runTest {
        history = threeTurns
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to """{"status":"streaming","user_row_id":7}"""))

        assertEquals(SendOutcome.Sent, chat.rewind("row-3", "two"))

        val submit = transport.sent.value.first { it.isCall("prompt.submit") }
        assertEquals("rt1", submit.param("session_id"))
        assertEquals("two", submit.param("text"))
        assertEquals("3", submit.param("truncate_before_row_id"))
        assertEquals("true", submit.param("confirm_truncate"))
        assertEquals("true", submit.param("confirm_empty_truncate"))
        val cut = chat.state.value
        assertTrue(cut.running)
        assertEquals(listOf("one", "First", "two"), cut.messages.map { it.textOf() })
        val prompt = assertIs<ChatMessage.User>(cut.messages.last())
        assertEquals(7L, prompt.rowId)
        assertFalse(prompt.pending)

        // The gateway's transcript after the turn: the cut, then the new exchange.
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
            {"id":7,"role":"user","content":"two"},{"id":8,"role":"assistant","content":"Second, again"}]}"""
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Second, again"}"""))
        transport.push(event("message.complete", "rt1", """{"text":"Second, again","status":"complete"}"""))

        val done = chat.state.first { s -> !s.running && s.messages.lastOrNull()?.key == "row-8" }
        assertEquals(listOf("row-1", "row-2", "row-7", "row-8"), done.messages.map { it.key })
    }

    @Test
    fun editingTheFirstPromptEmptiesTheChatBeforeTheNewOne() = runTest {
        history = threeTurns
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to """{"status":"streaming","user_row_id":7}"""))

        assertEquals(SendOutcome.Sent, chat.rewind("row-1", "  uno "))

        val submit = transport.sent.value.first { it.isCall("prompt.submit") }
        assertEquals("uno", submit.param("text"))
        assertEquals("1", submit.param("truncate_before_row_id"))
        val prompt = assertIs<ChatMessage.User>(chat.state.value.messages.single())
        assertEquals("uno", prompt.text)
        assertEquals("uno", prompt.sentText)
    }

    @Test
    fun aBusyGatewayLeavesTheChatAsItWas() = runTest {
        history = threeTurns
        val (chat, _) = resumedChat(backgroundScope, mapOf("prompt.submit" to "error:4009"))
        val before = chat.state.value.messages

        assertEquals(SendOutcome.NotSent, chat.rewind("row-3", "two"))

        assertEquals(before, chat.state.value.messages)
        assertTrue(chat.state.value.error!!.contains("Wait"))
        assertFalse(chat.state.value.running)
    }

    @Test
    fun aRowTheGatewayCantPlaceShowsItsTranscriptAgain() = runTest {
        history = threeTurns
        val (chat, _) = resumedChat(backgroundScope, mapOf("prompt.submit" to "error:4018"))
        // Another client cut the chat meanwhile.
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"}]}"""

        assertEquals(SendOutcome.NotSent, chat.rewind("row-3", "two"))

        assertEquals(listOf("row-1", "row-2"), chat.state.value.messages.map { it.key })
        assertTrue(chat.state.value.error!!.contains("can't be changed"))
    }

    @Test
    fun aLostAnswerAsksTheTranscriptWhetherTheRewindWent() = runTest {
        history = threeTurns
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to SILENT))

        val rewinding = backgroundScope.async { chat.rewind("row-5", "three") }
        transport.awaitSent { it.isCall("prompt.submit") }
        history = history.replace("""{"id":5,"role":"user","content":"three"},{"id":6,"role":"assistant","content":"Third"}""", """{"id":7,"role":"user","content":"three"}""")
        transport.serverClose(1006)

        assertEquals(SendOutcome.Sent, rewinding.await())
        assertEquals(listOf("row-1", "row-2", "row-3", "row-4", "row-7"), chat.state.value.messages.map { it.key })
    }

    @Test
    fun nothingRewindsWithoutAStoredRowOrMidTurn() = runTest {
        val (chat, transport) = newChat(backgroundScope, mapOf("prompt.submit" to """{"status":"streaming"}"""))
        assertTrue(chat.send("no row yet"))
        val key = chat.state.value.messages.single().key

        // No row id came back, and a turn is running besides.
        assertEquals(SendOutcome.NotSent, chat.rewind(key, "again"))

        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
    }

    @Test
    fun aRewindMidTurnSaysWhyItDidntGo() = runTest {
        history = threeTurns
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to """{"status":"streaming","user_row_id":7}"""))
        // Another client starts a turn while an edit waits in the composer.
        transport.push(event("message.start", "rt1"))
        chat.state.first { it.running }

        assertEquals(SendOutcome.NotSent, chat.rewind("row-3", "two, edited"))

        assertTrue(chat.state.value.error!!.contains("Wait"))
        assertEquals(0, transport.sent.value.count { it.isCall("prompt.submit") })
    }

    @Test
    fun aSentPromptKeepsTheRowItWasWrittenTo() = runTest {
        val (chat, _) = resumedChat(backgroundScope, mapOf("prompt.submit" to """{"status":"streaming","user_row_id":9}"""))

        assertTrue(chat.send(" plain words "))

        val prompt = assertIs<ChatMessage.User>(chat.state.value.messages.last())
        assertEquals(9L, prompt.rowId)
        assertEquals("plain words", prompt.sentText)
    }

    /** What a legacy rewind's `prompt.submit` sends, deep cut or not: the same three keys as before the session authority. */
    private val legacyRewindKeys = setOf("session_id", "text", "truncate_before_row_id", "confirm_truncate", "confirm_empty_truncate")

    /** What the session authority's `prompt.submit` after a cut sends: none of the truncation keys (CanonicalSubmitParams). */
    private val authorityPromptKeys = setOf("session_id", "text", "submission_id")

    private fun JsonObject.paramKeys() = this["params"]!!.jsonObject.keys

    @Test
    fun aLegacyEditOfAnEarlierPromptSendsTheTruncationKeysAsBefore() = runTest {
        history = threeTurns
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to """{"status":"streaming","user_row_id":7}"""))
        assertTrue(chat.state.value.canEdit("row-3"))

        // "three" and its reply go too, which the app asked about first (`discardedAfter`): no key says so on the wire.
        assertEquals(2, chat.state.value.discardedAfter("row-3"))
        assertEquals(SendOutcome.Sent, chat.rewind("row-3", "two, edited"))

        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals(legacyRewindKeys, submit.paramKeys())
        assertEquals("3", submit.param("truncate_before_row_id"))
        assertTrue(transport.sent.value.none { it.isCall("session.mutate") })
        assertEquals(listOf("one", "First", "two, edited"), chat.state.value.messages.map { it.textOf() })
    }

    @Test
    fun aLegacyRegenerateSendsThePromptsOwnTextWithTheTruncationKeys() = runTest {
        history = threeTurns
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to """{"status":"streaming","user_row_id":7}"""))
        // As the view model regenerates: the prompt the reply answered, with the text it went out with.
        val prompt = assertNotNull(chat.state.value.regenerateTarget("row-6"))

        assertEquals(SendOutcome.Sent, chat.rewind(prompt.key, assertNotNull(prompt.sentText)))

        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals(legacyRewindKeys, submit.paramKeys())
        assertEquals("5", submit.param("truncate_before_row_id"))
        assertEquals("three", submit.param("text"))
        assertTrue(transport.sent.value.none { it.isCall("session.mutate") })
    }

    @Test
    fun aLegacyRewindAtTheFirstPromptSaysTheCutMayEmptyTheChat() = runTest {
        history = threeTurns
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to """{"status":"streaming","user_row_id":7}"""))

        assertEquals(SendOutcome.Sent, chat.rewind("row-1", "one"))

        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals(legacyRewindKeys, submit.paramKeys())
        assertEquals("true", submit.param("confirm_empty_truncate"))
        assertEquals("1", submit.param("truncate_before_row_id"))
    }

    @Test
    fun aSessionAuthorityEditOfAnEarlierPromptCutsTheLaterTurnsWithoutAConfirmKey() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a1","status":"queued"}""")) { it.rewound() }
        assertTrue(chat.state.value.canEdit("row-3"))
        // The authority has no confirmation gate on the wire; the app's own dialog is the only one.
        assertEquals(2, chat.state.value.discardedAfter("row-3"))

        assertEquals(SendOutcome.Sent, chat.rewind("row-3", "two, edited"))

        val mutate = transport.sent.value.single { it.isCall("session.mutate") }
        assertEquals(setOf("session_id", "request_id", "expected_revision", "expected_generation", "operation", "payload"), mutate.paramKeys())
        assertEquals("""{"target_message_id":3}""", mutate.mutatePayload().toString())
        val submit = transport.sent.value.single { it.isCall("prompt.submit") }
        assertEquals(authorityPromptKeys, submit.paramKeys())
        assertEquals("two, edited", submit.param("text"))
        assertEquals(listOf("one", "First", "two, edited"), chat.state.value.messages.map { it.textOf() })
    }

    @Test
    fun aSessionAuthorityRegenerateSendsThePromptsOwnTextAfterTheCut() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a1","status":"queued"}""")) { it.rewound() }
        val prompt = assertNotNull(chat.state.value.regenerateTarget("row-6"))

        assertEquals(SendOutcome.Sent, chat.rewind(prompt.key, assertNotNull(prompt.sentText)))

        val calls = transport.sent.value.filter { it.isCall("session.mutate") || it.isCall("prompt.submit") }
        assertEquals(listOf("session.mutate", "prompt.submit"), calls.map { it["method"]!!.jsonPrimitive.content })
        assertEquals("""{"target_message_id":5}""", calls[0].mutatePayload().toString())
        assertEquals(authorityPromptKeys, calls[1].paramKeys())
        assertEquals("three", calls[1].param("text"))
        assertTrue(chat.state.value.running)
    }

    @Test
    fun aSessionAuthorityRewindAtTheFirstPromptEmptiesTheChatBeforeTheNewOne() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a1","status":"queued"}""")) { it.rewound() }

        assertEquals(SendOutcome.Sent, chat.rewind("row-1", "uno"))

        // No `confirm_empty_truncate` anywhere: the authority's rewind takes only the target row.
        assertEquals("""{"target_message_id":1}""", transport.sent.value.single { it.isCall("session.mutate") }.mutatePayload().toString())
        assertEquals(authorityPromptKeys, transport.sent.value.single { it.isCall("prompt.submit") }.paramKeys())
        assertEquals("uno", assertIs<ChatMessage.User>(chat.state.value.messages.single()).text)
    }

    @Test
    fun aSessionAuthorityWithoutSessionMutateCutsNothingAndSaysWhy() = runTest {
        history = threeTurns
        // Its `prompt.submit` refuses the legacy truncation keys, so there is nothing to fall back to.
        val (chat, transport) = authorityChat(backgroundScope) { it.error(-32601, "unknown method: session.mutate") }
        val before = chat.state.value.messages

        assertEquals(SendOutcome.NotSent, chat.rewind("row-3", "two, edited"))

        assertEquals(1, transport.sent.value.count { it.isCall("session.mutate") })
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertEquals(before, chat.state.value.messages)
        assertTrue(chat.state.value.error!!.contains("can't cut a chat back"))
        assertFalse(chat.state.value.running)
    }

    private fun FakeGateway.Call.rewound() =
        reply("""{"session_id":"stored-1","revision":5,"execution_generation":3,"operation":"rewind","rewound_count":4}""")

    @Test
    fun theSessionAuthorityRewindsWithAMutationThenAPlainPrompt() = runTest {
        history = threeTurns
        // Its `prompt.submit` takes no truncation keys (CanonicalSubmitParams): Desktop cuts with a fenced `rewind` first.
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a1","status":"queued"}""")) { it.rewound() }

        assertEquals(SendOutcome.Sent, chat.rewind("row-3", "two, edited"))

        val calls = transport.sent.value.filter { it.isCall("session.mutate") || it.isCall("prompt.submit") }
        assertEquals(listOf("session.mutate", "prompt.submit"), calls.map { it["method"]!!.jsonPrimitive.content })
        val (mutate, submit) = calls
        assertEquals("stored-1", mutate.param("session_id"))
        assertEquals("rewind", mutate.param("operation"))
        assertEquals("4", mutate.param("expected_revision"))
        assertEquals("2", mutate.param("expected_generation"))
        assertNotNull(mutate.param("request_id"))
        assertEquals("""{"target_message_id":3}""", mutate.mutatePayload().toString())
        assertEquals(setOf("session_id", "text", "submission_id"), submit["params"]!!.jsonObject.keys)
        assertEquals("two, edited", submit.param("text"))
        assertEquals(listOf("one", "First", "two, edited"), chat.state.value.messages.map { it.textOf() })
        assertTrue(chat.state.value.running)

        // The stored rows take over once the turn ends, and a later cut presents the receipt's fences.
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"},
            {"id":7,"role":"user","content":"two, edited"},{"id":8,"role":"assistant","content":"Second, again"}]}"""
        transport.push(event("message.start", "stored-1"))
        transport.push(event("message.complete", "stored-1", """{"text":"Second, again","status":"complete"}"""))
        chat.state.first { s -> !s.running && s.messages.lastOrNull()?.key == "row-8" }
        assertEquals(SendOutcome.Sent, chat.rewind("row-7", "two, once more"))
        val again = transport.sent.value.last { it.isCall("session.mutate") }
        assertEquals("5", again.param("expected_revision"))
        assertEquals("3", again.param("expected_generation"))
        assertEquals("""{"target_message_id":7}""", again.mutatePayload().toString())
    }

    @Test
    fun aRewindTheSessionAuthorityFencesOffCutsNothingAndIsReadyToTryAgain() = runTest {
        history = threeTurns
        var refuse = true
        val (chat, transport) = authorityChat(backgroundScope) { call -> if (refuse) call.fenceRefusal(revision = 9, generation = 3) else call.rewound() }
        val before = chat.state.value.messages

        assertEquals(SendOutcome.NotSent, chat.rewind("row-3", "two"))

        // Not sent again by itself: what changed elsewhere may be turns the cut would take.
        assertEquals(1, transport.sent.value.count { it.isCall("session.mutate") })
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertEquals(before, chat.state.value.messages)
        assertTrue(chat.state.value.error!!.contains("changed somewhere else"))
        assertFalse(chat.state.value.running)

        refuse = false
        assertEquals(SendOutcome.Sent, chat.rewind("row-3", "two"))
        val second = transport.sent.value.last { it.isCall("session.mutate") }
        assertEquals("9", second.param("expected_revision"))
        assertEquals("3", second.param("expected_generation"))
    }

    @Test
    fun aBusySessionAuthorityLeavesTheChatAsItWas() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope) { it.error(4001, "session_busy", "session_busy") }
        val before = chat.state.value.messages

        assertEquals(SendOutcome.NotSent, chat.rewind("row-3", "two"))

        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertEquals(before, chat.state.value.messages)
        assertTrue(chat.state.value.error!!.contains("Wait"))
    }

    @Test
    fun aRowTheSessionAuthorityCantPlaceShowsItsTranscriptAgain() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope) { call ->
            """{"jsonrpc":"2.0","id":${call.id},"error":{"code":4001,"message":"invalid_params","data":{"reason":"invalid_params","field":"target_message_id","detail":"target user message is no longer in session history"}}}"""
        }
        // Another client cut the chat meanwhile.
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"}]}"""

        assertEquals(SendOutcome.NotSent, chat.rewind("row-3", "two"))

        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertEquals(listOf("row-1", "row-2"), chat.state.value.messages.map { it.key })
        assertTrue(chat.state.value.error!!.contains("can't be changed"))
    }

    @Test
    fun aPromptRefusedAfterTheSessionAuthorityCutStaysToSendAgain() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to "error:5000")) { it.rewound() }
        // The cut went through; the gateway's transcript ends before "two".
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"}]}"""

        assertEquals(SendOutcome.Unsettled, chat.rewind("row-3", "two, edited"))

        val shown = chat.state.value
        assertEquals(listOf("one", "First", "two, edited"), shown.messages.map { it.textOf() })
        assertEquals(SendCheck.NotReceived, assertIs<ChatMessage.User>(shown.messages.last()).check)
        assertTrue(shown.error!!.contains("cut back"))
        assertFalse(shown.running)

        // Sent again from its bubble, it goes as an ordinary prompt: the cut is already made.
        gateway.answer = { """{"admission_id":"a2","status":"queued"}""" }
        assertNull(chat.resend(shown.messages.last().key))
        assertEquals(1, transport.sent.value.count { it.isCall("session.mutate") })
        assertEquals("two, edited", transport.sent.value.last { it.isCall("prompt.submit") }.param("text"))
    }

    @Test
    fun aSessionAuthorityCutWithNoAnswerShowsTheTranscriptAndSendsNothing() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope) { null }

        val rewinding = backgroundScope.async { chat.rewind("row-3", "one") }
        transport.awaitSent { it.isCall("session.mutate") }
        // The cut went through. What's left ends on a prompt with the same words, which is not this one arriving.
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"}]}"""
        transport.serverClose(1006)

        assertEquals(SendOutcome.NotSent, rewinding.await())
        assertTrue(transport.sent.value.none { it.isCall("prompt.submit") })
        assertEquals(listOf("row-1", "row-2"), chat.state.value.messages.map { it.key })
        assertTrue(chat.state.value.error!!.contains("Lost the connection"))
    }

    @Test
    fun aPromptWithNoAnswerAfterTheSessionAuthorityCutStaysToCheck() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to SILENT)) { it.rewound() }

        val rewinding = backgroundScope.async { chat.rewind("row-3", "two, edited") }
        transport.awaitSent { it.isCall("prompt.submit") }
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"one"},{"id":2,"role":"assistant","content":"First"}]}"""
        transport.serverClose(1006)

        assertEquals(SendOutcome.Unsettled, rewinding.await())
        val shown = chat.state.value
        assertEquals(listOf("one", "First", "two, edited"), shown.messages.map { it.textOf() })
        // It may be running: the authority writes the prompt's row only once its turn starts.
        assertEquals(SendCheck.Unknown, assertIs<ChatMessage.User>(shown.messages.last()).check)
        assertTrue(shown.error!!.contains("Check that it isn't running"))
    }

    @Test
    fun aStandaloneThreadMatchesTheSavedPromptEvenWhenCompletionBeatsAcknowledgment() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to SILENT,
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
            "profiles.configure" to """{"applied":{"ui_meta":true}}""",
        ))
        chat.refreshReplyThreads()
        assertNotNull(chat.state.value.replyThreads)
        val sending = backgroundScope.async { chat.submit("Keyboard question", replyThreadRoot = 2) }
        val prompt = transport.awaitSent { it.isCall("prompt.submit") }
        val wire = assertNotNull(prompt.param("text"))
        assertTrue(wire.contains("Thread ID: 2"))
        assertTrue(wire.contains("Hi! What next?"))
        assertEquals("Keyboard question", TranscriptRows.promptText(SessionMessage(role = "user", content = JsonPrimitive(wire))))
        assertEquals(null, prompt.param("submission_id"))
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.complete", "rt1",
            """{"text":"Keyboard answer","status":"complete","persisted_turn":{"user_row_id":3,"user_row_ids":[3],"final_assistant_row_id":4}}"""))
        chat.state.first { state -> state.messages.any { it.textOf() == "Keyboard answer" } && !state.running }
        transport.push("""{"jsonrpc":"2.0","id":${prompt["id"]},"result":{"status":"streaming","user_row_id":3}}""")
        assertEquals(SendOutcome.Sent, sending.await())
        transport.awaitSent { it.isCall("profiles.configure") }
        assertEquals(listOf(3L, 4L), chat.state.value.replyThreads?.membersOf(2))
        assertEquals(false, chat.state.value.running)
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })

        // The server no longer has the link. Even the live bubbles return to the main transcript.
        chat.refreshReplyThreads()
        assertEquals(listOf("hello", "Hi! What next?", "Keyboard question", "Keyboard answer"),
            chat.state.value.replyThreadMessages(null).map { it.textOf() })
    }

    @Test
    fun aStandaloneThreadStaysRunningWhenAnOlderCompletionArrivesBeforeItsAcknowledgment() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to SILENT,
            "session.active_list" to """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}""",
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
            "profiles.configure" to """{"applied":{"ui_meta":true}}""",
        ))
        chat.refreshReplyThreads()
        val send = backgroundScope.async { chat.submit("My threaded question", replyThreadRoot = 2) }
        val prompt = transport.awaitSent { it.isCall("prompt.submit") }
        transport.push(event("message.complete", "rt1",
            """{"text":"Older answer","status":"complete","persisted_turn":{"user_row_id":10,"user_row_ids":[10],"final_assistant_row_id":11}}"""))
        testScheduler.runCurrent()
        transport.push("""{"jsonrpc":"2.0","id":${prompt["id"]},"result":{"status":"streaming","user_row_id":12}}""")
        assertEquals(SendOutcome.Sent, send.await())
        assertTrue(chat.state.value.running)
        assertTrue(chat.replyThreadRunning)
        assertEquals(null, chat.state.value.unconfirmedThreadNoticeKey)
        assertTrue(chat.state.value.replyThreadMessages(2).any { it.textOf() == "My threaded question" })

        transport.push(event("message.complete", "rt1",
            """{"text":"My answer","status":"complete","persisted_turn":{"user_row_id":12,"user_row_ids":[12],"final_assistant_row_id":13}}"""))
        transport.awaitSent { it.isCall("profiles.configure") }
        assertEquals(listOf(12L, 13L), chat.state.value.replyThreads?.membersOf(2))
    }

    @Test
    fun aStandaloneThreadRetainsAnAnonymousFailureWhenIdle() = checkAnonymousFailure(idleUpdate = false)

    @Test
    fun aStandaloneThreadSettlesOnIdleUpdateWhenTheProbeDoesNotAnswer() = checkAnonymousFailure(idleUpdate = true)

    private fun checkAnonymousFailure(idleUpdate: Boolean) = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to """{"status":"streaming","user_row_id":12}""",
            "session.active_list" to if (idleUpdate) SILENT else """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"idle"}]}""",
        ))
        chat.submit("My threaded question", replyThreadRoot = 2)
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.complete", "rt1", """{"status":"error","error":"Turn failed"}"""))
        testScheduler.runCurrent()
        if (idleUpdate) {
            assertTrue(chat.state.value.running)
            transport.push(event("session.info", "rt1", """{"running":false}"""))
            testScheduler.runCurrent()
        }
        assertFalse(chat.state.value.running)
        assertTrue(chat.state.value.messages.any { it is ChatMessage.Assistant && it.error == "Turn failed" })
    }

    @Test
    fun discardingAnUnconfirmedThreadSendRetiresItsJournalEntry() = runTest {
        val journal = BotReplyThreadJournal(InMemoryKeyValueStore())
        val (chat, _) = authorityChat(backgroundScope, mapOf("prompt.submit" to SILENT), journal) { it.rewound() }
        chat.submit("Follow up", replyThreadRoot = 2)
        val bubble = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.check == SendCheck.Unknown }
        assertEquals(1, journal.pending(url, "default", "stored-1").size)
        assertEquals("Follow up", chat.takeBack(bubble.key))
        testScheduler.runCurrent()
        assertTrue(journal.pending(url, "default", "stored-1").isEmpty())
    }

    @Test
    fun aReactionWithoutAnInitialHistoryReadKeepsUnknownDelivery() = runTest {
        historyFails = true
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "message.react" to """{"row_id":2,"reactions":[{"author":"user","emoji":"👍"}]}""",
            "prompt.submit" to SILENT,
        ))
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.complete", "rt1",
            """{"status":"complete","text":"Live","persisted_turn":{"final_assistant_row_id":2}}"""))
        testScheduler.runCurrent()
        val answer = chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().single()
        assertFalse(chat.state.value.historyRead)
        historyFails = false
        chat.react(answer.key, ReplyReaction.Acknowledge) { true }
        val prompt = transport.sent.value.single { it.isCall("prompt.submit") }.param("text")
        val unknown = chat.state.value.messages.filterIsInstance<ChatMessage.User>().single { it.hidden }
        assertEquals(SendCheck.Unknown, unknown.check)
        history = history.removeSuffix("]}") + """,{"id":3,"role":"user","display_kind":"hidden","content":${JsonPrimitive(prompt)}}]}"""
        chat.checkDelivery(unknown.key)
        assertTrue(chat.state.value.messages.any { it.key == unknown.key && it is ChatMessage.User && it.check == SendCheck.Unknown })
    }

    @Test
    fun aStandaloneThreadIgnoresAnUnrelatedCompletionAfterAcknowledgmentWhileTheGatewayIsBusy() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to """{"status":"streaming","user_row_id":12}""",
            "session.active_list" to """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}""",
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
            "profiles.configure" to """{"applied":{"ui_meta":true}}""",
        ))
        chat.refreshReplyThreads()
        assertEquals(SendOutcome.Sent, chat.submit("My threaded question", replyThreadRoot = 2))
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.interim", "rt1", """{"text":"Checking the keyboard."}"""))
        transport.push(event("tool.start", "rt1", """{"tool_id":"my-tool","name":"terminal"}"""))
        transport.push(event("message.complete", "rt1",
            """{"text":"Older answer","status":"complete","persisted_turn":{"user_row_id":10,"user_row_ids":[10],"final_assistant_row_id":11}}"""))
        testScheduler.runCurrent()
        assertTrue(chat.state.value.running)
        assertEquals(null, chat.state.value.unconfirmedThreadNoticeKey)
        assertTrue(chat.state.value.replyThreadMessages(2).any { it.textOf() == "My threaded question" })
        val live = chat.state.value.replyThreadMessages(2).filterIsInstance<ChatMessage.Assistant>().single { it.streaming }
        assertTrue(live.text.contains("Checking the keyboard."))
        assertEquals("my-tool", live.tools.single { it.running }.id)
        assertFalse(chat.state.value.replyThreadMessages(null).any { it.key == live.key })
        assertEquals(0, transport.sent.value.count { it.isCall("profiles.configure") })

        transport.push(event("message.complete", "rt1",
            """{"text":"My answer","status":"complete","persisted_turn":{"user_row_id":12,"user_row_ids":[12],"final_assistant_row_id":13}}"""))
        transport.awaitSent { it.isCall("profiles.configure") }
        assertEquals(listOf(12L, 13L), chat.state.value.replyThreads?.membersOf(2))
    }

    @Test
    fun aStandaloneQueuedReplyStaysInItsThreadUntilTheUnidentifiedTurnStarts() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to """{"status":"queued"}""",
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
            "profiles.configure" to """{"applied":{"ui_meta":true}}""",
        ))
        chat.refreshReplyThreads()
        assertEquals(SendOutcome.Sent, chat.submit("Same words", replyThreadRoot = 2))
        val waiting = chat.state.value
        assertEquals(null, waiting.unconfirmedThreadNoticeKey)
        val queued = waiting.replyThreadMessages(2).filterIsInstance<ChatMessage.User>().single()
        assertTrue(queued.queued)
        assertEquals("Same words", queued.text)
        assertTrue(queued in waiting.replyThreadMessages(null))

        // The previous turn's end can arrive during compaction. It cannot settle this queued reply.
        transport.push(event("message.complete", "rt1",
            """{"text":"","status":"complete","persisted_turn":{"user_row_id":1,"final_assistant_row_id":2}}"""))
        testScheduler.runCurrent()
        assertEquals(null, chat.state.value.unconfirmedThreadNoticeKey)
        assertTrue(chat.state.value.replyThreadMessages(2).any { it.key == queued.key })
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.complete", "rt1",
            """{"text":"An answer","status":"complete","persisted_turn":{"user_row_id":3,"user_row_ids":[3],"final_assistant_row_id":4}}"""))
        chat.state.first { state -> state.messages.any { it.textOf() == "An answer" } && !state.running }
        assertNotNull(chat.state.value.unconfirmedThreadNoticeKey)
        assertEquals(listOf("hello", "Hi! What next?", "Same words", "An answer"),
            chat.state.value.replyThreadMessages(null).map { it.textOf() }.filter { it.isNotEmpty() })
        assertFalse(chat.state.value.replyThreadMessages(2).any { it.key == queued.key })
        assertEquals(0, transport.sent.value.count { it.isCall("profiles.configure") })
    }

    @Test
    fun aStandaloneQueuedReplyReturnsInlineIfItsStartCouldBeMissedDuringDisconnect() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to """{"status":"queued"}""",
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
        ))
        chat.refreshReplyThreads()
        assertEquals(SendOutcome.Sent, chat.submit("Queued question", replyThreadRoot = 2))
        val waiting = chat.state.value.replyThreadMessages(2).filterIsInstance<ChatMessage.User>().single()
        assertTrue(waiting.queued)

        transport.serverClose(1006)
        val detached = chat.state.first { it.attachment == Attachment.Detached }
        assertEquals(waiting.key, detached.unconfirmedThreadNoticeKey)
        assertFalse(detached.replyThreadMessages(2).any { it.key == waiting.key })
        assertTrue(detached.replyThreadMessages(null).any { it.key == waiting.key })
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
        assertEquals(0, transport.sent.value.count { it.isCall("profiles.configure") })
    }

    @Test
    fun aStandaloneThreadWithALostAcknowledgmentDoesNotClaimAnIdenticalSavedPrompt() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf("prompt.submit" to SILENT))
        val sending = backgroundScope.async { chat.submit("Same words", replyThreadRoot = 2) }
        transport.awaitSent { it.isCall("prompt.submit") }
        history = history.removeSuffix("]}") + """,{"id":3,"role":"user","content":"Same words"}]}"""
        testScheduler.advanceTimeBy(30_001)
        assertEquals(SendOutcome.Unsettled, sending.await())
        val unknown = chat.state.value.messages.filterIsInstance<ChatMessage.User>()
            .single { it.check == SendCheck.UnconfirmedThread }
        chat.checkDelivery(unknown.key)
        chat.retry()
        testScheduler.runCurrent()
        assertEquals(SendCheck.UnconfirmedThread, chat.state.value.messages.filterIsInstance<ChatMessage.User>()
            .single { it.key == unknown.key }.check)
        val resending = backgroundScope.async { chat.resend(unknown.key) }
        testScheduler.runCurrent()
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
        assertNull(resending.await())
        chat.dismissUnconfirmedSend(unknown.key)
        assertEquals(listOf("row-3"), chat.state.value.messages.filterIsInstance<ChatMessage.User>()
            .filter { it.text == "Same words" }.map { it.key })
        assertEquals(0, transport.sent.value.count { it.isCall("profiles.configure") })
    }

    @Test
    fun standaloneThreadKeepsStoredSteersAndEarlierStepsWithTheFinalAnswer() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to """{"status":"streaming","user_row_id":3}""",
            "session.steer" to """{"status":"queued"}""",
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
            "profiles.configure" to """{"applied":{"ui_meta":true}}""",
        ))
        chat.refreshReplyThreads()
        chat.submit("Question", replyThreadRoot = 2)
        transport.push(event("message.start", "rt1"))
        chat.state.first { it.runningReplyThread()?.second == 2L }
        assertEquals(SendOutcome.Sent, chat.steer("Use tabs", replyThreadRoot = 2))
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"user","content":"Question"},{"id":4,"role":"assistant","content":"Checking"},
            {"id":5,"role":"user","display_kind":"steer","content":"Use tabs"},
            {"id":6,"role":"assistant","content":"Done"}]}"""
        transport.push(event("message.complete", "rt1",
            """{"text":"Done","status":"complete","persisted_turn":{"user_row_id":3,"user_row_ids":[3,5],"row_ids":[3,4,5,6],"final_assistant_row_id":6}}"""))

        testScheduler.runCurrent()
        val finished = chat.state.value
        assertEquals(listOf(3L, 6L), finished.replyThreads?.membersOf(2))
        assertEquals(listOf("Question", "Checking", "Use tabs", "Done"), finished.replyThreadMessages(2).drop(1).map { it.textOf() })
    }

    @Test
    fun aStandaloneToolOnlyThreadReadsOnlyTheRowsNamedByItsReceipt() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to """{"status":"streaming","user_row_id":3}""",
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
            "profiles.configure" to """{"applied":{"ui_meta":true}}""",
        ))
        chat.refreshReplyThreads()
        assertEquals(SendOutcome.Sent, chat.submit("Run a tool", replyThreadRoot = 2))
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"user","content":"Run a tool"},
            {"id":4,"role":"assistant","content":"","tool_calls":[{"id":"call","function":{"name":"terminal","arguments":"{}"}}]},
            {"id":5,"role":"tool","tool_call_id":"call","content":"Done"},
            {"id":6,"role":"user","content":"Unrelated"},{"id":7,"role":"assistant","content":"Unrelated answer"}]}"""
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.complete", "rt1",
            """{"text":"","status":"complete","persisted_turn":{"user_row_id":3,"user_row_ids":[3],"row_ids":[3,4,5]}}"""))
        transport.awaitSent { it.isCall("profiles.configure") }
        assertEquals(listOf(3L, 4L), chat.state.value.replyThreads?.membersOf(2))
        assertEquals(null, chat.state.value.replyThreads?.rootOf(7))
    }

    @Test
    fun watchThreadLoadsItsOriginalPromptBeyondTheFirstPage() = runTest {
        val page = (3..62).joinToString(",") { """{"id":$it,"role":"user","content":"Message $it"}""" }
        history = """{"session_id":"stored-1","messages":[$page]}"""
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to """{"status":"streaming","user_row_id":63}""",
        ))
        history = """{"session_id":"stored-1","messages":[{"id":2,"role":"user","content":"Earlier question"}]}"""
        chat.submitWatchReplyInThread("Follow up", 2)
        val prompt = transport.sent.value.single { it.isCall("prompt.submit") }
        assertTrue(prompt.param("text").orEmpty().contains("Earlier question"))
    }

    @Test
    fun aStandaloneThreadWithAnAnonymousEarlyCompletionReturnsInlineAndDoesNotStayBusy() =
        anonymousEarlyCompletion("""{"status":"streaming","user_row_id":3}""")

    @Test
    fun anAnonymousEarlyCompletionStaysIdleWithoutAnAcknowledgedRow() =
        anonymousEarlyCompletion("""{"status":"streaming","turn_isolation":true}""")

    private fun anonymousEarlyCompletion(ack: String) = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to SILENT,
            "session.active_list" to """{"sessions":[{"id":"rt1","session_key":"stored-1","status":"idle"}]}""",
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
        ))
        chat.refreshReplyThreads()
        val sending = backgroundScope.async { chat.submit("Keyboard question", replyThreadRoot = 2) }
        val prompt = transport.awaitSent { it.isCall("prompt.submit") }
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.complete", "rt1", """{"text":"Keyboard answer","status":"complete"}"""))
        chat.state.first { state -> state.messages.any { it.textOf() == "Keyboard answer" } && !state.running }
        transport.push("""{"jsonrpc":"2.0","id":${prompt["id"]},"result":$ack}""")
        assertEquals(SendOutcome.Sent, sending.await())
        chat.state.first { !it.running && it.unconfirmedThreadNoticeKey != null }
        assertEquals(false, chat.state.value.running)
        assertNotNull(chat.state.value.unconfirmedThreadNoticeKey)
        assertEquals(listOf("hello", "Hi! What next?", "Keyboard question", "Keyboard answer"),
            chat.state.value.replyThreadMessages(null).map { it.textOf() })
    }

    @Test
    fun anAnonymousStandaloneCompletionReloadsOneClosedInlineReplyAfterAcknowledgment() = runTest {
        val (chat, transport) = resumedChat(backgroundScope, mapOf(
            "prompt.submit" to """{"status":"streaming","user_row_id":3}""",
            "session.active_list" to SILENT,
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
        ))
        chat.refreshReplyThreads()
        assertEquals(SendOutcome.Sent, chat.submit("Keyboard question", replyThreadRoot = 2))
        transport.push(event("message.start", "rt1"))
        transport.push(event("message.delta", "rt1", """{"text":"Keyboard"}"""))
        chat.state.first { state -> state.messages.filterIsInstance<ChatMessage.Assistant>().any { it.streaming && it.text == "Keyboard" } }
        assertTrue(chat.state.value.replyThreadMessages(2).any { it.textOf() == "Keyboard" })
        history = history.removeSuffix("]}") + """,
            {"id":3,"role":"user","content":"Keyboard question"},
            {"id":4,"role":"assistant","content":"Keyboard answer"}]}"""
        transport.push(event("message.complete", "rt1", """{"text":"Unverified completion text","status":"complete"}"""))
        val firstProbe = transport.awaitSent { it.isCall("session.active_list") }
        transport.push("""{"jsonrpc":"2.0","id":${firstProbe["id"]},"result":{"sessions":[{"id":"rt1","session_key":"stored-1","status":"working"}]}}""")
        testScheduler.runCurrent()
        assertTrue(chat.state.value.running)
        assertTrue(chat.state.value.messages.filterIsInstance<ChatMessage.Assistant>().any { it.streaming && it.text == "Keyboard" })
        val idleProbe = transport.awaitSent { it.isCall("session.active_list") && it["id"] != firstProbe["id"] }
        transport.push("""{"jsonrpc":"2.0","id":${idleProbe["id"]},"result":{"sessions":[{"id":"rt1","session_key":"stored-1","status":"idle"}]}}""")
        val shown = withTimeoutOrNull(1_000) { chat.state.first { state -> state.messages.any { it.key == "row-4" } } }
        assertNotNull(shown)
        assertFalse(shown.running)
        assertFalse(shown.messages.filterIsInstance<ChatMessage.Assistant>().any { it.streaming })
        assertEquals(listOf("hello", "Hi! What next?", "Keyboard question", "Keyboard answer"),
            shown.replyThreadMessages(null).map { it.textOf() })
        assertEquals(0, transport.sent.value.count { it.isCall("profiles.configure") })
    }

    @Test
    fun staleThreadSteerQueuesInItsOriginalThreadInsteadOfChangingAnInlineTurn() = runTest {
        val (chat, transport) = runningChat(backgroundScope, mapOf("prompt.submit" to """{"status":"queued"}"""))
        assertEquals(SendOutcome.Sent, chat.steer("Wait for me", replyThreadRoot = 2))
        assertFalse(transport.sent.value.any { it.isCall("session.steer") })
        val prompt = transport.sent.value.single { it.isCall("prompt.submit") }
        assertTrue(prompt.param("text").orEmpty().contains("Thread ID: 2"))
        assertTrue(chat.state.value.replyThreadMessages(2).filterIsInstance<ChatMessage.User>().single().queued)
    }

    @Test
    fun steeringAThreadKeepsTheTurnAndItsAnswerTogether() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope, mapOf(
            "prompt.submit" to """{"admission_id":"a1","status":"queued"}""",
            "session.steer" to """{"status":"queued"}""",
            "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
            "profiles.configure" to """{"applied":{"ui_meta":true}}""",
        )) { it.rewound() }
        chat.submit("Keyboard question", queue = true, replyThreadRoot = 2)
        val submission = transport.awaitSent { it.isCall("prompt.submit") }.param("submission_id")
        transport.push(authorityEvent("message.start", "a1"))
        transport.push(authorityEvent("message.delta", "a1", """{"text":"Checking"}"""))
        chat.state.first { it.runningReplyThread()?.second == 2L }
        assertEquals(SendOutcome.Sent, chat.steer("Use tabs", replyThreadRoot = 2))
        assertEquals("Use tabs", transport.sent.value.single { it.isCall("session.steer") }.param("text"))
        transport.push(authorityEvent("message.delta", "a1", """{"text":" options"}"""))
        testScheduler.runCurrent()
        val live = chat.state.value
        assertEquals(2L, live.runningReplyThread()?.second)
        assertTrue(live.replyThreadMessages(2).any { it.textOf() == "Use tabs" })
        assertFalse(live.replyThreadMessages(null).any { it.textOf().contains("options") || it.textOf() == "Use tabs" })
        transport.push(authorityEvent("message.complete", "a1",
            """{"text":"Checking options","status":"complete","persisted_turn":{"user_row_id":9,"final_assistant_row_id":10,"submission_id":"$submission"}}"""))
        chat.state.first { it.replyThreads?.membersOf(2) == listOf(9L, 10L) }
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
    }

    @Test
    fun queuedMainChatKeepsItsOwnContextAndDisplaysOnlyTheTypedText() = runTest {
        for (authority in listOf(false, true)) {
            history = threeTurns
            val calls = mapOf(
                "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{},"ui_meta":{"herald-bot-reply-threads":{"2":{"5":6}}}}]}""",
                "prompt.replace_queued" to """{"admission_id":"a2","status":"queued"}""",
                "prompt.submit" to """{"admission_id":"a1","status":"queued"}""",
            )
            val (chat, transport) = if (authority) authorityChat(backgroundScope, calls) { it.rewound() }
                else resumedChat(backgroundScope, calls)
            chat.refreshReplyThreads()
            assertEquals(SendOutcome.Sent, chat.submit("ok", queue = true))
            val prompt = transport.sent.value.single { it.isCall("prompt.submit") }
            val wire = assertNotNull(prompt.param("text"))
            assertTrue(wire.startsWith("[Kyllene Main Chat]"))
            assertTrue("two" in wire && "Second" in wire)
            assertFalse("three" in wire || "Third" in wire)
            assertEquals("ok", wire.withoutThreadContext())
            assertNull(prompt.param("api_text"))
            val bubble = chat.state.value.messages.filterIsInstance<ChatMessage.User>().last()
            assertEquals("ok", bubble.text)
            assertNull(bubble.replyThreadRoot)
            assertTrue(bubble.queued)
            if (authority) {
                val pending = """[{"status":"queued","admission_id":"a1","input_id":"sub","controls":["replace"],"text":${JsonPrimitive(wire)}}]"""
                val restored = ChatState().restoreQueued(HermesJson.parseToJsonElement(pending))
                assertEquals("ok", (restored.messages.single() as ChatMessage.User).text)
                transport.push(authorityEvent("session.info", "a1", """{"stored_session_id":"stored-1","pending":$pending}"""))
                testScheduler.runCurrent()
                assertTrue(chat.state.value.canEditQueued(bubble.key))
                assertEquals(QueuedEditOutcome.Replaced, chat.replaceQueued(bubble.key, "yes"))
                val edit = transport.sent.value.single { it.isCall("prompt.replace_queued") }
                assertEquals(wire.removeSuffix("ok") + "yes", edit.param("text"))
                assertEquals("yes", chat.state.value.messages.filterIsInstance<ChatMessage.User>().last().text)
            }
        }
    }

    @Test
    fun aBotThreadSendUsesTheSamePromptRpcAndLinksOnlyItsCommittedTurn() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(
            backgroundScope,
            mapOf(
                "prompt.submit" to """{"admission_id":"a1","status":"queued"}""",
                "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
                "profiles.configure" to """{"applied":{"ui_meta":true}}""",
            ),
        ) { it.rewound() }

        assertEquals(SendOutcome.Sent, chat.submit("Keyboard question", queue = true, replyThreadRoot = 2))
        val prompt = transport.sent.value.single { it.isCall("prompt.submit") }
        val submission = assertNotNull(prompt.param("submission_id"))
        assertEquals("stored-1", prompt.param("session_id"))
        assertEquals("Keyboard question", prompt.param("text"))
        val context = assertNotNull(prompt.param("api_text"))
        assertTrue(context.contains("Thread ID: 2"))
        assertTrue(context.endsWith("Keyboard question"))
        assertEquals(null, prompt.param("reply_to_message_id"))
        val waiting = chat.state.value
        val queued = waiting.replyThreadMessages(2).filterIsInstance<ChatMessage.User>().single()
        assertTrue(queued.queued)
        assertTrue(queued in waiting.replyThreadMessages(null))
        assertFalse(waiting.copy(replaceableAdmissions = setOf("a1")).canEditQueued(queued.key))
        assertEquals(null, waiting.unconfirmedThreadNoticeKey)
        transport.push(authorityEvent("message.start", "a1"))
        val running = chat.state.first { it.runningReplyThread()?.second == 2L }
        assertFalse(running.replyThreadMessages(null).any { it.key == queued.key })
        transport.push(authorityEvent("message.complete", "a1",
            """{"text":"Keyboard answer","status":"complete","persisted_turn":{"user_row_id":9,"final_assistant_row_id":10,"submission_id":"$submission"}}"""))

        chat.state.first { it.replyThreads?.membersOf(2L) == listOf(9L, 10L) }
        val save = transport.awaitSent { it.isCall("profiles.configure") }
        assertEquals("default", save.param("name"))
        assertEquals(1, transport.sent.value.count { it.isCall("prompt.submit") })
    }

    @Test
    fun aToolOnlyThreadCompletionReadsItsPersistedAnswerWithoutScreenPolling() = runTest {
        val (chat, transport) = authorityChat(
            backgroundScope,
            mapOf(
                "prompt.submit" to """{"admission_id":"a1","status":"queued"}""",
                "profiles.list" to """{"profiles":[{"name":"default","ui_meta_revisions":{}}]}""",
                "profiles.configure" to """{"applied":{"ui_meta":true}}""",
            ),
        ) { it.rewound() }

        val (outcome, submission) = chat.submitWatchReplyInThread("Run a tool", root = 2)
        assertEquals(SendOutcome.Sent, outcome)
        assertNotNull(submission)
        history = """{"session_id":"stored-1","messages":[
            {"id":1,"role":"user","content":"hello"},{"id":2,"role":"assistant","content":"Hi! What next?"},
            {"id":3,"role":"user","content":"Run a tool","display_metadata":{"submission_id":"$submission"}},
            {"id":4,"role":"assistant","content":"","tool_calls":[{"id":"call","function":{"name":"terminal","arguments":"{}"}}]},
            {"id":5,"role":"tool","tool_call_id":"call","content":"Done"}]}"""
        transport.push(authorityEvent("message.start", "a1"))
        transport.push(authorityEvent("message.complete", "a1",
            """{"text":"","status":"complete","persisted_turn":{"user_row_id":3,"row_ids":[3,4,5],"submission_id":"$submission"}}"""))

        val state = withTimeoutOrNull(1_000) { chat.state.first { it.replyThreads?.rootOf(4) == 2L } }
        assertEquals(listOf(3L, 4L), state?.replyThreads?.membersOf(2))
    }

    @Test
    fun aPromptSentOnTheSessionAuthorityGetsItsRowWhenItsTurnEnds() = runTest {
        // Its `prompt.submit` answers before the row is written, with no `user_row_id`; `message.complete` names it.
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a1","status":"queued"}""")) { it.rewound() }

        assertTrue(chat.send("three"))
        val submission = assertNotNull(transport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id"))
        val key = chat.state.value.messages.last().key
        assertFalse(chat.state.value.canEdit(key))
        transport.push(event("message.start", "stored-1"))
        transport.push(event("message.delta", "stored-1", """{"text":"Third"}"""))
        transport.push(
            event(
                "message.complete",
                "stored-1",
                """{"text":"Third","status":"complete","persisted_turn":{"row_ids":[9,10],"complete":true,"user_row_id":9,"submission_id":"$submission"}}""",
            ),
        )

        val done = chat.state.first { !it.running && it.messages.last() is ChatMessage.Assistant }
        val prompt = assertIs<ChatMessage.User>(done.messages.first { it.key == key })
        assertEquals(9L, prompt.rowId)
        assertTrue(done.canEdit(key))
        assertEquals(prompt, done.regenerateTarget(done.messages.last().key))

        assertEquals(SendOutcome.Sent, chat.rewind(key, "three, edited"))
        assertEquals("""{"target_message_id":9}""", transport.sent.value.single { it.isCall("session.mutate") }.mutatePayload().toString())
    }

    @Test
    fun aSessionAuthorityRewindsPromptGetsItsRowWhenItsTurnEndsAndKeepsTheNewGeneration() = runTest {
        history = threeTurns
        // Admitting the prompt moves the generation on again, after the cut's receipt gave 3.
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a1","status":"queued","execution_generation":4}""")) { it.rewound() }

        assertEquals(SendOutcome.Sent, chat.rewind("row-3", "two, edited"))
        val submission = assertNotNull(transport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id"))
        val key = chat.state.value.messages.last().key
        // The transcript can't be read when the turn ends: the turn's end alone gives the prompt its row.
        historyFails = true
        transport.push(event("message.start", "stored-1"))
        transport.push(
            event(
                "message.complete",
                "stored-1",
                """{"text":"Second, again","status":"complete","persisted_turn":{"row_ids":[7,8],"complete":true,"user_row_id":7,"submission_id":"$submission"}}""",
            ),
        )

        val done = chat.state.first { !it.running && it.messages.last() is ChatMessage.Assistant }
        assertEquals(7L, assertIs<ChatMessage.User>(done.messages.first { it.key == key }).rowId)
        assertTrue(done.canEdit(key))
        assertEquals(SendOutcome.Sent, chat.rewind(key, "two, once more"))
        val again = transport.sent.value.last { it.isCall("session.mutate") }
        assertEquals("""{"target_message_id":7}""", again.mutatePayload().toString())
        assertEquals("4", again.param("expected_generation"))
    }

    @Test
    fun aSessionAuthorityRewindWhoseTurnEndsBeforeItsReplyIsReadKeepsItsRow() = runTest {
        history = threeTurns
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to SILENT)) { it.rewound() }
        // The transcript can't be read afterwards, so only the turn's end gives the row.
        historyFails = true

        val rewinding = backgroundScope.async { chat.rewind("row-3", "two, edited") }
        val submit = transport.awaitSent { it.isCall("prompt.submit") }
        // A quick turn: it has started and ended, row and all, before the `prompt.submit` reply is read.
        transport.push(event("message.start", "stored-1"))
        transport.push(
            event(
                "message.complete",
                "stored-1",
                """{"text":"Second, again","status":"complete","persisted_turn":{"row_ids":[7,8],"complete":true,"user_row_id":7,"submission_id":"${submit.param("submission_id")}"}}""",
            ),
        )
        chat.state.first { s -> s.messages.any { it is ChatMessage.User && it.rowId == 7L } }
        transport.push("""{"jsonrpc":"2.0","id":${submit["id"]},"result":{"admission_id":"a1","status":"queued"}}""")

        assertEquals(SendOutcome.Sent, rewinding.await())
        val prompt = chat.state.value.messages.filterIsInstance<ChatMessage.User>().last()
        assertEquals("two, edited", prompt.text)
        assertEquals(7L, prompt.rowId)
    }

    @Test
    fun aPromptWhoseTurnStartsBeforeItsReplyIsReadIsNotLeftQueued() = runTest {
        val (chat, transport) = authorityChat(backgroundScope) { it.rewound() }
        val canned = gateway.answer
        // A quick turn: its start is on the wire ahead of the `prompt.submit` reply, which says "queued" for every prompt.
        gateway.answer = { call ->
            if (call.method != "prompt.submit") canned(call) else {
                call.socket.push(event("message.start", "stored-1"))
                """{"admission_id":"a1","status":"queued"}"""
            }
        }

        assertTrue(chat.send("three"))
        val submission = transport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id")
        transport.push(
            event(
                "message.complete",
                "stored-1",
                """{"text":"Third","status":"complete","persisted_turn":{"row_ids":[9,10],"complete":true,"user_row_id":9,"submission_id":"$submission"}}""",
            ),
        )

        val done = chat.state.first { !it.running && it.messages.last() is ChatMessage.Assistant }
        val prompt = done.messages.filterIsInstance<ChatMessage.User>().last()
        assertFalse(prompt.queued)
        assertEquals(prompt, done.regenerateTarget(done.messages.last().key))
    }

    @Test
    fun aFollowUpWhoseOwnTurnStartsBeforeItsQueuedReplyIsReadIsNotLeftQueued() = runTest {
        val (chat, transport) = authorityChat(backgroundScope) { it.rewound() }
        fun ended(admission: String, text: String, user: Int, submission: String?) = authorityEvent(
            "message.complete",
            admission,
            """{"text":"$text","status":"complete","persisted_turn":{"row_ids":[$user,${user + 1}],"complete":true,"user_row_id":$user,"submission_id":"$submission"}}""",
        )
        // Only the live copy shows the prompts: the fake transcript has neither.
        historyFails = true
        assertTrue(chat.send("one"))
        val first = transport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id")
        transport.push(authorityEvent("message.start", "a1"))
        chat.state.first { s -> s.messages.any { it is ChatMessage.Assistant && it.streaming } }
        val canned = gateway.answer
        gateway.answer = { call -> if (call.method == "prompt.submit") null else canned(call) }

        // Sent while "one" runs. The turns are quick: "one" ends and the follow-up's own turn starts (stamped with
        // its admission) before the reply, which says "queued", is read.
        val sending = backgroundScope.async { chat.send("two", queue = true) }
        val submit = transport.awaitSent { it.isCall("prompt.submit") && it.param("text") == "two" }
        transport.push(ended("a1", "First", 3, first))
        transport.push(authorityEvent("message.start", "a2"))
        chat.state.first { s -> s.messages.any { it is ChatMessage.Assistant && it.text == "First" && !it.streaming } && s.running }
        transport.push("""{"jsonrpc":"2.0","id":${submit["id"]},"result":{"admission_id":"a2","status":"queued"}}""")
        assertTrue(sending.await())
        transport.push(ended("a2", "Second", 5, submit.param("submission_id")))

        val done = chat.state.first { s -> !s.running && s.messages.any { it is ChatMessage.Assistant && it.text == "Second" } }
        val prompt = done.messages.filterIsInstance<ChatMessage.User>().single { it.text == "two" }
        assertFalse(prompt.queued, "stale Queued caption: ${done.messages}")
    }

    @Test
    fun aFollowUpWhoseOwnTurnEndsBeforeItsQueuedReplyIsReadLeavesTheChatIdle() = runTest {
        val (chat, transport) = authorityChat(backgroundScope) { it.rewound() }
        fun ended(admission: String, text: String, user: Int, submission: String?) = authorityEvent(
            "message.complete",
            admission,
            """{"text":"$text","status":"complete","persisted_turn":{"row_ids":[$user,${user + 1}],"complete":true,"user_row_id":$user,"submission_id":"$submission"}}""",
        )
        historyFails = true
        assertTrue(chat.send("one"))
        val first = transport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id")
        transport.push(authorityEvent("message.start", "a1"))
        chat.state.first { s -> s.messages.any { it is ChatMessage.Assistant && it.streaming } }
        val canned = gateway.answer
        gateway.answer = { call -> if (call.method == "prompt.submit") null else canned(call) }

        // Both turns end before the follow-up's "queued" reply is read.
        val sending = backgroundScope.async { chat.send("two", queue = true) }
        val submit = transport.awaitSent { it.isCall("prompt.submit") && it.param("text") == "two" }
        transport.push(ended("a1", "First", 3, first))
        transport.push(authorityEvent("message.start", "a2"))
        transport.push(ended("a2", "Second", 5, submit.param("submission_id")))
        chat.state.first { s -> !s.running && s.messages.any { it is ChatMessage.Assistant && it.text == "Second" } }
        transport.push("""{"jsonrpc":"2.0","id":${submit["id"]},"result":{"admission_id":"a2","status":"queued"}}""")
        assertTrue(sending.await())

        val done = chat.state.value
        assertFalse(done.running, "a late reply made the ended turn look running")
        assertFalse(done.messages.filterIsInstance<ChatMessage.User>().single { it.text == "two" }.queued)
    }

    @Test
    fun aPromptQueuedBehindATurnThatEndedBeforeTheResumeIsReadIsNotLeftQueued() = runTest {
        // A new bot's Bot Chat, opened while its intro runs (v0.23.4 session authority). The intro's
        // message.complete goes out before the session.resume reply, which still says running: true.
        val (connection, transport) = setup(
            backgroundScope,
            mapOf("prompt.submit" to """{"admission_id":"a2","status":"queued"}"""),
            ready = AUTHORITY_READY,
        )
        val canned = gateway.answer
        gateway.answer = { call ->
            if (call.method != "session.resume") canned(call) else {
                """{"session_id":"stored-1","running":true,"inflight":{"assistant":"Hi, I'm"},"revision":4,"execution_generation":2}"""
            }
        }
        val chat = ChatSession(url, "stored-1", "Bot", connection, SessionsApi(client()), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded && it.running }

        // The user's first prompt goes in behind the "running" intro (Queue, or a steer that fell back to it).
        assertEquals(SendOutcome.Sent, chat.submit("first question", queue = true))
        val submission = transport.sent.value.single { it.isCall("prompt.submit") }.param("submission_id")
        transport.push(authorityEvent("message.start", "a2"))
        transport.push(
            authorityEvent(
                "message.complete",
                "a2",
                """{"text":"Test reply","status":"complete","persisted_turn":{"row_ids":[3,4],"complete":true,"user_row_id":3,"submission_id":"$submission"}}""",
            ),
        )

        val done = chat.state.first { !it.running }
        val prompt = done.messages.filterIsInstance<ChatMessage.User>().single { it.text == "first question" }
        assertFalse(prompt.queued, "stale Queued caption: ${done.messages}")
        // Its reply is its own, below it, not the end of the intro the resume left open.
        assertEquals("Test reply", (done.messages.last() as ChatMessage.Assistant).text)
        assertEquals("Hi, I'm", (done.messages[done.messages.indexOf(prompt) - 1] as ChatMessage.Assistant).text)
    }

    @Test
    fun aTurnEndNamingAnotherSubmissionGivesNoRow() = runTest {
        val (chat, transport) = authorityChat(backgroundScope, mapOf("prompt.submit" to """{"admission_id":"a1","status":"queued"}""")) { it.rewound() }

        assertTrue(chat.send("three"))
        transport.push(event("message.start", "stored-1"))
        transport.push(
            event(
                "message.complete",
                "stored-1",
                """{"text":"Third","status":"complete","persisted_turn":{"row_ids":[9,10],"complete":true,"user_row_id":9,"submission_id":"someone-elses"}}""",
            ),
        )

        val done = chat.state.first { !it.running && it.messages.last() is ChatMessage.Assistant }
        assertNull(done.messages.filterIsInstance<ChatMessage.User>().last().rowId)
    }

    private companion object {
        const val SILENT = "silent"

        /** A gateway whose chats run on the session authority (the gateway-hosted Webapp listener). */
        const val AUTHORITY_READY =
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
    }

    @Test
    fun checkpointsAttachAStoredChatAndRestoreReadsTheTranscriptAgain() = runTest {
        val (connection, transport) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "rollback.list" to """{"enabled":true,"checkpoints":[{"hash":"9f2c1ab47e0d","timestamp":"2026-10-08T20:41:03+03:00","message":"auto"}]}""",
                "rollback.diff" to """{"stat":" app.py | 2 +-","diff":"-old\n+new"}""",
                "rollback.restore" to """{"success":true,"restored_to":"9f2c1ab47e0d","restored_files":["app.py"],"history_removed":2}""",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)

        // Not started yet: the call attaches the stored chat first, as rollback.* needs a live session.
        connection.state.first { it is dev.hermeskotlin.core.connection.ConnectionState.Connected }
        val list = assertNotNull(chat.checkpoints())
        assertEquals("rt1", transport.awaitSent { it.isCall("rollback.list") }.param("session_id"))
        val checkpoint = list.checkpoints.single()

        val diff = chat.checkpointDiff(checkpoint)
        assertEquals(" app.py | 2 +-", diff.stat)
        assertEquals("9f2c1ab47e0d", transport.awaitSent { it.isCall("rollback.diff") }.param("hash"))

        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"hello"}]}"""
        assertEquals("Restored 1 file to 9f2c1ab4. The chat's last turn was taken back too.", chat.restoreCheckpoint(checkpoint))
        // The gateway rewound the transcript, so it's read again.
        assertEquals(1, chat.state.first { it.messages.size == 1 }.messages.size)
    }

    @Test
    fun aFailedCheckpointListSaysWhyAndAFailedRestoreStillReadsTheTranscript() = runTest {
        val (connection, _) = setup(
            backgroundScope,
            mapOf(
                "session.resume" to """{"session_id":"rt1","running":false}""",
                "rollback.list" to "error:5020",
                "rollback.restore" to "error:5021",
            ),
        )
        val chat = ChatSession(url, "stored-1", "Greeting", connection, SessionsApi(client()), backgroundScope)
        connection.state.first { it is dev.hermeskotlin.core.connection.ConnectionState.Connected }

        // Not "unavailable": the sheet shows the gateway's error message (the fake's is "nope").
        assertEquals("nope", assertFailsWith<Exception> { chat.checkpoints() }.message)

        // The restore may still have happened on the gateway, so the transcript is read again. Attaching for the
        // rollback.* calls reads none, so the transcript below can only come from the restore's reload.
        history = """{"session_id":"stored-1","messages":[{"id":1,"role":"user","content":"hello"}]}"""
        assertEquals("nope", chat.restoreCheckpoint(Checkpoint("9f2c1ab47e0d", "", "")))
        assertEquals(1, chat.state.first { it.messages.size == 1 }.messages.size)
    }

    @Test
    fun aNewChatHasNoCheckpointsAndIsntCreatedForThem() = runTest {
        val (connection, transport) = setup(backgroundScope, emptyMap())
        val chat = ChatSession(url, null, null, connection, SessionsApi(client()), backgroundScope)
        connection.state.first { it is dev.hermeskotlin.core.connection.ConnectionState.Connected }
        assertNull(chat.checkpoints())
        assertTrue(transport.sent.value.none { it.isCall("session.create") || it.isCall("rollback.list") })
    }
}
