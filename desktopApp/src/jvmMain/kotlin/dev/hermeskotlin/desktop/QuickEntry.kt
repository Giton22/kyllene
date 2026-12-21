package dev.hermeskotlin.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.MessageSquarePlus
import com.composables.icons.lucide.Sparkles
import com.composeunstyled.Text
import com.composeunstyled.TextInput
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.UnstyledTextField
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.SegmentedControl
import dev.hermeskotlin.designsystem.components.Tooltip
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.onAccent
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.surfaceElevated
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.desktop.WindowChrome.dragsWindow
import dev.hermeskotlin.desktop.resources.*
import dev.hermeskotlin.ui.HeraldTheme
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import kotlin.math.ceil

/** Where a quick entry prompt goes. */
enum class QuickTarget(val label: StringResource) { NewChat(Res.string.quick_entry_new_chat), OpenChat(Res.string.quick_entry_this_chat) }

internal val QUICK_ENTRY_WIDTH = 660.dp
internal val QUICK_ENTRY_MIN_HEIGHT = 136.dp

/**
 * Hermes Desktop's quick entry: a small composer over whatever app is in front, summoned by Ctrl+Shift+Space.
 * Enter sends to a new chat or the open one and puts it away; Escape, or clicking elsewhere, puts it away too.
 */
@Composable
fun QuickEntryWindow(visible: Boolean, onDismiss: () -> Unit, onSend: (String, QuickTarget) -> Unit, raise: Int = 0) {
    if (!visible) return
    val state = rememberWindowState(size = DpSize(QUICK_ENTRY_WIDTH, QUICK_ENTRY_MIN_HEIGHT), position = spotlightPosition())
    // Where the system rounds a frameless window, it does, with its shadow and edge; elsewhere the window is
    // see-through and draws its own rounded panel.
    val native = WindowChrome.nativeCorners
    Window(
        onCloseRequest = onDismiss,
        state = state,
        title = stringResource(Res.string.quick_entry_window_title),
        undecorated = true,
        transparent = !native,
        resizable = false,
        alwaysOnTop = true,
        onKeyEvent = { event -> (event.type == KeyEventType.KeyDown && event.key == Key.Escape).also { if (it) onDismiss() } },
    ) {
        // Like a spotlight, it goes once something else is clicked.
        LaunchedEffect(window) {
            WindowChrome.roundCorners(window, CORNER)
            window.addWindowFocusListener(object : java.awt.event.WindowFocusListener {
                override fun windowGainedFocus(e: java.awt.event.WindowEvent?) = Unit

                override fun windowLostFocus(e: java.awt.event.WindowEvent?) = onDismiss()
            })
            window.toFront()
        }
        LaunchedEffect(window, raise) {
            if (raise != 0) javax.swing.SwingUtilities.invokeLater { LinuxWindowActivation.request(window) }
        }
        CompositionLocalProvider(desktopScrolling(window), LocalClipboard provides rememberPatientClipboard()) {
            HeraldTheme {
                QuickEntry(
                    window = window,
                    framed = !native,
                    onSend = onSend,
                    onHeightChange = { height ->
                        if (state.size.height != height) state.size = DpSize(QUICK_ENTRY_WIDTH, height)
                    },
                )
            }
        }
    }
}

/** The quick entry's corners where macOS rounds them; Windows 11 has its own size. */
private val CORNER = 12.dp

