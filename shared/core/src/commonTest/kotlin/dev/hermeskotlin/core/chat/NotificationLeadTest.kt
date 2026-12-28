package dev.hermeskotlin.core.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotificationLeadTest {
    @Test
    fun stripsPosixWindowsAndUriGeneratedImageEchoesWithoutCorruptingProseOrCode() {
        assertEquals(
            "Your image is ready.",
            stripGeneratedImageCacheEchoes("Your image is ready. /workspace/.hermes/cache/generated/images/cat.png"),
        )
        assertEquals(
            "Your image is ready.",
            stripGeneratedImageCacheEchoes("Your image is ready.\u00A0/workspace/.hermes/cache/generated/images/cat.png"),
        )
        assertEquals(
            "Your image is ready.",
            stripGeneratedImageCacheEchoes("Your image is ready. C:\\Users\\alice\\.hermes\\cache\\generated\\images\\cat.png"),
        )
        assertEquals(
            "Your image is ready.",
            stripGeneratedImageCacheEchoes("Your image is ready. file:///D:/work/.hermes/cache/generated/images/cat.png"),
        )
        assertEquals(
            "Your image is ready.",
            stripGeneratedImageCacheEchoes("Your image is ready. file:///workspace/.hermes/cache/generated/images/cat.png"),
        )
        assertEquals(
            "Your image is ready.",
            stripGeneratedImageCacheEchoes("Your image is ready. _/workspace/.hermes/cache/generated/images/cat.png_"),
        )
        assertEquals(
            "Your image is ready.",
            stripGeneratedImageCacheEchoes("Your image is ready. **/workspace/.hermes/cache/generated/images/cat.png**"),
        )
        assertEquals(
            "画像を生成しました：",
            stripGeneratedImageCacheEchoes("画像を生成しました：/workspace/.hermes/cache/generated/images/cat.png"),
        )
        assertEquals(
            "Run `ls` to inspect it.",
            stripGeneratedImageCacheEchoes("Run `ls /workspace/.hermes/cache/generated/images/cat.png` to inspect it."),
        )
        assertEquals(
            "See [my cat].",
            stripGeneratedImageCacheEchoes("See [my cat](/workspace/.hermes/cache/generated/images/cat.png)."),
        )
        assertEquals(
            "Cleared /root/.hermes/cache/generated/images/ today.",
            stripGeneratedImageCacheEchoes("Cleared /root/.hermes/cache/generated/images/ today."),
        )
        assertEquals(
            "Fixed /root/.hermes/cache/generated/images/cleanup.py today.",
            stripGeneratedImageCacheEchoes("Fixed /root/.hermes/cache/generated/images/cleanup.py today."),
        )
        assertTrue(isBlankAfterEchoRemoval(stripGeneratedImageCacheEchoes("- /workspace/.hermes/cache/generated/images/cat.png")))
        assertTrue(isBlankAfterEchoRemoval(stripGeneratedImageCacheEchoes("> /workspace/.hermes/cache/generated/images/cat.png")))
        assertTrue(isBlankAfterEchoRemoval(stripGeneratedImageCacheEchoes("> 1. /workspace/.hermes/cache/generated/images/cat.png")))
        assertTrue(isBlankAfterEchoRemoval(stripGeneratedImageCacheEchoes("- 1. /workspace/.hermes/cache/generated/images/cat.png")))
        assertFalse(isBlankAfterEchoRemoval("Your image is ready."))
        assertFalse(isBlankAfterEchoRemoval("\uD83C\uDFA8"))
    }

    @Test
    fun findsResultAcrossFencesHeadingsListsTablesPathsUrlsCjkAndClosingOffers() {
        val start = "Checking. " + "work ".repeat(45) + "\n\n"
        assertNull(findReplyLead("$start" + "work ".repeat(40) + "\u2026", 200))
        assertEquals("All 12 tests passed.", findReplyLead("$start- ```bash\n  pytest\n  ```\n\nAll 12 tests passed.", 200))
        assertEquals("All 12 tests passed.", findReplyLead("${start}Fixed `<!-- note -->` and ```foo```.\n\nAll 12 tests passed.", 200))
        assertEquals("The build passed.", findReplyLead("$start```git status``` shows a clean tree.\n\nThe build passed.", 200))
        assertEquals("The build passed.", findReplyLead("${start}The build passed.\n\n```markdown\n> ```\n> internal_debug_line()\n> ```\n```", 200))
        assertEquals("The build passed.", findReplyLead("${start}The build passed.\n\n> ```markdown\n> > ```\n> > internal_debug_line()\n> > ```\n> ```", 200))
        assertEquals("The dev server is running.", findReplyLead("${start}The dev server is running.\n\nhttp://localhost:8080", 200))
        assertEquals("Fixed the crash.", findReplyLead("${start}Fixed the crash.\n\nsrc/Main.kt:42", 200))
        assertEquals("See the docs above.", findReplyLead("${start}See the docs above.\n\nhttps://en.wikipedia.org/wiki/C_(programming_language)", 200))
        assertEquals("All 12 tests passed.", findReplyLead("$start## Summary\nAll 12 tests passed.", 200))
        assertEquals("All 12 tests passed.", findReplyLead("${start}All 12 tests passed.\n\n| Metric | Value |\n| --- | --- |\n| Latency | 12ms |", 200))
        assertEquals("Fixed three issues:", findReplyLead("${start}Fixed three issues:\n\n- Updated foo.kt\n- Updated bar.kt", 200))
        assertEquals("All 12 tests passed.", findReplyLead("${start}All 12 tests passed.\n\n**Thanks!**", 200))
        assertEquals("All 12 tests passed.", findReplyLead("${start}All 12 tests passed.\n\nLet me know if you want me to open a PR.", 200))
        assertEquals("src/mainのビルドが失敗しました。", findReplyLead("${start}src/mainのビルドが失敗しました。", 200))
        assertEquals("確認/修正が完了しました。", findReplyLead("${start}確認/修正が完了しました。", 200))
        assertEquals("修正しました。\u3000src/main", findReplyLead("${start}修正しました。\u3000src/main", 200))
    }

    @Test
    fun staysLinearOnVeryLongSlashFreeLinesAndLargeEchoProbes() {
        val longRun = "a".repeat(50_000)
        assertEquals("$longRun .hermes", stripGeneratedImageCacheEchoes("$longRun .hermes"))
        assertEquals(" ".repeat(50_000) + ".hermes", stripGeneratedImageCacheEchoes(" ".repeat(50_000) + ".hermes"))
        assertEquals("a".repeat(200), findReplyLead("Opening " + "x".repeat(250) + "\n\n" + longRun, 200))
    }
}
