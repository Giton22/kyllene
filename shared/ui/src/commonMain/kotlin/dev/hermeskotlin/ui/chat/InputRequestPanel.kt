package dev.hermeskotlin.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.composeunstyled.UnstyledButton
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.designsystem.components.CopyButton
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.inverse
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.onInverse
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.warningSoft
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import dev.hermeskotlin.ui.LocalFocusHeld
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutHandler
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import dev.hermeskotlin.ui.CopyableOnDesktop
import dev.hermeskotlin.ui.isDesktop
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Circle
import com.composables.icons.lucide.CircleCheck
import com.composables.icons.lucide.CircleStop
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageCircleQuestion
import com.composables.icons.lucide.RectangleEllipsis
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.SquareCheck
import com.composeunstyled.Text
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ApprovalChoice
import dev.hermeskotlin.core.chat.ClarifyQuestion
import dev.hermeskotlin.core.chat.InputAnswers
import dev.hermeskotlin.core.chat.ConnectionRequest
import dev.hermeskotlin.core.chat.InstallState
import dev.hermeskotlin.core.chat.McpInstall
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.TextField
import dev.hermeskotlin.designsystem.heading
import dev.hermeskotlin.designsystem.input
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Takes the composer's place while the agent waits on a person: the oldest open request first, the
 * rest queued behind it. Answering sends one response; another client answering first makes the
 * gateway withdraw the request, and the panel moves on. [onStop] keeps the task's Stop within reach
 * while the composer is hidden.
 *
 * An approval or a question can be minimized to a pill, to read the chat behind it; the pill brings the
 * card back with what was picked and typed. A request that wasn't open when it was minimized opens the card again.
 */
@Composable
internal fun InputRequestPanel(
    requests: List<InputRequest>,
    connected: Boolean,
    onAnswer: (InputRequest, JsonObject) -> Unit,
    onStop: (() -> Unit)? = null,
) {
    val request = requests.firstOrNull() ?: return
    // The requests open when the card was minimized; null while it shows. Saved, so a rotation keeps the pill.
    var minimizedWith by rememberSaveable(stateSaver = MinimizedWithSaver) { mutableStateOf<Set<String>?>(null) }
    // A card shown again, by a request that came since or by a password or login in front, is shown for good:
    // it doesn't fold back when that one goes.
    if (minimizedWith != null && !isMinimized(minimizedWith, requests)) SideEffect { minimizedWith = null }
    // Out here, so what was started on a question outlives the card while it's a pill.
    val draft = remember(request.id) { (request as? InputRequest.Clarify)?.let { ClarifyDraft(it.questions) } }
    val more = (requests.size - 1).takeIf { it > 0 }?.let { stringResource(Res.string.chat_requests_more, it) }
    if (isMinimized(minimizedWith, requests)) {
        RequestPill(request, more, onRestore = { minimizedWith = null })
        return
    }
    val onMinimize = { minimizedWith = requests.mapTo(HashSet()) { it.id } }.takeIf { request.minimizable }
    RequestCard(question = request is InputRequest.Clarify) {
        // Keyed, so nothing carries over to the next request: a password shown with the eye stays hidden.
        key(request.id) {
            when (request) {
                is InputRequest.Approval -> ApprovalContent(request, more, connected, onStop.takeIf { connected }, onMinimize) { onAnswer(request, it) }
                is InputRequest.Clarify -> if (draft != null) {
                    ClarifyContent(request, draft, more, connected, onStop.takeIf { connected }, onMinimize) { onAnswer(request, it) }
                }
                is InputRequest.Secret -> SecretContent(request, more, connected, onStop.takeIf { connected }) { onAnswer(request, it) }
                is InputRequest.VaultSaveLogin -> SaveLoginContent(request, more, connected, onStop.takeIf { connected }) { onAnswer(request, it) }
            }
        }
    }
}

