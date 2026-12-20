package dev.hermeskotlin.desktop

import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.ClarifyQuestion
import dev.hermeskotlin.core.chat.GeneratedImage
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.settings.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopNotifierTest {

    private val prefs = AppSettings(notifyRequests = true, notifyReplies = true)
    private val question = InputRequest.Clarify("q1", listOf(ClarifyQuestion(null, "Which branch?\nmore")))

    /** Each line its own marker, so a test sees which one a notice chose, whatever the language. */
    private val words = NoticeWords(
        replyFailed = "<failed>",
        replied = "<replied>",
        replyIn = "<reply in>",
        approval = "<approval>",
        question = "<question>",
        needsYou = "<needs you>",
    )

    private fun running(title: String? = "Release") = ChatState(title = title, storedSessionId = "s1", running = true)

    private fun done(text: String, outcome: TurnOutcome? = null, title: String? = "Release") = running(title).copy(
        running = false,
        messages = listOf(ChatMessage.Assistant("a1", text = text, outcome = outcome)),
    )

    private fun noticesFor(previous: ChatState?, state: ChatState, focused: Boolean, prefs: AppSettings, notified: MutableSet<String>) =
        noticesFor(previous, state, focused, prefs, notified, words)

    @Test
    fun aQuestionIsToldOnceWhileAway() {
        val notified = mutableSetOf<String>()
        val waiting = running().copy(inputRequests = listOf(question))
        val first = noticesFor(running(), waiting, focused = false, prefs, notified)
        assertEquals(listOf(DesktopNotice("<question> · Release", "Which branch?", "s1", "Release", question)), first)
        assertTrue(noticesFor(waiting, waiting, focused = false, prefs, notified).isEmpty())
    }

    @Test
    fun aQuestionInAnUntitledChatIsToldWithoutATitle() {
        val waiting = running(title = null).copy(inputRequests = listOf(question))
        assertEquals("<question>", noticesFor(running(null), waiting, focused = false, prefs, mutableSetOf()).single().title)
    }

    @Test
    fun aQuestionSeenInTheWindowIsNotToldLater() {
        val notified = mutableSetOf<String>()
        val waiting = running().copy(inputRequests = listOf(question))
        assertTrue(noticesFor(running(), waiting, focused = true, prefs, notified).isEmpty())
        assertTrue(noticesFor(waiting, waiting, focused = false, prefs, notified).isEmpty())
    }

    @Test
    fun aFinishedReplyIsToldByItsFirstLine() {
        val notices = noticesFor(running(), done("\nAll green.\nDetails follow"), focused = false, prefs, mutableSetOf())
        assertEquals(listOf(DesktopNotice("Release", "All green.", "s1", "Release", replyPreview = "All green.")), notices)
    }

    @Test
    fun aLongSteeredReplyLeadsWithTheFinalVisibleParagraph() {
        val text = "Checking the old plan.\n\n" + "Progress. ".repeat(30) +
            "\n\nThe revised build passed.\nAll checks finished.\n\nThanks!\n\nMEDIA:/tmp/report.pdf\n\n[SILENT]"
        val notices = noticesFor(running(), done(text, TurnOutcome.Complete), false, prefs, mutableSetOf())
        assertEquals("The revised build passed.", notices.single().body)
    }

    @Test
    fun completedRepliesKeepTheOpeningForPairingAndShowTheLastResult() {
        assertReplyNotices { text ->
            noticesFor(running(), done(text, TurnOutcome.Complete), false, prefs, mutableSetOf()).single()
        }
    }

    @Test
    fun finishedRepliesHideImageEchoesWithAndWithoutToolMetadata() {
        fun post(text: String, echo: String?): DesktopNotice {
            val tools = if (echo == null) emptyList() else listOf(
                ToolActivity("t", "image_generate", generatedImage = GeneratedImage("/root/cat.png", listOf(echo)))
            )
            val reply = ChatMessage.Assistant("a", text, tools = tools, outcome = TurnOutcome.Complete)
            return noticesFor(running(), done(text).copy(messages = listOf(reply)), false, prefs, mutableSetOf()).single()
        }
        assertImageNotices(words.replyIn) { text, _ -> post(text, null) }
        assertImageNotices(words.replyIn, ::post)
        val custom = "/custom/output/cat.png"
        val text = "Your image is ready. $custom"
        val notice = post(text, custom)
        assertEquals("Your image is ready.", notice.body)
        assertEquals(desktopReplyPreview(text), notice.replyPreview)
    }

    @Test
    fun generatedImageEchoesStayOutOfTheFinishedReply() {
        val path = "/workspace/.hermes/cache/generated/images/cat.png"
        val image = GeneratedImage("/root/cat.png", listOf(path))
        val tool = ToolActivity("t", "image_generate", generatedImage = image)
        val text = "Checking.\n\n" + "Progress. ".repeat(30) + "\n\nYour image is ready.\n\n$path"
        val reply = ChatMessage.Assistant("a", text, tools = listOf(tool), outcome = TurnOutcome.Complete)
        val state = done(text).copy(messages = listOf(reply))
        fun body(state: ChatState) = noticesFor(running(), state, false, prefs, mutableSetOf()).single().body
        assertEquals("Your image is ready.", body(state))
        val inline = reply.copy(text = text.replace("ready.\n\n", "ready. "))
        assertEquals("Your image is ready.", body(state.copy(messages = listOf(inline))))
    }

    @Test
    fun toolOnlyAndSilentTurnsDoNotSendReplyNotices() {
        for (text in listOf(" ", "[SILENT]")) {
            assertTrue(noticesFor(running(), done(text), focused = false, prefs, mutableSetOf()).isEmpty())
        }
    }

    @Test
    fun aReplyReadBackOnAReconnectBeforeTheTurnEndsIsStillTold() {
        // Back on line, the stored transcript has the reply, finished, before the resume says the turn is over.
        val readBack = done("Done while away", TurnOutcome.Complete).copy(running = true)
        val notices = noticesFor(readBack, readBack.copy(running = false), focused = false, prefs, mutableSetOf(), words, turnStart = running())
        assertEquals(listOf(DesktopNotice("Release", "Done while away", "s1", "Release", replyPreview = "Done while away")), notices)
    }

    @Test
    fun silentCompletionDoesNotNotifyAgainForThePreviousReply() {
        val previousReply = done("Already answered", TurnOutcome.Complete)
        val runningSilently = previousReply.copy(running = true)
        assertTrue(noticesFor(runningSilently, previousReply, focused = false, prefs, mutableSetOf()).isEmpty())
    }

    @Test
    fun aFailureSaysSo() {
        val notices = noticesFor(running(), done("boom", TurnOutcome.Error), focused = false, prefs, mutableSetOf())
        assertEquals("<failed>", notices.single().title)
        val text = "Failed to start.\n" + "details ".repeat(30) + "\n\nLast line"
        val failed = noticesFor(running(), done(text, TurnOutcome.Error), false, prefs, mutableSetOf()).single()
        assertEquals("Failed to start.", failed.body)
        assertEquals(null, failed.replyPreview)
    }

    @Test
    fun nothingWhileFocusedStoppedOrSwitchedOff() {
        assertTrue(noticesFor(running(), done("hi"), focused = true, prefs, mutableSetOf()).isEmpty())
        assertTrue(noticesFor(running(), done("hi", TurnOutcome.Interrupted), focused = false, prefs, mutableSetOf()).isEmpty())
        assertTrue(noticesFor(running(), done("hi"), focused = false, prefs.copy(notifyReplies = false), mutableSetOf()).isEmpty())
        val waiting = running().copy(inputRequests = listOf(question))
        assertTrue(noticesFor(running(), waiting, focused = false, prefs.copy(notifyRequests = false), mutableSetOf()).isEmpty())
    }
}