@Composable
private fun QuickEntry(
    window: java.awt.Window,
    framed: Boolean,
    onSend: (String, QuickTarget) -> Unit,
    onHeightChange: (Dp) -> Unit,
) {
    val text = remember { TextFieldState() }
    val focus = remember { FocusRequester() }
    var target by remember { mutableStateOf(QuickTarget.NewChat) }
    LaunchedEffect(Unit) {
        text.clearText()
        focus.requestFocus()
    }
    // Where the system rounds the window it isn't see-through, and shows its own background until the picture is in.
    val ground = Theme[colors][surfaceElevated]
    if (!framed) LaunchedEffect(ground) { paintWindowBackground(window, ground) }
    val density = LocalDensity.current
    // Measure at unbounded height so 3-line prompts, larger font scales and wrapped footers grow the window cleanly.
    Box(
        Modifier
            .fillMaxSize()
            .wrapContentHeight(align = Alignment.Top, unbounded = true)
            .onSizeChanged { measured ->
                onHeightChange(ceil(measured.height / density.density).toInt().dp.coerceAtLeast(QUICK_ENTRY_MIN_HEIGHT))
            },
    ) {
        QuickEntryContent(
            text = text,
            target = target,
            onTargetChange = { target = it },
            onSend = onSend,
            framed = framed,
            focusRequester = focus,
            modifier = Modifier.dragsWindow(window),
        )
    }
}

