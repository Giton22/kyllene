package dev.hermeskotlin.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The theme prelude goes in the document's own head, and a page is never wrapped twice. */
class HtmlDocumentTest {

    private val theme = WidgetTheme("#111111", "#666666", "#0088ff", "#dddddd", "#ffffff", dark = false, fontSize = 14f)

    @Test
    fun thePreludeGoesFirstInTheHead() {
        val page = htmlDocument("<!doctype html><html><head lang=\"en\"><title>t</title></head><body>b</body></html>", theme)

        assertTrue(page.contains("<head lang=\"en\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"))
    }

    @Test
    fun aHeaderInTheBodyIsNotTheHead() {
        val page = htmlDocument("<div><header><h1>T</h1></header><p>x</p></div>", theme)

        assertTrue(page.contains("<header><h1>T</h1></header>"), "the header is left as it was")
        assertTrue(page.indexOf("viewport") < page.indexOf("<header>"), "the prelude is in the document head")
    }

    @Test
    fun aDocumentWithNoHeadGetsOneAfterItsHtmlTag() {
        val page = htmlDocument("<html lang=\"en\"><body><p>x</p></body></html>", theme)

        assertTrue(page.contains("<html lang=\"en\"><head>"), "the head follows the html tag")
        assertEquals(1, Regex("<html").findAll(page).count(), "the document is not wrapped again")
    }
}
