package dev.hermeskotlin.core.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class SpeechTest {

    @Test
    fun repliesSoundLikeProseNotMarkup() {
        val reply = """
            ## Result
            Run `ls -la` in the [docs](https://example.com/docs):
            ```
            ls -la
            ```
            - **One** thing 🎉
            | Model | Price |
            |-------|-------|
            | a | b |
            See MEDIA:/tmp/report.pdf. Done.
        """.trimIndent()
        assertEquals("Result Run ls -la in the docs. One thing See. Done.", speakableText(reply))
    }

    @Test
    fun readAloudLeavesOutWhatTheReplyShowsAsFilesAndPictures() {
        val reply = """
            Here's the chart: ![chart](/opt/data/out/chart.png)
            ::preview{file="/opt/data/out/report.html"}
            The report is at file:///opt/data/out/report.pdf and MEDIA:/opt/data/out/report.pdf as well.
        """.trimIndent()
        assertEquals("Here's the chart. The report is at and as well.", readAloudText(reply))
    }

    @Test
    fun aTableIsReadRowByRow() {
        val two = """
            Which one:

            | Language | Reach for it when |
            |---|---|
            | **Go** | You want a simple service |
            | `Rust` | You need speed. |
            Pick one.
        """.trimIndent()
        assertEquals("Which one. Go: You want a simple service. Rust: You need speed. Pick one.", readAloudText(two))
        val three = """
            | Plan | Price | Seats | File |
            |:--|--:|---|---|
            | Basic | ${'$'}5 | 1 \| 2 | docs/basic.md |
            | Team | | 10 | |
            | | ${'$'}9 | | |
        """.trimIndent()
        assertEquals("Basic. Price: ${'$'}5. Seats: 1 2. Team. Seats: 10. Price: ${'$'}9.", readAloudText(three))
        // A row with more cells than the header, as an unescaped pipe in a command makes.
        val extra = """
            | Item | Command |
            |---|---|
            | List | `ls | sort` |
            | Go | Start simply | now | |
            | Bare |
        """.trimIndent()
        assertEquals("List. Command: ls. sort. Go. Command: Start simply. now. Bare.", readAloudText(extra))
        // An address ends with its cell, also when no space does.
        val tight = "|Site|Status|\n|---|---|\n|https://example.org|Not supported|\n|Basic https://example.org/a|Down|"
        assertEquals("Status: Not supported. Basic: Down.", readAloudText(tight))
        assertEquals(readAloudText(tight), readAloudText(tight.replace("|", " | ")))
        val bare = "Site|Allowed|Note\n---|---|---\nhttps://example.org|No|Yes\ndocs/a.md | No | Yes"
        assertEquals("Allowed: No. Note: Yes. Allowed: No. Note: Yes.", readAloudText(bare))
        // One in a code block is code.
        assertEquals("Done.", readAloudText("```\n| a | b |\n|---|---|\n| c | d |\n```\nDone."))
        assertEquals("One: a.", readAloudText("| x | y |\r\n|---|---|\r\n| One | a |\r\n"))
    }

    @Test
    fun aTableWithoutPipesAtItsEdgesIsReadRowByRowToo() {
        val table = """
            Pick by need
            Tool | When | Note
            :-- | --- | --:
            Go | Start simply |
            Rust | Speed matters | `a \| b`

            Either | or.
        """.trimIndent()
        assertEquals(
            "Pick by need. Go. When: Start simply. Rust. When: Speed matters. Note: a b. Either or.",
            readAloudText(table),
        )
        // A line under a sentence with a pipe is a rule, not a table's.
        assertEquals("Yes no. More.", readAloudText("Yes | no\n\n---\nMore."))
    }

    @Test
    fun aCodeBlockBetweenTildesIsLeftOut() {
        assertEquals("Run it. Done.", readAloudText("Run it.\n~~~python\nprint(42)\n```\n~~~\nDone."))
        assertEquals("Run it. Done.", readAloudText("Run it.\r\n~~~~\r\n~~~\r\nls\r\n~~~~\r\nDone.\r\n"))
        assertEquals("Run it. Done.", readAloudText("Run it.\n```\n~~~\n```\nDone."))
        assertEquals("Run it. Done.", readAloudText("Run it.\n- ~~~py\n  print(42)\n  ~~~\nDone."))
        assertEquals("Still writing.", readAloudText("Still writing:\n~~~\nls"))
        assertEquals("It was slow, now fast.", readAloudText("It was ~~slow~~, now ~~~fast~~~."))
    }

    @Test
    fun headingsAndListItemsEndInAPauseAndWrappedLinesDoNot() {
        val reply = """
            ## Why they built it
            Kit was building
            with agents.

            - **Fast** rechecks
            - No collector
              at all
            1. First ✅
            2. Second?

            ---
            **Bold end.**
            Last line
        """.trimIndent()
        assertEquals(
            "Why they built it. Kit was building with agents. Fast rechecks. No collector at all. 1. First. 2. Second? Bold end. Last line.",
            readAloudText(reply),
        )
        assertEquals("好的。", readAloudText("好的。"))
    }

    @Test
    fun pathsAndAddressesAreLeftOutAndWordsWithASlashAreNot() {
        assertEquals("I changed and. Done.", readAloudText("I changed `src/ui/Chat.kt` and docs/notes.md:12-14. Done."))
        assertEquals("It's in, see.", readAloudText("It's in ~/.config/app/, see /etc/app/conf.d/x."))
        assertEquals("Look at now.", readAloudText("Look at example.com/docs/a?b=1 now."))
        assertEquals("Open here.", readAloudText("Open C:\\Users\\me\\a.txt here."))
        assertEquals("The folder is new.", readAloudText("The folder tools/voice/ is new."))
        for (alone in listOf("~/notes", "`~/.bashrc`", "**./run.sh**", "www.example.org", "example.co.uk/guide", "`/etc/hosts`.", "src/main.c")) {
            assertEquals("", readAloudText(alone), alone)
        }
        assertEquals("See the guide. First. Next.", readAloudText("See [the guide](https://example.org/a_b).\n- First https://example.org\n- Next"))
        val words = "Use and/or 24/7, read/write, Go/Rust/Zig, Node.js/Express, 9 a.m./p.m., 1/2.5 and more at example.com with /compress."
        assertEquals(words, readAloudText(words))
    }

    /** The words are worked out for every finished reply as it's shown, so no text may break it or hold it up. */
    @Test
    fun endlessTextIsNoTrouble() {
        val columns = 5000
        assertEquals("1: 2.", readAloudText("a|b\n" + "- | ".repeat(columns) + "-\n1|2"))
        for (text in listOf("x/", "文/", "a.", "a/b.c", "~/", ":1", "www.")) readAloudText(text.repeat(columns) + "end")
        val rule = "|---".repeat(columns) + "|"
        for (text in listOf(rule, "`$rule`", "- $rule", "**$rule**", "> $rule")) assertEquals("", readAloudText(text))
        // A column's name is said in every row, unless it's a paragraph.
        val rows = 500
        val said = readAloudText("a|" + "word ".repeat(1000) + "|c\n-|-|-\n" + "1|2|3\n".repeat(rows))
        assertEquals(List(rows) { "1. 2. c: 3." }.joinToString(" "), said)
    }

    @Test
    fun aReplyOfOnlyCodeOrPicturesHasNothingToReadAloud() {
        assertEquals("", readAloudText("```kotlin\nfun main() = println(\"hi\")\n```"))
        assertEquals("", readAloudText("![plot](/tmp/plot.png)"))
        assertEquals("Done.", readAloudText("Done.\n```\nls\n```"))
        // Punctuation alone gives the gateway no words to say.
        assertEquals("", readAloudText("…"))
        assertEquals("", readAloudText("?! 😅"))
        assertEquals("3.", readAloudText("3."))
    }

    @Test
    fun theFirstChunkIsShortSoSpeechStartsSoon() {
        val text = "First sentence here. " + "Another one follows with more words in it. ".repeat(12)
        val chunks = speechChunks(text, maxChars = 200, firstChars = 60)
        assertEquals("First sentence here.", chunks.first())
        assertTrue(chunks.drop(1).all { it.length <= 200 })
        assertEquals(text.trim(), chunks.joinToString(" "))
    }

    @Test
    fun laterPiecesGrowSoALongReplyTakesFewerRequests() {
        val text = "Short opener here. " + "This sentence carries about fifty characters, yes. ".repeat(34)
        val chunks = speechChunks(text)
        assertTrue(chunks[0].length <= 160)
        chunks.zipWithNext { before, piece -> assertTrue(piece.length <= maxOf(160, before.length * 3), "${before.length} then ${piece.length}") }
        assertEquals(4, chunks.size, "a ${text.length}-char reply")
        assertEquals(text.trim(), chunks.joinToString(" "))
    }

    @Test
    fun aShortFirstPieceKeepsTheSecondOneShort() {
        // A first sentence just under 100 chars makes a short first piece. The second piece grows from it, not from the
        // 160 limit, so it's ready by the time the first one has been said.
        val text = "The backup started on time and finished cleanly, with every folder copied and nothing skipped. " +
            "Each folder was checked twice, and the logs showed no warnings at any point in the run. ".repeat(20)
        val chunks = speechChunks(text)
        assertTrue(chunks[0].length < 100)
        assertTrue(chunks[1].length <= chunks[0].length * 3, "second piece ${chunks[1].length}")
        assertEquals(text.trim(), chunks.joinToString(" "))
    }

    @Test
    fun piecesNeverPassTheCap() {
        val text = "Opener. " + "Every one of these sentences is the same length. ".repeat(200)
        val chunks = speechChunks(text)
        assertTrue(chunks.drop(3).isNotEmpty() && chunks.all { it.length <= 1200 })
        assertEquals(text.trim(), chunks.joinToString(" "))
    }

    /** A list with no full stops is one long "sentence": it's cut at its spaces, so speech still starts soon. */
    @Test
    fun aLongSentenceIsCutAtItsSpaces() {
        val list = (1..400).joinToString("\n") { "- item number $it on the list" }
        val chunks = speechChunks(list)
        assertTrue(chunks.first().length <= 160, "first piece ${chunks.first().length}")
        assertTrue(chunks.all { it.length <= 1200 })
        chunks.zipWithNext { before, piece -> assertTrue(piece.length <= maxOf(160, before.length * 3), "${before.length} then ${piece.length}") }
        assertEquals(list.split(Regex("""\s+""")).joinToString(" "), chunks.joinToString(" "))

        // A short opener and then a long sentence: the long one doesn't make the second piece too long to be ready.
        val opened = speechChunks("Hi. " + "word ".repeat(180).trim())
        assertTrue(opened.first().startsWith("Hi. word") && opened.first().length <= 160, opened.map { it.length }.toString())
        assertTrue(opened[1].length <= opened[0].length * 3, opened.map { it.length }.toString())

        // A long sentence that ends a short piece is judged against the next piece's limit, not the old one's.
        val text = "a ".repeat(74) + "a. " + "b ".repeat(49) + "b. " + "c ".repeat(199) + "c."
        val grown = speechChunks(text)
        grown.zipWithNext { before, piece -> assertTrue(piece.length <= maxOf(160, before.length * 3), grown.map { it.length }.toString()) }
        assertEquals(text, grown.joinToString(" "))

        // Only a single word longer than the limit stays whole.
        val word = "x".repeat(2500)
        assertEquals(listOf("Read", word), speechChunks("Read $word", maxChars = 2000, firstChars = 4))
    }

    /**
     * A long run of punctuation that is not a sentence end (`!!!` stuck to the next word) is examined once, not
     * rescanned from each of its characters: the whole reply still comes back as one piece with every character
     * kept, and the generous wall-clock bound below fails the quadratic scan (seconds at 64k) without being tight.
     */
    @Test
    fun aLongRejectedPunctuationRunIsScannedOnceAndKeptWhole() {
        val text = "a" + "!".repeat(64_000) + "b"
        val started = TimeSource.Monotonic.markNow()
        val chunks = speechChunks(text)
        val elapsed = started.elapsedNow()
        assertEquals(listOf(text), chunks)
        assertTrue(elapsed < 3.seconds, "a 64,000-character punctuation run took $elapsed")
    }

    /** Runs of mixed terminators and closers next to digits keep their text, whether or not they end a sentence. */
    @Test
    fun longRejectedRunsBesideDigitsAndClosersKeepTheirText() {
        val run = "?!\")]".repeat(4_000)
        // Not a sentence end: the run stays inside the word it is stuck to, which the long-word exception keeps
        // whole, and the surrounding words and numbers are untouched.
        val attached = "Count 4${run}6 and 2.0.1 too."
        assertEquals(listOf("Count", "4${run}6", "and 2.0.1 too."), speechChunks(attached))
        assertEquals(attached, speechChunks(attached).joinToString(" "))
        // A sentence end: the run closes a sentence, and the next one still splits normally at a matching cap.
        val split = "Wait$run Next at 4.6."
        assertEquals(listOf("Wait$run", "Next at 4.6."), speechChunks(split, maxChars = 16_005, firstChars = 16_005))
        assertEquals(split, speechChunks(split).joinToString(" "))
        // The decimal point itself inside a rejected run is not a sentence end either.
        val decimalRun = "9.${"!".repeat(20_000)}5"
        assertEquals(listOf(decimalRun), speechChunks(decimalRun))
    }

    /**
     * A full stop inside a number is not the end of a sentence: read aloud must say "four point six", not
     * "four. Six".
     */
    @Test
    fun aDecimalIsNotASentenceEnd() {
        assertEquals(listOf("The speed is 4.6 now."), speechChunks("The speed is 4.6 now."))
        assertEquals(listOf("Speed 1.0× and 1.2× are fine."), speechChunks("Speed 1.0× and 1.2× are fine."))
    }

    @Test
    fun aDottedVersionIsNotThreeSentences() {
        assertEquals(listOf("Version 2.0.1 released."), speechChunks("Version 2.0.1 released."))
        assertEquals(
            listOf("Model 2.0.1 stays loaded.", "Next sentence here."),
            speechChunks("Model 2.0.1 stays loaded. Next sentence here.", maxChars = 30, firstChars = 30),
        )
    }

    @Test
    fun quotedAndExclaimedSentencesStillEndWhereTheyShould() {
        val text = "He asked \"Why?\" She said \"Fine!\" Then left."
        // A tiny piece size keeps one sentence per piece, so this checks the split itself.
        assertEquals(
            listOf("He asked \"Why?\"", "She said \"Fine!\"", "Then left."),
            speechChunks(text, maxChars = 20, firstChars = 20),
        )
        assertEquals(text, speechChunks(text).joinToString(" "))
    }

    /**
     * Curly quotes, guillemets and corner brackets close a sentence like straight ones, so the sentences after them
     * still split. Each case is one the cut at spaces would get wrong: without the closer, the next short word joins
     * the first piece.
     */
    @Test
    fun typographicClosersStillEndTheSentence() {
        val text = "He said “Stop.” Then he left."
        assertEquals(listOf("He said “Stop.”", "Then he left."), speechChunks(text, maxChars = 20, firstChars = 20))
        assertEquals(text, speechChunks(text).joinToString(" "))
        assertEquals(listOf("She asked «Why?»", "No one knew."), speechChunks("She asked «Why?» No one knew.", maxChars = 20, firstChars = 20))
        assertEquals(listOf("He said ‘Go.’", "So we did go."), speechChunks("He said ‘Go.’ So we did go.", maxChars = 20, firstChars = 20))
        assertEquals(listOf("他说「好。」", "我们走吧。"), speechChunks("他说「好。」我们走吧。", maxChars = 6, firstChars = 6))
    }

    /**
     * Chinese and Japanese put no space after a sentence. A long reply in them is still cut at its stops, so the first
     * piece is short and none passes the cap: there are no spaces to cut it at otherwise.
     */
    @Test
    fun aReplyWithoutSpacesIsCutAtItsOwnStops() {
        assertEquals(
            listOf("第一句话。", "第二句话！", "第三句话？"),
            speechChunks("第一句话。第二句话！第三句话？", maxChars = 5, firstChars = 5),
        )
        // A plain `.`, `!` or `?` with a Chinese character right after it ends a sentence too, as it always did.
        assertEquals(listOf("真的吗?", "是的.", "好"), speechChunks("真的吗?是的.好", maxChars = 4, firstChars = 4))
        val text = "这是一个用来测试的中文句子。".repeat(150)
        val chunks = speechChunks(text)
        assertTrue(chunks.first().length <= 160, "first piece ${chunks.first().length}")
        assertTrue(chunks.all { it.length <= 1200 }, chunks.map { it.length }.toString())
        assertEquals(text, chunks.joinToString("").replace(" ", ""))
    }

    @Test
    fun arabicAndDevanagariStopsEndASentence() {
        assertEquals(
            listOf("هل أنت هنا؟", "نعم، أنا هنا الآن."),
            speechChunks("هل أنت هنا؟ نعم، أنا هنا الآن.", maxChars = 20, firstChars = 20),
        )
        assertEquals(
            listOf("यह पहला वाक्य है।", "यह दूसरा है।"),
            speechChunks("यह पहला वाक्य है। यह दूसरा है।", maxChars = 20, firstChars = 20),
        )
    }

    /** Punctuation alone is never a piece: the gateway has no words for it, and one it can't voice ends the reading. */
    @Test
    fun punctuationIsNeverAPieceOfItsOwn() {
        assertEquals(emptyList<String>(), speechChunks(""))
        assertEquals(emptyList<String>(), speechChunks("..."))
        assertEquals(emptyList<String>(), speechChunks("?! !"))
        // A leading `...` before a 157-character sentence would otherwise be a first piece of its own. It doesn't fit
        // in front of the sentence without making the first piece longer than 160, so it's left out.
        val sentence = "x".repeat(152) + " end."
        assertEquals(listOf(sentence), speechChunks("... $sentence"))
        // A `!` that would take the full first piece past its cap is left out too.
        assertEquals(listOf("Fine then!"), speechChunks("Fine then! !", maxChars = 10, firstChars = 10))
        // One that fits goes with the piece before it.
        assertEquals(
            listOf("Fine then!", "Good stuff is coming here now! !"),
            speechChunks("Fine then! Good stuff is coming here now! !", maxChars = 100, firstChars = 10),
        )
    }

    /** Joining punctuation to a piece never takes it past its cap, however much of it there is. */
    @Test
    fun punctuationNeverTakesAPiecePastItsCap() {
        val chunks = speechChunks("Hi. " + ". ".repeat(5000), maxChars = 400)
        assertEquals(1, chunks.size, chunks.map { it.length }.toString())
        assertTrue(chunks.single().startsWith("Hi.") && chunks.single().length <= 160, "piece ${chunks.single().length}")
    }

    /** Letters past U+FFFF are two surrogates in a String, neither a letter alone: they still have words to say. */
    @Test
    fun lettersPastTheBasicPlaneAreWordsToSay() {
        assertEquals(listOf("𝐃𝐨𝐧𝐞."), speechChunks("𝐃𝐨𝐧𝐞."))
        assertEquals(listOf("𠀀𠀁。"), speechChunks("𠀀𠀁。"))
        assertEquals("𝐃𝐨𝐧𝐞.", readAloudText("𝐃𝐨𝐧𝐞."))
    }

    @Test
    fun symbolsPastTheBasicPlaneAreNotWordsToSay() {
        // England's flag: the black flag is stripped as an emoji, its invisible tag characters are left.
        assertEquals("", readAloudText("🏴󠁧󠁢󠁥󠁮󠁧󠁿!"))
        // A musical symbol (U+1D11E).
        assertEquals(emptyList(), speechChunks("𝄞"))
        assertTrue(hasWordsToSay("Hi 𝄞"))
    }

    @Test
    fun aNewlineInsideASentenceDoesNotCutIt() {
        assertEquals(listOf("First line\nstill the same sentence."), speechChunks("First line\nstill the same sentence."))
    }

    @Test
    fun paragraphsKeepTheirTextWithTheDecimalIntact() {
        val text = "One paragraph line.\n\nSecond one at 4.6 speed."
        assertEquals(
            listOf("One paragraph line.", "Second one at 4.6 speed."),
            speechChunks(text, maxChars = 200, firstChars = 20),
        )
        assertEquals("One paragraph line. Second one at 4.6 speed.", speechChunks(text).joinToString(" "))
    }

    /** Numbers stay whole without costing the growing pieces: the same caps and growth as before still hold. */
    @Test
    fun numbersStayWholeWhileLaterPiecesStillGrow() {
        val text = "Build 2.0.1 runs at 4.6 and 1.2× the old rate. " +
            "This sentence carries about seventy characters, and 4.6 stays whole in it. ".repeat(12)
        val chunks = speechChunks(text)
        assertTrue(chunks.first().length <= 160, "first piece ${chunks.first().length}")
        chunks.zipWithNext { before, piece -> assertTrue(piece.length <= maxOf(160, before.length * 3), "${before.length} then ${piece.length}") }
        assertTrue(chunks.all { it.length <= 1200 })
        assertTrue(chunks.none { "4. 6" in it || "2. 0" in it || "1. 2" in it }, "a number was split: $chunks")
        assertEquals(text.trim(), chunks.joinToString(" "))
    }

    /** Feeds [levels] as 20 ms frames; the time the recording would end, or null if it wouldn't. */
    private fun endsAt(levels: List<Float>, activity: VoiceActivity = VoiceActivity()): Long? {
        val detector = EndOfSpeech(activity)
        levels.forEachIndexed { i, level -> if (detector.onFrame(level, (i + 1) * 20L)) return (i + 1) * 20L }
        return null
    }

    private fun frames(level: Float, ms: Long) = List((ms / 20).toInt()) { level }

    @Test
    fun aPauseAfterSpeechEndsTheRecordingInAQuietRoom() {
        val end = endsAt(frames(0.01f, 1_000) + frames(0.4f, 1_500) + frames(0.01f, 3_000))
        // Speech stops at 2.5 s; the first quiet frame (2.52 s) starts the 1.25 s pause.
        assertEquals(3_780L, end)
    }

    @Test
    fun anUnboostedPhoneMicStillCountsSoftSpeech() {
        // A phone's raw mic: speech near 0.05 over a 0.005 room never reached Desktop's fixed 0.075.
        val end = endsAt(frames(0.005f, 1_000) + frames(0.05f, 1_500) + frames(0.006f, 3_000))
        assertEquals(3_780L, end)
    }

    @Test
    fun aNoisyRoomStillFindsTheEndOfSpeech() {
        // Background hum above Desktop's fixed level would never count as quiet without the noise floor.
        val noisy = frames(0.12f, 1_000) + frames(0.6f, 1_500) + frames(0.13f, 3_000)
        val end = endsAt(noisy)
        assertTrue(end != null && end in 3_700L..4_000L, "ended at $end")
    }

    /** #185: road noise or a fan pokes above the quiet bar now and then; each blip used to start the pause over. */
    @Test
    fun briefNoiseAboveQuietDoesntHoldTheRecordingOpen() {
        // A noisy room (0.1); after speech, 100 ms blips half way to speech every 400 ms, never quiet for 1.25 s.
        val blips = List(15) { frames(0.1f, 300) + frames(0.2f, 100) }.flatten()
        val end = endsAt(frames(0.1f, 1_000) + frames(0.6f, 1_500) + blips)
        // Speech stops at 2.5 s: the pause runs on through the blips.
        assertTrue(end != null && end in 3_700L..4_000L, "ended at $end")
    }

    @Test
    fun knocksUpToSpeechDontHoldItOpenEither() {
        // A bump or a click as loud as speech, 40 ms, every 340 ms: shorter than any syllable.
        val knocks = List(15) { frames(0.1f, 300) + frames(0.6f, 40) }.flatten()
        val end = endsAt(frames(0.1f, 1_000) + frames(0.6f, 1_500) + knocks)
        assertTrue(end != null && end in 3_700L..4_000L, "ended at $end")
    }

    @Test
    fun softTalkJustAboveQuietStillHoldsIt() {
        // Trailing off: half a second of soft words, short of the speech bar but above quiet.
        val end = endsAt(frames(0.1f, 1_000) + frames(0.6f, 1_500) + frames(0.38f, 500) + frames(0.1f, 3_000))
        // The pause starts about when the soft words end (3.0 s), not at the end of the loud ones.
        assertTrue(end != null && end in 4_100L..4_300L, "ended at $end")
    }

    @Test
    fun clippedSyllablesWithGapsStillHoldIt() {
        // "It's a, uh, to the…": 100 ms syllables, each followed by 100 ms back at the noise, for 2.4 s.
        val syllables = List(12) { frames(0.6f, 100) + frames(0.1f, 100) }.flatten()
        val end = endsAt(frames(0.1f, 1_000) + syllables + frames(0.1f, 3_000))
        // The last syllable ends at 3.3 s; the recording runs until the whole pause after it.
        assertTrue(end != null && end in 4_500L..4_700L, "ended at $end")
    }

    @Test
    fun hummingAlongDoesNotCountAsSpeech() {
        // Steady noise alone never starts a turn; the idle limit ends the recording without speech.
        val detector = EndOfSpeech(VoiceActivity(idleMs = 2_000))
        var ended = 0L
        for (i in 1..200) {
            if (detector.onFrame(0.15f, i * 20L)) {
                ended = i * 20L
                break
            }
        }
        assertEquals(2_000L, ended)
        assertFalse(detector.heardSpeech)
    }

    @Test
    fun onlyAWholeStopUtteranceEndsTheChat() {
        assertTrue(isVoiceStopCommand("Stop."))
        assertTrue(isVoiceStopCommand("Hey Hermes, never mind!"))
        assertTrue(isVoiceStopCommand("okay goodbye"))
        assertFalse(isVoiceStopCommand("stop the docker container"))
        assertFalse(isVoiceStopCommand("how do I cancel a job"))
    }
}
