package dev.hermeskotlin.ui.voice

import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.voice.LiveAudioOutput
import dev.hermeskotlin.core.voice.LiveAudioRoute
import dev.hermeskotlin.core.voice.LiveAudioRouteKind
import dev.hermeskotlin.core.voice.LiveAudioRoutes
import dev.hermeskotlin.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class CallAudioOutputButtonTest {
    @Test
    fun aRejectedSwitchShowsAnErrorAndAnOpenPickerClosesWhenOnlyOneRouteRemains() = runComposeUiTest {
        val output = FakeOutput()
        setContent {
            HermesTheme(ColorScheme.Dark) {
                CallAudioOutputButton(output) { label, _, open ->
                    BasicText(label, Modifier.clickable(onClick = open))
                }
            }
        }

        onNodeWithText("Audio output").performClick()
        onNodeWithText("Phone earpiece").performClick()
        onNodeWithText("Audio output").performClick()
        onNodeWithText("Phone earpiece").performClick()
        runOnIdle {
            assertEquals(listOf(1), output.requests)
            output.result.complete(false)
        }
        onNodeWithText("Couldn’t switch audio output.").assertExists()

        onNodeWithText("Audio output").performClick()
        onNodeWithText("Phone earpiece").assertExists()
        runOnIdle { output.state.value = LiveAudioRoutes(listOf(speaker), selectedId = speaker.id) }
        onNodeWithText("Phone earpiece").assertDoesNotExist()
        onNodeWithText("Audio output").assertDoesNotExist()
    }

    @Test
    fun aTallErrorFitsAboveTheAnchorAndFallsBelowItWhenNeeded() {
        val position = CallAudioErrorPosition(above = true, gap = 8)
        val window = IntSize(360, 720)
        val toast = IntSize(220, 90)
        fun top(anchor: IntRect) =
            position.calculatePosition(anchor, window, LayoutDirection.Ltr, toast).y

        assertEquals(402, top(IntRect(140, 500, 188, 548)))
        assertEquals(80, top(IntRect(140, 24, 188, 72)))
    }

    private class FakeOutput : LiveAudioOutput {
        override val state = MutableStateFlow(LiveAudioRoutes(listOf(earpiece, speaker), selectedId = speaker.id))
        val requests = mutableListOf<Int>()
        val result = CompletableDeferred<Boolean>()

        override suspend fun select(id: Int): Boolean {
            requests += id
            return result.await()
        }
    }

    private companion object {
        val earpiece = LiveAudioRoute(1, LiveAudioRouteKind.Earpiece)
        val speaker = LiveAudioRoute(2, LiveAudioRouteKind.Speaker)
    }
}
