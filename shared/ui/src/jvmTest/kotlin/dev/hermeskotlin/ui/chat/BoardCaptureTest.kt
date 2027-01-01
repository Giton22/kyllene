package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class BoardCaptureTest {
    @Test
    fun onlyTheOwningTranscriptSwitchesUntilTheLastBoardLeaves() = runComposeUiTest {
        val scope = BoardCaptureScope()
        val other = BoardCaptureScope()
        var mask by mutableIntStateOf(0)
        setContent {
            CompositionLocalProvider(LocalBoardCapture provides scope) {
                Column {
                    BasicText(if (scope.backdropOnly) "backdrop" else "transcript")
                    for (id in listOf(1, 2)) if (mask and id != 0) key(id) {
                        LocalBoardCapture.current?.TrackBoard()
                        BasicText("board $id")
                    }
                }
            }
        }
        for (next in listOf(0, 1, 3, 2, 0, 2, 0)) {
            runOnIdle { mask = next }
            waitForIdle()
            onNodeWithText(if (next == 0) "transcript" else "backdrop").assertIsDisplayed()
            if (next != 0) onNodeWithText(if (next == 1) "board 1" else "board 2").assertIsDisplayed()
            runOnIdle { assertFalse(other.backdropOnly) }
        }
    }
}