@Composable
internal fun ConnectionPanel(
    request: ConnectionRequest,
    connected: Boolean,
    answer: (ConnectionRequest, String?, Boolean, Map<String, String>) -> Unit,
) {
    key(request.id) {
        var armed by remember(request.seq) { mutableStateOf(false) }
        LaunchedEffect(request.seq) {
            delay(APPROVAL_ARM_DELAY_MS)
            armed = true
        }
        val ready = connected && armed && request.sending == null
        RequestCard(question = false) {
            Header(Lucide.ShieldAlert, Theme[colors][warning], Theme[colors][warningSoft], stringResource(Res.string.chat_mcp_install), null)
            if (request.rejected) Text(stringResource(Res.string.chat_mcp_rejected))
            else if (request.unconfirmed) Text(stringResource(Res.string.chat_mcp_unconfirmed))
            else if (request.sending != null) Text(stringResource(Res.string.chat_mcp_waiting))
            for (server in request.installs) {
                key(server.name, server.launch, server.fields, server.directory, server.environment, server.remote) {
                    InstallRow(server, ready) { allow, values -> answer(request, server.name, allow, values) }
                }
            }
            if (request.canContinue) {
                Text(stringResource(Res.string.chat_mcp_continue_hint))
                AnswerPill(stringResource(Res.string.chat_mcp_continue), false, ready, { answer(request, null, false, emptyMap()) }, Modifier)
            }
        }
    }
}

@Composable
private fun InstallRow(server: McpInstall, ready: Boolean, answer: (Boolean, Map<String, String>) -> Unit) {
    Text(server.name, style = Theme[typography][label].copy(fontWeight = FontWeight.SemiBold))
    val status = when (server.state) {
        InstallState.Installing -> Res.string.chat_mcp_installing
        InstallState.Connected -> Res.string.chat_mcp_connected
        InstallState.Unavailable -> Res.string.chat_mcp_unavailable
        InstallState.Skipped -> Res.string.chat_mcp_skipped
        InstallState.Failed -> Res.string.chat_mcp_failed
        InstallState.Expired -> Res.string.chat_mcp_expired
        InstallState.Pending -> null
    }
    status?.let { Text(stringResource(it)) }
    var expanded by remember { mutableStateOf(false) }
    // Keep edits across an attempt for the same setup, never in saved UI or chat state.
    val drafts = remember(expanded) {
        if (expanded) server.fields.associate { it.name to TextFieldState(it.initial) } else emptyMap()
    }
    DisposableEffect(drafts) { onDispose { drafts.values.forEach { it.clearText() } } }
    val link = server.browser
    if (link != null) {
        val handler = LocalUriHandler.current
        var failed by remember(link.url) { mutableStateOf(false) }
        if (failed) Text(stringResource(Res.string.chat_mcp_desktop))
        else AnswerPill(stringResource(Res.string.sessions_mcp_browser, link.host), true, ready, {
            failed = runCatching { handler.openUri(link.url) }.isFailure
        }, Modifier)
        return
    }
    if (!server.actionable) {
        if (server.state == InstallState.Pending || server.state == InstallState.Failed) Text(stringResource(Res.string.chat_mcp_desktop))
        return
    }
    Text(stringResource(if (server.remote) Res.string.chat_mcp_contact else Res.string.chat_mcp_run))
    SelectionContainer {
        Column {
            Text(requireNotNull(server.launch), style = Theme[typography][code])
            server.directory?.let { Text(stringResource(Res.string.chat_mcp_directory, it)) }
            if (server.environment.isNotEmpty()) Text(stringResource(Res.string.chat_mcp_env, server.environment.joinToString()))
        }
    }
    if (expanded || server.fields.isEmpty()) server.instructions?.let { Text(it) }
    if (expanded) {
        for (field in server.fields) {
            TextField(
                state = drafts.getValue(field.name),
                label = field.label,
                enabled = ready,
                password = field.secret,
                supportingText = if (field.required) stringResource(Res.string.chat_mcp_required) else null,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            )
        }
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        if (expanded) AnswerPill(stringResource(Res.string.common_back), false, ready, { expanded = false }, Modifier)
        AnswerPill(stringResource(Res.string.chat_skip), false, ready, { answer(false, emptyMap()) }, Modifier)
        if (!expanded && server.fields.isNotEmpty()) {
            AnswerPill(stringResource(Res.string.chat_mcp_setup), true, ready, { expanded = true }, Modifier)
        } else {
            val label = if (server.state == InstallState.Failed) Res.string.chat_retry else Res.string.chat_mcp_allow
            val valid = server.fields.all { !it.required || drafts.getValue(it.name).text.isNotBlank() }
            AnswerPill(stringResource(label), true, ready && valid, {
                answer(true, drafts.mapValues { it.value.text.toString() })
            }, Modifier)
        }
    }
}

