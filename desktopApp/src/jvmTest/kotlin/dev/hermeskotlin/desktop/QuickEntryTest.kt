package dev.hermeskotlin.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.hermesTheme
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.w3c.dom.Element

@OptIn(ExperimentalTestApi::class)
class QuickEntryTest {
    private val resourceRoot = File("src/jvmMain/composeResources")

    private fun stringsFor(dir: File): Map<String, String> {
        val out = mutableMapOf<String, String>()
        dir.listFiles { f -> f.extension == "xml" }.orEmpty().forEach { file ->
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as Element
                out[e.getAttribute("name")] = e.textContent
            }
        }
        return out
    }

    private fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        val action = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action
        assertTrue(action != null && action.invoke(layouts) && layouts.isNotEmpty(), "Expected TextLayoutResult")
        return layouts.first()
    }

    private fun SemanticsNodeInteraction.assertNoTextOverflow(context: String, singleLine: Boolean = false) {
        val layout = textLayoutResult()
        if (singleLine) {
            assertEquals(1, layout.lineCount, "$context: expected 1 line, got ${layout.lineCount}")
        }
        val ellipsized = (0 until layout.lineCount).any { layout.isLineEllipsized(it) }
        val maxLineWidth = (0 until layout.lineCount).maxOfOrNull { layout.getLineRight(it) - layout.getLineLeft(it) } ?: 0f
        assertFalse(
            layout.didOverflowHeight || ellipsized || maxLineWidth > layout.size.width + 1f,
            "$context: overflowed (maxLineWidth=$maxLineWidth, box=${layout.size.width}x${layout.size.height}, didOverflowHeight=${layout.didOverflowHeight}, ellipsized=$ellipsized, lines=${layout.lineCount})",
        )
    }

    @Test
    fun parsesEnglishShortcutHints() {
        assertEquals(
            listOf(
                ShortcutHint("Enter", "to send"),
                ShortcutHint("Tab", "to switch"),
                ShortcutHint("Esc", "to close"),
            ),
            parseShortcutHints("Enter to send · Tab to switch · Esc to close"),
        )
    }

    @Test
    fun parsesColonAndCompactLocalizedHints() {
        assertEquals(
            listOf(
                ShortcutHint("Enter", "küldés"),
                ShortcutHint("Tab", "váltás"),
                ShortcutHint("Esc", "bezárás"),
            ),
            parseShortcutHints("Enter: küldés · Tab: váltás · Esc: bezárás"),
        )
        assertEquals(
            listOf(
                ShortcutHint("Enter", "发送"),
                ShortcutHint("Tab", "切换"),
                ShortcutHint("Esc", "关闭"),
            ),
            parseShortcutHints("Enter 发送 · Tab 切换 · Esc 关闭"),
        )
    }

    @Test
    fun parsesAllLocaleCataloguesAndEdgeCases() {
        val dirs = resourceRoot.listFiles { f -> f.isDirectory && (f.name == "values" || f.name.startsWith("values-")) }.orEmpty()
        assertEquals(8, dirs.size, "Expected all 8 desktop locales under ${resourceRoot.absolutePath}")
        dirs.forEach { dir ->
            val raw = stringsFor(dir)["quick_entry_keys"].orEmpty()
            val hints = parseShortcutHints(raw)
            assertEquals(3, hints.size, "${dir.name}: expected 3 hints from '$raw', got $hints")
            hints.forEach { hint ->
                assertTrue(hint.key.isNotBlank(), "${dir.name}: blank key in $hints")
                assertTrue(hint.label.isNotBlank(), "${dir.name}: blank label in $hints")
            }
        }
        assertEquals(emptyList(), parseShortcutHints("   "))
        assertEquals(listOf(ShortcutHint("Esc", "")), parseShortcutHints("Esc"))
        assertEquals(listOf(ShortcutHint("Enter", "send")), parseShortcutHints(" · Enter send · "))
    }

    @Test
    fun sendButtonRequiresNonBlankTextAndPreventsDoubleSend() = runComposeUiTest {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        try {
            val state = TextFieldState("")
            val sent = mutableListOf<Pair<String, QuickTarget>>()
            setContent {
                CompositionLocalProvider(LocalDesktopLayout provides true) {
                    hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                        Box(Modifier.size(QUICK_ENTRY_WIDTH, QUICK_ENTRY_MIN_HEIGHT)) {
                            QuickEntryContent(
                                text = state,
                                target = QuickTarget.NewChat,
                                onTargetChange = {},
                                onSend = { prompt, target -> sent += prompt to target },
                            )
                        }
                    }
                }
            }

            onNodeWithContentDescription("Send").assertIsNotEnabled()

            runOnIdle { state.edit { append("   \n  ") } }
            onNodeWithContentDescription("Send").assertIsNotEnabled()

            runOnIdle { state.edit { replace(0, length, "  Hello Hermes  ") } }
            onNodeWithContentDescription("Send").assertIsEnabled()

            // Two rapid clicks before the host window unmounts must still send only once.
            onNodeWithContentDescription("Send").performClick()
            onNodeWithContentDescription("Send").performClick()
            waitForIdle()

            assertEquals(listOf("Hello Hermes" to QuickTarget.NewChat), sent)
            assertEquals("", state.text.toString())
            onNodeWithContentDescription("Send").assertIsNotEnabled()
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun enterSubmitsOnceShiftEnterKeepsEditingAndTabSwitchesTarget() = runComposeUiTest {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        try {
            val state = TextFieldState("Line one")
            var target by mutableStateOf(QuickTarget.NewChat)
            val sent = mutableListOf<Pair<String, QuickTarget>>()
            setContent {
                CompositionLocalProvider(LocalDesktopLayout provides true) {
                    hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                        Box(Modifier.size(QUICK_ENTRY_WIDTH, QUICK_ENTRY_MIN_HEIGHT)) {
                            QuickEntryContent(
                                text = state,
                                target = target,
                                onTargetChange = { target = it },
                                onSend = { prompt, chosen -> sent += prompt to chosen },
                            )
                        }
                    }
                }
            }

            val field = onNodeWithContentDescription("Ask Hermes")
            field.performClick()
            field.performKeyInput {
                withKeyDown(Key.ShiftLeft) { pressKey(Key.Enter) }
            }
            waitForIdle()
            assertTrue(sent.isEmpty(), "Shift+Enter must not submit")

            field.performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
            assertEquals(QuickTarget.OpenChat, target)

            // Repeated Enter keydowns before unmount must not send twice.
            field.performKeyInput {
                pressKey(Key.Enter)
                pressKey(Key.Enter)
            }
            waitForIdle()
            assertEquals(1, sent.size, "Repeated Enter should submit only once, got $sent")
            assertEquals(QuickTarget.OpenChat, sent.single().second)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun threeLinePromptFitsWithoutVerticalClipping() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        try {
            for (fontScale in listOf(1.0f, 1.3f)) {
                runComposeUiTest {
                    val state = TextFieldState("Line 1\nLine 2\nLine 3")
                    var windowHeight by mutableStateOf(QUICK_ENTRY_MIN_HEIGHT)
                    setContent {
                        val base = LocalDensity.current
                        CompositionLocalProvider(
                            LocalDesktopLayout provides true,
                            LocalDensity provides Density(base.density, fontScale = fontScale),
                        ) {
                            hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                                Box(Modifier.size(QUICK_ENTRY_WIDTH, windowHeight).testTag("window")) {
                                    Box(
                                        Modifier
                                            .fillMaxSize()
                                            .wrapContentHeight(align = Alignment.Top, unbounded = true)
                                            .onSizeChanged { measured ->
                                                windowHeight = ceil(measured.height / base.density).toInt().dp.coerceAtLeast(QUICK_ENTRY_MIN_HEIGHT)
                                            },
                                    ) {
                                        QuickEntryContent(
                                            text = state,
                                            target = QuickTarget.NewChat,
                                            onTargetChange = {},
                                            onSend = { _, _ -> },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    waitForIdle()

                    val fieldBounds = onNodeWithContentDescription("Ask Hermes").getUnclippedBoundsInRoot()
                    val fieldHeight = fieldBounds.bottom - fieldBounds.top
                    val expectedMinHeight = (64f * fontScale).dp
                    assertTrue(
                        fieldHeight >= expectedMinHeight,
                        "@ ${fontScale}x: expected 3-line prompt height >= $expectedMinHeight, got $fieldHeight (windowHeight=$windowHeight)",
                    )
                    val footerSegmentBounds = onNodeWithText("New chat").getUnclippedBoundsInRoot()
                    assertTrue(
                        footerSegmentBounds.top >= fieldBounds.bottom,
                        "@ ${fontScale}x: footer overlaps prompt (${footerSegmentBounds.top} < ${fieldBounds.bottom})",
                    )
                    val windowBounds = onNodeWithTag("window").getUnclippedBoundsInRoot()
                    assertTrue(
                        footerSegmentBounds.bottom <= windowBounds.bottom,
                        "@ ${fontScale}x: footer clipped at window bottom (${footerSegmentBounds.bottom} > ${windowBounds.bottom})",
                    )
                }
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun footerFitsAllLocalesWithoutOverflowOrTruncation() {
        val locales = listOf(
            "values" to Locale.ENGLISH,
            "values-de" to Locale.GERMAN,
            "values-es" to Locale.forLanguageTag("es"),
            "values-fr" to Locale.FRENCH,
            "values-hu" to Locale.forLanguageTag("hu"),
            "values-pt-rBR" to Locale.forLanguageTag("pt-BR"),
            "values-uk" to Locale.forLanguageTag("uk"),
            "values-zh-rCN" to Locale.SIMPLIFIED_CHINESE,
        )
        val previous = Locale.getDefault()
        try {
            for (fontScale in listOf(1.0f, 1.3f)) {
                for ((dirName, locale) in locales) {
                    Locale.setDefault(locale)
                    val catalogue = stringsFor(File(resourceRoot, dirName))
                    val hints = parseShortcutHints(catalogue.getValue("quick_entry_keys"))
                    val newChatLabel = catalogue.getValue("quick_entry_new_chat")
                    val thisChatLabel = catalogue.getValue("quick_entry_this_chat")
                    runComposeUiTest {
                        val state = TextFieldState("Line 1\nLine 2\nLine 3")
                        var windowHeight by mutableStateOf(QUICK_ENTRY_MIN_HEIGHT)
                        setContent {
                            val base = LocalDensity.current
                            CompositionLocalProvider(
                                LocalDesktopLayout provides true,
                                LocalDensity provides Density(base.density, fontScale = fontScale),
                            ) {
                                hermesTheme(AccentPalette.Blue)(ColorScheme.Dark) {
                                    Box(Modifier.size(QUICK_ENTRY_WIDTH, windowHeight).testTag("window")) {
                                        Box(
                                            Modifier
                                                .fillMaxSize()
                                                .wrapContentHeight(align = Alignment.Top, unbounded = true)
                                                .onSizeChanged { measured ->
                                                    windowHeight = ceil(measured.height / base.density).toInt().dp.coerceAtLeast(QUICK_ENTRY_MIN_HEIGHT)
                                                },
                                        ) {
                                            QuickEntryContent(
                                                text = state,
                                                target = QuickTarget.NewChat,
                                                onTargetChange = {},
                                                onSend = { _, _ -> },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        waitForIdle()

                        val windowBounds = onNodeWithTag("window").getUnclippedBoundsInRoot()
                        for (segment in listOf(newChatLabel, thisChatLabel)) {
                            onNodeWithText(segment).assertNoTextOverflow("$dirName @ ${fontScale}x: segment '$segment'")
                        }
                        hints.forEach { hint ->
                            val keyNode = onNodeWithText(hint.key)
                            val keyBounds = keyNode.getUnclippedBoundsInRoot()
                            keyNode.assertNoTextOverflow("$dirName @ ${fontScale}x: keycap '${hint.key}'", singleLine = true)
                            assertTrue(
                                keyBounds.right <= windowBounds.right && keyBounds.bottom <= windowBounds.bottom,
                                "$dirName @ ${fontScale}x: keycap '${hint.key}' outside window ($keyBounds vs $windowBounds)",
                            )

                            val labelNode = onNodeWithText(hint.label)
                            val labelBounds = labelNode.getUnclippedBoundsInRoot()
                            labelNode.assertNoTextOverflow("$dirName @ ${fontScale}x: label '${hint.label}'", singleLine = true)
                            assertTrue(
                                labelBounds.right <= windowBounds.right && labelBounds.bottom <= windowBounds.bottom,
                                "$dirName @ ${fontScale}x: label '${hint.label}' outside window ($labelBounds vs $windowBounds)",
                            )
                        }
                    }
                }
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun rendersLightAndDarkThemesForEmptyAndFilledStates() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        try {
            for (scheme in listOf(ColorScheme.Dark, ColorScheme.Light)) {
                for (initialText in listOf("", "Summarize the deployment notes")) {
                    runDesktopComposeUiTest(width = 1400, height = 400) {
                        val state = TextFieldState(initialText)
                        setContent {
                            CompositionLocalProvider(
                                LocalDesktopLayout provides true,
                                LocalDensity provides Density(2f, fontScale = 1f),
                            ) {
                                hermesTheme(AccentPalette.Blue)(scheme) {
                                    Box(Modifier.size(QUICK_ENTRY_WIDTH, QUICK_ENTRY_MIN_HEIGHT).testTag("window")) {
                                        QuickEntryContent(
                                            text = state,
                                            target = QuickTarget.NewChat,
                                            onTargetChange = {},
                                            onSend = { _, _ -> },
                                        )
                                    }
                                }
                            }
                        }
                        waitForIdle()
                        val img = onNodeWithTag("window").captureToImage().toAwtImage()
                        assertTrue(img.width > 0 && img.height > 0)
                    }
                }
            }
        } finally {
            Locale.setDefault(previous)
        }
    }
}
