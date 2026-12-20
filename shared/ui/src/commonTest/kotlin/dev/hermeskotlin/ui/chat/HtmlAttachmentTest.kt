package dev.hermeskotlin.ui.chat

import dev.hermeskotlin.core.chat.extractReplyMedia
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class HtmlAttachmentTest {
    @Test
    fun onlyDeliveredGatewayHtmlOpens() {
        val (_, files) = extractReplyMedia("""
            MEDIA:/a.HTML
            MEDIA:https://example.org/page.html
            MEDIA://example.org/page.html
            MEDIA:/a.html.txt
            ::preview{file="/inline.html"}
            MEDIA:file:///b.htm
        """.trimIndent())
        assertEquals(listOf("/a.HTML", null, null, null, "/b.htm"), files.filterNot { it.preview }.map { htmlAttachment(it)?.path })
        assertNull(htmlAttachment(files.single { it.preview }))
    }

    @Test
    fun onlyFileUrisDecodeEscapesAndLocalAuthority() {
        fun path(source: String) = htmlAttachment(extractReplyMedia("MEDIA:$source").second.single())?.path
        assertNull(path("/data/html"))
        assertNull(path("/data/htm"))
        assertNull(path("file://other/data/report.html"))
        assertEquals("/data/a%20b.html", path("/data/a%20b.html"))
        assertEquals("/data/a b.html", path("file://localhost/data/a%20b.html"))
    }

    @Test
    fun checksBytesBeforeDecoding() {
        val page = "<p>é</p>".padEnd(2 * 1024 * 1024 - 1)
        assertEquals(page, assertIs<FileLoad.Ready>(attachmentHtml(page.encodeToByteArray())).text.text)
        assertEquals(FileLoad.Failed(FileProblem.TooLargeToPreview), attachmentHtml((page + "x").encodeToByteArray()))
        assertEquals(FileLoad.Failed(FileProblem.WidgetNotHtml), attachmentHtml(byteArrayOf(60, 0, 62)))
        assertEquals(FileLoad.Failed(FileProblem.HtmlEncoding), attachmentHtml(byteArrayOf(60, -61)))
        assertEquals(FileLoad.Failed(FileProblem.WidgetNotHtml), attachmentHtml(" \n".encodeToByteArray()))
    }
}
