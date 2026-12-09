package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.rpc.FakeGateway
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class BotReplyThreadsApiTest {
    @Test
    fun retriesAConcurrentWriteOnTheSameBotWithoutLosingEitherReply() = runTest {
        val writes = mutableListOf<JsonObject>()
        val gateway = FakeGateway(backgroundScope, reconnects = false)
        gateway.answer = { call ->
            when (call.method) {
                "profiles.list" -> if (writes.isEmpty()) {
                    """{"profiles":[{"name":"default","ui_meta_revisions":{}},{"name":"work","ui_meta_revisions":{}}]}"""
                } else {
                    """{"profiles":[{"name":"default","ui_meta_revisions":{}},{"name":"work","ui_meta":{"herald-bot-reply-threads":{"10":{"20":21}}},"ui_meta_revisions":{"herald-bot-reply-threads":1}}]}"""
                }
                "profiles.configure" -> {
                    writes += call.params
                    if (writes.size == 1) """{"applied":{"ui_meta":false,"ui_meta_conflicts":{"herald-bot-reply-threads":{"expected":0,"actual":1}}}}"""
                    else """{"applied":{"ui_meta":true}}"""
                }
                else -> "{}"
            }
        }
        val connection = gateway.start()
        val url = (connection.state.value as ConnectionState.Connected).gateway

        val saved = BotReplyThreadsApi(connection).link(url, "work", root = 10L, user = 30L, answer = 31L)

        assertEquals(listOf(20L, 21L, 30L, 31L), saved.membersOf(10L))
        assertEquals(listOf("work", "work"), writes.map { it["name"]?.jsonPrimitive?.content })
        assertEquals(listOf("0", "1"), writes.map {
            it["ui_meta_expected_revisions"]?.jsonObject?.get("herald-bot-reply-threads")?.jsonPrimitive?.content
        })
        assertEquals(setOf("herald-bot-reply-threads"), writes.last()["ui_meta"]?.jsonObject?.keys)
    }
}