/** Both delivery paths must choose the same result and pair on the same opening. */
internal inline fun assertReplyNotices(post: (String) -> DesktopNotice) {
    val o = "Still investigating. " + "work ".repeat(50) + "\n\n"
    val ok = "The build passed."
    val progress = "Currently building."
    val failed = "Build failed."
    val opening = o.lineSequence().first().take(200)
    val rows = buildList<Pair<String, String>> {
        add("$ok\n\n    println(42)" to ok)
        add("$progress\n\n> ```kt\n> code\n> ```\n\n$failed" to failed)
        add("$progress\n\n```kt\ncode\n```\n\n$failed" to failed)
        add("$progress\n\nThe build failed in src/main." to
            "The build failed in src/main.")

        for (sample in listOf(
            "    > println(42)", "    > git status", "\t> git status",
            "  \t> git status", ">\tgit status", ">     > git status",
            "> \t> git status", ">     println(42)", " \tprintln(42)",
            "`foo()`.", "`foo(\n    42)`.", "``foo(\n42)``.",
            "src/main", "/tmp/report.txt",
            "/workspace/.hermes/cache/generated/images/cat.png",
            "    println(42)\nnot a new paragraph",
            "---\n\nGenerated by a bot", "* * *\n\nGenerated by a bot",
            "<!-- private note -->", "Thanks!"
        )) add("$ok\n\n$sample" to ok)

        for (n in 0..3) {
            val q = " ".repeat(n) + "> "
            add("$progress\n\n$q$failed" to failed)
            add("$progress\n\n$q$q$failed" to failed)
        }
        for (prefix in listOf("", "> ", "  ", "    ", "> > ")) {
            for (f in listOf("```", "~~~")) {
                val block = "$prefix${f}kt\n${prefix}code\n$prefix$f"
                add("$progress\n\n$block\n\n$failed" to failed)
                add("$ok\n\n$block" to ok)
            }
        }
        for (literal in listOf("    > git status", "    > ```kt", ">     > ~~~"))
            add("$progress\n\n$literal\n\n$failed" to failed)
        for (f in listOf("```kt", "> ~~~"))
            add("$progress\n\n$f\n\nunfinished" to opening)

        add("$progress\n\n12/12 passed." to "12/12 passed.")
        add("$progress\n\nThe build failed. [Report](https://example.org/report)"
            to "The build failed. [Report](https://example.org/report)")
        add("$progress\n\nThe build failed in `main`." to
            "The build failed in `main`.")
    }
    for ((tail, expected) in rows) {
        val notice = post(o + tail)
        assertEquals(opening, notice.replyPreview, tail)
        assertEquals(expected, notice.body, tail)
    }

    val short = "A".repeat(197)
    val long = "A".repeat(198)
    val letters = "A".repeat(199)
    for ((text, body, preview) in listOf(
        Triple("$short\n\nB", short, short),
        Triple("$long\n\nB", "B", long),
        Triple("A".repeat(201), "A".repeat(200), "A".repeat(200)),
        Triple("$o$letters😀", letters, opening),
    )) {
        val notice = post(text)
        assertEquals(preview, notice.replyPreview, text)
        assertEquals(body, notice.body, text)
    }
}

