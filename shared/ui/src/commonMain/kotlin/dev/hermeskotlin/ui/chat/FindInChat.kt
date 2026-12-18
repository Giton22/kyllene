package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Search
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.TextInput
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.UnstyledTextField
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surfaceElevated
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * A request to open Find in chat from outside the chat: its options menu (no [query]: the bar opens as it was) or a
 * search of the chat list (the search's words, for the chat [sessionId] once it's the one open). Each request is new:
 * the same words asked again open the bar again.
 */
class FindRequest(val sessionId: String? = null, val query: String? = null)

/** Whether [request] opens the bar now: one not [taken] yet, for the chat open ([openId]) or for whichever is. */
internal fun takesFindRequest(request: FindRequest?, taken: FindRequest?, openId: String?): Boolean =
    request != null && request !== taken && (request.sessionId == null || request.sessionId == openId)

/**
 * Whether [request] still waits once [askedFor] is the chat asked for: a result's request is dropped when another chat,
 * or a new one (no id), is asked for in its place. The options menu's is for whichever chat is open.
 */
internal fun keepsFindRequest(request: FindRequest?, askedFor: String?): Boolean =
    request?.sessionId == null || request.sessionId == askedFor

/**
 * A chat the list's search found by what was said in it ([results] for [searchedFor]) opens with Find on those words;
 * null otherwise. Not one found by its id or title (no [SessionSummary.role]), or in a tool's output or a system note,
 * which Find doesn't look through: it would have nothing to show.
 */
internal fun searchFindRequest(searchedFor: String?, results: List<SessionSummary>?, sessionId: String): FindRequest? =
    searchedFor?.trim()?.takeIf { words -> words.isNotEmpty() && results.orEmpty().any { it.id == sessionId && it.role in FINDABLE_ROLES } }
        ?.let { FindRequest(sessionId, it) }

/** The roles of the search hits whose words Find can show: what the person and the agent said. */
private val FINDABLE_ROLES = setOf("user", "assistant")

/** Whether Find loads the whole chat for [query]: not for one character, which would match nearly every message. */
internal fun findLoadsWholeChat(query: String): Boolean = query.trim().length >= FIND_LOAD_MIN

/** The fewest characters Find loads the whole chat for, as the chat list's search asks. */
private const val FIND_LOAD_MIN = 2

/** Whether Find needs older pages loaded first: not on a saved copy, which can't say what came before it. */
internal fun wantsWholeChat(state: ChatState): Boolean = state.olderMessages && state.savedCopyAt == null

/** The words of [message] that Find in chat looks through; none for what isn't said (tool rows, events). */
internal fun findableText(message: ChatMessage): String = when (message) {
    is ChatMessage.User -> message.text
    is ChatMessage.Assistant -> message.transcriptText()
    is ChatMessage.Command -> "${message.command}\n${message.output}"
    is ChatMessage.Notice -> message.text
    is ChatMessage.Event -> ""
}

/**
 * The indexes of the [messages] that hold [query], ignoring case, oldest first; none for a blank query. With [everyWord]
 * (the bar opened on a search result's words), when no message holds the words together, the ones that hold every word
 * of it, as the chat list's search finds them.
 */
internal fun findMatches(messages: List<ChatMessage>, query: String, everyWord: Boolean = false): List<Int> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    val together = messages.indices.filter { findableText(messages[it]).contains(needle, ignoreCase = true) }
    val words = needle.split(WHITESPACE).filter { it.isNotEmpty() }
    if (!everyWord || together.isNotEmpty() || words.size < 2) return together
    return messages.indices.filter { i -> findableText(messages[i]).let { text -> words.all { text.contains(it, ignoreCase = true) } } }
}

/** Keeps [currentKey] when it is still in [matches], else falls back to the newest remaining match. */
internal fun resolveFoundMatch(matches: List<String>, currentKey: String?): Pair<String?, Int> {
    val index = matches.indexOf(currentKey)
    return if (index >= 0) currentKey to index else matches.lastOrNull() to matches.lastIndex
}

private val WHITESPACE = Regex("\\s+")

/**
 * Hermes Desktop's Ctrl+F: a field over the conversation, "3 of 12", and the way between matches. Enter goes to
 * the next (older) match, Shift+Enter back; Escape closes.
 */
@Composable
internal fun FindBar(
    query: TextFieldState,
    /** Which match is shown, from 0; meaningless while [total] is 0. */
    current: Int,
    total: Int,
    focus: FocusRequester,
    onStep: (older: Boolean) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** Takes the keyboard as it opens; a search result's bar doesn't, so the match isn't hidden under it. */
    focusOnOpen: Boolean = true,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    LaunchedEffect(Unit) { if (focusOnOpen) focus.requestFocus() }
    Row(
        modifier
            .fillMaxWidth()
            .background(Theme[colors][surfaceElevated], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(Lucide.Search, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(16.dp))
        UnstyledTextField(
            state = query,
            textStyle = Theme[typography][body],
            textColor = Theme[colors][textColor],
            cursorBrush = SolidColor(Theme[colors][accent]),
            selectionColors = LocalTextSelectionColors.current,
            lineLimits = TextFieldLineLimits.SingleLine,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 10.dp)
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Enter, Key.NumPadEnter -> true.also { onStep(!event.isShiftPressed) }
                        Key.Escape -> true.also { onClose() }
                        else -> false
                    }
                },
        ) {
            TextInput(placeholder = { Text(stringResource(Res.string.chat_find_placeholder), style = Theme[typography][body], color = Theme[colors][textTertiary]) })
        }
        if (query.text.isNotBlank()) {
            Text(
                if (total == 0) stringResource(Res.string.chat_find_none) else stringResource(Res.string.chat_find_position, current + 1, total),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
                modifier = Modifier.padding(end = 4.dp),
            )
        }
        IconButton(Lucide.ChevronUp, stringResource(Res.string.chat_find_previous), onClick = { onStep(true) }, enabled = total > 0, iconSize = 18.dp)
        IconButton(Lucide.ChevronDown, stringResource(Res.string.chat_find_next), onClick = { onStep(false) }, enabled = total > 0, iconSize = 18.dp)
        IconButton(Lucide.X, stringResource(Res.string.chat_find_close), onClick = onClose, iconSize = 18.dp)
    }
}
