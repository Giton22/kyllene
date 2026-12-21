package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.GatewayEvent
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionsApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PluginCardTest {

    private fun cardRow(
        id: Long = 2L,
        content: String = "[example-plugin posted a card 3f2a9c4e1b7d6a58]",
        metadata: String? = """{
            "completion_note": ["[\"plugin-card\",\"route-1\",\"example-plugin:build-42\"]"],
            "completion_admission": "adm-card-1",
            "display_text": "Build 42 passed in 18s.",
            "plugin_card": {"plugin_id": "example-plugin", "card_id": "build-42"}
        }""",
    ): SessionMessage = HermesJson.decodeFromString(
        """{"id": $id, "session_id": "stored-1", "role": "user", "content": ${HermesJson.encodeToString(content)},
            "timestamp": 1700000001.0, "active": 1, "compacted": 0, "display_kind": "plugin_card"
            ${metadata?.let { """, "display_metadata": $it""" }.orEmpty()}}""",
    )

    private fun cardEvent(
        pluginId: String = "example-plugin",
        cardId: String = "build-42",
        text: String = "Build 42 passed in 18s.",
    ): GatewayEvent = GatewayEvent(
        type = "plugin.card",
        sessionId = "stored-1",
        seq = null,
        payload = HermesJson.parseToJsonElement(
            """{"plugin_id":${HermesJson.encodeToString(pluginId)},"card_id":${HermesJson.encodeToString(cardId)},"text":${HermesJson.encodeToString(text)}}""",
        ) as JsonObject,
    )

    @Test
    fun aV0235CardRowIsNotAUserBubble() {
        val rows = listOf(
            SessionMessage(id = 1, sessionId = "stored-1", role = "user", content = HermesJson.parseToJsonElement("\"hello\"")),
            cardRow(id = 2),
        )
        val messages = historyToMessages(rows, liveSessionId = "stored-1")
        val prompts = messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf("hello"), prompts.map { it.text }, "card row shown as the user's prompt: ${prompts.map { it.text }}")
        val event = assertIs<ChatMessage.Event>(messages.last())
        assertTrue(event.event.toString().contains("Build 42 passed in 18s."), "card text missing from event: $event")
        assertTrue(event.event.toString().contains("example-plugin"), "plugin id missing from event: $event")
    }

    @Test
    fun aLegacyLineCardRowIsNotAUserBubble() {
        val rows = listOf(cardRow(id = 2, content = "[example-plugin posted a card build-42]"))
        val messages = historyToMessages(rows, liveSessionId = "stored-1")
        val prompts = messages.filterIsInstance<ChatMessage.User>()
        assertTrue(prompts.isEmpty(), "card row shown as the user's prompt: ${prompts.map { it.text }}")
        val event = assertIs<ChatMessage.Event>(messages.single())
        assertTrue(event.event.toString().contains("Build 42 passed in 18s."), "card text missing from event: $event")
    }

    @Test
    fun metadataAsObjectAndAsJsonStringBothShowTheCardText() {
        val metaJson = """{"display_text":"Build 42 passed in 18s.","plugin_card":{"plugin_id":"example-plugin","card_id":"build-42"}}"""
        val asObject = historyToMessages(listOf(cardRow(id = 2, metadata = metaJson)))
        val asString = historyToMessages(listOf(cardRow(id = 2, metadata = HermesJson.encodeToString(metaJson))))

        assertTrue(asObject.filterIsInstance<ChatMessage.User>().isEmpty(), "object metadata card became a user prompt")
        assertTrue(asString.filterIsInstance<ChatMessage.User>().isEmpty(), "string metadata card became a user prompt")
        assertEquals(asObject, asString)
        val event = assertIs<ChatMessage.Event>(asObject.single())
        assertTrue(event.event.toString().contains("Build 42 passed in 18s."))
        assertTrue(event.event.toString().contains("example-plugin"))
    }

    @Test
    fun missingDisplayTextFallsBackToContentWithoutBecomingAPrompt() {
        val line = "[example-plugin posted a card 3f2a9c4e1b7d6a58]"
        val messages = historyToMessages(listOf(cardRow(id = 2, content = line, metadata = null)))
        assertTrue(messages.filterIsInstance<ChatMessage.User>().isEmpty(), "card without display_text became a user prompt")
        val event = assertIs<ChatMessage.Event>(messages.single())
        assertTrue(event.event.toString().contains(line), "fallback content missing from event: $event")
    }

    @Test
    fun theLivePluginCardEventShowsTheCardOnce() {
        val before = ChatState()
        val after = before.reduce(cardEvent(), now = 1700000001.0)
        assertNotEquals(before, after, "plugin.card was ignored by the reducer (state unchanged)")
        assertTrue(after.messages.filterIsInstance<ChatMessage.Notice>().isEmpty(), "live card must be an Event, not a Notice")
        val event = assertIs<ChatMessage.Event>(after.messages.single())
        assertTrue(event.event.toString().contains("Build 42 passed in 18s."), "card text missing from live event: $event")

        val duplicate = after.reduce(cardEvent(), now = 1700000002.0)
        assertEquals(1, duplicate.messages.size, "duplicate plugin.card should not append a second card")

        val blank = after.reduce(cardEvent(cardId = "blank-1", text = "   "), now = 1700000003.0)
        assertEquals(after, blank, "blank plugin.card text should be ignored")
    }

    @Test
    fun hyphenatedPluginAndCardIdsDoNotCollideInLiveReducer() {
        val afterFirst = ChatState().reduce(
            cardEvent(pluginId = "card", cardId = "demo-1", text = "First card"),
            now = 1700000001.0,
        )
        val afterSecond = afterFirst.reduce(
            cardEvent(pluginId = "card-demo", cardId = "1", text = "Second card"),
            now = 1700000002.0,
        )
        assertEquals(2, afterSecond.messages.size, "distinct hyphenated (pluginId, cardId) pairs must not collide")
        assertEquals(2, afterSecond.messages.map { it.key }.distinct().size, "live plugin card keys must be unique")
        assertEquals(
            listOf(
                TranscriptEvent.PluginCard("First card", pluginId = "card", cardId = "demo-1"),
                TranscriptEvent.PluginCard("Second card", pluginId = "card-demo", cardId = "1"),
            ),
            afterSecond.messages.map { assertIs<ChatMessage.Event>(it).event },
        )

        val duplicateSecond = afterSecond.reduce(
            cardEvent(pluginId = "card-demo", cardId = "1", text = "Second card"),
            now = 1700000003.0,
        )
        assertEquals(afterSecond, duplicateSecond, "exact (pluginId, cardId) duplicate should still be skipped")
    }

    @Test
    fun pluginCardRowIsNotHijackedByCompactionOrDelegationMatchers() {
        val rows = listOf(
            cardRow(
                id = 2,
                content = "[CONTEXT SUMMARY]: earlier turns",
                metadata = """{"display_text":"Card after summary","plugin_card":{"plugin_id":"example-plugin","card_id":"c-1"}}""",
            ),
            cardRow(
                id = 3,
                content = "[ASYNC DELEGATION COMPLETE \u2014 worker-1]\nStatus: completed",
                metadata = """{"display_text":"Card after delegation","plugin_card":{"plugin_id":"example-plugin","card_id":"c-2"}}""",
            ),
        )
        val messages = historyToMessages(rows, liveSessionId = "stored-1")
        assertEquals(
            listOf(
                TranscriptEvent.PluginCard("Card after summary", pluginId = "example-plugin", cardId = "c-1"),
                TranscriptEvent.PluginCard("Card after delegation", pluginId = "example-plugin", cardId = "c-2"),
            ),
            messages.map { assertIs<ChatMessage.Event>(it).event },
        )
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun aCardPostedWhileTheChatIsOpenNeverBecomesAPrompt() = runTest {
        val gateway = FakeGateway(backgroundScope, reconnects = false)
        gateway.ready = {
            """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
        }
        gateway.answer = { call ->
            when (call.method) {
                "session.resume" -> """{"session_id":"stored-1","running":false,"revision":4,"execution_generation":2}"""
                else -> "{}"
            }
        }
        var currentHistory = """{"session_id":"stored-1","messages":[
            {"id":1,"session_id":"stored-1","role":"user","content":"hello","timestamp":1700000000.0,"active":1,"compacted":0},
            {"id":2,"session_id":"stored-1","role":"assistant","content":"Hi there.","timestamp":1700000000.5,"active":1,"compacted":0}
        ]}"""
        var historyReads = 0
        gateway.http = { request ->
            if (request.url.encodedPath == "/api/sessions/stored-1/messages") {
                historyReads++
                json(currentHistory)
            } else {
                json("{}")
            }
        }
        gateway.start(awaitConnected = false)

        val chat = ChatSession(FakeGateway.URL, "stored-1", "Greeting", gateway.connection, SessionsApi(gateway.client), backgroundScope)
        chat.start()
        chat.state.first { it.runtimeSessionId == "stored-1" && it.historyLoaded }
        val readsBeforeCard = historyReads

        // v0.23.5 session authority order: message.start {} -> stored row committed + plugin.card -> empty message.complete.
        currentHistory = """{"session_id":"stored-1","messages":[
            {"id":1,"session_id":"stored-1","role":"user","content":"hello","timestamp":1700000000.0,"active":1,"compacted":0},
            {"id":2,"session_id":"stored-1","role":"assistant","content":"Hi there.","timestamp":1700000000.5,"active":1,"compacted":0},
            {"id":3,"session_id":"stored-1","role":"user","content":"[example-plugin posted a card 3f2a9c4e1b7d6a58]",
             "timestamp":1700000001.0,"active":1,"compacted":0,"display_kind":"plugin_card",
             "display_metadata":{"completion_note":["[\"plugin-card\",\"route-1\",\"example-plugin:build-42\"]"],
             "completion_admission":"adm-card-1","display_text":"Build 42 passed in 18s.",
             "plugin_card":{"plugin_id":"example-plugin","card_id":"build-42"}}}
        ]}"""

        fun authEvent(type: String, payload: String = "{}") =
            """{"jsonrpc":"2.0","method":"event","params":{"authority_epoch":"e1","execution_generation":2,"admission_id":"adm-card-1","type":"$type","session_id":"stored-1","payload":$payload}}"""

        gateway.socket.push(authEvent("message.start"))
        gateway.socket.push(
            authEvent(
                "plugin.card",
                """{"plugin_id":"example-plugin","card_id":"build-42","text":"Build 42 passed in 18s.","directive":null}""",
            ),
        )
        gateway.socket.push(authEvent("message.complete", """{"text":"","status":"complete"}"""))
        runCurrent()

        val state = chat.state.first { !it.running && historyReads > readsBeforeCard }
        val prompts = state.messages.filterIsInstance<ChatMessage.User>()
        assertEquals(listOf("hello"), prompts.map { it.text }, "card row shown as the user's prompt: ${prompts.map { it.text }}")
        assertTrue(state.messages.filterIsInstance<ChatMessage.Notice>().isEmpty(), "card must not produce a Notice")
        val events = state.messages.filterIsInstance<ChatMessage.Event>()
        assertEquals(1, events.size, "card should appear once after reload, not duplicated: $events")
        assertEquals("row-3", events.single().key)
        assertTrue(events.single().event.toString().contains("Build 42 passed in 18s."), "card text missing: ${events.single()}")
    }
}
