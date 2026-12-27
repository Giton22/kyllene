package dev.hermeskotlin.core.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PluginResultTest {
    @Test
    fun feedbackIsBoundedAndRejectsUnrecognizedFields() {
        val form = """{"id":"a","choice":"Stop","field":"When","options":["East","West"],"expires":4102444800}"""
        fun parse(body: String) = Json.parseToJsonElement("""{"chat_action_v1":$body}""").jsonObject
            .action { _, _, _ -> error("Rendering cannot submit") }
        val action = assertNotNull(parse(form))
        assertTrue(action.valid("East", "a".repeat(120)))
        assertFalse(action.valid("East", "a".repeat(121)))
        assertFalse(action.valid("East", "  "))
        assertFalse(action.valid("East", "a\nb"))
        assertFalse(action.valid("Other", "one"))
        for (invalid in listOf(
            "null", "[]", form.replace("4102444800", "1"), form.replace("4102444800", "\"4102444800\""),
            form.replace("West", "East"), form.replace("East", " "), form.replace("East", "a".repeat(49)),
            form.replace("Stop", "a\\u202eb"), form.replace("When", ""), form.replace("\"East\"", "false"),
            form.replace("\"a\"", "\"../x\""), form.replace("\"East\",", ""),
            form.replace("\"East\"", "\"a\",\"b\",\"c\",\"d\",\"e\""),
            form.replace("}", ""","method":"plugin.other.chat_action.v1"}"""),
        )) assertNull(parse(invalid), invalid)
    }

    private val row = """{"label":"North","value":"7 min"}"""
    private fun result(view: String, text: String = "Next departures") = assertNotNull(
        Json.parseToJsonElement("""{"id":"a","revision":2,"text":"$text","view":$view,"final":true}""")
            .jsonObject.snapshot("routes", "a")
    )

    @Test
    fun labeledValuesKeepOrderAndLiteralContent() {
        val view = """{"v":1,"kind":"facts","rows":[$row,{"label":"West","value":"**12**"}]}"""
        assertEquals(listOf(PluginFact("North", "7 min"), PluginFact("West", "**12**")), result(view).facts)
        assertTrue(result(view, " ").facts.isEmpty())
    }

    @Test
    fun invalidViewLeavesOrdinaryResultIntact() {
        val view = """{"v":1,"kind":"facts","rows":[$row]}"""
        for (bad in listOf(
            "null", "[]", view.replace("1,", "\"1\","), view.replace("1,", "2,"),
            view.replace("facts", "button"), view.replace(row, ""), view.replace(row, "$row,null"),
            view.replace(row, List(9) { row }.joinToString()),
            view.replace("North", " ").replace("7 min", "a"), view.replace("\"7 min\"", "3"),
            view.replace("North", "a".repeat(49)), view.replace("7 min", "b".repeat(129)),
            view.replace("]}", """],"action":"send"}"""), view.replace(row, """$row,{"label":"a","value":"b","url":"x"}"""),
        )) {
            val snapshot = result(bad)
            assertTrue(snapshot.facts.isEmpty(), bad)
            assertEquals("Next departures", snapshot.text)
            assertTrue(snapshot.final)
        }
    }
}
