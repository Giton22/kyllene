package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.GoalContract
import dev.hermeskotlin.core.chat.GoalControl
import dev.hermeskotlin.core.chat.GoalGate
import dev.hermeskotlin.core.chat.HeartbeatControl
import dev.hermeskotlin.core.chat.LoopControl
import dev.hermeskotlin.core.chat.SessionControl
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.ui.ProvideAppLanguage
import dev.hermeskotlin.ui.applyAppLanguage
import dev.hermeskotlin.ui.preview.HeraldPreview
import dev.hermeskotlin.ui.preview.PreviewScene
import java.util.Locale
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SessionControlPanelTest {

    private val beforeLocale = Locale.getDefault()

    @AfterTest
    fun restoreLocale() {
        applyAppLanguage(null)
        Locale.setDefault(beforeLocale)
    }

    private fun emptyContract() = GoalContract("", "", "", "", "")

    private fun goal(
        title: String = "Ship the session control sheet",
        status: String = "active",
        turnsUsed: Int = 4,
        maxTurns: Int = 20,
        contract: GoalContract = emptyContract(),
        subgoals: List<String> = emptyList(),
        gates: List<GoalGate> = emptyList(),
        lastVerdict: String? = null,
        lastReason: String? = null,
    ) = GoalControl(
        title = title,
        status = status,
        turnsUsed = turnsUsed,
        maxTurns = maxTurns,
        contract = contract,
        subgoals = subgoals,
        gates = gates,
        pausedReason = null,
        lastVerdict = lastVerdict,
        lastReason = lastReason,
        waitBarrier = null,
        updatedAt = null,
    )

    @Test
    fun addingASubgoalKeepsTextTypedWhileWaiting() = runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
        val control = mutableStateOf(SessionControl(goal(), null, null, "r1"))
        var sent: String? = null
        setContent {
            ProvideAppLanguage("en") {
                HermesTheme(ColorScheme.Dark) {
                    SessionControlSheetView(
                        visible = true, control = control.value, busy = null, error = null,
                        onAction = { _, text, _ -> sent = text }, onDismiss = {},
                    )
                }
            }
        }
        val field = onNode(hasSetTextAction())
        field.performTextReplacement("First")
        onNodeWithText("Add").performClick()
        field.performTextReplacement("Second")
        runOnIdle { control.value = SessionControl(goal(subgoals = listOf(checkNotNull(sent))), null, null, "r2") }
        onNodeWithText("First").assertIsDisplayed()
        onNodeWithText("Second").assertIsDisplayed()
    }

    @Test
    fun sectionHeaderKeepsEyebrowSingleLineWhenStatusPillIsLongAt360dp() {
        val control = SessionControl(
            goal = null,
            loop = LoopControl(
                prompt = "Check deploy status",
                status = "active",
                selfPaced = false,
                intervalSeconds = 1800.0,
                times = 4,
                until = "",
                ticksFired = 1,
                lastFiredAt = 0.0,
                nextDueAt = 0.0,
                awaitingResponse = false,
                deferredByGoal = true,
                pausedReason = null,
                lastStopReason = null,
            ),
            heartbeat = HeartbeatControl(
                prompt = "Check notifications",
                status = "active",
                intervalSeconds = 12 * 3600 + 30 * 60,
                lastFiredAt = 0.0,
                fireCount = 1,
            ),
            revision = "r1",
        )
        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f, fontScale = 1.5f)) {
            setContent {
                ProvideAppLanguage("fr") {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 1.5f)) {
                        HermesTheme(ColorScheme.Dark) {
                            Box(Modifier.fillMaxSize()) {
                                SessionControlSheetView(
                                    visible = true,
                                    control = control,
                                    busy = null,
                                    error = null,
                                    onAction = { _, _, _ -> },
                                    onDismiss = {},
                                )
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("HEARTBEAT")).fetchSemanticsNodes().isNotEmpty() }
            val headerBounds = onNodeWithText("HEARTBEAT").fetchSemanticsNode().boundsInRoot
            val pillBounds = onNode(hasText("Toutes les 12 h 30 min", substring = true)).fetchSemanticsNode().boundsInRoot
            assertTrue(headerBounds.height < 30f, "HEARTBEAT eyebrow wrapped across lines at 360dp 1.5x font scale: $headerBounds")
            assertTrue(pillBounds.left >= headerBounds.right, "Status pill overlapped eyebrow: header=$headerBounds pill=$pillBounds")
            assertTrue(pillBounds.right <= 360f, "Status pill overflowed 360dp: $pillBounds")
        }
    }

    @Test
    fun freshGoalProgressKeepsZeroPercentRightAligned() {
        val control = SessionControl(
            goal = goal(turnsUsed = 0, maxTurns = 20),
            loop = null,
            heartbeat = null,
            revision = "r2",
        )
        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
            setContent {
                ProvideAppLanguage("en") {
                    HermesTheme(ColorScheme.Dark) {
                        Box(Modifier.fillMaxSize()) {
                            SessionControlSheetView(
                                visible = true,
                                control = control,
                                busy = null,
                                error = null,
                                onAction = { _, _, _ -> },
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitUntil { onAllNodesWithText("0%").fetchSemanticsNodes().isNotEmpty() }
            val zeroBounds = onNodeWithText("0%").fetchSemanticsNode().boundsInRoot
            assertTrue(zeroBounds.left > 180f, "Expected 0% to stay right-aligned on a fresh goal, got $zeroBounds")
            assertTrue(zeroBounds.right <= 360f, "0% overflowed 360dp: $zeroBounds")
        }
    }

    @Test
    fun goalProgressPercentageRoundsInsteadOfTruncating() {
        val control = SessionControl(
            goal = goal(turnsUsed = 53, maxTurns = 100),
            loop = null,
            heartbeat = null,
            revision = "r3",
        )
        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
            setContent {
                ProvideAppLanguage("en") {
                    HermesTheme(ColorScheme.Dark) {
                        Box(Modifier.fillMaxSize()) {
                            SessionControlSheetView(
                                visible = true,
                                control = control,
                                busy = null,
                                error = null,
                                onAction = { _, _, _ -> },
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitUntil { onAllNodes(hasText("53 of 100", substring = true)).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("53%").assertIsDisplayed()
        }
    }

    @Test
    fun whitespaceOnlyContractDoesNotRenderEmptyCard() {
        fun titleToSubgoalsGap(contract: GoalContract): Float {
            var gap = -1f
            val control = SessionControl(
                goal = goal(turnsUsed = 0, maxTurns = 0, contract = contract, subgoals = listOf("One criterion")),
                loop = null,
                heartbeat = null,
                revision = "r4",
            )
            runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
                setContent {
                    ProvideAppLanguage("en") {
                        HermesTheme(ColorScheme.Dark) {
                            Box(Modifier.fillMaxSize()) {
                                SessionControlSheetView(
                                    visible = true,
                                    control = control,
                                    busy = null,
                                    error = null,
                                    onAction = { _, _, _ -> },
                                    onDismiss = {},
                                )
                            }
                        }
                    }
                }
                waitUntil { onAllNodesWithText("SUB-GOALS").fetchSemanticsNodes().isNotEmpty() }
                val titleBounds = onNodeWithText("Ship the session control sheet").fetchSemanticsNode().boundsInRoot
                val subgoalsBounds = onNodeWithText("SUB-GOALS").fetchSemanticsNode().boundsInRoot
                gap = subgoalsBounds.top - titleBounds.bottom
            }
            return gap
        }

        val emptyGap = titleToSubgoalsGap(emptyContract())
        val whitespaceGap = titleToSubgoalsGap(GoalContract("   ", "\n", "\t", "", ""))
        assertTrue(
            abs(whitespaceGap - emptyGap) < 2f,
            "Whitespace-only contract rendered extra space (emptyGap=$emptyGap, whitespaceGap=$whitespaceGap)",
        )
    }

    @Test
    fun statusCalloutStripeDrawsOnStartEdgeInRtl() {
        val control = SessionControl(
            goal = goal(
                turnsUsed = 0,
                maxTurns = 0,
                lastVerdict = "blocked",
                lastReason = "Build failed on CI",
            ),
            loop = null,
            heartbeat = null,
            revision = "r5",
        )
        runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
            setContent {
                ProvideAppLanguage("en") {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                        HermesTheme(ColorScheme.Dark) {
                            Box(Modifier.fillMaxSize()) {
                                SessionControlSheetView(
                                    visible = true,
                                    control = control,
                                    busy = null,
                                    error = null,
                                    onAction = { _, _, _ -> },
                                    onDismiss = {},
                                )
                            }
                        }
                    }
                }
            }
            waitUntil { onAllNodesWithText("Build failed on CI").fetchSemanticsNodes().isNotEmpty() }
            val textBounds = onNodeWithText("Build failed on CI").fetchSemanticsNode().boundsInRoot
            val pixels = onAllNodes(isRoot()).onLast().captureToImage()
            val y = ((textBounds.top + textBounds.bottom) / 2f).toInt().coerceIn(0, pixels.height - 1)
            val row = IntArray(pixels.width)
            pixels.readPixels(row, startX = 0, startY = y, width = pixels.width, height = 1)
            fun isDangerRed(argb: Int): Boolean {
                val c = Color(argb)
                return c.red > 0.75f && c.green < 0.45f && c.blue < 0.45f
            }
            val redXs = row.indices.filter { isDangerRed(row[it]) }
            assertTrue(redXs.isNotEmpty(), "Expected danger accent stripe pixels at y=$y")
            assertTrue(redXs.all { it > 180 }, "In RTL, callout stripe should be on the right (start) edge, found red pixels at $redXs")
        }
    }

    @Test
    fun previewScenesFitPhoneAndDesktopInBothThemes() {
        for (dark in listOf(false, true)) {
            runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
                setContent {
                    ProvideAppLanguage("en") {
                        HeraldPreview(PreviewScene.Goal, dark = dark)
                    }
                }
                waitUntil { onAllNodesWithText("Goal and loops").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("GOAL").assertIsDisplayed()
                onNodeWithText("Working").assertIsDisplayed()
                onNodeWithText("4 of 20 turns").assertIsDisplayed()
                onNodeWithText("20%").assertIsDisplayed()
                onNodeWithText("exit 1").performScrollTo().assertIsDisplayed()
                val pill = onNodeWithText("Working").fetchSemanticsNode().boundsInRoot
                assertTrue(pill.right <= 360f, "Working pill overflowed 360dp (dark=$dark): $pill")
            }

            runSkikoComposeUiTest(size = Size(360f, 800f), density = Density(1f)) {
                setContent {
                    ProvideAppLanguage("en") {
                        HeraldPreview(PreviewScene.GoalStrip, dark = dark)
                    }
                }
                waitUntil { onAllNodes(hasContentDescription("Goal · Working", substring = true)).fetchSemanticsNodes().isNotEmpty() }
                val stripNode = onNode(hasContentDescription("Goal · Working", substring = true)).fetchSemanticsNode().boundsInRoot
                assertTrue(stripNode.left >= 0f && stripNode.right <= 360f, "Goal strip overflowed 360dp (dark=$dark): $stripNode")
            }

            runSkikoComposeUiTest(size = Size(1280f, 800f), density = Density(1f)) {
                setContent {
                    ProvideAppLanguage("en") {
                        CompositionLocalProvider(LocalDesktopLayout provides true) {
                            HeraldPreview(PreviewScene.Goal, dark = dark)
                        }
                    }
                }
                waitUntil { onAllNodesWithText("Goal and loops").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("GOAL").assertIsDisplayed()
                onNodeWithText("exit 1").performScrollTo().assertIsDisplayed()
                val pill = onNodeWithText("Working").fetchSemanticsNode().boundsInRoot
                assertTrue(pill.right <= 1280f, "Working pill overflowed 1280dp (dark=$dark): $pill")
            }
        }
    }
}