@Composable
private fun RequestCard(question: Boolean, content: @Composable () -> Unit) {
    // A floating card ringed in the request's own soft tint: amber for what needs care, the accent for a question.
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val ring = Theme[colors][if (question) accentSoft else warningSoft]
    val focusInside = remember { mutableStateOf(false) }
    CompositionLocalProvider(LocalFocusInPanel provides focusInside) {
    Box(
        Modifier
            .fillMaxWidth()
            .onFocusChanged { focusInside.value = it.hasFocus }
            .navigationBarsPadding()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp)
            .shadow(16.dp, shape, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.16f))
            .clip(shape)
            .background(Theme[colors][surface])
            .border(1.dp, ring, shape),
    ) {
        Column(
            Modifier.heightIn(max = 460.dp).verticalScrollWithBar().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            content()
        }
    }
    }
}

/** Saves [InputRequestPanel]'s minimized requests as a list of ids, which a saved state can hold. */
private val MinimizedWithSaver = Saver<Set<String>?, ArrayList<String>>(
    save = { with -> with?.let(::ArrayList) },
    restore = { it.toSet() },
)

/** Whether this request's card can be minimized to a pill: an approval or a question, not a password or a login to save. */
internal val InputRequest.minimizable: Boolean
    get() = this is InputRequest.Approval || this is InputRequest.Clarify

/**
 * Whether the panel shows as a pill: it was minimized with [minimizedWith] open, no request has come since, and
 * the one in front can be minimized. One answered elsewhere meanwhile leaves it a pill.
 */
internal fun isMinimized(minimizedWith: Set<String>?, requests: List<InputRequest>): Boolean =
    minimizedWith != null && requests.firstOrNull()?.minimizable == true && requests.all { it.id in minimizedWith }

/**
 * The open request, minimized: what waits, how many more, and an up arrow. A tap anywhere on it brings the card
 * back, where it's answered.
 */
@Composable
private fun RequestPill(request: InputRequest, more: String?, onRestore: () -> Unit) {
    val question = request is InputRequest.Clarify
    val ring = Theme[colors][if (question) accentSoft else warningSoft]
    val restore = stringResource(Res.string.chat_request_restore)
    Box(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .heightIn(min = MinTouchTarget)
                .shadow(12.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.16f))
                .clip(CircleShape)
                .background(Theme[colors][surface])
                .border(1.dp, ring, CircleShape)
                .handCursor()
                .clickable(role = Role.Button, onClickLabel = restore, onClick = onRestore)
                .padding(start = 8.dp, end = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(28.dp).background(ring, CircleShape), contentAlignment = Alignment.Center) {
                UnstyledIcon(
                    if (question) Lucide.MessageCircleQuestion else Lucide.ShieldAlert,
                    contentDescription = null,
                    tint = Theme[colors][if (question) accentText else warning],
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                stringResource(if (question) Res.string.chat_request_pill_question else Res.string.chat_request_pill_approval),
                style = Theme[typography][label].copy(fontWeight = FontWeight.SemiBold),
                color = Theme[colors][textColor],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (more != null) Text(more, style = Theme[typography][caption], color = Theme[colors][textTertiary], maxLines = 1)
            // The pill says what a tap does; the arrow only shows it.
            UnstyledIcon(Lucide.ChevronUp, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(18.dp))
        }
    }
}

/** Whether the focus is in the panel, so a question can move it on to its next field. */
private val LocalFocusInPanel = staticCompositionLocalOf<State<Boolean>> { mutableStateOf(false) }

/** Whether the panel may take the keys: nothing outside it has the focus, as a search or a dialog's field would. */
@Composable
private fun keysFree(): () -> Boolean {
    val held = LocalFocusHeld.current
    val inside = LocalFocusInPanel.current
    return { !held.value || inside.value }
}

/**
 * On the desktop, focuses [requester] as the panel shows and again as [key] changes, unless the user is typing
 * somewhere else; a frame or two first, for the composer it took the place of to let the focus go.
 */
