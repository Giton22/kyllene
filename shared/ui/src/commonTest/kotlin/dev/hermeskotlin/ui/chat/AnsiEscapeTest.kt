package dev.hermeskotlin.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals

class AnsiEscapeTest {

    @Test
    fun stripsColoursAroundDiffLines() {
        val diff = "\u001B[1mdiff --git a/a.kt b/a.kt\u001B[m\n" +
            "\u001B[31m-old\u001B[m\n" +
            "\u001B[32m+new\u001B[m"
        assertEquals("diff --git a/a.kt b/a.kt\n-old\n+new", stripAnsiEscapes(diff))
    }

    @Test
    fun stripsCursorMovesAndLongFormColours() {
        assertEquals("ab", stripAnsiEscapes("\u001B[2K\u001B[38;5;208ma\u001B[0mb"))
        assertEquals("ok", stripAnsiEscapes("\u001B[38:2:255:0:0mok\u001B[39m"))
    }

    @Test
    fun stripsOscHyperlinksAndTitles() {
        assertEquals("link", stripAnsiEscapes("\u001B]8;;https://example.com\u001B\\link\u001B]8;;\u001B\\"))
        assertEquals("after", stripAnsiEscapes("\u001B]0;title\u0007after"))
    }

    @Test
    fun leavesTextWithoutEscapesUnchanged() {
        val text = " 1 file changed, 2 insertions(+), 1 deletion(-)\n+- and a literal [0m"
        assertEquals(text, stripAnsiEscapes(text))
    }

    @Test
    fun keepsOtherControlCharactersAndNewlines() {
        assertEquals("a\tb\nc", stripAnsiEscapes("a\tb\u001B[0m\nc"))
    }
}
