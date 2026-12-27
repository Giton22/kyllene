package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.BackgroundProcess
import dev.hermeskotlin.core.chat.SubagentRow
import dev.hermeskotlin.core.chat.SubagentStatus
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.ProvideAppLanguage
import dev.hermeskotlin.ui.applyAppLanguage
import dev.hermeskotlin.ui.preview.HeraldPreview
import dev.hermeskotlin.ui.preview.PageSamples
import dev.hermeskotlin.ui.preview.PreviewScene
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ProcessesSheetTest {
    @Test
    fun activeSubagentWithNoShellProcessesCanExpandItsActivity() = runComposeUiTest {
        val roster = mutableStateOf(listOf(SubagentRow(
            key = "fixture",
            goal = "Check documentation links",
            status = SubagentStatus.Running,
            activity = listOf("Read the link index", "Check the reference pages"),
        )))
        setContent {
            HermesTheme(ColorScheme.Dark) {
                ProcessesSheetView(
                    visible = true,
                    state = ProcessesState(processes = emptyList(), subagents = roster.value),
                    onKill = {},
                    onDismiss = {},
                )
            }
        }

        onNodeWithText("None running").assertDoesNotExist()
        onNodeWithText("Read the link index").assertDoesNotExist()
        onNodeWithText("Check documentation links").performClick()
        onNodeWithText("Read the link index").assertExists()
        runOnIdle { roster.value = emptyList() }
        onNodeWithText("Check documentation links").assertDoesNotExist()
        onNodeWithText("None running").assertExists()
    }

    private fun sheet(state: ProcessesState): @Composable () -> Unit = {
        HermesTheme(ColorScheme.Dark) { ProcessesSheetView(visible = true, state = state, onKill = {}, onDismiss = {}) }
    }

    @Test
    fun aSubagentsOwnChildrenCountAsRunning() = runComposeUiTest {
        val child = SubagentRow(key = "child", goal = "Check the reference pages", status = SubagentStatus.Running)
        val parent = SubagentRow(key = "parent", goal = "Check documentation links", status = SubagentStatus.Running, children = listOf(child))
        setContent(sheet(ProcessesState(processes = emptyList(), subagents = listOf(parent))))

        onNodeWithText("2 running").assertExists()
        onNodeWithText("Check the reference pages").assertExists()
    }

    @Test
    fun aChatBeforeItsFirstReplyGetsOneNote() = runComposeUiTest {
        setContent(sheet(ProcessesState(unavailable = true, subagentsUnavailable = true)))

        onNodeWithText("Available once this chat is connected and has had its first reply.").assertExists()
        onNodeWithText("Subagent status is unavailable.").assertDoesNotExist()
    }

    @Test
    fun anEmptyRosterBeforeTheProcessListStillWaits() = runComposeUiTest {
        val state = mutableStateOf(ProcessesState(subagents = emptyList()))
        setContent { sheet(state.value)() }

        onNodeWithText("None running").assertDoesNotExist()
        onNodeWithText("No background shell processes.").assertDoesNotExist()
        runOnIdle { state.value = state.value.withProcesses(emptyList()) }
        onNodeWithText("None running").assertExists()
        onNodeWithText("Nothing running.", substring = true).assertExists()
    }

    @Test
    fun unavailableSubagentRosterStillShowsShellProcesses() = runComposeUiTest {
        setContent {
            HermesTheme(ColorScheme.Light) {
                ProcessesSheetView(
                    visible = true,
                    state = ProcessesState(
                        processes = listOf(BackgroundProcess("proc_1", "fixture build", null, null, true, null, null, "")),
                        subagentsUnavailable = true,
                    ),
                    onKill = {},
                    onDismiss = {},
                )
            }
        }

        onNodeWithText("Subagent status is unavailable.").assertExists()
        onNodeWithText("fixture build").assertExists()
        onNodeWithText("None running").assertDoesNotExist()
    }

    @Test
    fun expandedOutputShowsCopyBarWithPhoneTouchTargetAndHidesItWhenBlank() = runSkikoComposeUiTest(
        size = Size(360f, 800f),
        density = Density(1f),
    ) {
        val withOutput = BackgroundProcess("proc_log", "rsync -a /src /dst", "/opt/backup", 48211, true, 120, null, "line 1\nline 2\n")
        val blankOutput = BackgroundProcess("proc_blank", "sleep 60", "/tmp", 48212, true, 10, null, "   \n  ")
        setContent {
            ProvideAppLanguage("en") {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    HermesTheme(ColorScheme.Dark) {
                        ProcessesSheetView(
                            visible = true,
                            state = ProcessesState(processes = listOf(withOutput, blankOutput), subagents = emptyList()),
                            onKill = {},
                            onDismiss = {},
                            initiallyExpanded = "proc_log",
                        )
                    }
                }
            }
        }

        waitUntil { onAllNodesWithText("proc_log").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("proc_log").assertIsDisplayed()
        val copyBounds = onNodeWithContentDescription("Copy").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(copyBounds.width >= 48.dp, "Copy button width ${copyBounds.width} < 48.dp on phone")
        assertTrue(copyBounds.height >= 48.dp, "Copy button height ${copyBounds.height} < 48.dp on phone")
        assertTrue(copyBounds.right <= 360.dp, "Copy button clipped past 360dp: $copyBounds")

        onNodeWithText("sleep 60").performClick()
        waitUntil { onAllNodesWithText("No output yet.").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("No output yet.").assertIsDisplayed()
        onNodeWithContentDescription("Copy").assertDoesNotExist()
    }

    @Test
    fun sectionLabelsAnnounceCountAndKeepCountVisibleInLongLocaleAtLargeFontScale() = runSkikoComposeUiTest(
        size = Size(360f, 800f),
        density = Density(1f, fontScale = 2.0f),
    ) {
        val previous = Locale.getDefault()
        val state = ProcessesState(
            processes = listOf(
                BackgroundProcess("proc_1", "rsync -a /src /dst", "/opt/backup/2026-10-03/photos", 4194304, true, null, null, "ok"),
                BackgroundProcess("proc_2", "pytest", "/srv/app", 48212, false, null, 0, "ok"),
            ),
            subagents = listOf(
                SubagentRow(key = "sub_1", goal = "Check links", status = SubagentStatus.Running),
            ),
            stopping = setOf("proc_1"),
        )
        try {
            setContent {
                ProvideAppLanguage("hu") {
                    CompositionLocalProvider(
                        LocalDesktopLayout provides false,
                        LocalDensity provides Density(1f, fontScale = 2.0f),
                    ) {
                        HermesTheme(ColorScheme.Light) {
                            ProcessesSheetView(visible = true, state = state, onKill = {}, onDismiss = {})
                        }
                    }
                }
            }

            waitUntil { onAllNodesWithText("PARANCSÉRTELMEZŐ-FOLYAMATOK", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithContentDescription("Parancsértelmező-folyamatok, 1").assertIsDisplayed()
            val labelBounds = onNodeWithText("PARANCSÉRTELMEZŐ-FOLYAMATOK", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val countNodes = onAllNodesWithText("1", useUnmergedTree = true).fetchSemanticsNodes()
            val shellCountBounds = countNodes.map { it.boundsInRoot }.firstOrNull {
                it.top < labelBounds.bottom.value && it.bottom > labelBounds.top.value
            }
            assertTrue(shellCountBounds != null, "Expected count badge next to shell section heading")
            assertTrue(shellCountBounds.width >= 6f, "Count badge was crushed: $shellCountBounds")
            assertTrue(shellCountBounds.right <= 360f, "Count badge overflowed 360dp: $shellCountBounds")
            val pidBounds = onNodeWithText("pid 4194304", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(pidBounds.right <= 360.dp, "PID badge overflowed 360dp: $pidBounds")
        } finally {
            applyAppLanguage(null)
            Locale.setDefault(previous)
        }
    }

    @Test
    fun statusMessageStaysVisibleInShortLandscapeWindow() = runSkikoComposeUiTest(
        size = Size(640f, 320f),
        density = Density(1f),
    ) {
        val state = PageSamples.processes.copy(message = "Couldn't stop it.")
        setContent {
            ProvideAppLanguage("en") {
                CompositionLocalProvider(LocalDesktopLayout provides false) {
                    HermesTheme(ColorScheme.Dark) {
                        ProcessesSheetView(
                            visible = true,
                            state = state,
                            onKill = {},
                            onDismiss = {},
                            initiallyExpanded = "proc_1",
                        )
                    }
                }
            }
        }

        waitUntil { onAllNodesWithText("Couldn't stop it.").fetchSemanticsNodes().isNotEmpty() }
        val messageBounds = onNodeWithText("Couldn't stop it.").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(messageBounds.bottom <= 320.dp, "Status message pushed off 320dp landscape screen: $messageBounds")
    }

    @Test
    fun processesPreviewFitsPhoneAndDesktopInBothThemes() {
        for (dark in listOf(false, true)) {
            runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
                val previous = Locale.getDefault()
                try {
                    setContent {
                        ProvideAppLanguage("en") {
                            CompositionLocalProvider(LocalDesktopLayout provides false) {
                                HeraldPreview(PreviewScene.Processes, dark = dark)
                            }
                        }
                    }
                    waitUntil { onAllNodesWithText("Subagents & Processes").fetchSemanticsNodes().isNotEmpty() }
                    onNodeWithText("2 running").assertIsDisplayed()
                    onNodeWithContentDescription("Finished, 1").assertIsDisplayed()
                    val procBounds = onNodeWithText("proc_1").assertIsDisplayed().getUnclippedBoundsInRoot()
                    val copyBounds = onAllNodesWithContentDescription("Copy")
                        .fetchSemanticsNodes()
                        .map { it.boundsInRoot }
                        .firstOrNull { it.top < procBounds.bottom.value && it.bottom > procBounds.top.value }
                    assertTrue(copyBounds != null, "Expected Copy button next to proc_1 on 360dp phone (dark=$dark)")
                    assertTrue(copyBounds.right <= 360f, "Copy clipped on 360dp phone (dark=$dark): $copyBounds")
                } finally {
                    applyAppLanguage(null)
                    Locale.setDefault(previous)
                }
            }

            runSkikoComposeUiTest(size = Size(1280f, 800f), density = Density(1f)) {
                val previous = Locale.getDefault()
                try {
                    setContent {
                        ProvideAppLanguage("en") {
                            CompositionLocalProvider(LocalDesktopLayout provides true) {
                                HeraldPreview(PreviewScene.Processes, dark = dark)
                            }
                        }
                    }
                    waitUntil { onAllNodesWithText("Subagents & Processes").fetchSemanticsNodes().isNotEmpty() }
                    onNodeWithText("2 running").assertIsDisplayed()
                    onNodeWithContentDescription("Finished, 1").assertIsDisplayed()
                    val procBounds = onNodeWithText("proc_1").assertIsDisplayed().getUnclippedBoundsInRoot()
                    val copyBounds = onAllNodesWithContentDescription("Copy")
                        .fetchSemanticsNodes()
                        .map { it.boundsInRoot }
                        .firstOrNull { it.top < procBounds.bottom.value && it.bottom > procBounds.top.value }
                    assertTrue(copyBounds != null, "Expected Copy button next to proc_1 on desktop (dark=$dark)")
                    assertTrue(copyBounds.right <= 1280f, "Copy clipped on desktop (dark=$dark): $copyBounds")
                } finally {
                    applyAppLanguage(null)
                    Locale.setDefault(previous)
                }
            }
        }
    }
}