@Composable
private fun FocusWhenFree(requester: FocusRequester, key: Any? = Unit) {
    if (!isDesktop) return
    val free = keysFree()
    LaunchedEffect(key) {
        withFrameNanos {}
        withFrameNanos {}
        if (free()) runCatching { requester.requestFocus() }
    }
}

/** The request's icon in a tile of its soft tint, its title, and under it what it's about when there's a line to say. */
@Composable
private fun Header(
    icon: ImageVector,
    tint: Color,
    soft: Color,
    title: String,
    trailing: String?,
    onStop: (() -> Unit)? = null,
    subtitle: String? = null,
    onMinimize: (() -> Unit)? = null,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(soft, RoundedCornerShape(Theme[radii][radiusSmall])), contentAlignment = Alignment.Center) {
            UnstyledIcon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Theme[typography][heading], color = Theme[colors][textColor])
            subtitle?.let { Text(it, style = Theme[typography][caption], color = Theme[colors][textTertiary]) }
        }
        if (trailing != null) Text(trailing, style = Theme[typography][caption], color = Theme[colors][textTertiary])
        // In the top corner: folds the card to a pill, so the chat behind it can be read.
        if (onMinimize != null) {
            IconButton(Lucide.ChevronDown, contentDescription = stringResource(Res.string.chat_request_minimize), onClick = onMinimize)
        }
    }
    // On a line of its own, so the title and what it's about keep the width.
    if (onStop != null) {
        Button(stringResource(Res.string.chat_stop_task_button), onClick = onStop, variant = ButtonVariant.Ghost, size = ButtonSize.Small, leadingIcon = Lucide.CircleStop)
    }
}

/** A broader permission as a quiet text link, with the full touch height; [description] says what it allows. */
@Composable
private fun WiderChoice(title: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    val said = stringResource(Res.string.chat_approval_choice_spoken, title, description)
    Box(
        Modifier
            .heightIn(min = MinTouchTarget)
            .clip(RoundedCornerShape(Theme[radii][radiusSmall]))
            .handCursor(enabled)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = said }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(title, style = Theme[typography][bodySmall], color = Theme[colors][if (enabled) textTertiary else textMuted])
    }
}

/** A plain Enter (or the keypad's), with no modifier held: Shift+Enter is left to the field for a new line. */
private fun KeyEvent.isPlainEnter(): Boolean =
    type == KeyEventType.KeyDown && (key == Key.Enter || key == Key.NumPadEnter) &&
        !isShiftPressed && !isCtrlPressed && !isAltPressed && !isMetaPressed

/**
 * The desktop's keys for an approval: an Enter or Esc nothing focused took is [onEnter] or [onEscape], so
 * typing in a search or a dialog never answers it. Both are kept while it isn't [ready] yet, so an Enter meant
 * for the composer it replaced answers nothing and an Esc doesn't stop the task.
 */
@Composable
private fun AnswerKeys(ready: Boolean, onEnter: () -> Unit, onEscape: () -> Unit) {
    if (!isDesktop) return
    val free = keysFree()
    ShortcutHandler { shortcut ->
        when (shortcut) {
            Shortcut.Enter -> free().also { if (it && ready) onEnter() }
            Shortcut.Escape -> free().also { if (it && ready) onEscape() }
            else -> false
        }
    }
}

/** One of the two answers: a full-height pill, the plain one on surface-3 and the strong one in the inverse color. */
@Composable
private fun AnswerPill(text: String, strong: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier, keyHint: String? = null) {
    val fill = Theme[colors][if (strong) inverse else surface3]
    val on = Theme[colors][if (strong) onInverse else textColor]
    UnstyledButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .handCursor(enabled)
            .defaultMinSize(minHeight = MinTouchTarget)
            .alpha(if (enabled) 1f else 0.45f)
            .background(fill, CircleShape),
        indication = rememberHoverIndication(on),
        contentPadding = PaddingValues(horizontal = 12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text,
                style = Theme[typography][label].copy(fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Medium),
                color = on,
            )
            // The key that answers the same, quieter than the answer; a screen reader is told by the button.
            if (keyHint != null) {
                Text(keyHint, style = Theme[typography][caption], color = on.copy(alpha = 0.55f), modifier = Modifier.clearAndSetSemantics {})
            }
        }
    }
}