@Composable
internal fun QuickEntryContent(
    text: TextFieldState,
    target: QuickTarget,
    onTargetChange: (QuickTarget) -> Unit,
    onSend: (String, QuickTarget) -> Unit,
    framed: Boolean = true,
    focusRequester: FocusRequester = remember { FocusRequester() },
    modifier: Modifier = Modifier,
) {
    val fieldName = stringResource(Res.string.quick_entry_field)
    val sendLabel = stringResource(Res.string.quick_entry_send)
    val targetLabels = QuickTarget.entries.associateWith { stringResource(it.label) }
    val radius = Theme[radii][radiusLarge]
    val shape = remember(radius) { RoundedCornerShape(radius) }
    val canSend by remember(text) { derivedStateOf { text.text.isNotBlank() } }
    val submit = {
        val prompt = text.text.toString().trim()
        if (prompt.isNotEmpty()) {
            // Clear synchronously so rapid double-clicks or repeated Enter keys cannot submit twice before teardown.
            text.clearText()
            onSend(prompt, target)
        }
    }
    val promptStyle = Theme[typography][body].copy(fontSize = 15.5.sp, lineHeight = 22.sp)
    Column(
        Modifier.fillMaxWidth()
            .heightIn(min = QUICK_ENTRY_MIN_HEIGHT)
            .then(
                if (framed) {
                    Modifier.clip(shape)
                        .background(Theme[colors][surfaceElevated], shape)
                        .border(1.dp, Theme[colors][strokeStrong], shape)
                } else {
                    Modifier.background(Theme[colors][surfaceElevated])
                },
            )
            // Its free space moves it, as a title bar would.
            .then(modifier),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 82.dp).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(30.dp).background(Theme[colors][accentSoft], RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center,
            ) {
                UnstyledIcon(Lucide.Sparkles, contentDescription = null, tint = Theme[colors][accentText], modifier = Modifier.size(16.dp))
            }
            UnstyledTextField(
                state = text,
                textStyle = promptStyle,
                textColor = Theme[colors][textColor],
                cursorBrush = SolidColor(Theme[colors][accent]),
                selectionColors = LocalTextSelectionColors.current,
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 3),
                // A screen reader names the field, as it doesn't read a placeholder as one.
                modifier = Modifier.weight(1f).focusRequester(focusRequester).semantics { contentDescription = fieldName }.onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when {
                        (event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed -> true.also { submit() }
                        // Tab switches where it goes, as the chips below do.
                        event.key == Key.Tab && !event.isCtrlPressed -> true.also {
                            onTargetChange(if (target == QuickTarget.NewChat) QuickTarget.OpenChat else QuickTarget.NewChat)
                        }
                        else -> false
                    }
                },
            ) {
                TextInput(placeholder = { Text(stringResource(Res.string.quick_entry_placeholder), style = promptStyle, color = Theme[colors][textTertiary]) })
            }
            SendButton(enabled = canSend, contentDescription = sendLabel, onClick = submit)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Theme[colors][stroke]))
        Row(
            Modifier.fillMaxWidth().background(Theme[colors][surface]).padding(horizontal = 14.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val segmentWidth = (256f * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp.coerceAtMost(340.dp)
            SegmentedControl(
                options = QuickTarget.entries,
                selected = target,
                onSelect = onTargetChange,
                optionLabel = { targetLabels.getValue(it) },
                optionIcon = {
                    when (it) {
                        QuickTarget.NewChat -> Lucide.MessageSquarePlus
                        QuickTarget.OpenChat -> Lucide.MessageSquare
                    }
                },
                modifier = Modifier.width(segmentWidth),
            )
            ShortcutHints(
                raw = stringResource(Res.string.quick_entry_keys),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SendButton(enabled: Boolean, contentDescription: String, onClick: () -> Unit) {
    val fill by animateColorAsState(if (enabled) Theme[colors][accent] else Theme[colors][surface3])
    val iconTint by animateColorAsState(if (enabled) Theme[colors][onAccent] else Theme[colors][textMuted])
    val interaction = remember { MutableInteractionSource() }
    val ring = if (enabled) iconTint else Theme[colors][accent]
    Tooltip(contentDescription) {
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(fill, CircleShape)
                .then(if (!enabled) Modifier.border(1.dp, Theme[colors][stroke], CircleShape) else Modifier)
                .handCursor(enabled)
                .clickable(
                    interactionSource = interaction,
                    indication = rememberHoverIndication(iconTint, ring = ring, shape = CircleShape),
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .semantics { this.contentDescription = contentDescription },
            contentAlignment = Alignment.Center,
        ) {
            UnstyledIcon(Lucide.ArrowUp, contentDescription = null, tint = iconTint, modifier = Modifier.size(16.dp))
        }
    }
}

internal data class ShortcutHint(val key: String, val label: String)

/** Splits a localized `"Enter to send · Tab to switch · Esc to close"` string into keycap/label pairs. */
internal fun parseShortcutHints(raw: String): List<ShortcutHint> = raw
    .split('·')
    .mapNotNull { part ->
        val trimmed = part.trim()
        if (trimmed.isEmpty()) return@mapNotNull null
        val space = trimmed.indexOf(' ')
        if (space <= 0) {
            ShortcutHint(key = trimmed, label = "")
        } else {
            ShortcutHint(
                key = trimmed.substring(0, space).trimEnd(':'),
                label = trimmed.substring(space + 1).trim(),
            )
        }
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShortcutHints(raw: String, modifier: Modifier = Modifier) {
    val hints = remember(raw) { parseShortcutHints(raw) }
    val capShape = RoundedCornerShape(5.dp)
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        hints.forEach { hint ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    hint.key,
                    style = Theme[typography][code].copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                    color = Theme[colors][textSecondary],
                    singleLine = true,
                    modifier = Modifier
                        .background(Theme[colors][surface2], capShape)
                        .border(1.dp, Theme[colors][stroke], capShape)
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
                if (hint.label.isNotEmpty()) {
                    Text(
                        hint.label,
                        style = Theme[typography][caption].copy(fontSize = 11.5.sp),
                        color = Theme[colors][textTertiary],
                        singleLine = true,
                    )
                }
            }
        }
    }
}

/** Centred on the screen the mouse is on, a little way down from its top, as Hermes places it. */
private fun spotlightPosition(): WindowPosition {
    val screens = runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.defaultConfiguration } }.getOrDefault(emptyList())
    val pointer = runCatching { MouseInfo.getPointerInfo().location }.getOrNull()
    val screen = screens.firstOrNull { pointer != null && it.bounds.contains(pointer) } ?: screens.firstOrNull()
        ?: return WindowPosition(Alignment.TopCenter)
    // The bounds are in the screen's own scaled units, which is what dp are on the desktop.
    val bounds = screen.bounds
    return WindowPosition(
        x = (bounds.x + (bounds.width - QUICK_ENTRY_WIDTH.value) / 2).dp,
        y = (bounds.y + bounds.height * 0.22f).dp,
    )
}
