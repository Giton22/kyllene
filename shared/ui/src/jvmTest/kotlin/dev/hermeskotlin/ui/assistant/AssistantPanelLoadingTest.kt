package dev.hermeskotlin.ui.assistant

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.v2.runComposeUiTest
import com.composeunstyled.theme.ColorScheme
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.designsystem.HermesTheme
import dev.hermeskotlin.ui.components.ProvideAppWords
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test

/** Loading waits before composing the spinner so quick call-ups run no animation and announce no premature "Loading". */
@OptIn(ExperimentalTestApi::class)
class AssistantPanelLoadingTest {

    private object NoOpActions : AssistantActions {
        override val composer = TextFieldState()
        override fun send(hideKeyboard: () -> Unit) = Unit
        override fun stop() = Unit
        override fun answer(request: InputRequest, result: JsonObject) = Unit
        override fun claimListening(show: Int) = false
        override fun toggleDictation(hideKeyboard: () -> Unit) = Unit
        override fun setIncludeScreen(include: Boolean) = Unit
        override fun startCircling() = Unit
        override fun dropCircled() = Unit
    }

    @Test
    fun loadingDoesNotComposeOrAnnounceTheSpinnerBeforeTheDelay() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent {
            HermesTheme(ColorScheme.Light) {
                ProvideAppWords {
                    AssistantCard(
                        state = AssistantCardState(phase = AssistantPhase.Loading),
                        actions = NoOpActions,
                        microphoneAllowed = false,
                        onOpenHerald = {},
                        onSignIn = {},
                        onAllowMicrophone = {},
                        onOpenScreenSettings = {},
                        onClose = {},
                    )
                }
            }
        }
        mainClock.advanceTimeBy(100)
        onNodeWithContentDescription("Loading").assertDoesNotExist()

        mainClock.advanceTimeBy(400)
        onNodeWithContentDescription("Loading").assertExists()
    }
}