/** A command that wraps past this many lines shows its start until "Show full command". */
private const val COMMAND_PREVIEW_LINES = 4

/** How long a new approval or question ignores taps, so one aimed at the composer or pill it replaced doesn't answer it. */
private const val APPROVAL_ARM_DELAY_MS = 700L

/**
 * The exact command, wrapped so nothing hides off to the side. A long one shows its first lines until
 * "Show full command"; Copy takes all of it either way.
 */
@Composable
private fun CommandBlock(command: String) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    // Long means it wraps past the preview, measured as laid out, so a wider screen can take it back;
    // once open it stays offered to close.
    var long by remember(command) { mutableStateOf(false) }
    var full by remember(command) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // A prompt sign, the command, and Copy at its side, on the page's own ground.
        Row(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Theme[colors][background], shape)
                .border(1.dp, Theme[colors][stroke], shape)
                .padding(start = 12.dp, top = 2.dp, bottom = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            // Opened to many lines, the sign and Copy stay by the first one.
            verticalAlignment = if (full) Alignment.Top else Alignment.CenterVertically,
        ) {
            val mono = Theme[typography][code]
            BasicText(
                "$",
                style = mono.copy(color = Theme[colors][textMuted]),
                modifier = Modifier.padding(vertical = if (full) 8.dp else 0.dp).clearAndSetSemantics {},
            )
            // Part of it can be selected to copy on the desktop; Copy takes all of it.
            Box(Modifier.weight(1f).padding(vertical = 8.dp)) {
                CopyableOnDesktop {
                    BasicText(
                        command,
                        style = mono.copy(color = Theme[colors][textColor]),
                        maxLines = if (full) Int.MAX_VALUE else COMMAND_PREVIEW_LINES,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { if (!full) long = it.hasVisualOverflow },
                    )
                }
            }
            CopyButton(command, Modifier.size(MinTouchTarget))
        }
        if (long) {
            Button(
                stringResource(if (full) Res.string.chat_show_less else Res.string.chat_approval_full_command),
                onClick = { full = !full },
                variant = ButtonVariant.Ghost,
                size = ButtonSize.Small,
                leadingIcon = if (full) Lucide.ChevronUp else Lucide.ChevronDown,
            )
        }
    }
}

/** The tool and purpose ahead of the command, each only when the gateway named it. */
internal data class ApprovalIntro(val tool: String?, val purpose: String?)

/** [ApprovalIntro] for [request]; null when the gateway named neither. */
internal fun approvalIntro(request: InputRequest.Approval): ApprovalIntro? {
    val tool = request.toolName?.takeIf { it.isNotBlank() }
    val purpose = request.description.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }
    return if (tool == null && purpose == null) null else ApprovalIntro(tool, purpose)
}

/** The intro as one line: what the tool is, then the purpose in the gateway's words. */
@Composable
private fun approvalIntroText(intro: ApprovalIntro): String =
    listOfNotNull(intro.tool?.let { stringResource(Res.string.chat_approval_tool, it) }, intro.purpose).joinToString(" ")

