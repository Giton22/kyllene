package dev.hermeskotlin.core.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FramelessLiveTest {
    private fun frames(command: String) = framelessEvents(command).map { Json.parseToJsonElement(it).jsonObject }

    @Test
    fun transcriptsKeepTimingAndOnlyClientDelegationsAreActionable() {
        val raw = """{"type":"output_transcript.added","item":{"text":" Voy"},"start_ms":120,"end_ms":340}"""
        assertEquals(LiveEvent.Transcript(LiveFragment(LiveFragment.Speaker.Assistant, " Voy", 120, 340)), parseLiveEvent(raw))
        val request = """{"type":"delegation.created","item":{"id":"item1","target":"client","type":"delegation"}}"""
        assertEquals(LiveEvent.Delegation("item1"), parseLiveEvent(request))
        assertNull(parseLiveEvent(request.replace("client", "server")))
        assertNull(parseLiveEvent(request.replace("item1", "")))
        assertNull(parseLiveEvent(request.replace("\"item1\"", "42")))
        assertNull(parseLiveEvent(request.replace("\"delegation\"", "\"other\"")))
        assertNull(parseLiveEvent("""{"type":"input_transcript.added","item":{}}"""))
    }

    @Test
    fun chunkByBytesNotCharactersAndKeepTheDelegation() {
        val text = "a".repeat(499) + "🎧¿Qué día es? ".repeat(150)
        val result = frames(LiveCommands.commentary("say", "d1", text))
        assertTrue(result.size > 2)
        val parts = result.mapIndexed { index, frame ->
            assertEquals(if (index == 0) "say" else "say_$index", frame["event_id"]!!.jsonPrimitive.content)
            assertEquals("delegation.context.append", frame["type"]!!.jsonPrimitive.content)
            assertEquals("d1", frame["delegation_item_id"]!!.jsonPrimitive.content)
            assertEquals("speakable", frame["channel"]!!.jsonPrimitive.content)
            val item = frame["content"]!!.jsonArray.single().jsonObject
            assertEquals("input_text", item["type"]!!.jsonPrimitive.content)
            item["text"]!!.jsonPrimitive.content.also { assertTrue(it.encodeToByteArray().size in 1..500) }
        }
        assertEquals(text, parts.joinToString(""))
    }

    @Test
    fun sessionContextAndProgressUseQuietChannel() {
        val frame = frames(LiveCommands.instructions("i", "Be brief.")).single()
        assertEquals("session.context.append", frame["type"]!!.jsonPrimitive.content)
        assertFalse("delegation_item_id" in frame)
        assertEquals("commentary", frame["channel"]!!.jsonPrimitive.content)
        assertEquals("commentary", frames(LiveCommands.thinking("t", "d", "Working")).single()["channel"]!!.jsonPrimitive.content)
        assertEquals(listOf(LiveCommands.close()), framelessEvents(LiveCommands.close()))
    }

    @Test
    fun malformedOrNonObjectCommandsPassThroughWithoutThrowing() {
        assertEquals(listOf("not json"), framelessEvents("not json"))
        assertEquals(listOf("[1,2]"), framelessEvents("[1,2]"))
    }
}
