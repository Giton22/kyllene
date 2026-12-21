package dev.hermeskotlin.designsystem.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.hermesTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The desktop title bar sits on the window's root and reads each event after the app's controls (the Main pass),
 * counting an untaken one as the bar's. The system picks who gets a press from the event before it, so a hover
 * over a button in the bar's row has to reach the root taken, or the click turns into a window drag.
 */
@OptIn(ExperimentalTestApi::class)
class HandCursorHoverTest {
    @Test
    fun aHoverOverAHandCursorControlReachesTheRootTaken() = runSkikoComposeUiTest(size = Size(200f, 100f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        var clicks = 0
        setContent {
            Box(
                Modifier.fillMaxSize().testTag("window").pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                        }
                    }
                },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(32.dp).testTag("button").handCursor().clickable { clicks++ })
            }
        }

        val window = onNodeWithTag("window")
        window.performMouseInput { moveTo(Offset(4f, 4f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken, "a hover over the empty bar must stay the bar's, so it still drags")

        onNodeWithTag("button").performMouseInput { moveTo(center) }
        waitForIdle()
        assertEquals(true, lastHoverTaken, "a hover over a control must be taken, so the next press is the app's")

        onNodeWithTag("button").performMouseInput { moveBy(Offset(2f, 0f)) }
        waitForIdle()
        assertTrue(lastHoverTaken == true)

        onNodeWithTag("button").performMouseInput { click(center) }
        waitForIdle()
        assertEquals(1, clicks, "the control still gets its click")

        window.performMouseInput { moveTo(Offset(4f, 4f)) }
        waitForIdle()
        assertFalse(lastHoverTaken ?: true, "leaving the control gives the bar its hovers back")
    }

    @Test
    fun aDisabledHandCursorLeavesHoversToTheBar() = runSkikoComposeUiTest(size = Size(200f, 100f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        setContent {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                        }
                    }
                },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(32.dp).testTag("button").handCursor(enabled = false))
            }
        }

        onNodeWithTag("button").performMouseInput { moveTo(center) }
        waitForIdle()
        onNodeWithTag("button").performMouseInput { moveBy(Offset(2f, 0f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken)
    }

    @Test
    fun aHoverOverATextFieldReachesTheRootTaken() = runSkikoComposeUiTest(size = Size(320f, 120f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides true) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Light) {
                    Box(
                        Modifier.fillMaxSize().testTag("window").pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                                }
                            }
                        },
                    ) {
                        TextField(
                            state = rememberTextFieldState("hello"),
                            modifier = Modifier.padding(top = 12.dp, start = 16.dp, end = 16.dp).testTag("field"),
                        )
                    }
                }
            }
        }

        val window = onNodeWithTag("window")
        window.performMouseInput { moveTo(Offset(4f, 4f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken, "empty space above the field stays the title bar's")

        onNodeWithTag("field").performMouseInput { moveTo(Offset(center.x, top + 10f)) }
        waitForIdle()
        assertEquals(true, lastHoverTaken, "a hover over the upper part of a TextField must be taken")

        onNodeWithTag("field").performMouseInput { moveBy(Offset(4f, 0f)) }
        waitForIdle()
        assertEquals(true, lastHoverTaken)
    }

    @Test
    fun aDisabledTextFieldLeavesHoversToTheBar() = runSkikoComposeUiTest(size = Size(320f, 120f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides true) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Light) {
                    Box(
                        Modifier.fillMaxSize().pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                                }
                            }
                        },
                    ) {
                        TextField(
                            state = rememberTextFieldState("hello"),
                            enabled = false,
                            modifier = Modifier.padding(top = 12.dp, start = 16.dp, end = 16.dp).testTag("field"),
                        )
                    }
                }
            }
        }

        onNodeWithTag("field").performMouseInput { moveTo(Offset(center.x, top + 10f)) }
        waitForIdle()
        onNodeWithTag("field").performMouseInput { moveBy(Offset(4f, 0f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken)
    }

    @Test
    fun aHoverOverTheSidebarResizeGripReachesTheRootTaken() = runSkikoComposeUiTest(size = Size(800f, 200f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides true) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Light) {
                    val state = rememberSidebarState(initialDockedOpen = true)
                    Box(
                        Modifier.fillMaxSize().testTag("window").pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                                }
                            }
                        },
                    ) {
                        SidebarLayout(
                            state = state,
                            dockedBreakpoint = 600.dp,
                            dockedWidth = 260.dp,
                            onDockedWidthChange = {},
                            sidebar = { Box(Modifier.fillMaxSize()) },
                            content = { Box(Modifier.fillMaxSize()) },
                        )
                    }
                }
            }
        }

        waitForIdle()
        val window = onNodeWithTag("window")
        window.performMouseInput { moveTo(Offset(40f, 20f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken, "empty sidebar top bar must stay the title bar's")

        window.performMouseInput { moveTo(Offset(260f, 20f)) }
        waitForIdle()
        assertEquals(true, lastHoverTaken, "the docked sidebar resize grip in the top 40dp must take hover")

        window.performMouseInput { moveTo(Offset(320f, 20f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken, "empty content top bar must stay the title bar's")
    }

    @Test
    fun aHoverOverTheDrawerScrimReachesTheRootTaken() = runSkikoComposeUiTest(size = Size(480f, 200f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        lateinit var sidebarState: SidebarState
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides true) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Light) {
                    sidebarState = rememberSidebarState(initialDockedOpen = false)
                    LaunchedEffect(Unit) { sidebarState.open() }
                    Box(
                        Modifier.fillMaxSize().testTag("window").pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                                }
                            }
                        },
                    ) {
                        SidebarLayout(
                            state = sidebarState,
                            dockedBreakpoint = 600.dp,
                            sidebar = { Box(Modifier.fillMaxSize()) },
                            content = { Box(Modifier.fillMaxSize()) },
                        )
                    }
                }
            }
        }

        waitForIdle()
        assertTrue(sidebarState.isOpen)
        val window = onNodeWithTag("window")
        window.performMouseInput { moveTo(Offset(440f, 20f)) }
        waitForIdle()
        assertEquals(true, lastHoverTaken, "the drawer dismiss scrim in the top 40dp must take hover")

        window.performMouseInput { click(Offset(440f, 20f)) }
        waitForIdle()
        assertFalse(sidebarState.isOpen, "clicking the scrim in the top 40dp still closes the drawer")
    }

    @Test
    fun aHoverOverASelectedSegmentReachesTheRootTaken() = runSkikoComposeUiTest(size = Size(320f, 120f), testTimeout = 10.seconds) {
        var lastHoverTaken: Boolean? = null
        setContent {
            CompositionLocalProvider(LocalDesktopLayout provides true) {
                hermesTheme(AccentPalette.Blue)(ColorScheme.Light) {
                    Box(
                        Modifier.fillMaxSize().testTag("window").pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    if (event.type == PointerEventType.Move) lastHoverTaken = event.changes.all { it.isConsumed }
                                }
                            }
                        },
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        SegmentedControl(
                            options = listOf("7d", "30d"),
                            selected = "7d",
                            onSelect = {},
                            optionLabel = { it },
                            modifier = Modifier.padding(top = 6.dp).width(200.dp).testTag("segments"),
                        )
                    }
                }
            }
        }

        val window = onNodeWithTag("window")
        window.performMouseInput { moveTo(Offset(4f, 4f)) }
        waitForIdle()
        assertEquals(false, lastHoverTaken)

        val bounds = onNodeWithTag("segments").fetchSemanticsNode().boundsInWindow
        // Left half is the currently selected "7d" option.
        window.performMouseInput { moveTo(Offset(bounds.left + bounds.width * 0.25f, bounds.top + bounds.height * 0.5f)) }
        waitForIdle()
        assertEquals(true, lastHoverTaken, "hovering the selected segment must still claim hover")
    }
}