@Composable
private fun ApprovalContent(
    request: InputRequest.Approval,
    more: String?,
    connected: Boolean,
    onStop: (() -> Unit)?,
    onMinimize: (() -> Unit)?,
    answer: (JsonObject) -> Unit,
) {
    var confirmAlways by remember(request.id) { mutableStateOf(false) }
    val choose = { choice: ApprovalChoice -> answer(InputAnswers.approval(choice)) }
    // The panel lands where the composer or the pill was; a tap meant for either mustn't answer it.
    var armed by remember(request.id) { mutableStateOf(false) }
    LaunchedEffect(request.id) {
        delay(APPROVAL_ARM_DELAY_MS)
        armed = true
    }
    val ready = connected && armed

    Header(
        Lucide.ShieldAlert,
        Theme[colors][warning],
        Theme[colors][warningSoft],
        stringResource(Res.string.chat_approval_title),
        more,
        onStop,
        subtitle = approvalIntro(request)?.let { approvalIntroText(it) },
        onMinimize = onMinimize,
    )
    if (request.command.isNotBlank()) CommandBlock(request.command)
    // Allow once is the stronger of the two, so a little wider.
    AnswerKeys(ready && !confirmAlways, onEnter = { choose(ApprovalChoice.Once) }, onEscape = { choose(ApprovalChoice.Deny) })
    // A desktop's buttons sit at the end at their own width, as a dialog's do, rather than stretched across the window.
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, if (isDesktop) Alignment.End else Alignment.Start)) {
        val deny = if (isDesktop) Modifier.widthIn(min = 120.dp) else Modifier.weight(1f)
        val once = if (isDesktop) Modifier.widthIn(min = 150.dp) else Modifier.weight(1.3f)
        AnswerPill(stringResource(Res.string.common_deny), strong = false, enabled = ready, onClick = { choose(ApprovalChoice.Deny) }, modifier = deny, keyHint = "Esc".takeIf { isDesktop })
        AnswerPill(stringResource(Res.string.chat_approval_once), strong = true, enabled = ready, onClick = { choose(ApprovalChoice.Once) }, modifier = once, keyHint = "Enter".takeIf { isDesktop })
    }
    val wider = request.choices.filter { it == ApprovalChoice.Session || it == ApprovalChoice.Always }
    if (wider.isNotEmpty()) {
        // Wraps rather than squeezes a link when the screen is narrow or the text large.
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            wider.forEachIndexed { i, choice ->
                if (i > 0) Box(Modifier.padding(horizontal = 4.dp).size(3.dp).background(Theme[colors][textMuted], CircleShape))
                val session = choice == ApprovalChoice.Session
                WiderChoice(
                    title = stringResource(if (session) Res.string.chat_approval_session else Res.string.chat_approval_always),
                    description = stringResource(if (session) Res.string.chat_approval_session_detail else Res.string.chat_approval_always_detail),
                    enabled = ready,
                    onClick = { if (session) choose(choice) else confirmAlways = true },
                )
            }
        }
        // Said where it shows: the broader choices cover a kind of command, not just this one.
        Text(
            stringResource(Res.string.chat_approval_choices_note),
            style = Theme[typography][caption],
            color = Theme[colors][textTertiary],
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    Dialog(
        visible = confirmAlways,
        onDismissRequest = { confirmAlways = false },
        title = stringResource(Res.string.chat_approval_always_title),
        message = stringResource(Res.string.chat_approval_always_message),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = { confirmAlways = false }, variant = ButtonVariant.Ghost)
            Button(stringResource(Res.string.chat_approval_always), onClick = { confirmAlways = false; choose(ApprovalChoice.Always) })
        },
    )
}

/** What the user has started on a question: the one in view, the choices picked and the text typed. */
internal class ClarifyDraft(questions: List<ClarifyQuestion>) {
    var index by mutableStateOf(0)
    val picked = questions.map { mutableStateListOf<String>() }
    val typed = questions.map { TextFieldState() }
}