internal inline fun assertImageNotices(fallback: String, post: (String, String) -> DesktopNotice) {
    val sandbox = "/workspace/.hermes/cache/generated/images/cat.png"
    val host = "/root/.hermes/cache/generated/images/cat.png"
    val start = "Checking.\n\n" + "Progress. ".repeat(30) + "\n\n"
    val ready = "Your image is ready."
    val ordinary = "The build failed in src/main."

    for (path in listOf(sandbox, host)) {
        val cases = listOf(
            start + ready + " " + path to ready,
            start + ready + "\n\n" + path to ready,
            ready + " " + path to ready,
            ready + "\n\n" + path to ready,
            ready + " " + path + "\n\n```kt\nunfinished" to ready,
            start + ready + " " + path + " " + path to ready,
            start + ordinary + " " + path to ordinary,
            path to fallback,
            "$ready $path\n\nOther prose." to ready,
            "$ready $path\n\nOther prose.\n\n```kt\n" + "unfinished ".repeat(30) to ready,
            "$ready ($path), " + host.replace("cat.png", "dog.webp") to ready,
            "Your image ($path) is ready." to ready,
        )
        for ((text, expected) in cases) {
            val notice = post(text, path)
            assertEquals(desktopReplyPreview(text), notice.replyPreview, text)
            assertEquals(expected, notice.body, text)
        }
    }
}
