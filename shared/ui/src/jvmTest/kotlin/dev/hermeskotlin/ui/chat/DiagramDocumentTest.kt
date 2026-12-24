package dev.hermeskotlin.ui.chat

import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DiagramDocumentTest {
    @Test
    fun labelsRemainDataAndOnlyTheBundledScriptsAreAllowed() = runBlocking {
        val source = "graph LR\r\nA[\"</script><script>throw 1</script>☃\"]"
        val page = diagramDocument(source, dark = false)
        assertFalse(source in page)
        assertTrue("data-source=\"${Base64.encode(source.encodeToByteArray())}\"" in page)
        assertTrue("default-src 'none'" in page)
        val scripts = page.split("<script>").drop(1).map { it.substringBefore("</script>") }
        assertEquals(2, scripts.size)
        val hashes = scripts.map {
            val hash = MessageDigest.getInstance("SHA-256").digest(it.encodeToByteArray())
            "'sha256-${Base64.encode(hash)}'"
        }
        assertEquals(hashes.joinToString(" "), page.substringAfter("script-src ").substringBefore('"'))
    }
}