@Composable
private fun ClarifyContent(
    request: InputRequest.Clarify,
    draft: ClarifyDraft,
    more: String?,
    connected: Boolean,
    onStop: (() -> Unit)?,
    onMinimize: (() -> Unit)?,
    answer: (JsonObject) -> Unit,
) {
    val questions = request.questions
    // The card lands where the composer or the pill was; a tap meant for either mustn't skip or send it.
    var armed by remember(request.id) { mutableStateOf(false) }
    LaunchedEffect(request.id) {
        delay(APPROVAL_ARM_DELAY_MS)
        armed = true
    }
    var index by draft::index
    val picked = draft.picked
    val drafts = draft.typed
    val question = questions[index]
    val last = index == questions.lastIndex

    fun answerOf(i: Int): List<String> {
        val typed = drafts[i].text.toString().trim()
        return if (questions[i].multiSelect) picked[i] + listOfNotNull(typed.takeIf { it.isNotEmpty() }) else {
            listOfNotNull(typed.takeIf { it.isNotEmpty() } ?: picked[i].firstOrNull())
        }
    }

    val counter = if (questions.size > 1) stringResource(Res.string.chat_find_position, index + 1, questions.size) else more
    Header(Lucide.MessageCircleQuestion, Theme[colors][accentText], Theme[colors][accentSoft], stringResource(Res.string.chat_clarify_title), counter, onStop, onMinimize = onMinimize)
    CopyableOnDesktop { Text(question.question, style = Theme[typography][body], color = Theme[colors][textColor]) }
    if (question.choices.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            question.choices.forEach { choice ->
                ChoiceRow(choice, question, selected = choice in picked[index]) {
                    val selection = picked[index]
                    when {
                        question.multiSelect && choice in selection -> selection.remove(choice)
                        question.multiSelect -> selection.add(choice)
                        else -> {
                            selection.clear()
                            selection.add(choice)
                            drafts[index].clearText()
                        }
                    }
                }
            }
        }
    }
    val canGoOn = (connected || !last) && answerOf(index).isNotEmpty()
    val goOn: () -> Unit = { if (last) answer(InputAnswers.clarify(request, questions.indices.map(::answerOf))) else index++ }
    // On the desktop the answer is typed straight away, each question in turn; Enter goes on as Send or
    // Next does, Shift+Enter starts a new line.
    val field = remember(request.id) { FocusRequester() }
    FocusWhenFree(field, index)
    TextField(
        state = drafts[index],
        modifier = if (isDesktop) Modifier.onPreviewKeyEvent { it.isPlainEnter().also { enter -> if (enter && canGoOn) goOn() } } else Modifier,
        placeholder = stringResource(if (question.choices.isEmpty()) Res.string.chat_clarify_answer else Res.string.chat_clarify_other),
        singleLine = false,
        maxLines = 4,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
        focusRequester = field,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            stringResource(if (index > 0) Res.string.common_back else Res.string.chat_skip),
            onClick = { if (index > 0) index-- else answer(InputAnswers.clarifyCancel.takeIf { request.batch } ?: InputAnswers.clarify(request, listOf(emptyList()))) },
            variant = ButtonVariant.Outline,
            enabled = armed && (connected || index > 0),
            modifier = Modifier.weight(1f),
        )
        Button(
            stringResource(if (last) Res.string.chat_send else Res.string.chat_next),
            onClick = goOn,
            enabled = armed && canGoOn,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ChoiceRow(choice: String, question: ClarifyQuestion, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val icon = when {
        question.multiSelect -> if (selected) Lucide.SquareCheck else Lucide.Square
        else -> if (selected) Lucide.CircleCheck else Lucide.Circle
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) Theme[colors][accentSoft] else Theme[colors][input], shape)
            .handCursor()
            .then(
                if (question.multiSelect) Modifier.toggleable(selected, role = Role.Checkbox) { onClick() }
                else Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(
            icon,
            contentDescription = null,
            tint = if (selected) Theme[colors][accentText] else Theme[colors][textTertiary],
            modifier = Modifier.size(18.dp),
        )
        Text(choice, style = Theme[typography][bodySmall], color = Theme[colors][textColor])
    }
}

