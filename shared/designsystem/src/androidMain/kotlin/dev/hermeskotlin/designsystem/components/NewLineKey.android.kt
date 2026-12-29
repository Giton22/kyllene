package dev.hermeskotlin.designsystem.components

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange

actual fun Modifier.commitComposingOnEnter(state: TextFieldState, inputTransformation: InputTransformation?): Modifier = onPreviewKeyEvent { event ->
    val plainEnter = event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter) &&
        !event.isShiftPressed && !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed
    if (!plainEnter) return@onPreviewKeyEvent false
    val composing = state.composition ?: return@onPreviewKeyEvent false
    // A keyboard that has finished a word still holds something as its composing text: SwiftKey keeps the
    // auto-space, others an empty region. There is no word of the user's to commit there, and reworking the
    // buffer under the keyboard makes it re-apply that text over the line break, so the key reads as doing
    // nothing but a flash. Leave those to the keyboard, whose own Enter inserts the line break (#692).
    if (state.text.substring(composing.min, composing.max).isBlank()) return@onPreviewKeyEvent false
    state.edit {
        val start = selection.min
        replace(start, selection.max, "\n")
        selection = TextRange(start + 1)
        inputTransformation?.run { transformInput() }
    }
    true
}
