package dev.hermeskotlin.core.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GenUiRowsTest {
    private val board = """[{"type":"list","items":[{"title":"PR","url":"https://github.com/org/repo/pull/16"}]},
        {"type":"link","text":"Read","url":"https://example.com/a"},
        {"type":"button","label":"Status","run":"Show status"}]"""
    private fun rows(data: String, page: String = data, state: String = "{}") = genUiRows(
        Json.parseToJsonElement("""{"stored":$data,"blocks":$data}""").jsonObject,
        GenUiPage.Ready("""<script id="hb-standalone-data" type="application/json">$page</script>
            <script id="hb-standalone-state" type="application/json">{"boardVersion":1,"current":true,"state":$state}</script>"""),
    )

    @Test
    fun realDestinationsStayAttachedToTheirLabels() {
        assertEquals(listOf(
            GenUiRow("PR", url = "https://github.com/org/repo/pull/16"),
            GenUiRow("Read", url = "https://example.com/a"),
            GenUiRow("Status", prompt = "Show status"),
        ), rows(board))
    }

    @Test
    fun mismatchedProfileSnapshotAndUnrecognizedLayoutsUseTheSandbox() {
        assertNull(rows(board, board.replace("Show status", "Other")))
        assertNull(rows(board, "null"))
        assertNull(rows("""[{"type":"chart"}]"""))
    }

    @Test
    fun rejectedLinksAndCommandsCannotActOrDisableNeighbors() {
        for (url in listOf("http://example.com", "javascript:alert(1)", "file:///tmp/a", "https://127.0.0.1",
            "https://localhost", "https://user@example.com", "https://example.com\\\\@localhost")) {
            val items = requireNotNull(rows(board.replace("https://example.com/a", url)))
            assertEquals(GenUiRow("Read"), items[1])
            assertEquals("Show status", items[2].prompt)
        }
        for (prompt in listOf("/reset", " !shell", "@file:path", "look @diff", "\\u200b/reset", "line\\n/stop")) {
            assertEquals(GenUiRow("Status"), requireNotNull(rows(board.replace("Show status", prompt))).last())
        }
    }

    @Test
    fun onlyDocumentedFieldsCanDeclareATarget() {
        val extra = board.replace("""PR"""", """PR","message":"Prompt"""")
        assertNull(requireNotNull(rows(extra)).first().prompt)
        val misplaced = board.replace(""""url":"https://github""", """"href":"https://github""")
        assertNull(requireNotNull(rows(misplaced)).first().url)
    }

    @Test
    fun dashboardNeighborsAndListAliasesKeepTheirOrder() {
        val mixed = """[{"type":"kpis","items":[{"label":"Open","value":2}]},
            {"type":"list","rows":["Today",{"name":"Review","url":"https://example.com/pr"}]},
            {"type":"flip","cards":[{"front":"\u003cscript>Q","back":"A"}]},
            {"type":"button","label":"Send","run":"Details"}]"""
        val result = requireNotNull(rows(mixed))
        assertTrue(result.first().sandbox!!.contains("kpis"))
        assertTrue(result[3].sandbox!!.contains("flip"))
        assertTrue("<script>Q" !in result[3].sandbox!!)
        assertTrue("https://example.com/pr" !in result[3].sandbox!!)
        assertEquals("Today", result[1].label)
        assertEquals("https://example.com/pr", result[2].url)
        assertEquals("Details", result[4].prompt)
    }

    @Test
    fun rawTargetsAndExactTypesMatchTheReaderBeforeFiltering() {
        val data = """[{"type":"link","text":"A","url":" https://wrong.org","href":"https://right.org"},
            {"type":"link","text":"B","url":"https://wrong.org ","href":"https://right.org"},
            {"type":" button ","label":"C","run":"Wrong"},
            {"type":"list","items":[{"title":"D","url":" https://wrong.org"}]},
            {"type":"link","text":"E","url":"https://localhost","href":"https://wrong.org"},
            {"type":"link","text":"F","url":"https://first.org","href":"https://wrong.org"}]"""
        val result = requireNotNull(rows(data))
        assertEquals(listOf("https://right.org", "https://first.org"), result.mapNotNull { it.url })
        assertEquals(emptyList(), result.mapNotNull { it.prompt })
    }

    @Test
    fun savedChecklistPositionsRequireTheIntactPage() {
        val mixed = """[{"type":"checklist","items":["Task A"]},
            {"type":"list","items":[{"title":"Pull request","url":"https://example.com/pr/16"}]},
            {"type":"checklist","items":["Task B"]}]"""
        assertEquals("https://example.com/pr/16", requireNotNull(rows(mixed))[1].url)
        assertNull(rows(mixed, state = """{"0":[0],"2":[]}"""))
    }
}