@Composable
private fun SecretContent(request: InputRequest.Secret, more: String?, connected: Boolean, onStop: (() -> Unit)?, answer: (JsonObject) -> Unit) {
    val value = remember(request.id) { TextFieldState() }
    val kind = request.kind
    // Cleared when the request goes (answered, withdrawn or timed out), not on send: a send that fails
    // leaves the request open, and the value must still be there to try again.
    DisposableEffect(request.id) { onDispose { value.clearText() } }
    // A code is sent trimmed; one that is only blanks would decline the prompt.
    val typed = value.text.toString().let { if (kind == InputRequest.Secret.Kind.VaultCode) it.trim() else it }
    val submit = { if (connected && typed.isNotEmpty()) answer(InputAnswers.value(typed)) }
    val title = stringResource(
        when (kind) {
            InputRequest.Secret.Kind.Sudo -> Res.string.chat_secret_sudo_title
            InputRequest.Secret.Kind.Secret -> Res.string.chat_secret_title
            InputRequest.Secret.Kind.VaultUnlock -> Res.string.chat_secret_vault_title
            InputRequest.Secret.Kind.VaultCode -> Res.string.chat_secret_code_title
        },
    )

    Header(if (kind == InputRequest.Secret.Kind.VaultCode) Lucide.RectangleEllipsis else Lucide.KeyRound, Theme[colors][warning], Theme[colors][warningSoft], title, more, onStop)
    if (kind == InputRequest.Secret.Kind.Sudo) {
        Text(stringResource(Res.string.chat_secret_sudo_detail), style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
        request.command?.takeIf { it.isNotBlank() }?.let { CommandBlock(it) }
    } else {
        Text(request.prompt, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary])
    }
    // Typed straight away on the desktop, and sent with Enter.
    val field = remember(request.id) { FocusRequester() }
    FocusWhenFree(field)
    TextField(
        state = value,
        focusRequester = field,
        label = when (kind) {
            InputRequest.Secret.Kind.Sudo -> stringResource(Res.string.chat_secret_password)
            InputRequest.Secret.Kind.Secret -> request.envVar
            InputRequest.Secret.Kind.VaultUnlock -> stringResource(Res.string.chat_secret_master_password)
            InputRequest.Secret.Kind.VaultCode -> stringResource(Res.string.chat_secret_code)
        },
        // A one-time code is read off another screen, so it shows as typed.
        password = kind != InputRequest.Secret.Kind.VaultCode,
        keyboardOptions = if (kind == InputRequest.Secret.Kind.VaultCode) {
            KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done)
        } else {
            KeyboardOptions(imeAction = ImeAction.Done)
        },
        onKeyboardAction = { submit() },
        supportingText = stringResource(Res.string.chat_secret_gateway_only),
        contentType = ContentType.SmsOtpCode.takeIf { kind == InputRequest.Secret.Kind.VaultCode },
    )
    val vault = kind == InputRequest.Secret.Kind.VaultUnlock || kind == InputRequest.Secret.Kind.VaultCode
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            stringResource(if (vault) Res.string.chat_skip else Res.string.chat_decline),
            onClick = { answer(InputAnswers.value("")) },
            variant = ButtonVariant.Outline,
            enabled = connected,
            modifier = Modifier.weight(1f),
        )
        Button(
            stringResource(
                when (kind) {
                    InputRequest.Secret.Kind.VaultUnlock -> Res.string.common_unlock
                    InputRequest.Secret.Kind.VaultCode -> Res.string.chat_send
                    else -> Res.string.chat_submit
                },
            ),
            onClick = submit,
            enabled = connected && typed.isNotEmpty(),
            modifier = Modifier.weight(1f),
        )
    }
}

/** A login for the page the agent is on, saved to the gateway's vault so the agent can sign in with it. */
@Composable
private fun SaveLoginContent(request: InputRequest.VaultSaveLogin, more: String?, connected: Boolean, onStop: (() -> Unit)?, answer: (JsonObject) -> Unit) {
    val identifier = remember(request.id) { TextFieldState() }
    val password = remember(request.id) { TextFieldState() }
    // Cleared when the request goes, not on send: see SecretContent.
    DisposableEffect(request.id) {
        onDispose {
            identifier.clearText()
            password.clearText()
        }
    }
    val save = {
        if (connected && password.text.isNotEmpty()) {
            answer(InputAnswers.saveLogin(identifier.text.toString().trim(), password.text.toString()))
        }
    }
    val page = request.origin.ifBlank { request.site }

    Header(Lucide.KeyRound, Theme[colors][warning], Theme[colors][warningSoft], request.title, more, onStop)
    Text(
        if (page.isBlank()) stringResource(Res.string.chat_login_detail) else stringResource(Res.string.chat_login_detail_page, page),
        style = Theme[typography][bodySmall],
        color = Theme[colors][textSecondary],
    )
    val first = remember(request.id) { FocusRequester() }
    FocusWhenFree(first)
    TextField(
        state = identifier,
        focusRequester = first,
        label = stringResource(Res.string.chat_login_identifier),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false, imeAction = ImeAction.Next),
        contentType = ContentType.Username,
    )
    TextField(
        state = password,
        label = stringResource(Res.string.chat_secret_password),
        password = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        onKeyboardAction = { save() },
        supportingText = stringResource(Res.string.chat_secret_gateway_only),
        contentType = ContentType.Password,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            stringResource(Res.string.chat_login_dont_save),
            onClick = { answer(InputAnswers.value("")) },
            variant = ButtonVariant.Outline,
            enabled = connected,
            modifier = Modifier.weight(1f),
        )
        Button(stringResource(Res.string.chat_save), onClick = save, enabled = connected && password.text.isNotEmpty(), modifier = Modifier.weight(1f))
    }
}
