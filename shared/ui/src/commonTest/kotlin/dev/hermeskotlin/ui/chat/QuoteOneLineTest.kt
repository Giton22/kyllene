package dev.hermeskotlin.ui.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The pure side of the reply quote: [quoteOneLine] and its [QUOTE_MAX] cut. */
class QuoteOneLineTest {
    @Test
    fun theQuoteTakenFromAReplyIsOneLineAndStopsAtTwoLines() {
        assertEquals("Done.", quoteOneLine("Done."))
        assertEquals("One Two.", quoteOneLine("\u2068One\n\n   Two.\u2069"))
        // A quoted `@` can't pull files in: the word joiner after it keeps the gateway from expanding it.
        assertEquals("see @\u2060file: log", quoteOneLine("see @file: log"))
        // Cut on a wide character: the pair stays whole rather than ending in a lone surrogate.
        assertEquals("x".repeat(159) + "…", quoteOneLine("x".repeat(159) + "🙂"))
        val quote = quoteOneLine("café ".repeat(80))
        assertTrue(quote.endsWith("…"), quote)
        assertTrue(quote.length <= QUOTE_MAX + 1, quote)
    }
}
