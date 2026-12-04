package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.Checkpoint
import dev.hermeskotlin.core.chat.CheckpointDiff
import dev.hermeskotlin.core.chat.Checkpoints
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.well
import dev.hermeskotlin.ui.preview.PageSamples
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CheckpointsSheetTest {

    @Test
    fun multiFileStatKeepsOverflowCountVisibleOnLongPathAt360dp() = runSkikoComposeUiTest(size = Size(360f, 800f)) {
        val hash = "9f2c1ab47e0d55aa"
        val longPath = "shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/chat/CheckpointsSheet.kt"
        val state = CheckpointsState(
            list = Checkpoints(
                enabled = true,
                checkpoints = listOf(Checkpoint(hash, "2026-10-08T20:41:03+03:00", "before patch sheet")),
            ),
            diffs = mapOf(
                hash to CheckpointDiff(
                    stat = " $longPath | 8 +++++---\n b.kt | 2 ++\n c.kt | 2 --\n 3 files changed, 7 insertions(+), 5 deletions(-)",
                    diff = "--- a/$longPath\n+++ b/$longPath\n@@ -1,2 +1,2 @@\n-old\n+new",
                ),
            ),
        )
        setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    Box(Modifier.fillMaxSize()) {
                        CheckpointsSheetView(
                            visible = true,
                            state = state,
                            onDiff = {},
                            onRestore = {},
                            running = false,
                            onDismiss = {},
                            initiallyExpanded = hash,
                        )
                    }
                }
            }
        }

        val overflowBounds = onNodeWithText("+2").getUnclippedBoundsInRoot()
        val addedBounds = onNodeWithText("+7").getUnclippedBoundsInRoot()
        val removedBounds = onNodeWithText("-5").getUnclippedBoundsInRoot()
        assertTrue(overflowBounds.right <= addedBounds.left, "Overflow badge +2 should sit left of +7 pill")
        assertTrue(removedBounds.right <= 360.dp, "Stat pills should fit within 360 dp, was ${removedBounds.right}")
    }

    @Test
    fun elidedMultiFileStatUsesSummaryFileCountInOverflowBadge() = runSkikoComposeUiTest(size = Size(360f, 800f)) {
        val hash = "9f2c1ab47e0d55aa"
        val state = CheckpointsState(
            list = Checkpoints(
                enabled = true,
                checkpoints = listOf(Checkpoint(hash, "2026-10-08T20:41:03+03:00", "before wide edit")),
            ),
            diffs = mapOf(
                hash to CheckpointDiff(
                    stat = " a.kt | 2 ++\n b.kt | 3 ---\n ...\n 12 files changed, 40 insertions(+), 10 deletions(-)",
                    diff = "--- a/a.kt\n+++ b/a.kt\n@@ -1 +1 @@\n-old\n+new",
                ),
            ),
        )
        setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    Box(Modifier.fillMaxSize()) {
                        CheckpointsSheetView(
                            visible = true,
                            state = state,
                            onDiff = {},
                            onRestore = {},
                            running = false,
                            onDismiss = {},
                            initiallyExpanded = hash,
                        )
                    }
                }
            }
        }

        onNodeWithText("+11").assertExists()
        onNodeWithText("+40").assertExists()
        onNodeWithText("-10").assertExists()
    }

    @Test
    fun hunkLinesStartingWithTripleMinusOrPlusKeepTintedBackground() = runSkikoComposeUiTest(size = Size(360f, 800f)) {
        val hash = "9f2c1ab47e0d55aa"
        val state = CheckpointsState(
            list = Checkpoints(
                enabled = true,
                checkpoints = listOf(Checkpoint(hash, "2026-10-08T20:41:03+03:00", "before markdown edit")),
            ),
            diffs = mapOf(
                hash to CheckpointDiff(
                    stat = " notes.md | 3 ++-\n 1 file changed, 1 insertion(+), 2 deletions(-)",
                    diff = """--- a/notes.md
+++ b/notes.md
@@ -1,3 +1,2 @@
----
--- keep comment
+++ added note
 keep""",
                ),
            ),
        )
        var wellColor = Color.Unspecified
        setContent {
            HermesTheme(ColorScheme.Dark) {
                wellColor = Theme[colors][well]
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    Box(Modifier.fillMaxSize().testTag("sheet")) {
                        CheckpointsSheetView(
                            visible = true,
                            state = state,
                            onDiff = {},
                            onRestore = {},
                            running = false,
                            onDismiss = {},
                            initiallyExpanded = hash,
                        )
                    }
                }
            }
        }

        val pixels = onNodeWithTag("sheet").captureToImage().toPixelMap()
        fun rightEdgeColor(lineText: String): Color {
            val bounds = onNodeWithText(lineText).fetchSemanticsNode().boundsInRoot
            val x = (bounds.right - 4f).toInt().coerceIn(0, pixels.width - 1)
            val y = ((bounds.top + bounds.bottom) / 2f).toInt().coerceIn(0, pixels.height - 1)
            return pixels[x, y]
        }

        assertNotEquals(wellColor, rightEdgeColor("----"), "Removed '---' inside hunk must keep removed tint")
        assertNotEquals(wellColor, rightEdgeColor("--- keep comment"), "Removed '-- keep comment' inside hunk must keep removed tint")
        assertNotEquals(wellColor, rightEdgeColor("+++ added note"), "Added '++ added note' inside hunk must keep added tint")
    }

    @Test
    fun extremeSingleLineDiffDoesNotCrashConstraints() = runSkikoComposeUiTest(size = Size(360f, 800f)) {
        val hash = "9f2c1ab47e0d55aa"
        val hugeLine = "+" + "a".repeat(45_000)
        val state = CheckpointsState(
            list = Checkpoints(
                enabled = true,
                checkpoints = listOf(Checkpoint(hash, "2026-10-08T20:41:03+03:00", "before bundle edit")),
            ),
            diffs = mapOf(
                hash to CheckpointDiff(
                    stat = " bundle.min.js | 1 +\n 1 file changed, 1 insertion(+)",
                    diff = "--- a/bundle.min.js\n+++ b/bundle.min.js\n@@ -0,0 +1 @@\n$hugeLine",
                ),
            ),
        )
        setContent {
            HermesTheme(ColorScheme.Dark) {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    Box(Modifier.fillMaxSize()) {
                        CheckpointsSheetView(
                            visible = true,
                            state = state,
                            onDiff = {},
                            onRestore = {},
                            running = false,
                            onDismiss = {},
                            initiallyExpanded = hash,
                        )
                    }
                }
            }
        }

        onNodeWithText("bundle.min.js").assertExists()
    }

    @Test
    fun sampleCheckpointsToggleAndRenderInLightAndDark() {
        for (scheme in listOf(ColorScheme.Light, ColorScheme.Dark)) {
            runSkikoComposeUiTest(size = Size(1280f, 800f)) {
                setContent {
                    HermesTheme(scheme) {
                        CompositionLocalProvider(LocalDesktopLayout provides true) {
                            Box(Modifier.fillMaxSize()) {
                                CheckpointsSheetView(
                                    visible = true,
                                    state = PageSamples.checkpoints,
                                    onDiff = {},
                                    onRestore = {},
                                    running = false,
                                    onDismiss = {},
                                    initiallyExpanded = "9f2c1ab47e0d55aa",
                                )
                            }
                        }
                    }
                }

                onNodeWithText("backup.sh").assertExists()
                onNodeWithText("+3").assertExists()
                onNodeWithText("-1").assertExists()
                onNodeWithText("before patch backup.sh").performClick()
                onNodeWithText("backup.sh").assertDoesNotExist()
                onNodeWithText("before patch backup.sh").performClick()
                onNodeWithText("backup.sh").assertExists()
            }
        }
    }
}
