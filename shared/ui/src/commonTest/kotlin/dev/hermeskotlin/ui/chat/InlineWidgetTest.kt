package dev.hermeskotlin.ui.chat

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

import androidx.compose.ui.unit.dp
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.media.FileText
import dev.hermeskotlin.core.media.GatewayFile
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InlineWidgetTest {
    private val theme = WidgetTheme("#111111", "#222222", "#333333", "#444444", "#555555", false, 16f)

    @Test
    fun boardActionsRequireBothAnAndroidBoardAndAnExplicitHost() {
        val board = theme.copy(boardBackground = 0xff133751.toInt())
        val connected = widgetDocument("board", board, "", actions = true)
        assertTrue("--background:#133751ff" in connected)
        assertTrue("iframe{color-scheme:light;" in connected)
        assertTrue("iframe{color-scheme:dark;" in widgetDocument("board", board.copy(dark = true), ""))
        assertFalse("iframe{color-scheme:" in widgetDocument("preview", theme, ""))
        assertTrue("Object.defineProperty(window,'hermes'" in connected)
        assertTrue("sandbox=\"allow-scripts\"" in connected)
        assertFalse("ky-board" in widgetDocument("board", board, ""))
        assertFalse("ky-board" in widgetDocument("preview", theme, "", actions = true))
    }

    @Test
    fun boardPromptCannotChangeDestinationOrRunCommands() {
        listOf("send", "send\n   ", "draft\n\u0000", "other\nHi", "send\n" + "x".repeat(16_385)).forEach {
            assertNull(BoardPrompt.parse(it))
        }
        val text = "¿Más?\nSí, por favor"
        assertFalse(assertNotNull(BoardPrompt.parse("send\n$text")).draft)
        assertEquals(text, BoardPrompt.parse("send\n$text")?.text)
        assertTrue(assertNotNull(BoardPrompt.parse("draft\n$text")).draft)
        listOf(" /stop", "!run", "@file:a", "see @diff", "x".repeat(501)).forEach {
            assertTrue(assertNotNull(BoardPrompt.parse("send\n$it")).draft)
        }
    }

    @Test
    fun olderOrUnknownWebViewsCannotRunWidgetsWithoutNetworkIsolation() {
        assertTrue(supportsWidgetIsolation("152.0.7977.0"))
        assertTrue(supportsWidgetIsolation("155.0.8059.43"))
        listOf(null, "", "unknown", "151.0.0.0").forEach { assertFalse(supportsWidgetIsolation(it)) }
    }

    @Test
    fun onlyExplicitWorkspaceHtmlIsEligible() {
        fun item(path: String, preview: Boolean = true) = ReplyMedia(path, path.substringAfterLast('/'), false, preview = preview)
        assertEquals(GatewayFile("/tmp/chart.HTML"), widgetFile(item("/tmp/chart.HTML")))
        assertEquals(GatewayFile("~/chart.htm"), widgetFile(item("~/chart.htm")))
        assertEquals(GatewayFile("/tmp/chart.html"), widgetFile(item("file:///tmp/chart.html")))
        assertEquals(GatewayFile("E:/work/chart.html"), widgetFile(item("E:/work/chart.html")))
        assertEquals(GatewayFile("e:/work/chart.htm"), widgetFile(item("e:/work/chart.htm")))
        assertEquals(GatewayFile("E:/work/chart.html"), widgetFile(item("E:\\work\\chart.html")))
        assertEquals(GatewayFile("//server/share/chart.html"), widgetFile(item("\\\\server\\share\\chart.html")))
        assertEquals(GatewayFile("E:/work/chart.html"), widgetFile(item("file:///E:/work/chart.html")))
        assertNull(widgetFile(item("/tmp/chart.html", preview = false)))
        assertNull(widgetFile(item("E:/work/chart.html", preview = false)))
        listOf("https://example.com/a.html", "data:text/html,a", "//example.com/a.html", "chart.html", "e:chart.html", "/tmp/a.pdf", "E:/work/a.pdf").forEach {
            assertNull(widgetFile(item(it)), it)
        }
    }

    @Test
    fun partialBinaryEmptyAndLargeDocumentsAreNotExecuted() {
        fun text(value: String = "<p>hello</p>", size: Long = 12, truncated: Boolean = false, binary: Boolean = false) =
            FileText(value, size, truncated, binary)
        assertNull(widgetProblem(text()))
        assertNotNull(widgetProblem(text(truncated = true)))
        assertNotNull(widgetProblem(text(binary = true)))
        assertNotNull(widgetProblem(text(value = "  ")))
        assertNotNull(widgetProblem(text(size = 524_289)))
        assertNotNull(widgetProblem(text(value = "é".repeat(262_145))))
    }

    @Test
    fun standalonePlaceholderFilterKeepsOtherStatusMessages() {
        val board = widgetDocument("<p>card</p>", theme, "")
        assertTrue(board.contains(".hb-standalone-action-status[data-status=idle]"))
        assertTrue(board.contains("note.textContent.trim()==='No chat here.'"))
        assertTrue(board.contains("note.hidden=false"))
    }

    @Test
    fun genUiMeasuresLayoutWithoutOverridingTheRenderer() {
        val html = "<style>.hb-flip-inner{transform-style:preserve-3d}</style>"
        val board = widgetDocument(html, theme.copy(boardBackground = 0xffeeeeee.toInt()), "")
        assertTrue(board.contains("html.hb-standalone-page #hb-standalone-root"))
        assertTrue(board.contains("Math.ceil(n.getBoundingClientRect().height)"))
        assertTrue(board.contains(".hb-flip-inner{transform-style:preserve-3d}"))
        assertFalse(board.contains("perspective:none"))
        assertFalse(board.contains("transition:none"))
    }

    @Test
    fun wrapperDeclaresUtf8BeforeTheWidgetContent() {
        val result = widgetDocument("<p>70°F – →</p>", theme, "")
        assertTrue(result.startsWith("<!doctype html><html><head><meta charset=\"utf-8\">"))
        assertTrue(result.contains("70°F – →"))
    }

    @Test
    fun wrapperKeepsHostileMarkupInsideTheSandboxedDocument() {
        val html = "\" onload=\"alert(1)\"><script>parent.document.body.remove()</script></iframe><p>&quoted</p>"
        val result = widgetDocument(html, theme, "Zm9udA==")
        assertTrue(result.contains("srcdoc=\"&lt;!doctype html&gt;"))
        assertTrue(result.contains("sandbox=\"allow-scripts\""))
        assertFalse(result.contains("allow-same-origin"))
        assertEquals(1, Regex("<iframe ").findAll(result).count())
        assertEquals(1, Regex("</iframe>").findAll(result).count())
        assertFalse(result.contains(html))
        assertTrue(result.contains("&lt;/iframe&gt;"))
        assertTrue(result.contains("&amp;quoted"))
        assertTrue(result.contains("connect-src 'none'"))
        assertTrue(result.contains("form-action 'none'"))
    }

    @Test
    fun preludeUsesResolvedAppearanceAndPrecedesPageStyles() {
        val result = widgetDocument("<style>:root{--accent:red}</style>", theme, "Zm9udA==")
        assertTrue(result.indexOf("--accent:#333333") < result.indexOf("--accent:red"))
        listOf("--foreground:#111111", "--muted-foreground:#222222", "--border:#444444", "--card:#555555",
            "color-scheme:light", "font-size:16.0px", "data:font/ttf;base64,Zm9udA==").forEach {
            assertTrue(result.contains(it), it)
        }
        assertTrue(widgetDocument("<p>dark</p>", theme.copy(dark = true), "").contains("color-scheme:dark"))
    }

    @Test
    fun themeColorsKeepTheirTransparency() {
        // Herald's dark-theme line: white at 7%, which as #ffffff drew solid white widget borders.
        assertEquals("#ffffff12", cssColor(0x12ffffff))
        assertEquals("#16161aff", cssColor(0xff16161a.toInt()))
        assertEquals("#00000000", cssColor(0))
    }

    @Test
    fun theWidgetReportsOnlyThroughTheWrapperTitle() {
        val result = widgetDocument("<p>tall</p>", theme, "")
        // Inside the sandboxed document, ahead of the widget's own markup.
        assertTrue(result.indexOf("parent.postMessage({heraldReport:v},'*')") in 0 until result.indexOf("&lt;p&gt;tall"))
        // The wrapper takes only a well-formed report from its own frame, and only as its title.
        assertTrue(result.contains("e.source===f.contentWindow"))
        assertTrue(result.contains("iframe{display:block;width:100%;height:100%;border:0}"))
        assertTrue(result.contains("/^t?b?\\|[0-9,;-]{0,500}\\|[0-9a-z]{1,8}\\|[0-9]{1,5},[0-9]{1,5}$/.test(v))document.title='$WIDGET_REPORT'+v"))
    }

    @Test
    fun aReportReadsItsEndsAndAreas() {
        assertEquals(WidgetReport(atTop = true, atBottom = false, keeps = listOf(WidgetArea(0f, 10f, 300f, 40f))),
            widgetReport("${WIDGET_REPORT}t|0,10,300,40|k3x9a"))
        assertEquals(WidgetReport(atTop = false, atBottom = true, keeps = listOf(WidgetArea(-5f, 0f, 1f, 1f))),
            widgetReport("${WIDGET_REPORT}b|-5,0,1,1;1,2,3;x,1,2,3|k3x9a"))
        assertEquals(WidgetReport(), widgetReport("${WIDGET_REPORT}tb||k3x9a"))
        assertNull(widgetReport("HTML widget"))
        assertNull(widgetReport(null))
    }

    @Test
    fun responsiveReportsCarryMeasuredContentAndViewportHeights() {
        val widget = widgetReport("${WIDGET_REPORT}tb||k3x9a|520,280")
        assertEquals(520, widget?.contentHeight)
        assertEquals(280, widget?.viewportHeight)
        assertEquals(null, widgetReport("${WIDGET_REPORT}tb||k3x9a|999999,280"))
    }

    @Test
    fun aViewportHeightCanvasCannotKeepGrowingItsOwnViewport() {
        val sizing = WidgetHeightTracker()
        assertEquals(310, sizing.measuredHeight(WidgetReport(contentHeight = 310, viewportHeight = 280)))
        assertNull(sizing.measuredHeight(WidgetReport(contentHeight = 340, viewportHeight = 310)))
        assertNull(sizing.measuredHeight(WidgetReport(contentHeight = 340, viewportHeight = 310)))
        assertEquals(490, sizing.measuredHeight(WidgetReport(contentHeight = 490, viewportHeight = 310)))
    }

    @Test
    fun responsiveWidgetHeightDoesNotBounceAcrossItsOwnViewportBreakpoint() {
        val sizing = WidgetHeightTracker()
        assertEquals(200, sizing.measuredHeight(WidgetReport(contentHeight = 200, viewportHeight = 280)))
        assertEquals(400, sizing.measuredHeight(WidgetReport(contentHeight = 400, viewportHeight = 200)))
        assertNull(sizing.measuredHeight(WidgetReport(contentHeight = 200, viewportHeight = 400)))
    }

    @Test
    fun delayedViewportFeedbackSettlesButLaterEditsCanStillResizeTheWidget() {
        val clock = TestTimeSource()
        val sizing = WidgetHeightTracker(clock)
        assertEquals(200, sizing.measuredHeight(WidgetReport(contentHeight = 200, viewportHeight = 280)))
        assertNull(sizing.measuredHeight(WidgetReport(contentHeight = 200, viewportHeight = 200)))
        assertEquals(430, sizing.measuredHeight(WidgetReport(contentHeight = 430, viewportHeight = 200)))
        assertNull(sizing.measuredHeight(WidgetReport(contentHeight = 430, viewportHeight = 430)))
        assertNull(sizing.measuredHeight(WidgetReport(contentHeight = 200, viewportHeight = 430)))
        assertNull(sizing.measuredHeight(WidgetReport(contentHeight = 430, viewportHeight = 430)))
        clock += 3.seconds
        assertEquals(200, sizing.measuredHeight(WidgetReport(contentHeight = 200, viewportHeight = 430)))
    }

    @Test
    fun viewportRelativeContentDoesNotKeepExpandingItsFrame() {
        val sizing = WidgetHeightTracker()
        assertEquals(336, sizing.measuredHeight(WidgetReport(contentHeight = 336, viewportHeight = 280)))
        assertNull(sizing.measuredHeight(WidgetReport(contentHeight = 403, viewportHeight = 336)))
    }

    @Test
    fun dragsGoToTheTranscriptOnlyAtThePagesEnd() {
        val middle = WidgetReport(atTop = false, atBottom = false)
        val top = WidgetReport(atTop = true, atBottom = false)
        val fixed = WidgetReport()
        // A finger moving up scrolls the page down: the widget keeps it while there's page below.
        assertTrue(widgetKeepsDrag(top, 10f, 10f, 0f, -8f))
        assertFalse(widgetKeepsDrag(top, 10f, 10f, 0f, 8f))
        assertTrue(widgetKeepsDrag(middle, 10f, 10f, 1f, 8f))
        assertFalse(widgetKeepsDrag(fixed, 10f, 10f, 1f, -8f))
        // Sideways, a slider: the transcript scrolls only up and down.
        assertTrue(widgetKeepsDrag(fixed, 10f, 10f, 8f, -3f))
        // On an inner scroller or a canvas, the widget keeps every drag.
        val canvas = fixed.copy(keeps = listOf(WidgetArea(0f, 100f, 200f, 50f)))
        assertTrue(widgetKeepsDrag(canvas, 20f, 120f, 0f, 8f))
        assertFalse(widgetKeepsDrag(canvas, 20f, 160f, 0f, 8f))
        // Held from the touch itself, before any movement.
        assertTrue(widgetKeepsTouch(canvas, 20f, 120f))
        assertFalse(widgetKeepsTouch(canvas, 20f, 160f))
    }

    @Test
    fun widgetCacheEvictsTheLeastRecentlyViewedMessage() {
        val cache = WidgetPreviewCache(capacity = 2)
        val file = GatewayFile("/tmp/chart.html")
        val first = WidgetPreviewKey("first", file)
        val second = WidgetPreviewKey("second", file)
        val third = WidgetPreviewKey("third", file)
        val document = FileText("<p>hello</p>", 12, false, false)
        val view = cache.store(first, document)
        cache.store(second, document.copy(text = "<p>two</p>"))

        assertEquals(view, cache[first])
        cache.store(third, document)
        assertNull(cache[second])
        assertEquals(view, cache[first])
        cache.remove(first)
        assertNull(cache[first])
    }

    @Test
    fun widgetHeightSurvivesHtmlEvictionAndOnlyAppliesAtItsMeasuredLayout() {
        val cache = WidgetPreviewCache(capacity = 1)
        val file = GatewayFile("/tmp/chart.html")
        val first = WidgetPreviewKey("first", file)
        val second = WidgetPreviewKey("second", file)
        val document = FileText("<p>one</p>", 10, false, false)
        cache.store(first, document)
        cache.rememberHeight(first, 420.dp, theme, 176.dp)
        cache.store(second, document.copy(text = "<p>two</p>"))

        assertNull(cache[first])
        assertEquals(176.dp, cache.height(first, 420.dp, theme))
        assertNull(cache.height(first, 320.dp, theme))
        assertNull(cache.height(first, 420.dp, theme.copy(fontSize = 20f)))
        assertNull(cache.height(second, 420.dp, theme))
        cache.remove(first)
        assertNull(cache.height(first, 420.dp, theme))
    }

    @Test
    fun boardsFitTheTranscriptAndKeepControlsInteractive() {
        assertEquals("7f3a09bc", phoneBoardId(GatewayFile("/work/genui-boards/7f3a09bc.html")))
        assertNull(phoneBoardId(GatewayFile("/work/7f3a09bc.html")))
        val sizing = WidgetHeightTracker()
        assertEquals(940.dp, sizing.boardHeight(WidgetReport(contentHeight = 940, viewportHeight = 280)))
        val fitted = WidgetReport(keeps = listOf(WidgetArea(10f, 20f, 200f, 30f)), contentHeight = 940, viewportHeight = 940)
        assertNull(sizing.boardHeight(fitted))
        assertFalse(widgetKeepsDrag(fitted, 100f, 80f, 0f, -40f))
        assertFalse(widgetKeepsDrag(fitted, 100f, 80f, 0f, 40f))
        assertTrue(widgetKeepsDrag(fitted, 100f, 30f, 40f, 0f))
        assertEquals(1350.dp, sizing.boardHeight(fitted.copy(contentHeight = 1350)))
        assertEquals(8192.dp, WidgetHeightTracker().boardHeight(fitted.copy(contentHeight = 99999)))
    }

    @Test
    fun onlyExpiredOrOversizePhonePagesCanRecoverFromTheBoardApi() {
        val file = GatewayFile("/work/genui-boards/7f3a09bc.html")
        assertEquals("7f3a09bc", recoverableBoardId(file, FileProblem.Missing))
        for (suffix in listOf(2, 10, 20)) {
            val collision = GatewayFile("~/genui-boards/7f3a09bc-$suffix.html")
            assertEquals("7f3a09bc", recoverableBoardId(collision, FileProblem.WidgetTooBig))
        }
        assertEquals("7f3a09bc", recoverableBoardId(file, FileProblem.TooLargeToPreview))
        for (problem in listOf(null, FileProblem.Private, FileProblem.SignInAgain, FileProblem.WidgetNotHtml)) {
            assertNull(recoverableBoardId(file, problem))
        }
        for (path in listOf("/other/7f3a09bc.html", "/genui-boards/7f3a09bc-21.html", "/genui-boards/chart.html")) {
            assertNull(recoverableBoardId(GatewayFile(path), FileProblem.Missing))
        }
    }

    @Test
    fun loaderPreservesTheFileAndGatewayFailure() = runTest {
        val file = GatewayFile("/tmp/chart.html")
        val expected = FileLoad.Ready(FileText("<p>profile B</p>", 16, false, false))
        val files = WidgetFiles("gateway/profile B", { requested ->
            assertEquals(file, requested)
            expected
        }, { FileDownload.Failed("not used") })
        assertEquals(expected, loadWidget(files, file))
        val failed = files.copy(load = { FileLoad.Failed("Profile unavailable") })
        assertEquals(FileLoad.Failed("Profile unavailable"), loadWidget(failed, file))
    }

    @Test
    fun cancelledLoadsAndDownloadsStayCancelled() = runTest {
        val files = WidgetFiles("chat", { throw kotlinx.coroutines.CancellationException("left chat") },
            { throw kotlinx.coroutines.CancellationException("left chat") })
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { loadWidget(files, GatewayFile("/tmp/a.html")) }
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { downloadWidget(files, GatewayFile("/tmp/a.html")) }
        assertTrue(loadWidget(files.copy(load = { error("offline") }), GatewayFile("/tmp/a.html")) is FileLoad.Failed)
    }

    @Test
    fun downloadFailuresRemainRecoverable() = runTest {
        val files = WidgetFiles("chat", { FileLoad.Loading }, { throw IllegalStateException("offline") })
        assertTrue(downloadWidget(files, GatewayFile("/tmp/chart.html")) is FileDownload.Failed)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun loaderTimesOutAndRejectsTruncatedText() = runTest {
        val file = GatewayFile("/tmp/chart.html")
        val files = WidgetFiles("chat", { awaitCancellation() }, { FileDownload.Failed("not used") })
        assertTrue(loadWidget(files, file) is FileLoad.Failed)
        assertEquals(20_000, testScheduler.currentTime)
        assertTrue(loadWidget(files.copy(load = { FileLoad.Ready(FileText("partial", 900_000, true, false)) }), file) is FileLoad.Failed)
    }
}
