package dev.hermeskotlin.ui.chat

import androidx.compose.runtime.mutableStateMapOf
import dev.hermeskotlin.core.chat.BotReplyThreads
import dev.hermeskotlin.core.chat.hasReplyThreadRow
import dev.hermeskotlin.core.chat.hasRunningReplyThread
import dev.hermeskotlin.core.chat.replyThreadCount
import dev.hermeskotlin.core.chat.replyThreadMessages
import dev.hermeskotlin.core.chat.replyThreadRowId
import dev.hermeskotlin.core.chat.replyThreadRoot
import dev.hermeskotlin.core.chat.runningReplyThread

import dev.hermeskotlin.ui.gateways.savedLabel
import dev.hermeskotlin.ui.PlatformBackHandler
import dev.hermeskotlin.ui.ReleaseFocusWhenKeyboardPutAway
import dev.hermeskotlin.ui.hideKeyboardOnSend
import dev.hermeskotlin.ui.enterSends
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutHandler
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import dev.hermeskotlin.ui.clearOfWindowControls
import dev.hermeskotlin.ui.hasSpeechPlayback
import dev.hermeskotlin.ui.hasVoice
import dev.hermeskotlin.ui.windowControlsHeight
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.fullScreenDialogProperties
import dev.hermeskotlin.ui.DialogStatusBarAppearance
import dev.hermeskotlin.ui.frostedPanel
import dev.hermeskotlin.ui.stepChat
import dev.hermeskotlin.core.chat.SendOutcome
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.PluginResult
import dev.hermeskotlin.core.chat.PluginResultRef
import dev.hermeskotlin.core.phone.AgentScreens
import dev.hermeskotlin.core.phone.desktopAgentScreenChat
import dev.hermeskotlin.core.phone.gatewayAgentScreenChat
import dev.hermeskotlin.core.bots.MentionQuery
import dev.hermeskotlin.core.chat.ReplyMedia
import dev.hermeskotlin.core.chat.ReplyReaction
import dev.hermeskotlin.core.chat.PathRefKind
import dev.hermeskotlin.core.chat.PathRefQuery
import dev.hermeskotlin.core.chat.completion
import dev.hermeskotlin.core.chat.pathRefQuery
import dev.hermeskotlin.core.chat.screenViews
import dev.hermeskotlin.core.projects.PathEntry
import dev.hermeskotlin.core.projects.ProjectsApi
import kotlin.coroutines.cancellation.CancellationException
import dev.hermeskotlin.core.media.GatewayFileKind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import org.koin.compose.koinInject
import com.composables.icons.lucide.File
import com.composables.icons.lucide.Folder
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Stable
import dev.hermeskotlin.core.chat.linkFileUris
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.LinkPreview
import dev.hermeskotlin.designsystem.components.LocalFileLinks
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Ellipsis
import dev.hermeskotlin.designsystem.HeraldBrandBlue
import dev.hermeskotlin.designsystem.HeraldMark
import dev.hermeskotlin.designsystem.components.commitComposingOnEnter
import dev.hermeskotlin.designsystem.components.glow
import dev.hermeskotlin.designsystem.components.halo
import dev.hermeskotlin.designsystem.dangerSoft
import dev.hermeskotlin.designsystem.radiusSmall
import dev.hermeskotlin.designsystem.radiusXSmall
import dev.hermeskotlin.designsystem.successSoft
import dev.hermeskotlin.designsystem.surface3
import dev.hermeskotlin.designsystem.textMuted
import dev.hermeskotlin.designsystem.warningSoft
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.strokeStrong
import dev.hermeskotlin.designsystem.userBubble
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.hoverable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import dev.hermeskotlin.designsystem.components.ScrollbarBox
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import dev.hermeskotlin.core.bots.botLook
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import dev.hermeskotlin.designsystem.components.DiagramCache
import dev.hermeskotlin.designsystem.components.LocalDiagramCache
import dev.hermeskotlin.designsystem.components.LocalDiagramRenderer
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.util.lerp
import androidx.compose.foundation.layout.offset
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.ArrowDown
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.Brain
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.CircleCheck
import com.composables.icons.lucide.Clock
import com.composables.icons.lucide.Sparkles
import com.composables.icons.lucide.WifiOff
import com.composables.icons.lucide.History
import dev.hermeskotlin.ui.components.savedCopyLabel
import dev.hermeskotlin.ui.components.failureWords
import dev.hermeskotlin.core.network.GatewayFailure
import dev.hermeskotlin.ui.inbox.Words as SaidWords
import dev.hermeskotlin.ui.inbox.text as wordsText
import dev.hermeskotlin.ui.inbox.words
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.role
import dev.hermeskotlin.designsystem.radiusXLarge
import androidx.compose.ui.semantics.Role
import dev.hermeskotlin.designsystem.surface2
import com.composables.icons.lucide.CloudOff
import com.composables.icons.lucide.Lightbulb
import com.composables.icons.lucide.ListEnd
import com.composables.icons.lucide.Info
import dev.hermeskotlin.core.chat.MESSAGE_AGENT_TOOL
import dev.hermeskotlin.core.chat.toolInProgress
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.handle
import dev.hermeskotlin.core.bots.mentionQuery
import dev.hermeskotlin.core.bots.mentionable
import dev.hermeskotlin.ui.bots.BotAvatar
import dev.hermeskotlin.ui.bots.LocalBotFaces
import dev.hermeskotlin.ui.bots.DecodedBotAvatar
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.RotateCw
import com.composables.icons.lucide.SearchCheck
import com.composables.icons.lucide.TriangleAlert
import com.composables.icons.lucide.Users
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Pause
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.Volume2
import com.composables.icons.lucide.SquarePen
import com.composables.icons.lucide.FileDiff
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.ListTodo
import com.composables.icons.lucide.SquareTerminal
import com.composables.icons.lucide.Wrench
import com.composables.icons.lucide.X
import com.composables.icons.lucide.Zap
import com.composeunstyled.Text
import com.composeunstyled.UnstyledButton
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.designsystem.rememberHoverIndication
import dev.hermeskotlin.core.chat.Attachment
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.TranscriptRows
import dev.hermeskotlin.core.chat.TranscriptEvent
import dev.hermeskotlin.core.chat.replyTextOrNull
import dev.hermeskotlin.core.chat.GatewayNotice
import dev.hermeskotlin.core.chat.SubagentTranscriptRead
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.OutgoingAttachment
import dev.hermeskotlin.core.chat.SendCheck
import dev.hermeskotlin.core.chat.SessionRefusal
import dev.hermeskotlin.core.chat.SubagentStatus
import dev.hermeskotlin.core.chat.subagentRows
import com.composables.icons.lucide.Hourglass
import com.composables.icons.lucide.MonitorSmartphone
import dev.hermeskotlin.core.chat.GeneratedImage
import dev.hermeskotlin.core.chat.replyMedia
import dev.hermeskotlin.core.chat.unservableEchoes
import dev.hermeskotlin.core.chat.ToolActivity
import dev.hermeskotlin.core.chat.TodoList
import dev.hermeskotlin.core.chat.TodoStatus
import dev.hermeskotlin.core.chat.TurnOutcome
import dev.hermeskotlin.core.chat.compactCount
import dev.hermeskotlin.core.chat.canEdit
import dev.hermeskotlin.core.chat.canEditQueued
import dev.hermeskotlin.core.chat.discardedAfter
import dev.hermeskotlin.core.chat.regenerateTarget
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.models.displayModelName
import dev.hermeskotlin.core.slash.SlashCommand
import dev.hermeskotlin.core.slash.SlashKind
import dev.hermeskotlin.core.slash.SlashSuggestion
import dev.hermeskotlin.designsystem.code
import dev.hermeskotlin.ui.journey.JourneySheet
import dev.hermeskotlin.core.pet.PetSprite
import dev.hermeskotlin.ui.pet.PetSheet
import dev.hermeskotlin.ui.pet.PetView
import dev.hermeskotlin.ui.keysLabel
import androidx.compose.foundation.layout.BoxWithConstraints
import dev.hermeskotlin.ui.pet.rememberPetState
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.ReadAloudState
import dev.hermeskotlin.ui.voice.VoiceChatState
import dev.hermeskotlin.ui.voice.VoicePanel
import dev.hermeskotlin.ui.voice.VoicePhase
import dev.hermeskotlin.ui.voice.VoiceScreen
import dev.hermeskotlin.ui.voice.briefError
import dev.hermeskotlin.core.voice.readAloudText
import dev.hermeskotlin.core.voice.speakableText
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import dev.hermeskotlin.ui.voice.rememberMicrophonePermission
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.composables.icons.lucide.AudioLines
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.Paperclip
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.Tooltip
import dev.hermeskotlin.designsystem.components.handCursor
import dev.hermeskotlin.designsystem.components.verticalScrollWithBar
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import dev.hermeskotlin.ui.CopyableOnDesktop
import dev.hermeskotlin.designsystem.components.VerticalScrollbar
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.LocalDesignWords
import dev.hermeskotlin.designsystem.components.MinTouchTarget
import dev.hermeskotlin.designsystem.components.labelledIconWidth
import dev.hermeskotlin.designsystem.components.CopyButton
import dev.hermeskotlin.designsystem.components.Dialog
import androidx.compose.ui.window.Dialog as WindowDialog
import dev.hermeskotlin.designsystem.components.DropdownMenu
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.MenuAction
import dev.hermeskotlin.core.settings.RunningSend
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.designsystem.components.plainTextClipEntry
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.GitBranch
import com.composables.icons.lucide.Pencil
import dev.hermeskotlin.designsystem.components.LocalTextHighlights
import dev.hermeskotlin.designsystem.components.MarkdownText
import dev.hermeskotlin.designsystem.components.highlightColor
import dev.hermeskotlin.designsystem.components.withHighlights
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.Surface
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.heading
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.onAccent
import dev.hermeskotlin.designsystem.onUserBubble
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.success
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surfaceElevated
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.display
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.warning
import dev.hermeskotlin.ui.LocalAppSettings
import dev.hermeskotlin.ui.LocalFocusHeld
import dev.hermeskotlin.ui.KeepScreenOn
import dev.hermeskotlin.ui.rememberChangingConfigurations
import dev.hermeskotlin.ui.components.EmptyState
import dev.hermeskotlin.ui.components.messageTime
import dev.hermeskotlin.ui.components.fullMessageTime
import androidx.compose.ui.text.TextRange
import dev.hermeskotlin.ui.components.uses24HourClock
import kotlinx.coroutines.delay
import androidx.compose.runtime.produceState
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.koin.compose.viewmodel.koinViewModel
import dev.hermeskotlin.ui.sessions.OtherChatEvent
import dev.hermeskotlin.ui.sessions.SessionsBadge
import dev.hermeskotlin.ui.sessions.RowContextMenu
import dev.hermeskotlin.ui.sessions.RowMenuItem
import dev.hermeskotlin.ui.sessions.onSecondaryPress
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun ChatScreen(
    target: ChatTarget,
    onOpenSidebar: () -> Unit,
    onNewChat: () -> Unit,
    /** The open chat's options, given the button's bounds in the window; null until it exists on the gateway. */
    onOpenMenu: ((Rect?) -> Unit)?,
    /** Opens another stored chat by id and title (`/resume`, `/branch`). */
    onOpenChat: (String, String?) -> Unit,
    /** Switches profile (`/profile`); null is the gateway's launch profile. */
    onSwitchProfile: (String?) -> Unit,
    viewModel: ChatViewModel = koinViewModel(),
    /** The desktop's keys reach the chat; off while something covers it. */
    keysEnabled: Boolean = true,
    /** What the Sessions button says about the other chats. */
    sessionsBadge: SessionsBadge = SessionsBadge(),
    /** Something that just happened in another chat, for the banner; null shows none. */
    otherChatBanner: OtherChatEvent? = null,
    onOpenOtherChat: (OtherChatEvent) -> Unit = {},
    onDismissOtherChat: (OtherChatEvent) -> Unit = {},
    /** Goes to the next chat needing the user; false when none does. Null offers no Next. */
    onNextChat: (() -> Boolean)? = null,
    /** The projects, profiles and gateways an empty new chat can start in instead, from its greeting. */
    greetingPlaces: GreetingPlaces? = null,
    filesOpen: Boolean = false,
    onCloseFiles: () -> Unit = {},
) {
    LaunchedEffect(target) { viewModel.open(target) }
    val transcript = viewModel.transcript.collectAsStateWithLifecycle().value
    val state = transcript.state
    val gatewayScreenOwner by viewModel.gatewayScreenOwner.collectAsStateWithLifecycle()
    // The same chat reopened with a new position (a notification for it) keeps the last one until the new one is read.
    val readPosition = viewModel.readPosition.collectAsStateWithLifecycle().value
        ?.takeIf { it.target.sameChatIdentity() == target.sameChatIdentity() }
    val ownsTranscript = transcript.owner?.sameChatIdentity() == target.sameChatIdentity()
    // Keep this small lifecycle signal observable through stop/start, when transcript collection is paused.
    val screenShown = viewModel.screenShown.collectAsState().value
    val picker = viewModel.picker.collectAsStateWithLifecycle().value
    val connection = viewModel.connectionState.collectAsStateWithLifecycle().value
    val connected = connection is ConnectionState.Connected
    // Why the last attempt failed, said again while the next one is under way rather than flicking to "Reconnecting…".
    var lastFailure by remember(target.gateway.url) { mutableStateOf<GatewayFailure?>(null) }
    when (connection) {
        is ConnectionState.Reconnecting -> lastFailure = connection.failure
        is ConnectionState.Connecting -> Unit
        else -> lastFailure = null
    }
    val attachments = viewModel.attachments.collectAsStateWithLifecycle().value
    val attachmentError = viewModel.attachmentError.collectAsStateWithLifecycle().value?.text()
    var modelsOpen by remember { mutableStateOf(false) }
    var attachOpen by remember { mutableStateOf(false) }
    var petsOpen by remember { mutableStateOf(false) }
    var journeyOpen by remember { mutableStateOf(false) }
    var usageOpen by remember { mutableStateOf(false) }
    // Not keyed by the chat: the requests collector below holds this one state, and the sheet follows the chat.
    var processesOpen by rememberSaveable { mutableStateOf(false) }
    var checkpointsOpen by remember { mutableStateOf(false) }
    var controlOpen by remember { mutableStateOf(false) }
    var focusComposer by remember { mutableIntStateOf(0) }
    // Cleared (here or on another client) while open, there is nothing left to show.
    val hasControl = state.control != null
    LaunchedEffect(hasControl) { if (!hasControl) controlOpen = false }
    val conversationKey = Triple(target.gateway.gatewayUrl, target.profile, target.storedSessionId)
    var replyThread by rememberSaveable(conversationKey.toString()) { mutableStateOf<Long?>(null) }
    var threadList by rememberSaveable(conversationKey.toString()) { mutableStateOf(false) }
    val closeThreads = {
        replyThread = null
        threadList = false
    }
    val threadDrafts = rememberSaveable(
        conversationKey,
        saver = listSaver(
            save = { drafts -> drafts.entries.flatMap { listOf(it.key, it.value.text.toString()) } },
            restore = { saved ->
                mutableStateMapOf<Long, TextFieldState>().apply {
                    saved.chunked(2).forEach { (id, text) -> put(id as Long, TextFieldState(text as String)) }
                }
            },
        ),
    ) { mutableStateMapOf<Long, TextFieldState>() }
    LaunchedEffect(target, ownsTranscript, connected, screenShown) {
        if (ownsTranscript && connected && screenShown && target.bot != null) {
            viewModel.refreshReplyThreads(target, retry = true)
            while (true) {
                delay(10_000)
                viewModel.refreshReplyThreads(target)
            }
        }
    }
    var viewing by remember(conversationKey, target.nonce) { mutableStateOf<ViewerImage?>(null) }
    var previewing by remember(conversationKey, target.nonce) { mutableStateOf<GatewayFile?>(null) }
    // On a wide desktop window a file opens in a rail beside the chat, as Hermes Desktop's right panel, which
    // Ctrl+J puts away and brings back; a picture still opens in the picture viewer.
    var railShown by remember { mutableStateOf(true) }
    LaunchedEffect(previewing) { if (previewing != null) railShown = true }
    // The chat's own width, not the window's: with the sidebar folded away there's room for the rail sooner.
    var paneWidth by remember { mutableStateOf(0.dp) }
    val wide = paneWidth >= RAIL_MIN_PANE
    val filesSessionId = state.storedSessionId?.takeIf { filesOpen && ownsTranscript && transcript.widgetFiles != null }
    val docked = previewing?.let { isDesktop && wide && it.kind != GatewayFileKind.Image && replyThread == null } == true
    val railFile = previewing.takeIf { docked && railShown }
    // Over a sheet or a viewer, typing and shortcuts are the dialog's, not the chat's behind it.
    val processesShown = processesOpen && ownsTranscript
    val dialogOpen = modelsOpen || attachOpen || petsOpen || journeyOpen || usageOpen || processesShown ||
        checkpointsOpen || controlOpen || filesSessionId != null || viewing != null || (previewing != null && !docked)
    val canThread = ownsTranscript && target.bot != null && state.replyThreads != null
    val threadRoot = replyThread.takeIf { canThread }
    LaunchedEffect(target, threadRoot, connected) {
        if (threadRoot != null && connected && state.olderMessages) viewModel.loadThreadRoot(target, threadRoot)
    }
    val latest = state.messages.lastOrNull { it is ChatMessage.User || it is ChatMessage.Assistant }
    val latestThread = latest?.replyThreadRoot(state.replyThreads)
    val editing = viewModel.editing.collectAsStateWithLifecycle().value
    val readAloud = viewModel.voice.reading.collectAsStateWithLifecycle().value
    val voiceChat = viewModel.voice.chat.collectAsStateWithLifecycle().value
    val dictation = viewModel.voice.dictation.collectAsStateWithLifecycle().value
    var notice by remember { mutableStateOf<String?>(null) }
    val threadPane: (@Composable () -> Unit)? = if (threadList && canThread && threadRoot == null) {
        { BotThreadList(state, onOpen = { replyThread = it }, onClose = closeThreads, onOlder = viewModel::loadOlder) }
    } else threadRoot?.let { root ->
        val unread = state.replyThreads?.unreadAnswer(root)?.takeIf { answer ->
            state.messages.any { it is ChatMessage.Assistant && it.hasReplyThreadRow(answer, state.replyThreads) }
        }
        val readChat = root == latestThread && readPosition != null && !state.running
        val draft = threadDrafts.getOrPut(root) { TextFieldState() }
        val content: @Composable () -> Unit = {
            CompositionLocalProvider(
                LocalMediaLoader provides viewModel::loadMedia,
                LocalWidgetFiles provides transcript.widgetFiles,
                LocalLinkPreviewLoader provides viewModel::loadLinkPreview,
                LocalOpenImage provides { viewing = it },
                LocalNotice provides { notice = it },
            ) {
                BotReplyThreadPane(
                    state, root, draft, connected, viewModel, onClose = closeThreads,
                    connectionIdle = viewModel.connectionIdle,
                    onBack = if (threadList) ({ replyThread = null }) else null,
                    onSend = { text, steerKey, result -> viewModel.sendReplyInThread(target, root, text, steerKey, result) },
                    onRetrySync = { viewModel.refreshReplyThreads(target, retry = true) },
                    editing = editing, readAloud = readAloud,
                    canReadAloud = hasSpeechPlayback && voiceChat.phase == VoicePhase.Off && !dictation.active,
                    onReadLatest = if ((readChat || unread != null) && screenShown && connected && state.historyRead) {
                        {
                            if (readChat) viewModel.readLatest(target, state)
                            if (unread != null) viewModel.markThreadRead(target, root, unread)
                        }
                    } else null,
                    loadSubagentTranscript = { id, cursor ->
                        if (ownsTranscript) viewModel.loadSubagentTranscript(target, id, cursor) else null
                    },
                    openFile = { file -> previewing = file },
                    fileDetail = { file, close ->
                        FileViewer(file, close, load = { viewModel.previewFile(it, target) },
                            download = { viewModel.downloadFile(it, target) }, docked = true)
                    },
                )
            }
        }
        content
    }
    // Esc in the rail is the viewer's own: back a file, then closed.
    ShortcutHandler(enabled = keysEnabled && docked) { shortcut ->
        (shortcut == Shortcut.ToggleRail).also { if (it) railShown = !railShown }
    }
    val unconfirmedThread = stringResource(Res.string.chat_reply_thread_link_unconfirmed)
    LaunchedEffect(ownsTranscript, state.unconfirmedThreadNoticeKey, threadPane != null) {
        if (ownsTranscript && state.unconfirmedThreadNoticeKey != null && threadPane == null) notice = unconfirmedThread
    }
    // The notices below are set from callbacks, outside composition, so their words are read here first.
    val voiceNeedsMic = stringResource(Res.string.chat_notice_voice_mic)
    val dictationNeedsMic = stringResource(Res.string.chat_notice_dictation_mic)
    val noDesktopVoice = stringResource(Res.string.chat_notice_no_desktop_voice)
    val noDesktopDictation = stringResource(Res.string.chat_notice_no_desktop_dictation)
    val voiceNeedsDecoder = stringResource(Res.string.chat_notice_voice_needs_ffmpeg)
    val nothingWaiting = stringResource(Res.string.chat_notice_nothing_waiting)
    val noticeScope = rememberCoroutineScope()
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_500)
            notice = null
        }
    }
    // Cancel unfinished file reads before their results can land in another chat's composer.
    val attachmentPicker = key(conversationKey, target.nonce) {
        rememberAttachmentPicker(onPicked = viewModel::addAttachments, onError = viewModel::showAttachmentError)
    }
    val microphone = rememberMicrophonePermission()
    val startVoiceChat = { ringback: Boolean ->
        microphone.withMicrophone(onDenied = { notice = voiceNeedsMic }) {
            viewModel.startVoiceChat(ringback)
        }
    }
    val toggleDictation = {
        microphone.withMicrophone(onDenied = { notice = dictationNeedsMic }) {
            viewModel.toggleDictation()
        }
    }
    // Turning the phone rebuilds the screen without leaving it: the voice the chat owns plays on through it.
    val changingConfigurations = rememberChangingConfigurations()
    // Dictation stops when the app leaves the screen; a voice chat goes on like a call (VoiceController.onBackground).
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (!changingConfigurations()) viewModel.voice.onBackground()
        viewModel.onScreen(false)
        // Preserve the actual reading position and remember a turn still running while away.
        viewModel.markLooked()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        viewModel.onScreen(true)
        // The way back in sight is the only moment a chat that missed live events asks again: a socket that
        // never reported a drop leaves the connection Connected, so no attach catches up on its own.
        viewModel.resync()
    }
    // A room replacing the chat takes it off screen without a stop; a reply read aloud stops with it, but not
    // with a turn of the phone.
    DisposableEffect(viewModel) {
        onDispose {
            viewModel.onScreen(false)
            if (!changingConfigurations()) viewModel.stopReading()
        }
    }
    LaunchedEffect(viewModel) {
        viewModel.requests.collect { request ->
            when (request) {
                ChatRequest.NewChat -> onNewChat()
                ChatRequest.PickModel -> modelsOpen = true
                ChatRequest.BrowseSessions -> onOpenSidebar()
                is ChatRequest.OpenChat -> onOpenChat(request.storedSessionId, request.title)
                is ChatRequest.SwitchProfile -> onSwitchProfile(request.profile)
                ChatRequest.OpenPets -> petsOpen = true
                ChatRequest.OpenJourney -> journeyOpen = true
                ChatRequest.OpenUsage -> usageOpen = true
                ChatRequest.OpenProcesses -> processesOpen = true
                ChatRequest.OpenCheckpoints -> checkpointsOpen = true
                // The goal may have been cleared since the menu offered it; an empty sheet would stay up.
                ChatRequest.OpenControl -> controlOpen = viewModel.state.value.control != null
                // `/voice` and the like where the desktop has no native audio (macOS): say so, as a silent no-op reads as broken.
                // A voice chat answers aloud, so it also needs spoken replies; a call and dictation don't.
                ChatRequest.StartVoice -> when {
                    hasSpeechPlayback -> startVoiceChat(false)
                    hasVoice -> notice = voiceNeedsDecoder
                    else -> notice = noDesktopVoice
                }
                ChatRequest.StartCall -> if (hasVoice) startVoiceChat(true) else notice = noDesktopVoice
                ChatRequest.StartDictation -> if (hasVoice) toggleDictation() else notice = noDesktopDictation
                ChatRequest.FocusComposer -> focusComposer++
            }
        }
    }

    // The `@word` at the cursor, read in a derived state so typing only redraws the chat when the list changes.
    val faces = LocalBotFaces.current
    val mention by remember(viewModel) {
        derivedStateOf { viewModel.composer.let { mentionQuery(it.text.toString(), it.selection.end) } }
    }
    val mentions = remember(mention, faces, target.bot) {
        mention?.let { faces.bots.mentionable(it.query, self = target.bot?.name) }.orEmpty()
    }
    // On the desktop, `@` also offers the agent's files, as Hermes Desktop's composer does: `@file:` and `@folder:`
    // references the gateway expands, completed from its machine.
    val pathRef by remember(viewModel) {
        derivedStateOf { viewModel.composer.let { pathRefQuery(it.text.toString(), it.selection.end) } }
    }
    val projectsApi = koinInject<ProjectsApi>()
    val detailWidthStore = if (isDesktop) koinInject<SettingsStore>() else null
    var pathEntries by remember { mutableStateOf(emptyList<PathEntry>()) }
    val folderTyped = pathRef?.folder
    LaunchedEffect(folderTyped, connected, target.profile) {
        pathEntries = emptyList()
        if (!isDesktop || folderTyped == null || !connected) return@LaunchedEffect
        delay(PATH_COMPLETION_DELAY_MS)
        // Any failure (an error, a timeout, the socket closing) just offers nothing.
        pathEntries = try {
            projectsApi.completePath(target.profile, folderTyped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }
    val refs = if (isDesktop) refChoices(mention, pathRef, pathEntries) else emptyList()
    val density = LocalDensity.current
    val modelPillBounds = remember { mutableStateOf<Rect?>(null) }
    // On a phone, Back leaves an edit as Esc does on the desktop, before the chat list behind the chat takes it.
    PlatformBackHandler(enabled = !isDesktop && editing != null) { viewModel.cancelEdit() }
    val imagePaste = if (ownsTranscript && connected && keysEnabled && !dialogOpen && editing == null &&
        attachments.size < OutgoingAttachment.MAX_COUNT
    ) attachmentPicker.imagePasteModifier { read -> viewModel.pasteImages(target, read) } else Modifier
    // One per chat, so a streamed reply doesn't redraw every card; a tap is checked against the transcript last drawn.
    val drawnState by rememberUpdatedState(state)
    val cardChat = transcript.session?.takeIf { ownsTranscript }
    // Dismissals survive a stop. Observations and media belong only to the visible attachment.
    val dismissed = remember(cardChat, target.nonce) { mutableStateSetOf<PluginResultRef>() }
    val link = connection as? ConnectionState.Connected
    val ownerVersion by viewModel.chatOwnerVersion.collectAsStateWithLifecycle()
    val results = if (screenShown && cardChat != null && cardChat === gatewayScreenOwner &&
        cardChat.ownerVersion == ownerVersion && link?.gateway == cardChat.gateway && state.attachment is Attachment.Attached
    ) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        key(cardChat, target.nonce, link.client, state.attachment, state.storedSessionId, lifecycle) {
            val scope = rememberCoroutineScope()
            remember { ResultSession(cardChat, scope, lifecycle, dismissed) }
        }
    } else null
    val onCardAnswer = remember(viewModel, cardChat) {
        cardChat?.let { chat ->
            { text: String, onResult: (SendOutcome) -> Unit -> viewModel.sendCardAnswer(chat, drawnState, text, onResult) }
        }
    }
    Box(Modifier.fillMaxSize().onSizeChanged { paneWidth = with(density) { it.width.toDp() } }) {
    CompositionLocalProvider(
        LocalModelPillBounds provides modelPillBounds.takeIf { isDesktop },
        LocalAgentScreens provides rememberAgentScreenContext(),
        LocalResultSession provides results,
        LocalDiagramCache provides remember(conversationKey, target.nonce) { DiagramCache() }.takeIf { screenShown },
    ) {
    ChatView(
        // A bot's chat is titled "Bot Chat" on the gateway; the bot's name says more.
        // A stored chat opened without its title (a branch, until its resume names it) isn't a new one.
        title = target.bot?.label ?: state.title?.takeIf { it.isNotBlank() } ?: target.title
            ?: stringResource(if (target.storedSessionId != null) Res.string.app_untitled_session else Res.string.chat_new_chat),
        titleFace = LocalBotFaces.current.let { faces ->
            faces.find(target.bot?.name)?.let { bot -> { BotAvatar(bot, faces.picture(bot), size = 22.dp) } }
        },
        // Not held back for the read position: the saved copy shows at once, and the "New messages" line follows.
        state = if (ownsTranscript) state else state.copy(historyLoaded = false),
        conversationKey = conversationKey,
        agentScreenChat = state.storedSessionId?.let {
            desktopAgentScreenChat(target.gateway.gatewayUrl.value, target.profile, it)
        },
        gatewayScreenChat = state.storedSessionId?.takeIf { ownsTranscript && screenShown && connected }?.let {
            gatewayAgentScreenChat(target.gateway.gatewayUrl.value, target.profile, it)
        },
        gatewayScreenOwner = gatewayScreenOwner,
        savedViewport = { viewModel.viewportFor(conversationKey, target) },
        onSaveViewport = viewModel::saveViewport,
        picker = picker,
        connected = connected,
        connectionLabel = connectionLabel(connection),
        linkStatus = linkStatus(connection, target.gateway.gatewayUrl.host, lastFailure)?.wordsText(),
        onRetryConnection = viewModel::retryConnection,
        attachments = attachments,
        attachmentError = attachmentError,
        comments = viewModel.comments.collectAsStateWithLifecycle().value,
        voiceChat = voiceChat,
        dictation = dictation,
        readAloud = readAloud,
        suggestions = viewModel.suggestions.collectAsStateWithLifecycle().value,
        suggestedReply = viewModel.nextPrompt.suggestion.collectAsStateWithLifecycle().value,
        mentions = mentions,
        onMention = { bot ->
            val typed = mention ?: return@ChatView
            viewModel.composer.edit { replace(typed.start, typed.end, "@${bot.handle} ") }
        },
        refs = refs,
        onRef = { ref ->
            viewModel.composer.edit {
                replace(ref.start, ref.end, ref.insert)
                placeCursorBeforeCharAt(ref.start + ref.insert.length)
            }
        },
        sprite = viewModel.pets.sprite.collectAsStateWithLifecycle().value,
        // Re-rolled per conversation, kept while a new chat gets its stored id or moves to another project.
        placeholder = stringResource(remember(target.copy(cwd = null, draft = null)) { (if (target.storedSessionId == null) NEW_CHAT_PROMPTS else FOLLOW_UP_PROMPTS).random() }),
        notice = notice,
        actions = viewModel,
        onOpenSubagentTranscript = {
            if (docked) previewing = null
            closeThreads()
        },
        loadSubagentTranscript = { id, cursor ->
            if (ownsTranscript) viewModel.loadSubagentTranscript(target, id, cursor) else null
        },
        connectionIdle = viewModel.connectionIdle,
        onCardAnswer = onCardAnswer,
        widgetFiles = transcript.widgetFiles,
        editing = editing,
        // Only for the chat it was taken for, not one the screen moved on to (a branch, a fresh start).
        // Until the gateway says how far it was read, the chat list's own idea of it.
        readUpTo = (if (readPosition == null) target.readUpTo else readPosition.readUpTo)
            ?.takeIf { state.storedSessionId == target.storedSessionId },
        visit = readPosition?.visit ?: 0,
        onReadLatest = if (latestThread == null && readPosition != null && ownsTranscript && screenShown && connected && state.historyRead && !state.running) {
            { viewModel.readLatest(target, state) }
        } else null,
        onOpenSidebar = onOpenSidebar,
        // Already on an untouched new chat: nothing to start over from.
        onNewChat = onNewChat.takeIf { target.storedSessionId != null || state.messages.isNotEmpty() },
        onOpenMenu = onOpenMenu,
        onOpenModels = { modelsOpen = true },
        // A desktop has no camera, and its file dialog picks photos as well: + goes straight to it.
        onAttach = { if (isDesktop) attachmentPicker.pickFiles() else attachOpen = true },
        onDictate = toggleDictation,
        onVoiceChat = { startVoiceChat(false) },
        onOpenPets = { petsOpen = true },
        onOpenControl = viewModel::openControl,
        onViewImage = { viewing = it },
        // The same file again, after Ctrl+J put the rail away, still has to bring it back.
        onOpenFile = { previewing = it; railShown = true },
        onNotice = { notice = it },
        wallpaper = rememberChatWallpaper(),
        place = target.gateway.savedLabel(),
        profile = target.profile,
        // Only while nothing has been sent: a stored chat stays where it began.
        places = greetingPlaces?.takeIf { target.storedSessionId == null && state.storedSessionId == null && target.bot == null },
        cwd = target.cwd,
        sessionsBadge = sessionsBadge,
        otherChatBanner = otherChatBanner,
        onOpenOtherChat = onOpenOtherChat,
        onDismissOtherChat = onDismissOtherChat,
        onNextChat = onNextChat?.let { next -> { if (!next()) notice = nothingWaiting } },
        focusComposer = focusComposer,
        keysEnabled = keysEnabled && !dialogOpen && (isDesktop || threadPane == null),
        onCloseReplyThread = if (threadPane != null) ({ if (threadList && threadRoot != null) replyThread = null else closeThreads() }) else null,
        onOpenThreadList = if (canThread) ({
            if (docked) previewing = null
            replyThread = null
            threadList = true
        }) else null,
        onOpenReplyThread = if (canThread) {
            { id ->
                if (docked) previewing = null
                threadList = false
                replyThread = state.replyThreads?.rootOf(id) ?: id
            }
        } else null,
        attachmentPicker = attachmentPicker.takeIf { isDesktop },
        imagePaste = imagePaste,
        onOpenToolDetails = {
            if (docked) previewing = null
            closeThreads()
        },
        onDetailRailWidthChange = { width -> detailWidthStore?.update { it.copy(detailRailWidth = width) } },
        threadOverlay = threadPane?.takeUnless { isDesktop },
        rail = threadPane?.takeIf { isDesktop } ?: railFile?.let { file ->
            {
                FileViewer(file, onDismiss = { previewing = null }, load = { viewModel.previewFile(it, target) },
                    download = { viewModel.downloadFile(it, target) }, docked = true)
            }
        },
    )
    }
    }

    AttachSheet(visible = attachOpen, onDismiss = { attachOpen = false }, picker = attachmentPicker)
    PetSheet(
        visible = petsOpen,
        controller = viewModel.pets,
        onDismiss = { petsOpen = false },
        onAdopted = { name ->
            viewModel.showPet()
            petsOpen = false
            noticeScope.launch { notice = getString(Res.string.chat_notice_adopted, name) }
        },
    )
    JourneySheet(visible = journeyOpen, controller = viewModel.journey, onLoad = viewModel::loadJourney, onDismiss = { journeyOpen = false })
    UsageSheet(
        visible = usageOpen,
        controller = viewModel.usage,
        live = state.usage,
        onLoad = viewModel::loadUsage,
        onDismiss = { usageOpen = false },
    )
    ProcessesSheet(
        visible = processesShown,
        controller = viewModel.processes,
        onStart = viewModel::watchProcesses,
        onKill = viewModel::killProcess,
        onDismiss = { processesOpen = false },
    )
    CheckpointsSheet(
        visible = checkpointsOpen,
        controller = viewModel.checkpoints,
        onLoad = viewModel::loadCheckpoints,
        onDiff = viewModel::checkpointDiff,
        onRestore = viewModel::restoreCheckpoint,
        running = state.running,
        onDismiss = { checkpointsOpen = false },
    )
    SessionControlSheet(
        visible = controlOpen,
        control = state.control,
        controller = viewModel.control,
        onAction = viewModel::runControl,
        onDismiss = { controlOpen = false },
    )
    filesSessionId?.let { id ->
        key(conversationKey, id, target.nonce) {
            val history = remember(viewModel) {
                viewModel.chatFilesHistory(target, id)
            }
            // Files has its own thumbnails and no message revision. Read from its original gateway.
            val loadFile: suspend (String) -> ByteArray? = { viewModel.fetchMediaBytes(it, target) }
            CompositionLocalProvider(LocalMediaLoader provides loadFile) {
                ChatFilesScreen(
                    title = target.bot?.label ?: state.title ?: target.title.orEmpty(),
                    history = history,
                    fallbackMessages = state.messages,
                    onDismiss = onCloseFiles,
                    loadThumbnail = loadFile,
                    files = requireNotNull(transcript.widgetFiles),
                )
            }
        }
    }
    // A linked picture opens in the picture viewer, like one the reply delivered. A file docked in the rail has it.
    GatewayFileViewer(
        file = previewing.takeIf { !docked },
        onDismiss = { previewing = null },
        load = { viewModel.previewFile(it, target) },
        download = { viewModel.downloadFile(it, target) },
    )
    val viewerMediaCache = rememberChatMediaCache(viewModel)
    val viewerMediaLoader = remember<suspend (String) -> ByteArray?>(viewModel) { { source -> viewModel.loadMedia(source) } }
    val viewerCachedMedia = remember<(String) -> ByteArray?>(viewModel) { { source -> viewModel.cachedMedia(source) } }
    viewing?.let { image ->
        CompositionLocalProvider(
            LocalMediaCache provides viewerMediaCache,
            LocalMediaLoader provides viewerMediaLoader,
            LocalCachedMedia provides viewerCachedMedia,
        ) {
            ImageViewer(image, onDismiss = { viewing = null })
        }
    }
    ModelSheet(
        visible = modelsOpen,
        onDismiss = { modelsOpen = false },
        state = state,
        picker = picker,
        onRefresh = { viewModel.loadModels(withPrices = true) },
        onSelectModel = {
            viewModel.selectModel(it)
            modelsOpen = false
        },
        onSelectEffort = { viewModel.setReasoningEffort(it.wire) },
        onFast = viewModel::setFast,
        // On the desktop it opens over the pill that opened it, as a desktop app's picker drops from its button.
        // Read in the sheet, so the pill moving doesn't recompose the whole chat.
        quickPicker = true,
        anchor = { modelPillBounds.value.takeIf { isDesktop } },
        // A Bot Chat's model is its bot's (selectModel sets it there), so say what a pick changes.
        note = target.bot?.let { stringResource(Res.string.chat_model_bot_note, it.label) },
    )
    ModelConfirmDialog(
        pending = picker.confirm,
        onConfirm = { viewModel.selectModel(it, confirmed = true) },
        onDismiss = viewModel::dismissConfirm,
    )
}

@Composable
internal fun rememberChatMediaCache(actions: ChatActions): MediaCache = remember(actions) {
    object : MediaCache {
        override fun cached(source: String, scope: String?) = actions.cachedMedia(source, scope)
        override suspend fun load(source: String, scope: String?) = actions.loadMedia(source, scope)
        override suspend fun download(source: String) = actions.downloadMedia(source)
    }
}

/**
 * The chat as it looks: top bar, conversation, and the dock with the composer or the agent's question.
 * Stateless, so previews can draw it from sample data; [ChatScreen] feeds it the live chat.
 */
@Composable
internal fun ChatView(
    title: String,
    /** Drawn beside the title, e.g. the face of the bot whose chat this is. */
    titleFace: (@Composable () -> Unit)? = null,
    state: ChatState,
    onOpenReplyThread: ((Long) -> Unit)? = null,
    onCloseReplyThread: (() -> Unit)? = null,
    onOpenThreadList: (() -> Unit)? = null,
    /** Isolates the transcript's scroll state across gateways, profiles and chats. */
    conversationKey: Any? = null,
    agentScreenChat: String? = state.storedSessionId,
    gatewayScreenChat: String? = null,
    gatewayScreenOwner: ChatSession? = null,
    /** Where the reader was in this chat's list when it last left the screen, read as the list comes back. */
    savedViewport: () -> TranscriptViewport? = { null },
    onSaveViewport: ((TranscriptViewport) -> Unit)? = null,
    picker: ModelPickerState,
    connected: Boolean,
    /** Which way the link is down, shown under the title while not [connected]. */
    connectionLabel: String = stringResource(Res.string.chat_link_none),
    /** Shown in the chat while the link is being made again, so a reply that stopped streaming says why. */
    linkStatus: String? = null,
    /** Tries the gateway again now, from the offline banner. */
    onRetryConnection: () -> Unit = {},
    attachments: List<OutgoingAttachment>,
    attachmentError: String?,
    /** Comments on parts of the chat, waiting for the next send. */
    comments: List<PendingComment> = emptyList(),
    voiceChat: VoiceChatState,
    dictation: DictationState,
    /** The reply being read aloud, and why the last one couldn't be. */
    readAloud: ReadAloudState = ReadAloudState(),
    suggestions: List<SlashSuggestion>,
    /** The message the gateway's Next Prompt plugin expects next, shown over an empty composer. */
    suggestedReply: SuggestedReply? = null,
    /** Bots matching the `@word` being typed, to pick one to mention. */
    mentions: List<Bot> = emptyList(),
    onMention: (Bot) -> Unit = {},
    /** `@file:` and `@folder:` references matching what's typed (the desktop's). */
    refs: List<RefChoice> = emptyList(),
    onRef: (RefChoice) -> Unit = {},
    sprite: PetSprite?,
    placeholder: String,
    notice: String?,
    actions: ChatActions,
    onCardAnswer: ((String, (SendOutcome) -> Unit) -> Unit)? = null,
    widgetFiles: WidgetFiles? = null,
    /** The prompt being edited in the composer, whose send replaces it. */
    editing: String? = null,
    /** How far this chat had been read when it was opened (epoch seconds); later messages are marked new. */
    readUpTo: Double? = null,
    /** Changes when the open chat is opened again at another position; [readUpTo] alone may only be a better answer. */
    visit: Any? = readUpTo,
    onReadLatest: (() -> Unit)? = null,
    onOpenSidebar: () -> Unit,
    onNewChat: (() -> Unit)?,
    onOpenMenu: ((Rect?) -> Unit)?,
    onOpenModels: () -> Unit,
    onAttach: () -> Unit,
    onDictate: () -> Unit,
    onVoiceChat: () -> Unit,
    onOpenPets: () -> Unit,
    /** Opens the goal and loops sheet from the strip above the composer. */
    onOpenControl: () -> Unit = {},
    onViewImage: (ViewerImage) -> Unit,
    /** A tapped link to a file on the gateway. */
    onOpenFile: (GatewayFile) -> Unit = {},
    onNotice: (String) -> Unit,
    /** The chat background from Settings, drawn behind the conversation (and frosted under the composer). */
    wallpaper: ImageBitmap? = null,
    /** The gateway's name, said where Hermes runs: under the title and on the empty chat. */
    place: String? = null,
    /** The profile the chat runs in; null is the launch profile, shown as "default". */
    profile: String? = null,
    /** On an empty new chat, where else it can start: picked on its greeting. */
    places: GreetingPlaces? = null,
    /** The folder a new chat starts in, named on its greeting; null: no project. */
    cwd: String? = null,
    sessionsBadge: SessionsBadge = SessionsBadge(),
    otherChatBanner: OtherChatEvent? = null,
    onOpenOtherChat: (OtherChatEvent) -> Unit = {},
    onDismissOtherChat: (OtherChatEvent) -> Unit = {},
    onNextChat: (() -> Unit)? = null,
    /** Goes up each time the composer should take the keyboard (a chat opened to type in). */
    focusComposer: Int = 0,
    /** The desktop's keys reach the chat; off while something covers it. */
    keysEnabled: Boolean = true,
    /** Takes files dropped on the chat and pasted into it (the desktop's). */
    attachmentPicker: AttachmentPicker? = null,
    imagePaste: Modifier = Modifier,
    /** A panel at the right, beside the conversation: the desktop's file rail. */
    rail: (@Composable () -> Unit)? = null,
    threadOverlay: (@Composable () -> Unit)? = null,
    onOpenSubagentTranscript: () -> Unit = {},
    loadSubagentTranscript: suspend (String, String?) -> SubagentTranscriptRead? = { _, _ -> null },
    connectionIdle: StateFlow<Boolean> = MutableStateFlow(false),
    onOpenToolDetails: () -> Unit = {},
    onDetailRailWidthChange: (Int?) -> Unit = {},
) {
    ShortcutHandler(enabled = isDesktop && keysEnabled && onCloseReplyThread != null) { shortcut ->
        (shortcut == Shortcut.Escape).also { if (it) onCloseReplyThread?.invoke() }
    }
    val composerFocus = remember { FocusRequester() }
    var focusComment by remember { mutableStateOf<Long?>(null) }
    val composerShown = !state.needsAnswer && voiceChat.phase == VoicePhase.Off
    val commentHost = remember(comments, actions, composerShown) {
        if (!composerShown) return@remember null
        object : CommentHost {
            override fun canAskAside() = actions.canAskAside()

            override fun onSelection(action: SelectionAction, source: CommentSource, anchor: SelectionAnchor) {
                when (action) {
                    SelectionAction.Comment -> focusComment = actions.addComment(source, anchor)
                    SelectionAction.Explain -> actions.explain(source, anchor)
                    SelectionAction.AskAside -> {
                        actions.askAside(source, anchor)
                        composerFocus.requestFocus()
                    }
                }
            }
            override fun highlights(messageKey: String) =
                comments.filter { it.source.messageKey == messageKey }.flatMap { it.highlights }
        }
    }
    val closeThread by rememberUpdatedState(onCloseReplyThread)
    val threadComments = remember(commentHost) {
        commentHost?.let { host ->
            object : CommentHost by host {
                override fun onSelection(action: SelectionAction, source: CommentSource, anchor: SelectionAnchor) {
                    host.onSelection(action, source, anchor)
                    closeThread?.invoke()
                }
            }
        }
    }
    val screenProviders = arrayOf(
        LocalAgentScreenChat provides agentScreenChat,
        LocalScreenViews provides LocalAgentScreens.current.let { screens ->
            // Worked out again when a tool call changes, not on every token of a reply.
            val calls = ScreenViews.calls(state.messages)
            // What a card's openness goes by: where the user spoke (or the chat was compacted), and how much followed.
            val movedOn = state.messages.mapNotNull { message -> message.key.takeIf { ScreenViews.movesOn(message) } }
            val count = state.messages.size
            remember(calls, movedOn, count, screens, agentScreenChat) {
                val views = if (isDesktop) {
                    screenViews(calls, canShowRunning = { screens.desktopCall(agentScreenChat, it.id) != null })
                } else {
                    screenViews(calls, took = { screens.took(agentScreenChat, it) })
                }
                ScreenViews.of(state.messages, views)
            }
        },
        LocalAgentScreenSend provides onCardAnswer,
    )
    if (threadOverlay != null) {
        CompositionLocalProvider(*screenProviders, LocalCommentHost provides threadComments, content = threadOverlay)
    }
    var selectedDelegationReply by rememberSaveable(conversationKey) { mutableStateOf<String?>(null) }
    var selectedSubagentKey by rememberSaveable(conversationKey) { mutableStateOf<String?>(null) }
    fun closeSubagents() {
        selectedDelegationReply = null
        selectedSubagentKey = null
    }
    val subagents = rememberSubagentToolOwners(state)
    val inspected = remember(state.messages, subagents, selectedDelegationReply, selectedSubagentKey) {
        val reply = selectedDelegationReply ?: return@remember null
        val selected = selectedSubagentKey ?: return@remember null
        selectedDelegationRow(state.messages, subagents, reply, selected)
    }
    val mediaCache = rememberChatMediaCache(actions)
    val mediaLoader = remember<suspend (String) -> ByteArray?>(actions) { { source -> actions.loadMedia(source) } }
    val cachedMedia = remember<(String) -> ByteArray?>(actions) { { source -> actions.cachedMedia(source) } }
    val subagentInspector: (@Composable () -> Unit)? = inspected?.let { row ->
        {
            key(conversationKey, selectedDelegationReply, selectedSubagentKey) {
                CompositionLocalProvider(
                    LocalCommentHost provides commentHost,
                    LocalMediaCache provides mediaCache,
                    LocalMediaLoader provides mediaLoader,
                    LocalCachedMedia provides cachedMedia,
                    LocalOpenImage provides onViewImage,
                    LocalFileLinks provides { link -> GatewayFile.fromLink(link)?.let(onOpenFile) },
                ) {
                    SubagentInspector(
                        selected = row,
                        runtimeId = state.runtimeSessionId.takeIf { connected },
                        load = loadSubagentTranscript,
                        onStop = actions::stopSubagent,
                        onDismiss = ::closeSubagents,
                        desktop = isDesktop,
                        modifier = Modifier.fillMaxSize(),
                        idle = connectionIdle,
                    )
                }
            }
        }
    }
    val density = LocalDensity.current
    var chatPaneWidth by remember { mutableStateOf(0.dp) }
    var toolSelection by rememberSaveable(conversationKey) { mutableStateOf<Pair<String, String>?>(null) }
    val selectedTool = toolSelection
    val toolReplyKey = selectedTool?.first
    val showToolActivity = LocalAppSettings.current.showToolActivity
    val inspectedTools = remember(toolReplyKey, state.messages, showToolActivity) {
        toolReplyKey?.takeIf { showToolActivity }?.let { replyKey ->
            state.messages.filterIsInstance<ChatMessage.Assistant>().firstOrNull { it.key == replyKey }
                ?.tools?.filter { it.name != MESSAGE_AGENT_TOOL }?.takeIf { it.isNotEmpty() }
        }
    }
    LaunchedEffect(rail != null, inspectedTools != null) {
        if (rail != null || inspectedTools == null) toolSelection = null
    }
    var transcriptPreview by remember(conversationKey) { mutableStateOf<TranscriptPreview?>(null) }
    val preview = transcriptPreview
    val previewInRail = isDesktop && rail == null && preview != null
    val showToolDetails = inspectedTools != null && rail == null && subagentInspector == null && preview == null
    val inspectorInRail = isDesktop && rail == null && subagentInspector != null
    val desktopRail = if (inspectorInRail) subagentInspector else rail
    val desktopDetailsOpen = isDesktop && (showToolDetails || desktopRail != null || previewInRail)
    val savedRailWidth = LocalAppSettings.current.detailRailWidth
    var preferredRailWidth by remember(savedRailWidth) { mutableStateOf(savedRailWidth?.dp) }
    var draggedRailWidth by remember(desktopDetailsOpen) { mutableStateOf<Dp?>(null) }
    val railLimits = detailRailWidths(chatPaneWidth)
    val defaultRailWidth = if (rail != null) RAIL_WIDTH else (chatPaneWidth * 0.44f).coerceIn(200.dp, 520.dp)
    val railWidth = if (desktopDetailsOpen) {
        (draggedRailWidth ?: preferredRailWidth ?: defaultRailWidth).coerceIn(railLimits)
    } else 0.dp
    val fullTranscriptOpen = !isDesktop && (subagentInspector != null || preview != null)
    if (!isDesktop && preview != null) key(preview) {
        TranscriptPreviewViewer(preview, docked = false, onOpenFile = onOpenFile) { transcriptPreview = null }
    }
    if (!isDesktop && subagentInspector != null) {
        WindowDialog(onDismissRequest = ::closeSubagents, properties = fullScreenDialogProperties()) {
            val backgroundColor = Theme[colors][background]
            DialogStatusBarAppearance(lightBackground = backgroundColor.luminance() > 0.5f)
            Box(Modifier.fillMaxSize().background(backgroundColor).windowInsetsPadding(WindowInsets.safeDrawing)) {
                subagentInspector?.invoke()
            }
        }
    }
    val canAttach = attachmentPicker != null && connected && attachments.size < OutgoingAttachment.MAX_COUNT
    var dropping by remember { mutableStateOf(false) }
    // A chat that stops taking files mid-drag takes its drop target away, which then says nothing more.
    LaunchedEffect(canAttach) { if (!canAttach) dropping = false }
    Box(
        Modifier
            .fillMaxSize()
            .then(if (isDesktop) Modifier.onSizeChanged { chatPaneWidth = with(density) { it.width.toDp() } } else Modifier)
            .background(Theme[colors][background])
            .then(if (wallpaper == null) Modifier.halo() else Modifier)
            .then(if (canAttach) Modifier.fileDrop(onHover = { dropping = it }) { attachmentPicker?.attachFiles(it) } else Modifier),
        contentAlignment = Alignment.TopCenter,
    ) {
        // A voice chat fills the screen until folded to the panel over the chat; each new one opens full.
        var voiceFolded by rememberSaveable { mutableStateOf(false) }
        var voiceCaptions by rememberSaveable { mutableStateOf(true) }
        var typeAfterVoice by remember { mutableStateOf(false) }
        val voiceOn = voiceChat.phase != VoicePhase.Off
        val voiceFull = voiceOn && !voiceFolded
        LaunchedEffect(voiceOn) { if (!voiceOn) voiceFolded = false }
        // A reply read aloud plays to its end with the phone put down, and stops if it leaves the chat
        // (regenerated, or a reload that keys it anew), so its Stop is never gone while it plays. Paused for a minute,
        // it may wait for good, so the screen goes dark as usual; a moment of other audio (a chime, a navigation
        // prompt) pauses it too, and goes on by itself, so that doesn't turn the screen off.
        val pausedForGood by produceState(false, readAloud.paused) {
            value = false
            if (readAloud.paused) {
                delay(60_000)
                value = true
            }
        }
        KeepScreenOn(readAloud.key != null && !pausedForGood)
        // A chat whose transcript hasn't loaded yet hasn't lost it.
        LaunchedEffect(readAloud.key, state.messages, state.historyLoaded) {
            val key = readAloud.key ?: return@LaunchedEffect
            if (state.historyLoaded && state.messages.none { it.key == key }) actions.stopReading()
        }
        // The rail takes the right of the screen; the conversation centres in what's left.
        if (desktopRail != null || showToolDetails || previewInRail) {
            Box(
                Modifier.align(Alignment.TopEnd).width(railWidth).fillMaxHeight()
                    .background(Theme[colors][background]).border(1.dp, Theme[colors][stroke]),
            ) {
                if (desktopRail != null) {
                    if (onCloseReplyThread != null) {
                        CompositionLocalProvider(*screenProviders, LocalCommentHost provides threadComments, content = desktopRail)
                    } else desktopRail()
                } else if (previewInRail && preview != null) key(preview) {
                    TranscriptPreviewViewer(preview, docked = true, onOpenFile = onOpenFile) { transcriptPreview = null }
                }
                else if (inspectedTools != null && selectedTool != null) key(toolReplyKey) {
                    CompositionLocalProvider(LocalCommentHost provides commentHost) {
                        ToolDetailsViewer(inspectedTools, selectedTool.first, selectedTool.second, docked = isDesktop) {
                            toolSelection = null
                        }
                    }
                }
                if (desktopDetailsOpen && railWidth > 0.dp) {
                    DetailRailDivider(
                        railWidth, railLimits, onDragWidth = { draggedRailWidth = it },
                        onSaveWidth = { width ->
                            preferredRailWidth = width
                            onDetailRailWidthChange(width?.value?.roundToInt())
                        },
                        modifier = Modifier.align(Alignment.CenterStart),
                    )
                }
            }
        }
        Column(
            Modifier
                .padding(end = railWidth)
                // A desktop window's chat takes its whole width, so the bar's buttons sit at its edges and the
                // scrollbar and the wheel work at the window's side; the reading column inside keeps to READING_WIDTH.
                .then(if (isDesktop) Modifier else Modifier.widthIn(max = READING_WIDTH))
                .fillMaxSize()
                // The insets pad the chat only, so the voice screen can reach under the status bar.
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .imePadding()
                // Under the voice screen the chat is out of reach, TalkBack included.
                .then(if (voiceFull) Modifier.clearAndSetSemantics {} else Modifier),
        ) {
            TopBar(
                title = title,
                titleFace = titleFace,
                status = if (!isDesktop && linkStatus != null) null else chatStatus(state, connected, connectionLabel, place),
                onOpenSidebar = onOpenSidebar,
                onNewChat = onNewChat,
                onOpenThreadList = onOpenThreadList,
                unreadThreads = onOpenThreadList != null && remember(state.messages, state.replyThreads) {
                    state.messages.any { row ->
                        row.replyThreadRoot(state.replyThreads)?.let { state.replyThreads?.unreadAnswer(it) } != null
                    }
                },
                onOpenMenu = onOpenMenu,
                sessionsBadge = sessionsBadge,
                onNextChat = onNextChat,
            )
            // The composer floats over the conversation, which scrolls on beneath it; its height pads the list.
            val dockHeightState = remember { mutableIntStateOf(0) }
            // A desktop's empty chat holds the composer up in the middle, under the greeting, as desktop chat apps
            // open; the first message sends it down to the foot. A phone keeps it under the thumb.
            var paneHeight by remember { mutableIntStateOf(0) }
            var paneWidth by remember { mutableIntStateOf(0) }
            val centred = isDesktop && state.historyLoaded && state.messages.isEmpty() && !state.olderMessages && state.historyError == null
            // 0 held in the middle, 1 at the foot.
            val toFoot by animateFloatAsState(if (centred) 0f else 1f, label = "dock")
            // The composer alone, without a list of suggestions over it: what's held in place, so a slash list opens
            // up over the greeting like a menu and the box being typed in doesn't move.
            // The lists' own height, measured as they open and fade out, is taken off: a composer that grows (lines,
            // attachments) stays centred as a whole.
            val slashListHeightState = remember(composerShown) { mutableIntStateOf(0) }
            val referenceListsHeightState = remember(composerShown) { mutableIntStateOf(0) }
            fun restingTopPx(): Float {
                val restingDock = (dockHeightState.intValue - slashListHeightState.intValue - referenceListsHeightState.intValue).coerceAtLeast(0)
                return (paneHeight - restingDock) * (1f + CENTRED_DOCK_BIAS) / 2f
            }
            fun dockTopPx(): Float {
                val dock = dockHeightState.intValue
                val restingDock = (dock - slashListHeightState.intValue - referenceListsHeightState.intValue).coerceAtLeast(0)
                val restingTop = (paneHeight - restingDock) * (1f + CENTRED_DOCK_BIAS) / 2f
                return lerp(restingTop + restingDock - dock, (paneHeight - dock).toFloat(), toFoot).coerceAtLeast(0f)
            }
            val controlsInsetPx = remember { { dockHeightState.intValue } }
            // Reading back up the chat folds the composer to one line; nearing the end opens it again.
            val composerFold = remember { ComposerFold() }
            // Ctrl+F: the matches for what's typed, from the newest back, each brought on screen and marked.
            var findOpen by remember { mutableStateOf(false) }
            val focusHeld = LocalFocusHeld.current
            // Closing the find bar hands the keyboard back to the composer rather than to nothing.
            var findClosed by remember { mutableStateOf(0) }
            LaunchedEffect(findClosed) {
                if (findClosed > 0 && isDesktop) runCatching { composerFocus.requestFocus() }
            }
            val findQuery = remember { TextFieldState() }
            val findFocus = remember { FocusRequester() }
            val findText = findQuery.text.toString()
            // What the list shows; find and its scrolling count the same rows.
            val showReasoning = LocalAppSettings.current.showReasoning
            val showTools = LocalAppSettings.current.showToolActivity
            val showUsage = LocalAppSettings.current.showUsage
            val gatewayCards = LocalAgentScreens.current.gatewayCards.filter {
                gatewayScreenOwner != null && it.owner === gatewayScreenOwner && it.call.chat == gatewayScreenChat && it.isCurrent()
            }
            val runningThreadReplyKey = remember(state.messages, state.running, findOpen, onOpenReplyThread != null) {
                if (onOpenReplyThread != null && !findOpen) state.runningReplyThread()?.first else null
            }
            val listed = remember(state.messages, state.replyThreads, showReasoning, showTools, showUsage, gatewayCards, findOpen, onOpenReplyThread != null, runningThreadReplyKey) {
                val shown = if (onOpenReplyThread != null && !findOpen) {
                    state.replyThreadMessages(root = null, runningTimelineKey = runningThreadReplyKey)
                } else state.messages
                val anchors = gatewayCards.mapNotNull { it.anchor?.replyKey(shown) }
                shown.withoutBlankReplies(showReasoning, showTools, anchors, showUsage)
            }
            // The matched messages by key, so older history loading above them keeps the one shown; worked out only
            // while the bar is open, not on every streamed word.
            val settled = listed.takeIf { findOpen && !state.running }
            val matches = remember(listed.size, listed.lastOrNull()?.key, settled, findText, findOpen) {
                if (findOpen) findMatches(listed, findText).map { listed[it].key } else emptyList()
            }
            var foundKey by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(findText, findOpen) { foundKey = matches.lastOrNull() }
            LaunchedEffect(matches) { if (foundKey !in matches) foundKey = matches.lastOrNull() }
            val (activeFoundKey, match) = resolveFoundMatch(matches, foundKey)
            val found = activeFoundKey.takeIf { findOpen && match >= 0 }
            LaunchedEffect(found) {
                val index = listed.indexOfFirst { it.key == found }
                val list = composerFold.list
                if (index >= 0 && list != null) {
                    composerFold.onNavigate(index < list.firstVisibleItemIndex || (index == list.firstVisibleItemIndex && list.firstVisibleItemScrollOffset > 0))
                    list.animateScrollToItem(index)
                }
            }
            if (findOpen) {
                FindBar(
                    query = findQuery,
                    current = match,
                    total = matches.size,
                    focus = findFocus,
                    onStep = { older ->
                        if (matches.isNotEmpty()) foundKey = matches[stepChat(match, matches.size, forward = !older)]
                    },
                    onClose = {
                        findOpen = false
                        findClosed++
                    },
                    modifier = Modifier.align(Alignment.CenterHorizontally).widthIn(max = READING_WIDTH).padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            // The list keeps the open composer's height below the last message, so folding it doesn't move the end
            // and undo the fold; only the jump button and the pet follow the composer's real height.
            val composerShrinkState = remember { mutableIntStateOf(0) }
            val openDockHeight by remember { derivedStateOf { dockHeightState.intValue + composerShrinkState.intValue } }
            val listInset = with(LocalDensity.current) { openDockHeight.toDp() }
            val hazeState = rememberHazeState()
            val controlHaze = if (isDesktop) null else rememberHazeState()
            // Comments wait in the composer, so the selection menus offer them only while it shows.
            // Type on the voice screen ends the call; the composer takes the keyboard once it's back.
            // Once the call is over the wish is spent either way: a question waiting in the composer's place
            // mustn't hand the keyboard over minutes later when it's answered.
            LaunchedEffect(composerShown, typeAfterVoice, voiceOn) {
                if (!typeAfterVoice || voiceOn) return@LaunchedEffect
                typeAfterVoice = false
                if (composerShown) composerFocus.requestFocus()
            }
            // Asked for once: a question waiting in the composer's place doesn't take the keyboard when it's answered.
            LaunchedEffect(focusComposer) {
                // Not laid out yet (the chat still coming up), the field just isn't focused: nothing to type over.
                if (focusComposer > 0 && composerShown) runCatching { composerFocus.requestFocus() }
            }
            val shortcutScope = rememberCoroutineScope()
            // The desktop's keys for the chat; a voice chat over it has the screen.
            ShortcutHandler(enabled = keysEnabled && !fullTranscriptOpen && !voiceFull && !(showToolDetails && !isDesktop)) { shortcut ->
                when (shortcut) {
                    Shortcut.FocusComposer -> composerShown.also { if (it) composerFocus.requestFocus() }
                    Shortcut.FindInChat -> true.also {
                        // Again while it's open, the query is selected to type over, as a browser's Ctrl+F does.
                        if (findOpen) {
                            findFocus.requestFocus()
                            findQuery.edit { selection = TextRange(0, length) }
                        } else {
                            findOpen = true
                        }
                    }
                    Shortcut.ModelPicker -> true.also { onOpenModels() }
                    Shortcut.PageUp, Shortcut.PageDown -> {
                        val list = composerFold.list ?: return@ShortcutHandler false
                        composerFold.onNavigate(shortcut == Shortcut.PageUp)
                        val page = list.layoutInfo.viewportSize.height * PAGE_SCROLL
                        shortcutScope.launch { list.animateScrollBy(if (shortcut == Shortcut.PageUp) -page else page) }
                        true
                    }
                    // Text in the composer keeps Ctrl+Home / Ctrl+End for its caret; an empty one leaves them to the chat.
                    // Any other field with the focus (search, Find) keeps them too.
                    Shortcut.ScrollTop, Shortcut.ScrollBottom -> {
                        val list = composerFold.list ?: return@ShortcutHandler false
                        if (actions.composer.text.isNotEmpty()) return@ShortcutHandler false
                        if (focusHeld.value && !composerFold.typing) return@ShortcutHandler false
                        composerFold.onNavigate(shortcut == Shortcut.ScrollTop)
                        shortcutScope.launch { if (shortcut == Shortcut.ScrollTop) list.scrollToItem(0) else list.animateToEnd() }
                        true
                    }
                    // Esc stops the reply, as its Stop does; with none running it leaves an edit.
                    Shortcut.Escape -> when {
                        onCloseReplyThread != null -> false
                        findOpen -> true.also {
                            findOpen = false
                            findClosed++
                        }
                        state.running && connected -> true.also { actions.interrupt() }
                        editing != null -> true.also { actions.cancelEdit() }
                        else -> false
                    }
                    // The quick entry's prompt goes out on its own: what's being typed here, and its files, stay.
                    is Shortcut.Prompt -> connected.also { if (it) actions.sendPrompt(shortcut.text) }
                    // A paste with nothing focused: files and pictures attach, text goes in the composer.
                    Shortcut.Paste -> composerShown.also {
                        if (it && !(canAttach && attachmentPicker?.pasteAttachments() == true)) {
                            val text = attachmentPicker?.clipboardText() ?: return@ShortcutHandler false
                            composerFocus.requestFocus()
                            actions.composer.edit {
                                append(text)
                                placeCursorAtEnd()
                            }
                        }
                    }
                    // Typing with nothing focused writes in the composer.
                    is Shortcut.Type -> composerShown.also {
                        if (it) {
                            composerFocus.requestFocus()
                            actions.composer.edit {
                                append(shortcut.text)
                                placeCursorAtEnd()
                            }
                        }
                    }
                    else -> false
                }
            }
            // A new loader each time the link comes back, so cards that failed offline try again; good ones come from the cache.
            val linkPreviewLoader = remember<suspend (String) -> LinkPreview?>(actions, connected) { { url -> actions.loadLinkPreview(url) } }
            val keyboard = WindowInsets.ime.exclude(WindowInsets.navigationBars)
            var galleryPaneHeight by remember { mutableIntStateOf(0) }
            Box(Modifier.weight(1f).fillMaxWidth().onSizeChanged {
                paneHeight = it.height
                paneWidth = it.width
                // Sample both in the same layout pass, including when returning with the keyboard open.
                galleryPaneHeight = it.height + keyboard.getBottom(density)
            }) {
                Box(Modifier.fillMaxSize().hazeSource(hazeState)) {
                    if (wallpaper != null) {
                        // Under the transcript in the blur around the jump button and the reconnect banner too.
                        ChatWallpaper(
                            wallpaper,
                            LocalAppSettings.current.wallpaperStrength,
                            Modifier.fillMaxSize().then(if (controlHaze != null) Modifier.hazeSource(controlHaze, zIndex = -1f) else Modifier),
                        )
                    }
                    // The newest page can come to no message at all; the chat isn't a new one then.
                    if (state.historyLoaded && (state.messages.isNotEmpty() || state.olderMessages)) {
                        val viewport = with(density) { galleryPaneHeight.toDp() } - listInset
                        CompositionLocalProvider(
                            LocalRunningReveals provides remember { mutableStateSetOf() },
                            LocalGalleryViewport provides viewport,
                            LocalMediaCache provides mediaCache,
                            LocalMediaLoader provides mediaLoader,
                            LocalCachedMedia provides cachedMedia,
                            LocalWidgetFiles provides widgetFiles,
                            LocalLinkPreviewLoader provides linkPreviewLoader,
                            LocalOpenImage provides onViewImage,
                            LocalFileLinks provides { link -> GatewayFile.fromLink(link)?.let(onOpenFile) },
                            LocalNotice provides onNotice,
                            LocalSubagents provides SubagentContext(
                                subagents,
                                onStop = (actions::stopSubagent).takeIf { connected && state.runtimeSessionId != null },
                            ) { reply, selected ->
                                toolSelection = null
                                transcriptPreview = null
                                onOpenSubagentTranscript()
                                selectedDelegationReply = reply
                                selectedSubagentKey = selected
                            },
                            *screenProviders,
                            LocalCommentHost provides commentHost,
                            LocalOpenToolDetails provides { replyKey, toolId ->
                                closeSubagents()
                                transcriptPreview = null
                                onOpenToolDetails()
                                toolSelection = replyKey to toolId
                            },
                            LocalOpenTranscriptPreview provides { selected ->
                                closeSubagents()
                                toolSelection = null
                                onOpenToolDetails()
                                transcriptPreview = selected
                            },
                        ) {
                            key(conversationKey) {
                                Messages(
                                    listed,
                                    transcript = state.messages,
                                    conversationKey = conversationKey,
                                    savedViewport = savedViewport,
                                    onSaveViewport = onSaveViewport,
                                    olderMessages = state.olderMessages,
                                    loadingOlder = state.loadingOlder,
                                    savedCopy = state.savedCopyAt != null,
                                    partialReply = state.partialReplyKey,
                                    bottomInset = listInset,
                                    controlsInsetPx = controlsInsetPx,
                                    controlHaze = controlHaze,
                                    fold = composerFold,
                                    actions = actions,
                                    connected = connected,
                                    // A saved copy may lack what changed since; edits wait for the gateway's transcript.
                                    canReact = connected && state.replyReactionsSupported,
                                    canChange = state.canChangeChat(connected && state.savedCopyAt == null),
                                    editing = editing,
                                    replaceable = state.replaceableAdmissions - state.replacingAdmissions,
                                    readUpTo = readUpTo,
                                    visit = visit,
                                    onReadLatest = onReadLatest,
                                    reading = readAloud.key,
                                    readingPaused = readAloud.paused,
                                    // The voice chat and dictation have the speaker and the microphone.
                                    canReadAloud = hasSpeechPlayback && !voiceOn && !dictation.active,
                                    found = found,
                                    gatewayCards = gatewayCards,
                                    onOpenReplyThread = onOpenReplyThread,
                                    replyThreads = state.replyThreads,
                                    runningThreadReplyKey = runningThreadReplyKey,
                                    replyThreadCount = state::replyThreadCount,
                                )
                            }
                        }
                    } else {
                        val emptyBottomInset = with(density) {
                            if (isDesktop) {
                                (paneHeight - lerp(restingTopPx(), (paneHeight - dockHeightState.intValue).toFloat(), toFoot)).coerceAtLeast(0f).toDp()
                            } else {
                                dockHeightState.intValue.toDp()
                            }
                        }
                        Box(
                            Modifier.align(Alignment.TopCenter).widthIn(max = READING_WIDTH).fillMaxSize()
                                .padding(bottom = emptyBottomInset),
                        ) {
                            when {
                                !state.historyLoaded -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Spinner() }
                                state.historyError != null ->
                                    EmptyState(Lucide.CloudOff, stringResource(Res.string.chat_history_failed), state.historyError.orEmpty(), error = true) {
                                        Button(stringResource(Res.string.chat_try_again), onClick = actions::retry, variant = ButtonVariant.Secondary, leadingIcon = Lucide.RefreshCw)
                                    }
                                else -> Greeting(
                                    onAttach = onAttach,
                                    onDictate = onDictate,
                                    onVoiceChat = onVoiceChat,
                                    connected = connected,
                                    dictation = dictation,
                                    canAttach = attachments.size < OutgoingAttachment.MAX_COUNT,
                                    place = place,
                                    profile = profile,
                                    places = places,
                                    cwd = cwd,
                                    overComposer = centred,
                                )
                            }
                        }
                    }
                }
                var lastLinkStatus by remember { mutableStateOf("") }
                if (linkStatus != null) lastLinkStatus = linkStatus
                val opaqueComposer = LocalAppSettings.current.opaqueComposer && composerShown && !centred && toFoot >= 1f
                val reconnectBanner: @Composable () -> Unit = {
                    androidx.compose.animation.AnimatedVisibility(visible = linkStatus != null, enter = fadeIn(), exit = fadeOut()) {
                        // On the opaque backing there's no transcript next to it to blur. It keeps the blur's room above
                        // and below, so the dock doesn't jump when the backing comes or goes.
                        val onBacking = opaqueComposer && controlHaze != null
                        Box(Modifier.padding(vertical = if (onBacking) TranscriptControlRim else 0.dp)) {
                            OfflineBanner(place, lastLinkStatus, controlHaze.takeUnless { onBacking }, onRetryConnection)
                        }
                    }
                }
                // Over the top of the conversation: other chats, the desktop link status and older pages.
                Column(
                    Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // Another chat replied or waits on the user. Kept while it slides away, so its text doesn't go first.
                    var lastBanner by remember { mutableStateOf(otherChatBanner) }
                    if (otherChatBanner != null) lastBanner = otherChatBanner
                    AnimatedVisibility(
                        visible = otherChatBanner != null,
                        enter = fadeIn() + slideInVertically { -it },
                        exit = fadeOut() + slideOutVertically { -it },
                    ) {
                        lastBanner?.let { event ->
                            OtherChatBanner(
                                event,
                                onOpen = { onOpenOtherChat(event) },
                                onDismiss = { onDismissOtherChat(event) },
                            )
                        }
                    }
                    if (isDesktop) reconnectBanner()
                    // A chat read from the device's copy says so, and how old it is, once the gateway is known to be away;
                    // while it's only being asked, the copy is replaced without a word.
                    var lastSavedAt by remember { mutableStateOf(0L) }
                    state.savedCopyAt?.let { lastSavedAt = it }
                    val showSaved = state.savedCopyAt != null && state.messages.isNotEmpty() && (state.historyError != null || !connected)
                    AnimatedVisibility(visible = showSaved, enter = fadeIn(), exit = fadeOut()) {
                        // Offline, the reconnect banner offers the retry; connected, the transcript itself failed to load.
                        SavedCopyPill(lastSavedAt, onRetry = if (connected) actions::retry else null)
                    }
                    AnimatedVisibility(visible = state.loadingOlder, enter = fadeIn(), exit = fadeOut()) {
                        StatusPill(stringResource(Res.string.chat_loading_older))
                    }
                }
                Column(
                    Modifier
                        .then(if (isDesktop) Modifier.align(Alignment.TopCenter).offset { IntOffset(0, dockTopPx().roundToInt()) } else Modifier.align(Alignment.BottomCenter))
                        .widthIn(max = READING_WIDTH)
                        .fillMaxWidth()
                        .onSizeChanged { dockHeightState.intValue = it.height },
                ) {
                    Dock(
                        hazeState = hazeState,
                        opaqueComposer = opaqueComposer,
                        reconnectBanner = reconnectBanner.takeUnless { isDesktop },
                        reconnectingInBanner = !isDesktop && linkStatus != null,
                        actions = actions,
                        placeholder = placeholder,
                        state = state,
                        picker = picker,
                        connected = connected,
                        attachments = attachments,
                        attachmentError = attachmentError,
                        voiceChat = voiceChat,
                        dictation = dictation,
                        readAloud = readAloud,
                        suggestions = suggestions,
                        suggestedReply = suggestedReply,
                        mentions = mentions,
                        onMention = onMention,
                        refs = refs,
                        onRef = onRef,
                        notice = notice,
                        editing = editing != null,
                        editingQueued = editing != null && state.messages.any { it.key == editing && it is ChatMessage.User && it.queued },
                        comments = comments,
                        focusComment = focusComment,
                        onCommentFocused = { focusComment = null },
                        composerFocus = composerFocus,
                        composerFold = composerFold,
                        onComposerShrink = { composerShrinkState.intValue = it },
                        composerShown = composerShown,
                        onSlashListHeight = { slashListHeightState.intValue = it },
                        onReferenceListsHeight = { referenceListsHeightState.intValue = it },
                        onOpenModels = onOpenModels,
                        onAttach = onAttach,
                        onDictate = onDictate,
                        onVoiceChat = onVoiceChat,
                        onOpenControl = onOpenControl,
                        voiceFull = voiceFull,
                        onExpandVoice = { voiceFolded = false },
                        imagePaste = imagePaste,
                        onPasteFiles = { canAttach && keysEnabled && attachmentPicker?.pasteAttachments() == true },
                    )
                }
                // The pet sits on the composer's top edge, over the conversation rather than in the dock's height.
                if (sprite != null && LocalAppSettings.current.showPet && !state.needsAnswer) {
                    PetView(
                        sprite = sprite,
                        state = rememberPetState(state),
                        onClick = onOpenPets,
                        // On the desktop the composer may be held up in the middle; the pet sits on it there too.
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(
                                // At the composer's end, which keeps to the reading width in a wide window.
                                end = 28.dp + with(LocalDensity.current) { ((paneWidth.toDp() - READING_WIDTH) / 2).coerceAtLeast(0.dp) },
                            )
                            .offset {
                                val edge = if (isDesktop) (paneHeight - dockTopPx()).roundToInt() else dockHeightState.intValue
                                IntOffset(0, -(edge - 6.dp.roundToPx()).coerceAtLeast(0))
                            },
                    )
                }
            }
        }
        AnimatedVisibility(visible = voiceFull, enter = fadeIn(), exit = fadeOut()) {
            val replyText = (state.messages.lastOrNull { it is ChatMessage.Assistant && it.text.isNotBlank() } as? ChatMessage.Assistant)?.text
            // Keyed on the text, so a streaming reply elsewhere in the list doesn't redo it every delta.
            val lastReply = remember(replyText) { replyText?.let(::speakableText)?.takeIf { it.isNotBlank() } }
            VoiceScreen(
                // Not while it fades out after the call ends, or a Back then would fold the next call.
                active = voiceFull,
                chatTitle = title,
                state = voiceChat,
                lastReply = lastReply,
                captions = voiceCaptions,
                onToggleCaptions = { voiceCaptions = !voiceCaptions },
                onMinimize = { voiceFolded = true },
                onSkip = actions::skipSpeech,
                onMute = actions::toggleVoiceMute,
                onEnd = actions::stopVoiceChat,
                onType = {
                    typeAfterVoice = true
                    actions.stopVoiceChat()
                },
                onSendNow = actions::sendVoiceNow,
            )
        }
        // Files dragged over the chat: it says where they go before they're let go, as a desktop app does.
        AnimatedVisibility(visible = dropping && canAttach, enter = fadeIn(), exit = fadeOut()) { DropOverlay() }
    }
}

/** Over the chat while files are dragged onto it: a dashed frame and a word that they'll be attached. */
@Composable
private fun DropOverlay() {
    val accentColor = Theme[colors][accent]
    Box(
        Modifier
            .fillMaxSize()
            .background(Theme[colors][background].copy(alpha = 0.82f))
            .padding(16.dp)
            .drawBehind {
                val corner = 16.dp.toPx()
                drawRoundRect(
                    color = accentColor,
                    cornerRadius = CornerRadius(corner, corner),
                    style = Stroke(width = 2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 8.dp.toPx()))),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            UnstyledIcon(Lucide.Paperclip, contentDescription = null, tint = accentColor, modifier = Modifier.size(28.dp))
            Text(stringResource(Res.string.chat_drop_title), style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold), color = Theme[colors][textColor])
            Text(
                stringResource(Res.string.chat_drop_limits, OutgoingAttachment.MAX_COUNT, OutgoingAttachment.MAX_BYTES / 1_000_000),
                style = Theme[typography][bodySmall],
                color = Theme[colors][textTertiary],
            )
        }
    }
}

/** Covers the panels and composer, padding and gaps included, with the page colour when [hazeState] is given. */
@Composable
private fun ComposerBackdrop(hazeState: HazeState?, content: @Composable ColumnScope.() -> Unit) {
    Box {
        if (hazeState != null) {
            Box(
                Modifier.matchParentSize().hazeSource(hazeState)
                    .background(Theme[colors][background].copy(alpha = 1f)),
            )
        }
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
internal fun ColumnScope.RunningTaskCard(state: ChatState, connected: Boolean, actions: ChatActions) {
    // One place says what's happening: the current action, with the status text and plan folded beneath.
    AnimatedVisibility(
        visible = state.running,
        enter = expandVertically(tween(440), Alignment.Bottom) + fadeIn(tween(300)),
        exit = shrinkVertically(tween(350), Alignment.Bottom) + fadeOut(tween(220)),
    ) {
        ProgressPanel(
            step = currentStep(state),
            status = state.status,
            tool = state.runningTool(),
            todos = state.livePlan(),
            turnKey = runningTurnKey(state),
            turnStartedAtMillis = state.turnStartedAtMillis,
            onStop = actions::interrupt,
            // Not once it's over: the card fades out with the turn already ended.
            canStop = connected && state.running,
        )
    }
}

/** What floats at the bottom of the chat: banners, the live status, and the composer or the agent's question. */
@Composable
private fun ColumnScope.Dock(
    hazeState: HazeState,
    opaqueComposer: Boolean,
    reconnectBanner: (@Composable () -> Unit)?,
    reconnectingInBanner: Boolean,
    actions: ChatActions,
    placeholder: String,
    state: ChatState,
    picker: ModelPickerState,
    connected: Boolean,
    attachments: List<OutgoingAttachment>,
    attachmentError: String?,
    voiceChat: VoiceChatState,
    dictation: DictationState,
    readAloud: ReadAloudState,
    suggestions: List<SlashSuggestion>,
    suggestedReply: SuggestedReply?,
    mentions: List<Bot>,
    onMention: (Bot) -> Unit,
    refs: List<RefChoice>,
    onRef: (RefChoice) -> Unit,
    notice: String?,
    editing: Boolean,
    /** The prompt being edited is still queued: its edit changes it where it waits, and can go mid-turn. */
    editingQueued: Boolean,
    comments: List<PendingComment>,
    focusComment: Long?,
    onCommentFocused: () -> Unit,
    composerFocus: FocusRequester,
    composerFold: ComposerFold,
    onComposerShrink: (Int) -> Unit,
    composerShown: Boolean,
    /** How tall the `/` list stands, as it opens and fades out. */
    onSlashListHeight: (Int) -> Unit,
    onReferenceListsHeight: (Int) -> Unit,
    onOpenModels: () -> Unit,
    onAttach: () -> Unit,
    onDictate: () -> Unit,
    onVoiceChat: () -> Unit,
    /** Opens the goal and loops sheet from the strip above the composer. */
    onOpenControl: () -> Unit,
    /** The voice chat is open over the whole screen. */
    voiceFull: Boolean,
    onExpandVoice: () -> Unit,
    imagePaste: Modifier,
    /** A paste in the composer: true when it attached files, a picture or a long text (the desktop's). */
    onPasteFiles: () -> Boolean = { false },
) {
    (state.attachment as? Attachment.Failed)?.let {
        Banner(it.message, actionLabel = stringResource(Res.string.chat_retry), onAction = actions::retry)
    }
    state.error?.let { Banner(it, actionLabel = null, onAction = actions::dismissError) }
    state.notices.forEach { notice -> key(notice.key) { NoticeBanner(notice, actions::dismissNotice) } }
    // Send again submits the same composer. Keep the callback scoped to its presence in the dock.
    val hideKeyboard = if (composerShown) {
        hideKeyboardOnSend { composerFold.typing && actions.composer.text.isEmpty() }
    } else ({})
    // Turned away, not failed: the prompt is back in the composer, ready to go again. Once the composer is
    // emptied there's nothing to send, so the banner can only be closed.
    state.refused?.let { refused ->
        val canResend = actions.composer.text.isNotBlank()
        Banner(
            "${refused.title}. ${refused.detail}",
            actionLabel = stringResource(Res.string.chat_send_again).takeIf { canResend },
            onAction = { if (canResend) actions.send(hideKeyboard = hideKeyboard) else actions.dismissError() },
            icon = if (refused == SessionRefusal.OpenElsewhere) Lucide.MonitorSmartphone else Lucide.Hourglass,
        )
    }
    attachmentError?.let { Banner(it, actionLabel = null, onAction = actions::dismissAttachmentError) }
    voiceChat.error?.let { Banner(briefError(it), actionLabel = null, onAction = actions::dismissVoiceChatError) }
    dictation.error?.let { Banner(briefError(it), actionLabel = null, onAction = actions::dismissDictationError) }
    readAloud.error?.let { Banner(briefError(it), actionLabel = null, onAction = actions::dismissReadAloudError) }
    AnimatedVisibility(visible = notice != null) { NoticeLine(notice.orEmpty()) }
    // Escape puts a desktop's open list away, as a menu's does, until the typing changes; the chat's own Escape
    // (stopping a task) waits for the next press.
    var dismissedAt by remember(composerShown) { mutableStateOf<String?>(null) }
    val typedNow = actions.composer.text.toString()
    val listsAway = dismissedAt != null && dismissedAt == typedNow
    if (dismissedAt != null && !listsAway) dismissedAt = null
    val slashShown = suggestions.isNotEmpty() && connected && !listsAway
    // The suggestion Up and Down have marked on the desktop, reset as the list changes with the typing. The `/`
    // list starts with none, so Enter still sends what's typed; the `@` lists start on the first, which Enter takes.
    val markedState = remember(composerShown, suggestions, mentions, refs) { mutableIntStateOf(-1) }
    var marked by markedState
    // The pointer marks the row it's on, on the desktop. One lambda per list, so a row's pointer handler, which
    // keeps the one it started with, writes the mark the list shows.
    val onMark: ((Int) -> Unit)? = if (isDesktop) remember(markedState) { { i: Int -> markedState.intValue = i } } else null
    if (composerShown) {
        Column(Modifier.onSizeChanged { onSlashListHeight(it.height) }) {
            AnimatedVisibility(visible = slashShown, enter = fadeIn(), exit = fadeOut()) {
                // Kept through the fade-out, so the list doesn't empty before it leaves.
                var shown by remember { mutableStateOf(suggestions) }
                if (suggestions.isNotEmpty()) shown = suggestions
                SlashSuggestions(shown, hazeState, marked = marked, onPick = actions::pickSuggestion, onMark = onMark)
            }
        }
    }
    // The panels, `@` lists and composer frost their own backing. The `/` list above it still frosts the transcript.
    val opaqueHaze = rememberHazeState().takeIf { opaqueComposer }
    val panelHaze = opaqueHaze ?: hazeState
    // One solid backing from the reconnect banner down to the composer, so no transcript shows between the panels.
    ComposerBackdrop(opaqueHaze) {
        reconnectBanner?.invoke()
        RunningTaskCard(state, connected, actions)
        if (!state.running) TodoPanel(state.todos.takeUnless { state.planDismissed }, state.todosLive, panelHaze, actions::dismissPlan)
        // The chat's automation sits here whether or not a turn runs: the goal works on its own between turns.
        SessionControlStrip(state.control.takeUnless { state.controlDismissed }, panelHaze, onOpenControl, actions::dismissControl)

        if (state.inputRequests.isNotEmpty()) {
            // The task's Stop is on the live task card above.
            InputRequestPanel(state.inputRequests, connected, onAnswer = actions::answer, onStop = null)
        } else if (!state.connectionRequest?.installs.isNullOrEmpty()) {
            // Measure the composer first when a tall, read-only card shares a short screen.
            Box(Modifier.weight(1f, fill = false)) {
                key(actions, state.runtimeSessionId) {
                    ConnectionPanel(requireNotNull(state.connectionRequest), connected && state.runtimeSessionId != null, actions::answerConnection)
                }
            }
        }
        if (!state.needsAnswer && voiceChat.phase != VoicePhase.Off) {
            // Full screen, the voice screen has these; the panel would only animate unseen beneath it.
            if (!voiceFull) {
                VoicePanel(
                    hazeState = hazeState,
                    state = voiceChat,
                    onSkip = actions::skipSpeech,
                    onMute = actions::toggleVoiceMute,
                    onEnd = actions::stopVoiceChat,
                    onExpand = onExpandVoice,
                    onSendNow = actions::sendVoiceNow,
                )
            }
        } else if (composerShown) {
            Column(Modifier.onSizeChanged { onReferenceListsHeight(it.height) }) {
                AnimatedVisibility(visible = mentions.isNotEmpty() && suggestions.isEmpty() && !listsAway, enter = fadeIn(), exit = fadeOut()) {
                    var shown by remember { mutableStateOf(mentions) }
                    if (mentions.isNotEmpty()) shown = mentions
                    MentionSuggestions(
                        remember(shown) { shown.map { MentionChoice(it.label, it.handle, it) } },
                        panelHaze,
                        onPick = { choice -> choice.bot?.let(onMention) },
                        marked = if (isDesktop) marked.coerceAtLeast(0) else -1,
                        onMark = onMark,
                    )
                }
                // `@file:` and `@folder:` references: the kinds while `@` is typed, then the gateway's files and folders.
                AnimatedVisibility(visible = refs.isNotEmpty() && suggestions.isEmpty() && !listsAway, enter = fadeIn(), exit = fadeOut()) {
                    var shown by remember { mutableStateOf(refs) }
                    if (refs.isNotEmpty()) shown = refs
                    val fileLabel = stringResource(Res.string.chat_ref_file)
                    val folderLabel = stringResource(Res.string.chat_ref_folder)
                    MentionSuggestions(
                        remember(shown, fileLabel, folderLabel) {
                            shown.map { ref ->
                                val label = when (ref.kind) {
                                    PathRefKind.File -> fileLabel
                                    PathRefKind.Folder -> folderLabel
                                    null -> ref.label
                                }
                                MentionChoice(label, ref.shown, null, ref.icon)
                            }
                        },
                        panelHaze,
                        onPick = { choice -> shown.firstOrNull { it.shown == choice.handle }?.let(onRef) },
                        // While bots are listed too, the keys walk theirs: only one list shows a mark.
                        marked = if (isDesktop && mentions.isEmpty()) marked.coerceAtLeast(0) else -1,
                        onMark = onMark.takeIf { mentions.isEmpty() },
                    )
                }
            }
            // Over an empty composer only: once the user types, their own words are the next message.
            val replyShown = suggestedReply != null && connected && !state.running && !editing && actions.composer.text.isEmpty()
            AnimatedVisibility(visible = replyShown, enter = fadeIn(), exit = fadeOut()) {
                // Kept through the fade-out, so the chip doesn't empty before it leaves.
                var shown by remember { mutableStateOf(suggestedReply) }
                if (suggestedReply != null) shown = suggestedReply
                shown?.let { reply ->
                    SuggestedReplyChip(
                        reply.text,
                        panelHaze,
                        onUse = { actions.useSuggestedReply(reply) },
                        onDismiss = actions::dismissSuggestedReply,
                    )
                }
            }
            if (editing) {
                Banner(
                    stringResource(if (editingQueued) Res.string.chat_editing_queued_banner else Res.string.chat_editing_banner),
                    actionLabel = stringResource(Res.string.common_cancel),
                    onAction = actions::cancelEdit,
                    icon = Lucide.Pencil,
                )
            }
            Composer(
                // A queued prompt's edit cuts nothing, so it isn't held for the turn's end as a rewind is.
                editing = editing && !editingQueued,
                editingQueued = editingQueued,
                hazeState = panelHaze,
                reconnectingInBanner = reconnectingInBanner,
                actions = actions,
                placeholder = placeholder,
                state = state,
                picker = picker,
                connected = connected,
                attachments = attachments,
                dictation = dictation,
                comments = comments,
                focusComment = focusComment,
                onCommentFocused = onCommentFocused,
                focus = composerFocus,
                fold = composerFold,
                hideKeyboard = hideKeyboard,
                onShrink = onComposerShrink,
                onOpenModels = onOpenModels,
                onAttach = onAttach,
                onDictate = onDictate,
                onVoiceChat = onVoiceChat,
                imagePaste = imagePaste,
                onKey = { event ->
                    // A bot named so far comes before "A file" / "A folder", which any short @ word offers too.
                    val listed = when {
                        listsAway -> 0
                        slashShown -> suggestions.size
                        suggestions.isNotEmpty() -> 0
                        mentions.isNotEmpty() -> mentions.size
                        else -> refs.size
                    }
                    val step = suggestionStep(event)
                    val at = if (slashShown) marked else marked.coerceAtLeast(0)
                    when {
                        isPasteKey(event) -> !editing && onPasteFiles()
                        isDesktop && listed > 0 && event.key == Key.Escape && event.type == KeyEventType.KeyDown ->
                            true.also { dismissedAt = actions.composer.text.toString() }
                        listed > 0 && step != null -> true.also { marked = moveHighlight(marked, step, listed) }
                        !isPickKey(event) || listed == 0 -> false
                        // Enter takes a `/` suggestion only once one is marked; Tab takes the first too.
                        slashShown -> (marked in suggestions.indices || event.key == Key.Tab).also {
                            if (it) actions.pickSuggestion(suggestions[at.coerceIn(suggestions.indices)])
                        }
                        mentions.isNotEmpty() -> true.also { onMention(mentions[at.coerceIn(mentions.indices)]) }
                        else -> true.also { onRef(refs[at.coerceIn(refs.indices)]) }
                    }
                },
            )
        }
    }
}

@Composable
private fun ComposerNotice.text(): String = when (this) {
    is ComposerNotice.Said -> text
    ComposerNotice.PromptNotSent -> stringResource(Res.string.chat_notice_prompt_not_sent)
    ComposerNotice.CallNotStarted -> stringResource(Res.string.chat_notice_call_not_started)
    ComposerNotice.QueuedEditOvertaken -> stringResource(Res.string.chat_notice_queued_edit_overtaken)
    ComposerNotice.ImagePasteTimedOut -> stringResource(Res.string.android_attach_photo_failed)
    is ComposerNotice.TooManyAttachments -> stringResource(Res.string.chat_notice_too_many_files, max)
    is ComposerNotice.FileTooLarge -> stringResource(Res.string.chat_notice_file_too_large, name, megabytes)
}

/** How things stand, by the color of the dot beside a status line. */
internal enum class StatusTone { Ok, Busy, Waiting, Trouble, Neutral }

/** The line under the top bar's title, with its dot. */
internal data class BarStatus(val text: String, val tone: StatusTone)

/** [BarStatus] before it's put into words: chosen in plain code, so a test can check the choice. */
internal data class ChatStatusPick(val text: Words, val tone: StatusTone)

/** The status line for a chat: the link first, then a question waiting, the agent at work, else where it runs. */
@Composable
internal fun chatStatus(state: ChatState, connected: Boolean, connectionLabel: String, place: String?): BarStatus =
    chatStatusPick(state, connected, connectionLabel, place).let { BarStatus(it.text.text(), it.tone) }

private val ChatState.needsAnswer: Boolean
    get() = inputRequests.isNotEmpty() || connectionRequest?.let { request ->
        request.sending == null && request.installs.any { it.actionable }
    } == true

/** [chatStatus]'s choice. */
internal fun chatStatusPick(state: ChatState, connected: Boolean, connectionLabel: String, place: String?): ChatStatusPick = when {
    !connected -> ChatStatusPick(Words.Said(connectionLabel), StatusTone.Trouble)
    state.attachment is Attachment.Attaching -> ChatStatusPick(Words.Of(Res.string.chat_screen_opening), StatusTone.Busy)
    state.needsAnswer -> ChatStatusPick(Words.Of(Res.string.chat_status_needs_answer), StatusTone.Waiting)
    state.running -> {
        // Once every step is done the agent is wrapping up, not on a step.
        val plan = state.livePlan()
        val step = planStep(plan)
        // Only the delegation running now: a subagent whose end never arrived mustn't haunt later turns.
        val working = currentStep(state).team.count { it == SubagentStatus.Running }
        ChatStatusPick(
            when {
                plan != null && step != null -> Words.Of(Res.string.chat_status_working_step, listOf(step, plan.total))
                working > 0 -> Words.Count(Res.plurals.chat_status_working_subagents, working)
                else -> Words.Of(Res.string.chat_status_working)
            },
            StatusTone.Busy,
        )
    }
    // Product and place names: nothing to translate.
    else -> ChatStatusPick(Words.Said(listOfNotNull("Hermes", place).joinToString(" · ")), StatusTone.Ok)
}

/** Where the empty chat says Hermes runs: "Hermes on homelab · default profile". */
internal fun greetingPlace(place: String?, profile: String?): Words = when {
    place != null && profile != null -> Words.Of(Res.string.chat_greeting_place_profile, listOf(place, profile))
    place != null -> Words.Of(Res.string.chat_greeting_place_default, listOf(place))
    profile != null -> Words.Of(Res.string.chat_greeting_profile, listOf(profile))
    else -> Words.Of(Res.string.chat_greeting_default)
}

/**
 * The sessions button, the title with a status line under it, and new chat with the chat's options
 * grouped in a pill on the right.
 */
@Composable
internal fun TopBar(
    title: String,
    titleFace: (@Composable () -> Unit)?,
    status: BarStatus?,
    onOpenSidebar: () -> Unit,
    onNewChat: (() -> Unit)?,
    onOpenMenu: ((Rect?) -> Unit)?,
    /** In place of New chat and the menu, e.g. a room's own buttons. */
    trailing: (@Composable () -> Unit)? = null,
    /** What the Sessions button says about the other chats. */
    sessionsBadge: SessionsBadge = SessionsBadge(),
    /** A long press on Sessions: the next chat needing the user. */
    onNextChat: (() -> Unit)? = null,
    onOpenThreadList: (() -> Unit)? = null,
    unreadThreads: Boolean = false,
) {
    Row(
        Modifier.fillMaxWidth().clearOfWindowControls().padding(start = 4.dp, end = 10.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SessionsButton(sessionsBadge, onClick = onOpenSidebar, onNext = onNextChat)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                titleFace?.invoke()
                Text(
                    title,
                    style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold, lineHeight = 19.sp),
                    color = Theme[colors][textColor],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // A desktop's sidebar already names the gateway, so "Hermes · host" would only say it twice: the line
            // shows when there's news (working, a question, a lost link).
            if (status != null && status.text.isNotBlank() && !(isDesktop && status.tone == StatusTone.Ok)) StatusLine(status)
        }
        // The buttons fill the pill edge to edge, so each keeps its whole 44dp to tap. A desktop's are bare toolbar
        // buttons, set apart from the window's own buttons by a gap, so they don't read as one group with them.
        val shape = RoundedCornerShape(Theme[radii][radiusMedium])
        Row(
            if (isDesktop) {
                Modifier.padding(end = 12.dp)
            } else {
                Modifier
                    .clip(shape)
                    .background(Theme[colors][surface], shape)
                    .border(1.dp, Theme[colors][stroke], shape)
            },
            horizontalArrangement = Arrangement.spacedBy(if (isDesktop) 2.dp else 0.dp),
        ) {
            if (trailing != null) {
                trailing()
            } else {
                if (onOpenThreadList != null) Box {
                    BarButton(Lucide.MessageSquare, stringResource(Res.string.sessions_section_threads), onOpenThreadList)
                    if (unreadThreads) ThreadDot(Modifier.align(Alignment.TopEnd).padding(3.dp))
                }
                BarButton(Lucide.SquarePen, stringResource(Res.string.chat_new_chat), onClick = { onNewChat?.invoke() }, enabled = onNewChat != null, keys = "Ctrl+N")
                // A plain holder: only the click reads it. The desktop's menu hangs from the button.
                val menuButton = remember { arrayOfNulls<Rect>(1) }
                BarButton(
                    Lucide.Ellipsis,
                    stringResource(Res.string.chat_options),
                    onClick = { onOpenMenu?.invoke(menuButton[0]) },
                    enabled = onOpenMenu != null,
                    modifier = Modifier.onGloballyPositioned { menuButton[0] = it.boundsInWindow() },
                )
            }
        }
    }
}

/** A dot in [BarStatus.tone] with a soft ring, then the status in small grey type. */
@Composable
internal fun StatusLine(status: BarStatus) {
    val (dot, ring) = when (status.tone) {
        StatusTone.Ok -> Theme[colors][success] to Theme[colors][successSoft]
        StatusTone.Busy -> Theme[colors][accentText] to Theme[colors][accentSoft]
        StatusTone.Waiting -> Theme[colors][warning] to Theme[colors][warningSoft]
        StatusTone.Trouble -> Theme[colors][danger] to Theme[colors][dangerSoft]
        StatusTone.Neutral -> Theme[colors][textMuted] to Theme[colors][surface3]
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Box(Modifier.size(12.dp).background(ring, CircleShape).padding(3.dp).background(dot, CircleShape))
        Text(
            status.text,
            style = Theme[typography][caption],
            // Trouble is said in its own color, so a lost link reads at a glance.
            color = if (status.tone == StatusTone.Trouble) Theme[colors][danger] else Theme[colors][textTertiary],
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A 44dp square icon button with no fill, the top bar's style. */
@Composable
internal fun BarButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color = Theme[colors][textSecondary],
    /** The keys that do the same, named in the tooltip ("Ctrl+N"). */
    keys: String? = null,
    modifier: Modifier = Modifier,
) {
    val button = @Composable {
        UnstyledButton(
            onClick = onClick,
            enabled = enabled,
            // A desktop toolbar's button is pointer-sized, rounded as its other icon buttons are.
            modifier = modifier
                .size(if (isDesktop) 32.dp else MinTouchTarget)
                .handCursor(enabled)
                .clip(RoundedCornerShape(if (isDesktop) 8.dp else Theme[radii][radiusSmall]))
                .alpha(if (enabled) 1f else 0.35f),
            indication = rememberHoverIndication(Theme[colors][textColor]),
        ) {
            UnstyledIcon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(if (isDesktop) 17.dp else 19.dp))
        }
    }
    // With a mouse, the icon's name shows on a rest over it.
    if (isDesktop) Tooltip(if (keys != null) "$contentDescription (${keysLabel(keys)})" else contentDescription) { button() } else button()
}

/**
 * An empty chat: the mark, a question in display type with one word in the accent, where Hermes runs, and
 * pills for the other ways to begin than typing.
 */
@Composable
private fun Greeting(
    onAttach: () -> Unit,
    onDictate: () -> Unit,
    onVoiceChat: () -> Unit,
    connected: Boolean,
    dictation: DictationState,
    canAttach: Boolean,
    place: String?,
    profile: String?,
    /** Where the new chat can start instead, picked on it; null while it can't move (it has begun, or is a bot's). */
    places: GreetingPlaces? = null,
    /** The folder the new chat starts in; null: no project. */
    cwd: String? = null,
    /** The composer sits right under it, in the middle: it stands on the composer rather than in its own middle. */
    overComposer: Boolean = false,
) {
    val accentWord = Theme[colors][accentText]
    Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = if (overComposer) Alignment.BottomStart else Alignment.CenterStart) {
        Column(Modifier.fillMaxWidth().padding(bottom = if (overComposer) 22.dp else 30.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
            AppMark(52.dp)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // A chat already set to start in a folder names it even while the projects are still loading (or
                // couldn't be), so a send never goes somewhere the screen didn't say.
                if (places != null && (places.hasProjects || cwd != null)) {
                    ProjectQuestion(places, cwd)
                } else {
                    // The question keeps its word order per language; the accent word goes where its placeholder is.
                    val question = stringResource(Res.string.chat_greeting_question, ACCENT_MARK).split(ACCENT_MARK)
                    val accented = stringResource(Res.string.chat_greeting_accent)
                    Text(
                        remember(accentWord, question, accented) {
                            buildAnnotatedString {
                                append(question.first())
                                withStyle(SpanStyle(color = accentWord)) { append(accented) }
                                append(question.drop(1).joinToString(""))
                            }
                        },
                        style = Theme[typography][display],
                        color = Theme[colors][textColor],
                    )
                }
                PlaceLine(places, greetingPlace(place, profile).text())
            }
            // Other ways to begin than typing, named rather than left to the composer's icons.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StartPill(Lucide.Paperclip, stringResource(Res.string.chat_attach), onClick = onAttach, enabled = canAttach)
                // Tracks the composer's mic: while recording the same tap finishes it.
                if (showMic(dictation)) {
                    StartPill(
                        if (dictation.recording) Lucide.Square else Lucide.Mic,
                        stringResource(dictateLabel(dictation)),
                        onClick = onDictate,
                        enabled = connected && !dictation.transcribing,
                    )
                }
                if (hasSpeechPlayback) StartPill(Lucide.AudioLines, stringResource(Res.string.chat_voice_chat), onClick = onVoiceChat, enabled = connected)
            }
        }
    }
}

/** Stands in for the greeting's accent word while its question is split around it; never shown. */
private const val ACCENT_MARK = "\u0000"

/** Where an empty desktop chat holds its composer: a little below the middle, the greeting over it. */
private const val CENTRED_DOCK_BIAS = 0.2f

/** How wide the conversation and the composer are at most: lines longer than this get hard to read. */
internal val READING_WIDTH = 760.dp

/** The pointer moving onto a list's row [index] marks it, so the keys and the pointer share one highlight. */
private fun Modifier.marksOnHover(index: Int, onMark: ((Int) -> Unit)?): Modifier =
    if (onMark == null) this else pointerInput(index, onMark) {
        awaitPointerEventScope {
            while (true) if (awaitPointerEvent().type == PointerEventType.Enter) onMark(index)
        }
    }

/** The app's mark: the summit at dawn in a rounded square, as on the launcher, with its glow under it unless it's small. */
@Composable
internal fun AppMark(size: Dp, glow: Boolean = true) {
    val shape = RoundedCornerShape(size * 0.29f)
    Image(
        HeraldMark,
        contentDescription = null,
        modifier = Modifier
            .size(size)
            .then(if (glow) Modifier.glow(shape, bubbleGlow(HeraldBrandBlue)) else Modifier)
            .clip(shape),
    )
}

/** A pill on the empty chat: an accent icon and a label on a ringed surface. */
@Composable
private fun StartPill(icon: ImageVector, text: String, onClick: () -> Unit, enabled: Boolean) {
    val shape = RoundedCornerShape(percent = 50)
    UnstyledButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .heightIn(min = MinTouchTarget)
            .handCursor(enabled)
            .alpha(if (enabled) 1f else 0.4f)
            .clip(shape)
            .background(Theme[colors][surface], shape)
            .border(1.dp, Theme[colors][stroke], shape),
        indication = rememberHoverIndication(Theme[colors][textColor]),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            UnstyledIcon(icon, contentDescription = null, tint = Theme[colors][accentText], modifier = Modifier.size(16.dp))
            Text(text, style = Theme[typography][label], color = Theme[colors][textColor], singleLine = true)
        }
    }
}

/** What the empty chat's dictation pill says for [state]. */
internal fun dictateLabel(state: DictationState): StringResource = when {
    state.transcribing -> Res.string.chat_transcribing
    state.recording -> Res.string.chat_finish_dictating
    else -> Res.string.chat_dictate
}

/** Hermes Desktop's composer lines (`composer.newSessionPlaceholders` / `followUpPlaceholders`). */
private val NEW_CHAT_PROMPTS = listOf(
    Res.string.chat_prompt_new_1,
    Res.string.chat_prompt_new_2,
    Res.string.chat_prompt_new_3,
    Res.string.chat_prompt_new_4,
    Res.string.chat_prompt_new_5,
    Res.string.chat_prompt_new_6,
    Res.string.chat_prompt_new_7,
)

private val FOLLOW_UP_PROMPTS = listOf(
    Res.string.chat_prompt_follow_1,
    Res.string.chat_prompt_follow_2,
    Res.string.chat_prompt_follow_3,
    Res.string.chat_prompt_follow_4,
    Res.string.chat_prompt_follow_5,
    Res.string.chat_prompt_follow_6,
    Res.string.chat_prompt_follow_7,
)

/** Where the list opens: the end, following, or where a reader scrolled away from it last stood, by message. */
internal data class ListPlace(val index: Int, val offset: Int, val pinned: Boolean)

internal fun openingPlace(messages: List<ChatMessage>, saved: TranscriptViewport?): ListPlace {
    val at = saved?.takeIf { !it.pinned }?.firstKey?.let { key -> messages.indexOfFirst { it.key == key } } ?: -1
    // A message no longer loaded (the chat started over from its newest page) leaves nothing to come back to.
    return if (at >= 0) ListPlace(at, saved!!.firstOffset.coerceAtLeast(0), pinned = false)
    else ListPlace(messages.lastIndex.coerceAtLeast(0), LIST_END, pinned = true)
}

internal fun List<ChatMessage>.lastReplyKey(): String? = lastOrNull {
    it is ChatMessage.Assistant && (it.text.isNotBlank() || it.commentary.isNotEmpty())
}?.key

@Composable
internal fun Messages(
    messages: List<ChatMessage>,
    transcript: List<ChatMessage>,
    conversationKey: Any?,
    savedViewport: () -> TranscriptViewport?,
    onSaveViewport: ((TranscriptViewport) -> Unit)?,
    /** The conversation goes back further than [messages]; nearing the top loads the page before. */
    olderMessages: Boolean,
    loadingOlder: Boolean,
    /** Replaced by current history when the gateway answers; its unread position is provisional. */
    savedCopy: Boolean,
    /** The reply whose turn began before what's loaded ([ChatState.partialReplyKey]). */
    partialReply: String?,
    bottomInset: Dp,
    /** How high the dock really stands in px, read during placement for what floats just above it. */
    controlsInsetPx: () -> Int,
    controlHaze: HazeState?,
    /** Folds the composer by how near the reader is to the end. */
    fold: ComposerFold,
    actions: ChatActions,
    connected: Boolean,
    canChange: Boolean,
    canReact: Boolean,
    editing: String?,
    /** The queued admissions the gateway offers to replace ([ChatState.replaceableAdmissions]). */
    replaceable: Set<String> = emptySet(),
    /** How far the chat had been read when it was opened (epoch seconds); later messages are marked new. */
    readUpTo: Double? = null,
    /** What the reader does holds for one visit, also when a better [readUpTo] arrives during it. */
    visit: Any? = readUpTo,
    onReadLatest: (() -> Unit)? = null,
    /** A thread link can arrive after its answer is already on screen. */
    unreadAnswer: Long? = null,
    /** The reply being read aloud, by its key. */
    reading: String? = null,
    /** The reply being read is held where it is. */
    readingPaused: Boolean = false,
    /** Replies offer Read aloud. */
    canReadAloud: Boolean = true,
    /** The message Find in chat is on, by its key, marked with an outline. */
    found: String? = null,
    gatewayCards: List<AgentScreens.GatewayCard> = emptyList(),
    onOpenReplyThread: ((Long) -> Unit)? = null,
    replyThreads: BotReplyThreads? = null,
    runningThreadReplyKey: String? = null,
    replyThreadCount: (Long) -> Int = { 0 },
    showLiveTools: Boolean = true,
) {
    var confirm by remember { mutableStateOf<Pair<MessageChange, String>?>(null) }
    val lastPrompt = (transcript.lastOrNull { it is ChatMessage.User } as? ChatMessage.User)?.takeUnless { it.hidden }?.key
    val lastReply = remember(transcript) { transcript.lastReplyKey() }
    val faces = LocalBotFaces.current
    val partners = remember(messages, faces) { messages.map { exchangePartner(it, faces) } }
    // The rewind rules read only the messages; a queued edit, the admissions the gateway can replace too.
    val chat = remember(transcript, replaceable) { ChatState(messages = transcript, replaceableAdmissions = replaceable) }
    ConfirmChange(confirm, canChange, lastPrompt, chat, actions, onDismiss = { confirm = null })
    // Edit and branch only show while the chat can change; each asks before it does anything.
    fun ask(change: MessageChange, key: String): (() -> Unit)? = if (canChange) ({ confirm = change to key }) else null
    // A rewind asks only when it throws away more than the exchange it redoes.
    fun rewind(change: MessageChange, promptKey: String, key: String, run: () -> Unit): (() -> Unit)? = when {
        !canChange -> null
        chat.discardedAfter(promptKey) > 0 -> ({ confirm = change to key })
        else -> run
    }
    // Laid out top-down and opened at the end. A list holds its place by the top of what's on screen, so a reply
    // growing below the lines being read leaves them where they are; following the bottom is done here instead.
    // Back on screen after the list was taken down (the screen rebuilt on waking, or a spinner in its place), it
    // comes back to where the reader was, and doesn't open again at the end or the "New messages" line.
    // Not when the message the reader was on is gone: the list opens afresh then, "New messages" line and all.
    val saved = remember { savedViewport()?.takeIf { it.pinned || !openingPlace(messages, it).pinned } }
    val opening = remember { openingPlace(messages, saved) }
    // Not saved with the screen: the view model has where the reader was, by message, which outlasts rows loaded
    // or replaced meanwhile where an index would not.
    val listState = remember { LazyListState(opening.index, opening.offset) }
    // What the opening had worked out holds for the same read position (and the same saved copy or not) only.
    fun restored(sameCopy: Boolean) = saved?.takeIf { it.readUpTo == readUpTo && (!sameCopy || it.savedCopy == savedCopy) }
    val scope = rememberCoroutineScope()
    val newest = messages.lastOrNull()
    val awayFromBottom by remember { derivedStateOf { listState.layoutInfo.hiddenBelow() > 600 } }
    // Following while the reader sits right at the end; where they drag to decides whether it carries on.
    var pinned by remember { mutableStateOf(opening.pinned) }
    val previews = remember { saved?.previews ?: mutableMapOf() }
    val showPreviews = LocalAppSettings.current.showLinkPreviews
    LaunchedEffect(messages, showPreviews) {
        if (!showPreviews) previews.clear()
        else if (previews.isNotEmpty()) previews.keys.retainAll(messages.mapTo(HashSet()) { it.key })
    }
    var readerNavigated by remember(visit) { mutableStateOf(saved?.visit == visit && saved?.readerNavigated == true) }
    // Once the user sends from here, what follows is their own conversation, not news to mark or jump to.
    var sentThisVisit by remember(visit) { mutableStateOf(false) }
    var unreadSettled by remember(readUpTo) { mutableStateOf(sentThisVisit || restored(sameCopy = false)?.unreadSettled ?: false) }
    // The opening jump is done; only then may reaching the end mark the chat read. A saved copy giving way to
    // current history looks for the unread line again, so it waits for that too.
    var positioned by remember(readUpTo, savedCopy) {
        mutableStateOf(restored(sameCopy = true)?.positioned ?: (readUpTo == null || unreadSettled))
    }
    val oldest = messages.firstOrNull()?.key
    var previousOldest by remember { mutableStateOf(oldest) }
    SideEffect {
        // A short newest page can fit in the viewport. Adding rows above it changes the bottom-aligned
        // layout before the follow effect can react, so carry the bottom anchor into the new layout.
        if (oldest.isOlderThan(previousOldest) && pinned && !listState.isScrollInProgress) {
            listState.requestScrollToItem(messages.lastIndex, LIST_END)
        }
        previousOldest = oldest
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo }.collect { info ->
            when (followStep(pinned, info.hiddenBelow(), listState.isScrollInProgress)) {
                FollowStep.Unpin -> pinned = false
                FollowStep.Pin -> pinned = true
                FollowStep.ScrollToEnd -> listState.scrollToItem(info.totalItemsCount - 1, LIST_END)
                FollowStep.None -> Unit
            }
        }
    }
    // The reader last moved up through the chat, and no page has been asked for since. What they scroll while a page
    // is on its way doesn't count, so one swipe doesn't ask for two.
    var readingBack by remember { mutableStateOf(false) }
    val pageOnItsWay by rememberUpdatedState(loadingOlder)
    fun moved(back: Boolean) {
        if (!pageOnItsWay) readingBack = back
    }
    // The composer folds by how near the end the list stands; scrolling back up lets go of one opened by a tap.
    DisposableEffect(listState, fold, visit) {
        fold.list = listState
        fold.onNavigate = { back ->
            readerNavigated = true
            moved(back)
        }
        onDispose {
            fold.list = null
            fold.onNavigate = {}
            fold.heldOpen = false
        }
    }
    LaunchedEffect(fold) { snapshotFlow { pinned }.collect { fold.following = it } }
    // Scrolling up near the top loads the page before. It goes in above, keyed, so the list keeps what's on screen in
    // place. Each page takes a move by the reader: a page of tool calls can add a single message, or none, so being
    // near the top alone would load page after page of a chat just opened.
    val nearTop by remember { derivedStateOf { listState.firstVisibleItemIndex <= OLDER_PAGE_LEAD } }
    LaunchedEffect(nearTop, readingBack, olderMessages, loadingOlder) {
        if (loadingOlder) readingBack = false
        else if (nearTop && readingBack && olderMessages) {
            readingBack = false
            actions.loadOlder()
        }
    }
    val readBackScroll = remember {
        object : NestedScrollConnection {
            private var before = listState.position()

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                before = listState.position()
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                // By where the list went: what a box inside a message scrolled is in [consumed] too. What's left over
                // counts as well: at the very top, or in a list too short to scroll, the list goes nowhere.
                val now = listState.position()
                if (now != before) moved(back = now < before) else if (available.y != 0f) moved(back = available.y > 0f)
                return Offset.Zero
            }
        }
    }
    // Moves that don't pass through nested scrolling: the scrollbar, which sets the list's place at once, and a screen
    // reader's scroll action. Not the list following its end, nor rows that came or went above, which change where the
    // same message stands.
    var scrollbarHeld by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        var before = listState.position()
        snapshotFlow { listState.position() to (!pinned && (scrollbarHeld || listState.isScrollInProgress)) }.collect { (now, scrolling) ->
            if (scrolling && now.count == before.count && now < before) moved(back = true)
            before = now
        }
    }
    // Whether the page the chat opened on leaves room on the screen, and so gets one more. Settled once a visit, by the
    // gateway's page and not the saved copy before it, and kept while the list is off the screen.
    var fillDecided by remember(visit) { mutableStateOf(saved?.takeIf { it.visit == visit }?.fillDecided ?: false) }
    val canFill by rememberUpdatedState(olderMessages && !loadingOlder)
    val revealing = LocalRunningReveals.current
    LaunchedEffect(visit, savedCopy, fillDecided) {
        if (savedCopy || fillDecided) return@LaunchedEffect
        // The layout can still be the saved copy's, which may hold as many rows. A reply longer than in that copy then
        // opens to its height.
        awaitLayout()
        snapshotFlow {
            revealing.isEmpty() && listState.layoutInfo.let { it.totalItemsCount > 0 && it.viewportSize.height > 0 }
        }.first { it }
        awaitLayout()
        fillDecided = true
        if (canFill && !listState.canScrollForward && !listState.canScrollBackward) actions.loadOlder()
    }
    // A page can hold nothing to show, as when the chat ends in background turns the bot kept silent about. There is
    // nothing to scroll then, so pages load until one shows something, which takes the place of the one to fill the
    // screen. Asked once for what's loaded, and again after a reconnect: a page that couldn't be read changes nothing.
    var askedWithNothingShown by remember(visit, connected) { mutableStateOf<List<ChatMessage>?>(null) }
    LaunchedEffect(messages.isEmpty(), transcript, olderMessages, loadingOlder, savedCopy, askedWithNothingShown) {
        if (messages.isNotEmpty() || !olderMessages || loadingOlder || savedCopy || transcript == askedWithNothingShown) return@LaunchedEffect
        askedWithNothingShown = transcript
        fillDecided = true
        actions.loadOlder()
    }
    val readBackTravel = with(LocalDensity.current) { READ_BACK_TRAVEL.toPx() }
    val readBack = remember(readBackTravel, fold, visit) { ReadBackDetector(readBackTravel, onScroll = { readerNavigated = true }) { fold.heldOpen = false } }
    // A prompt just sent here is always shown, wherever the reader was. One sent elsewhere, or a stored one coming
    // in with history, only pulls a reader who hasn't moved.
    // The newest message when the list came back where the reader was: it isn't news, so it pulls no one.
    val newestWhenRestored = remember { newest?.key.takeIf { !opening.pinned } }
    LaunchedEffect(newest?.key) {
        // A fast submit can acknowledge the local prompt before the screen ever draws it pending.
        val sentHere = newest is ChatMessage.User && (newest.pending || newest.key.startsWith("local-"))
        if (sentHere) {
            sentThisVisit = true
            unreadSettled = true
            positioned = true
        }
        if (newest is ChatMessage.User && (sentHere || (!readerNavigated && newest.key != newestWhenRestored))) {
            pinned = true
            listState.scrollToItem(messages.lastIndex, LIST_END)
        }
    }
    // How much reply the bottom holds; more of it arriving while the reader is away from the end is new to them.
    val tail = messages.replyMark()
    var replySeen by remember { mutableStateOf(ReplySeen(oldest, tail)) }
    var previousReplyMessages by remember { mutableStateOf(messages) }
    LaunchedEffect(awayFromBottom, messages) {
        val arrivedWithPage = oldest.isOlderThan(replySeen.oldest) &&
            messages.replyArrivedWithPage(previousReplyMessages, replySeen.mark)
        val onlyDismissedCards = messages.onlyDismissedSideCardsFrom(previousReplyMessages)
        replySeen = replySeen.next(awayFromBottom, oldest, tail, arrivedWithPage, onlyDismissedCards)
        previousReplyMessages = messages
    }
    val newBelow = awayFromBottom && replySeen.new
    // Where the messages that came since the chat was last read begin. It stays put for the rest of this visit,
    // so reading on doesn't move or remove it under the reader; the next visit starts from the new last look.
    // While every loaded message is new, the first of them may be on an older page: no line then, and the chat
    // opens at its end.
    // A saved copy may omit older unread messages or contain rows the gateway no longer serves.
    // Discover the boundary again against current history, without pulling a reader who has taken over.
    var unreadFrom by remember(readUpTo, savedCopy) { mutableStateOf(restored(sameCopy = true)?.unreadFrom) }
    // Kept as the list leaves the screen. Read through the latest composition: the values above are replaced, not
    // changed, when the read position or the saved copy changes.
    val viewport by rememberUpdatedState {
        TranscriptViewport(
            conversationKey = conversationKey,
            firstKey = messages.getOrNull(listState.firstVisibleItemIndex)?.key,
            firstOffset = listState.firstVisibleItemScrollOffset,
            pinned = pinned,
            readUpTo = readUpTo,
            savedCopy = savedCopy,
            fillDecided = fillDecided,
            readerNavigated = readerNavigated,
            visit = visit,
            unreadSettled = unreadSettled,
            positioned = positioned,
            unreadFrom = unreadFrom,
            previews = previews,
        )
    }
    val saveViewport by rememberUpdatedState(onSaveViewport)
    DisposableEffect(listState) { onDispose { saveViewport?.invoke(viewport()) } }
    LaunchedEffect(readUpTo, messages, olderMessages, savedCopy) {
        if (readUpTo == null || unreadFrom != null || unreadSettled) return@LaunchedEffect
        // Nothing shows yet; the page that does is on its way.
        if (messages.isEmpty() && olderMessages) return@LaunchedEffect
        if (messages.any { it is ChatMessage.User && it.pending }) {
            unreadSettled = true
            positioned = true
            return@LaunchedEffect
        }
        // A saved copy holds only the newest rows, so it may go back further too.
        val key = openingUnreadKey(messages, readUpTo, moreBefore = olderMessages || savedCopy)
        if (key == null) {
            if (!savedCopy) unreadSettled = true
            if (!readerNavigated && messages.isNotEmpty()) {
                pinned = true
                listState.scrollToItem(messages.lastIndex, LIST_END)
            }
            positioned = true
            return@LaunchedEffect
        }
        unreadFrom = key
        val index = messages.indexOfFirst { it.key == key }
        if (index >= 0 && !readerNavigated) {
            // Opened at the line instead of the end, so reading starts where it was left.
            pinned = false
            listState.scrollToItem(index)
        }
        positioned = true
    }
    val readLatest by rememberUpdatedState(onReadLatest)
    val renderedEnd by rememberUpdatedState(messages.size to newest?.key)
    // Asked again whenever the messages change, not just the tail: a page loaded above, or a row redrawn, can turn
    // down an ask made while the rendered list and the chat's differed for a frame.
    LaunchedEffect(listState, positioned, onReadLatest != null, messages, unreadAnswer) {
        if (!positioned || onReadLatest == null) return@LaunchedEffect
        snapshotFlow {
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()
            val (count, lastKey) = renderedEnd
            lastVisible != null && lastVisible.key == lastKey &&
                layout.totalItemsCount == count && !listState.canScrollForward
        }.collect { atEnd -> if (atEnd) readLatest?.invoke() }
    }
    val cardsByMessage = remember(messages, gatewayCards) {
        gatewayCards.mapNotNull { card -> card.anchor?.replyKey(messages)?.let { it to card } }
            .groupBy({ it.first }, { it.second })
    }
    val unservable = remember(messages) { unservableEchoes(messages) }
    val unreadLine = remember(messages, unreadFrom, readUpTo) { unreadLineKey(messages, unreadFrom, readUpTo) }
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) {
        // At the very top the list doesn't take the wheel, so asking for more there is seen here, once nothing else took it.
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.firstOrNull() ?: continue
                if (event.type == PointerEventType.Scroll && !change.isConsumed && change.scrollDelta.y < 0f) moved(back = true)
            }
        }
    }) {
        // The list spans the pane, so the wheel and the scrollbar work at its edges; what's read keeps to the
        // reading width in the middle. Desktop messages sit a little closer together, as a pointer's eye reads them.
        val side = 16.dp + ((maxWidth - READING_WIDTH) / 2).coerceAtLeast(0.dp)
        fun anchor(index: Int, growth: Int = 0) {
            if (listState.isScrollInProgress) return
            if (pinned) {
                listState.requestScrollToItem(messages.lastIndex, LIST_END)
            } else {
                val next = messages.getOrNull(index + 1)
                val below = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == next?.key }
                if (below != null) {
                    listState.requestScrollToItem(index + 1, -below.offset)
                } else if (growth > 0) {
                    // A visible preview can open above the composer without a following prompt to hold.
                    listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset + growth)
                }
            }
        }
        // History replaces the live row under a different key. Fold from its last visible height
        // only when the same tool activity is still on screen, never on a fresh history load.
        val settled = (messages.lastOrNull() as? ChatMessage.Assistant)?.takeIf { it.silentBackground }
        val fold = if (settled == null) Modifier else key(settled.key) {
            val start = remember {
                val live = previousReplyMessages.lastOrNull() as? ChatMessage.Assistant
                if (live == null || live.silentBackground || live.tools.lastOrNull()?.id != settled.tools.lastOrNull()?.id) null
                else listState.layoutInfo.visibleItemsInfo.lastOrNull { it.key == live.key }?.size
            }
            val progress = if (start == null) null else revealProgress { anchor(messages.lastIndex) }
            if (start == null || progress == null) Modifier else Modifier.layout { measurable, constraints ->
                val child = measurable.measure(constraints)
                layout(child.width, lerp(maxOf(start, child.height), child.height, progress.value)) {
                    child.placeRelative(0, 0)
                }
            }
        }
        // Open a new live row at the foot, or a finished reply inserted between visible messages.
        // Paging, scrolling back and restoring the conversation must not replay an entrance.
        var openingReplies by remember { mutableStateOf(emptySet<String>()) }
        val inserted = remember(messages.size) {
            if (messages.size != previousReplyMessages.size + 1) null else {
                val last = messages.lastOrNull() as? ChatMessage.Assistant
                if (pinned && last?.streaming == true && last.text.isBlank() &&
                    messages.getOrNull(messages.lastIndex - 1)?.key == previousReplyMessages.lastOrNull()?.key
                ) return@remember last.key
                val visible = listState.layoutInfo.visibleItemsInfo
                val next = visible.firstOrNull { messages.getOrNull(it.index)?.key != it.key }
                val index = next?.index ?: -1
                val row = messages.getOrNull(index) as? ChatMessage.Assistant
                row?.key?.takeIf {
                    !row.streaming && row.text.isNotBlank() && index > visible.first().index &&
                        messages.getOrNull(index + 1)?.key == next?.key &&
                        previousReplyMessages.none { it.key == row.key }
                }
            }
        }
        // A new turn or another insertion must not cut an opening short.
        val opening = if (inserted == null) openingReplies else openingReplies + inserted
        val reveals = mutableMapOf<String, State<Float>>()
        for (id in opening) key(id) {
            val progress = revealProgress {
                // Anchor below the last opening even when the newer insertion came first in the list.
                listState.layoutInfo.visibleItemsInfo.lastOrNull { it.key in opening }?.let { anchor(it.index) }
            }
            if (progress != null) reveals[id] = progress
        }
        SideEffect {
            // The previous frame may have requested the following prompt at its old index.
            if (inserted in reveals && inserted !in openingReplies && openingReplies.isNotEmpty()) {
                anchor(messages.indexOfLast { it.key in reveals })
            }
            openingReplies = reveals.keys
        }
        val gap = if (isDesktop) 16.dp else 20.dp
        val inlineBudget = transcriptInlineBudget(maxHeight - bottomInset)
        val contentWidth = (maxWidth - side * 2).coerceAtLeast(0.dp)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().nestedScroll(readBack).nestedScroll(readBackScroll)
                .then(if (controlHaze != null) Modifier.hazeSource(controlHaze) else Modifier),
            contentPadding = PaddingValues(start = side, end = side, top = 12.dp, bottom = 12.dp + bottomInset),
            verticalArrangement = Arrangement.spacedBy(if (reveals.isEmpty()) gap else 0.dp, Alignment.Bottom),
        ) {
            // By kind, so a row scrolled off is reused for one of its own sort rather than rebuilt (a reply for a reply).
            itemsIndexed(messages, key = { _, it -> it.key }, contentType = { _, it -> it::class }) { index, message ->
                // Rows of one exchange with another bot are tied together by a line in that bot's colour.
                val partner = partners.getOrNull(index)
                // The "New messages" line breaks the tie: it never runs through it.
                val divided = message.key == unreadLine
                val linkedAbove = partner != null && !divided && partners.getOrNull(index - 1) == partner
                val linkedBelow = partner != null && partners.getOrNull(index + 1) == partner &&
                    messages.getOrNull(index + 1)?.key != unreadLine
                val rail = partner?.let { name -> faces.find(name)?.let { Color(0xFF000000 or botLook(it).color.toLong()) } }
                val threadRow = message.replyThreadRowId(replyThreads)?.takeIf { onOpenReplyThread != null }
                val threadCount = threadRow?.let(replyThreadCount) ?: 0
                val openThread: (() -> Unit)? = threadRow?.let { row -> { onOpenReplyThread?.invoke(row) } }
                // During insertion the gap opens with the row. Keep the list's normal spacing
                // for scrolling, so a large wheel movement keeps the same item boundaries.
                val entrance = replyReveal(0, reveals[message.key], outer = true)
                val row = if (reveals.isNotEmpty() && index < messages.lastIndex) entrance.padding(bottom = gap) else entrance
                Column(if (message === settled) row.then(fold) else row) {
                    // The line marking where the new messages start sits on top of the first of them.
                    if (divided) UnreadDivider(Modifier.padding(bottom = 20.dp))
                    // Drawn just outside the message, so marking it doesn't move a line of it.
                    val foundColor = Theme[colors][accent]
                    val foundOutline = if (message.key == found) {
                        Modifier.drawWithContent {
                            drawContent()
                            val out = 6.dp.toPx()
                            drawRoundRect(
                                foundColor,
                                topLeft = Offset(-out, -out),
                                size = Size(size.width + 2 * out, size.height + 2 * out),
                                cornerRadius = CornerRadius(12.dp.toPx()),
                                style = Stroke(2.dp.toPx()),
                            )
                        }
                    } else {
                        Modifier
                    }
                    Box(
                        foundOutline.drawBehind {
                            if (rail != null && (linkedAbove || linkedBelow)) {
                                // In the list's side margin, clear of avatars and text.
                                val x = -9.dp.toPx()
                                val gap = 20.dp.toPx()
                                drawLine(
                                    rail.copy(alpha = 0.55f),
                                    start = Offset(x, if (linkedAbove) -gap else 6.dp.toPx()),
                                    end = Offset(x, if (linkedBelow) size.height + gap else size.height - 6.dp.toPx()),
                                    strokeWidth = 3.dp.toPx(),
                                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                                )
                            }
                        },
                    ) {
                    when (message) {
                        is ChatMessage.User -> UserBubble(
                            message,
                            actions,
                            connected,
                            // Any prompt with a stored row is edited in place; the last one without can still go through /undo.
                            // Not while the prompt is still on its way or its delivery is in doubt.
                            // A queued one is edited where it waits, on a gateway that offers that.
                            editLabel = stringResource(
                                if (chat.canEdit(message.key) || chat.canEditQueued(message.key)) Res.string.chat_edit else Res.string.chat_edit_last_prompt,
                            ),
                            onEdit = if (chat.canEditQueued(message.key)) {
                                { actions.startQueuedEdit(message.key) }.takeIf { connected }
                            } else if (chat.canEdit(message.key)) {
                                rewind(MessageChange.Edit, message.key, message.key) { actions.startEdit(message.key) }
                            } else {
                                ask(MessageChange.EditLastPrompt, message.key)
                                    .takeIf { message.key == lastPrompt && !message.pending && message.check == null }
                            }.takeIf { editing != message.key },
                            onBranch = ask(MessageChange.Branch, message.key).takeIf { !message.pending && message.check == null },
                            editing = editing == message.key,
                            onOpenReplyThread = openThread,
                            threadCount = threadCount,
                        )
                        is ChatMessage.Assistant -> if (runningThreadReplyKey == message.key) {
                            if (LocalAppSettings.current.showToolActivity) {
                                LiveSteps(message.tools.filter { it.name != MESSAGE_AGENT_TOOL }, message.key)
                            }
                        } else CompositionLocalProvider(
                            LocalTranscriptInlineBudget provides inlineBudget,
                            LocalTranscriptContentWidth provides contentWidth,
                        ) {
                            val reply = @Composable {
                                AssistantReply(
                                    message,
                                    onOpenReplyThread = openThread,
                                    threadCount = threadCount,
                                    onBranch = ask(MessageChange.Branch, message.key),
                                    onRegenerate = chat.regenerateTarget(message.key)?.let { prompt ->
                                        rewind(MessageChange.Regenerate, prompt.key, message.key) { actions.regenerate(message.key) }
                                    },
                                    last = message.key == lastReply,
                                    partial = message.key == partialReply,
                                    galleryAtEnd = index == messages.lastIndex,
                                    previews = previews,
                                    following = { pinned },
                                    onPreviewFrame = { anchor(index, it) },
                                    onRevealFrame = { anchor(index) },
                                    unservable = unservable,
                                    reading = message.key == reading,
                                    readingPaused = readingPaused,
                                    onReadAloud = if (canReadAloud) ({ text -> actions.readAloud(message.key, text) }) else null,
                                    onStopReading = actions::stopReading,
                                    onReact = if (canReact) {
                                        { reaction -> actions.reactToReply(message.key, reaction) }
                                    } else null,
                                    onPauseReading = actions::pauseReading,
                                    onResumeReading = actions::resumeReading,
                                    showLiveTools = showLiveTools,
                                )
                            }
                            // An answer to another bot's message folds under it; never while it's still being written.
                            val to = message.repliedTo
                            if (to != null && !message.streaming) RepliedToFold(to, message.text, reply) else reply()
                        }
                        is ChatMessage.Event -> CompositionLocalProvider(
                            LocalTranscriptInlineBudget provides inlineBudget,
                            LocalTranscriptContentWidth provides contentWidth,
                        ) {
                            TranscriptEventRow(message.event)
                        }
                        is ChatMessage.Command -> CommandOutput(message) { actions.dismissSideCard(message) }
                        is ChatMessage.Notice -> NoticeLine(message)
                    }
                    }
                    for (card in cardsByMessage[message.key].orEmpty()) {
                        key(card.cardId) {
                            Box(Modifier.padding(top = 12.dp)) { GatewayAgentScreenCard(card) }
                        }
                    }
                }
            }
        }
        // Clear of the composer floating over the chat's end. Any press on it moves the list, even a click on its track.
        VerticalScrollbar(
            listState,
            Modifier.align(Alignment.TopEnd).fillMaxHeight().padding(top = windowControlsHeight() + 4.dp, bottom = bottomInset + 4.dp, end = 2.dp)
                .pointerInput(visit) {
                    awaitPointerEventScope {
                        while (true) {
                            when (awaitPointerEvent(PointerEventPass.Initial).type) {
                                PointerEventType.Press -> {
                                    readerNavigated = true
                                    scrollbarHeld = true
                                }
                                PointerEventType.Release -> scrollbarHeld = false
                            }
                        }
                    }
                },
        )
        val reduceMotion = !isDesktop && scope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f
        AnimatedVisibility(
            visible = awayFromBottom,
            enter = if (reduceMotion) EnterTransition.None else fadeIn() + scaleIn(),
            exit = if (reduceMotion) ExitTransition.None else fadeOut() + scaleOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
                .offset {
                    val bottomPx = (12.dp.roundToPx() + controlsInsetPx() - if (controlHaze != null) TranscriptControlRim.roundToPx() else 0).coerceAtLeast(0)
                    IntOffset(0, -bottomPx)
                },
        ) {
            val shape = RoundedCornerShape(Theme[radii][radiusMedium])
            // A pointer-sized button on the desktop, named on a rest over it.
            val size = if (isDesktop) 34.dp else 40.dp
            val jumpLabel = stringResource(Res.string.chat_jump_latest)
            TranscriptControlBackdrop(shape, controlHaze) {
                Tooltip(if (isDesktop && !newBelow) jumpLabel else "") { UnstyledButton(
                    onClick = {
                        readerNavigated = true
                        moved(back = false)
                        scope.launch {
                            if (reduceMotion) {
                                val last = listState.layoutInfo.totalItemsCount - 1
                                if (last < 0) return@launch
                                listState.scrollToItem(last, LIST_END)
                            } else {
                                listState.animateToEnd()
                            }
                            pinned = true
                        }
                    },
                    modifier = Modifier
                        .heightIn(min = size)
                        .handCursor()
                        .widthIn(min = size)
                        .clip(shape)
                        .background(if (newBelow) Theme[colors][accent] else Theme[colors][surfaceElevated])
                        .border(1.dp, if (newBelow) Theme[colors][accent] else Theme[colors][strokeStrong], shape)
                        .then(if (reduceMotion) Modifier else Modifier.animateContentSize()),
                    indication = rememberHoverIndication(Theme[colors][textColor]),
                ) {
                    // Says "New reply" when something arrived below, not only by the arrow.
                    val tint = if (newBelow) Theme[colors][onAccent] else Theme[colors][textColor]
                    Row(
                        Modifier.padding(horizontal = if (newBelow) 14.dp else 11.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        UnstyledIcon(
                            Lucide.ArrowDown,
                            contentDescription = if (newBelow) null else jumpLabel,
                            tint = tint,
                            modifier = Modifier.size(18.dp),
                        )
                        if (newBelow) Text(stringResource(Res.string.chat_new_reply), style = Theme[typography][label], color = tint)
                    }
                } }
            }
        }
    }
}

/** How far the reader scrolls back up through the chat before a composer opened by a tap folds again. */
private val READ_BACK_TRAVEL = 48.dp

/** Over how much of the chat's end the composer goes from folded to open. */
private val FOLD_RANGE = 160.dp

/** How much of the conversation's height Page Up and Page Down scroll, keeping a few lines for context. */
private const val PAGE_SCROLL = 0.85f

/**
 * How far the composer is open. Scroll-linked: fully open with the end of the chat in view, folding over the
 * [FOLD_RANGE] above it and folded beyond; a tap on the folded line holds it open until the reader scrolls back up.
 */
@Stable
internal class ComposerFold {
    /** The conversation while it's on screen; none (an empty chat) leaves the composer open. */
    var list: LazyListState? by mutableStateOf(null)

    /** Explicit navigation takes precedence over a delayed initial unread jump. Told whether it goes back up the chat. */
    var onNavigate: (back: Boolean) -> Unit = {}

    /** The list is following the end; a reply growing there never folds the composer between two frames. */
    var following: Boolean by mutableStateOf(true)

    var heldOpen: Boolean by mutableStateOf(false)

    /** The composer's text box has the keyboard; read when a key decides whether it's the composer's or the chat's. */
    var typing: Boolean = false

    /** 1 with the end in view, down to 0 once it lies [range] px or more below. */
    fun nearEnd(range: Float): Float {
        val list = list ?: return 1f
        if (following) return 1f
        return foldFor(list.layoutInfo.hiddenBelow(), range)
    }
}

/** How open the composer stands with the chat's end [hiddenBelow] px out of view: 1 at the end, 0 past [range]. */
internal fun foldFor(hiddenBelow: Int, range: Float): Float =
    if (hiddenBelow == Int.MAX_VALUE) 0f else (1f - hiddenBelow / range).coerceIn(0f, 1f)

/**
 * Tells when the reader scrolls back up through the chat: [travel] px of the list actually moving towards older
 * messages, by a drag or the fling after it, calls [onReadBack]. Any move towards the end starts the count over,
 * and the list's own following never counts, as it doesn't pass through nested scrolling.
 */
internal class ReadBackDetector(
    private val travel: Float,
    private val onScroll: () -> Unit = {},
    private val onReadBack: () -> Unit,
) : NestedScrollConnection {
    private var moved = 0f

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        // A wheel tick or drag against the end must leave the pending unread jump intact.
        if (consumed.y != 0f) onScroll()
        // A positive delta pulls the content down, bringing older messages into view.
        moved = if (consumed.y > 0f) moved + consumed.y else 0f
        if (moved >= travel) {
            moved = 0f
            onReadBack()
        }
        return Offset.Zero
    }
}

/** A scroll offset past any message: the list stops it at the end of the last one. */
private const val LIST_END = 1_000_000

/** How many messages from the top the page before starts loading, so it's usually in before the reader gets there. */
private const val OLDER_PAGE_LEAD = 3

/** How far the end of the conversation lies below the visible area, in pixels (0 when it's in view). */
private fun LazyListLayoutInfo.hiddenBelow(): Int {
    val last = visibleItemsInfo.lastOrNull() ?: return 0
    if (last.index < totalItemsCount - 1) return Int.MAX_VALUE
    return (last.offset + last.size - (viewportEndOffset - afterContentPadding)).coerceAtLeast(0)
}

internal enum class FollowStep { None, Pin, Unpin, ScrollToEnd }

/**
 * What to do after the list was laid out again. While the reader scrolls, ending up at the end pins the list
 * and leaving it unpins; otherwise a pinned list whose end moved out of view (a reply grew, the composer
 * grew) is scrolled back to it.
 */
internal fun followStep(pinned: Boolean, hiddenBelow: Int, readerScrolling: Boolean): FollowStep = when {
    readerScrolling -> when {
        hiddenBelow <= 1 && !pinned -> FollowStep.Pin
        hiddenBelow > 1 && pinned -> FollowStep.Unpin
        else -> FollowStep.None
    }
    pinned && hiddenBelow > 0 -> FollowStep.ScrollToEnd
    else -> FollowStep.None
}

/** Returns once what is composed now is laid out: the next frame can be the one that does it, so the one after. */
private suspend fun awaitLayout() = repeat(2) { withFrameNanos { } }

/** Where the list stands, to tell which way it went. */
private fun LazyListState.position() = ListPosition(firstVisibleItemIndex, firstVisibleItemScrollOffset, layoutInfo.totalItemsCount)

/** The first message on screen, how far it's scrolled past, and how many the list has; a smaller one is further up. */
private data class ListPosition(val index: Int, val offset: Int, val count: Int) : Comparable<ListPosition> {
    override fun compareTo(other: ListPosition) = compareValuesBy(this, other, ListPosition::index, ListPosition::offset)
}

/** Glides to the end of the conversation, then settles exactly there in case the reply grew on the way. */
private suspend fun LazyListState.animateToEnd() {
    val last = layoutInfo.totalItemsCount - 1
    if (last < 0) return
    if (layoutInfo.visibleItemsInfo.none { it.index == last }) animateScrollToItem(last)
    layoutInfo.hiddenBelow().takeIf { it in 1..<Int.MAX_VALUE }?.let { animateScrollBy(it.toFloat()) }
    scrollToItem(last, LIST_END)
}

/**
 * How much there is to read at the chat's end, for the "New reply" pill: the latest prompt's length and the reply
 * text written since it (all of it when no prompt is loaded). Thinking, tools, notices and other events add
 * nothing, and keys aren't compared, so the live reply giving way to its stored row(s) isn't news.
 */
internal fun List<ChatMessage>.replyMark(): Pair<Int, Int> {
    val prompt = indexOfLast { it is ChatMessage.User }
    return (getOrNull(prompt)?.replyLength() ?: 0) to subList(prompt + 1, size).sumOf { it.replyLength() }
}

/**
 * The text a reader would scroll down for: a prompt, a reply's text and commentary, a command's output, or a turn having failed
 * or ended with a warning. A reply's blank space isn't counted: the stream and the stored rows space its steps
 * differently. A failure counts the same whatever it says, as the stored row may word it differently.
 */
private fun ChatMessage.replyLength(): Int = when (this) {
    is ChatMessage.User -> text.length
    is ChatMessage.Assistant -> text.count { !it.isWhitespace() } +
        commentary.sumOf { update -> update.count { !it.isWhitespace() } } +
        (if (error != null || outcome == TurnOutcome.Error) 1 else 0) + (if (warning != null) 1 else 0)
    is ChatMessage.Command -> output.length
    is ChatMessage.Event -> if (event is TranscriptEvent.FailedTurn) 1 else 0
    is ChatMessage.Notice -> 0
}

internal fun List<ChatMessage>.replyArrivedWithPage(previous: List<ChatMessage>, mark: Pair<Int, Int>): Boolean {
    val oldest = previous.firstOrNull()?.key ?: return false
    val start = indexOfFirst { it.key == oldest }
    // The page can bring the prompt for a partly loaded turn. Compare only the portion we already had.
    if (start >= 0) return subList(start, size).replyMark() != mark

    // If history folded the first assistant bubble into an older row, compare the transcript after that bubble.
    val row = oldest.storedRowId() ?: return false
    val boundary = indexOfLast { message -> message.key.storedRowId()?.let { it <= row } == true }
    return boundary >= 0 && subList(boundary + 1, size).replyMark() != previous.subList(1, previous.size).replyMark()
}

/**
 * True when this list differs from [previous] only because one or more finished command cards or failed local sends
 * were dismissed, with no new prompt, reply or command text arriving in the same update.
 */
internal fun List<ChatMessage>.onlyDismissedSideCardsFrom(previous: List<ChatMessage>): Boolean {
    val keptKeys = mapTo(HashSet()) { it.key }
    val withoutDismissed = previous.filterNot {
        ((it is ChatMessage.Command && it.canDismiss) || (it is ChatMessage.User && it.canDismissFailedSend)) &&
            it.key !in keptKeys
    }
    return withoutDismissed.size < previous.size &&
        withoutDismissed.size == size &&
        withoutDismissed.zip(this).all { (before, after) -> before.key == after.key } &&
        withoutDismissed.replyMark() == replyMark()
}

/**
 * The [replyMark] and oldest loaded row as they last were, and whether reply text has come ([new]) since the reader
 * left the end. It stays new until they are back there, even if a later turn brings the mark back to what it was.
 */
internal data class ReplySeen(val oldest: String?, val mark: Pair<Int, Int>, val new: Boolean = false) {
    /**
     * An earlier stored row becoming the oldest is an older page loading above, which isn't news by itself. Then
     * [arrivedWithPage] tells whether reply text came in the same update, from the part that was already loaded
     * (see [replyArrivedWithPage]). [mark] is kept but not compared: the page can bring the prompt of a turn that was
     * only partly loaded, which changes the mark without any new reply.
     */
    fun next(
        away: Boolean,
        oldest: String?,
        mark: Pair<Int, Int>,
        arrivedWithPage: Boolean = false,
        onlyDismissedCards: Boolean = false,
    ): ReplySeen {
        val arrived = when {
            onlyDismissedCards -> false
            oldest.isOlderThan(this.oldest) -> arrivedWithPage
            else -> mark != this.mark
        }
        return ReplySeen(oldest, mark, new = away && (new || arrived))
    }
}

private fun String?.isOlderThan(previous: String?): Boolean {
    val before = previous.storedRowId() ?: return false
    val now = storedRowId() ?: return false
    return now < before
}

/** The stored row a message's key (`row-<id>`, as `historyToMessages` gives it) was made from, if any. */
private fun String?.storedRowId(): Long? = this?.takeIf { it.startsWith("row-") }?.removePrefix("row-")?.substringBefore('-')?.toLongOrNull()

/** Tells apart the ways the link can be down: none, being re-made, or needing a new sign-in. */
@Composable
internal fun connectionLabel(state: ConnectionState): String = stringResource(connectionLabelKey(state))

/** [connectionLabel]'s choice. */
internal fun connectionLabelKey(state: ConnectionState): StringResource = when (state) {
    is ConnectionState.Connecting, is ConnectionState.Reconnecting -> Res.string.chat_link_connecting_again
    ConnectionState.SessionExpired -> Res.string.chat_link_signed_out
    is ConnectionState.Failed, ConnectionState.Idle, is ConnectionState.Connected -> Res.string.chat_link_none
}

/**
 * What the chat says while the link is being made again: why it failed, naming [host] ([failureWords]), else
 * reconnecting. A retry under way says why the one before it failed ([lastFailure]). Null when it's up, or down for
 * good (the title says so then).
 */
internal fun linkStatus(state: ConnectionState, host: String, lastFailure: GatewayFailure? = null): SaidWords? = when (state) {
    is ConnectionState.Reconnecting -> failureWords(state.failure, host) ?: words(Res.string.chat_link_reconnecting)
    is ConnectionState.Connecting -> if (state.attempt > 1) lastFailure?.let { failureWords(it, host) } ?: words(Res.string.chat_link_reconnecting) else null
    is ConnectionState.Connected, ConnectionState.Idle, ConnectionState.SessionExpired, is ConnectionState.Failed -> null
}

/** The banner over the chat while the gateway can't be reached: where, what's being done about it, and Retry now. */
@Composable
internal fun OfflineBanner(
    place: String?,
    status: String,
    controlHaze: HazeState? = null,
    onRetry: () -> Unit,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    val rim = if (controlHaze == null) 0.dp else TranscriptControlRim
    TranscriptControlBackdrop(shape, controlHaze, Modifier.fillMaxWidth().padding(horizontal = 14.dp - rim)) {
        Row(
            Modifier
                .fillMaxWidth()
                // Keep the banner itself opaque even as the nearby transcript softly fades out around it.
                .background(Theme[colors][dangerSoft].compositeOver(Theme[colors][background]), shape)
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                .semantics(mergeDescendants = true) {},
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(Lucide.WifiOff, contentDescription = null, tint = Theme[colors][danger], modifier = Modifier.size(16.dp))
            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                // Announced once as it appears: the line under it changes with every attempt, and isn't.
                Text(
                    stringResource(Res.string.chat_offline_title, offlineTitle(place)),
                    style = Theme[typography][bodySmall].copy(fontWeight = FontWeight.Medium),
                    color = Theme[colors][textColor],
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                val line = stringResource(Res.string.chat_offline_draft_kept, status)
                CopyableOnDesktop { Text(line, style = Theme[typography][caption], color = Theme[colors][textSecondary]) }
            }
            RetryChip(stringResource(Res.string.chat_retry_now), onClick = onRetry)
        }
    }
}

/** Who the offline banner says can't be reached: the place, else Hermes. */
internal fun offlineTitle(place: String?): String = place?.takeIf { it.isNotBlank() } ?: "Hermes"

/** A small pill button, drawn 30dp tall with the full touch height around it. */
@Composable
private fun RetryChip(text: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .heightIn(min = MinTouchTarget)
            .handCursor()
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = Theme[typography][caption].copy(fontWeight = FontWeight.Medium),
            color = Theme[colors][textColor],
            maxLines = 1,
            modifier = Modifier
                .heightIn(min = 30.dp)
                .clip(CircleShape)
                .background(Theme[colors][surface3], CircleShape)
                .indication(interaction, rememberHoverIndication(Theme[colors][textColor]))
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/**
 * A small floating line saying the chat shown is the copy saved on this device at [savedAt] (epoch ms), its age kept
 * current. With [onRetry], the gateway answered but its transcript didn't load, and the pill offers to try again.
 */
@Composable
private fun SavedCopyPill(savedAt: Long, onRetry: (() -> Unit)?) {
    val now by produceState(Clock.System.now().toEpochMilliseconds()) {
        while (true) {
            delay(30_000)
            value = Clock.System.now().toEpochMilliseconds()
        }
    }
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Row(
        Modifier
            .background(Theme[colors][surfaceElevated], shape)
            .border(1.dp, Theme[colors][strokeStrong], shape)
            .padding(start = 12.dp, end = if (onRetry != null) 4.dp else 12.dp, top = 2.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UnstyledIcon(Lucide.History, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(12.dp))
        Text(
            if (onRetry != null) stringResource(Res.string.chat_saved_copy_stale, savedCopyLabel(savedAt, now)) else savedCopyLabel(savedAt, now),
            style = Theme[typography][caption],
            color = Theme[colors][textSecondary],
            modifier = Modifier.padding(vertical = 4.dp),
        )
        if (onRetry != null) RetryChip(stringResource(Res.string.chat_try_again), onClick = onRetry)
    }
}

/** A small floating line with a spinner, for something under way. */
@Composable
private fun StatusPill(text: String) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Row(
        Modifier
            .background(Theme[colors][surfaceElevated], shape)
            .border(1.dp, Theme[colors][strokeStrong], shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spinner(Modifier.size(12.dp))
        Text(text, style = Theme[typography][caption], color = Theme[colors][textSecondary])
    }
}

/** Desktop's turn marker: the prompt in a full-width box with a tinted fill and outline; replies run bare beneath. */
@Composable
internal fun UserBubble(
    message: ChatMessage.User,
    actions: ChatActions,
    connected: Boolean,
    editLabel: String,
    onEdit: (() -> Unit)?,
    onBranch: (() -> Unit)?,
    /** It's in the composer being edited. */
    editing: Boolean,
    onOpenReplyThread: (() -> Unit)? = null,
    threadCount: Int = 0,
) {
    if (message.hidden) {
        message.check?.let {
            UnsettledActions(it, message, actions, connected, allowEdit = false, reaction = ReplyReaction.fromPrompt(message.text))
        }
        return
    }
    val shape = userBubbleShape()
    val clipboard = LocalClipboard.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var menuOpen by remember { mutableStateOf(false) }
    var contextMenuOpen by remember { mutableStateOf(false) }
    val selection = remember { SelectionProbe() }
    // A prompt in doubt always has one: its Edit is there.
    val hasMenu = onOpenReplyThread != null || message.text.isNotBlank() || onEdit != null || onBranch != null || message.check == SendCheck.Unknown
    val review = remember(message.text) { parseReview(message.text) }
    val commentHost = LocalCommentHost.current
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Column(
        Modifier.fillMaxWidth().then(if (isDesktop) Modifier.hoverable(hover) else Modifier),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.End,
    ) {
        // A long press opens the prompt's actions just under it; on a phone the text itself isn't selectable, Copy is in there.
        // The bubble hugs its text, up to most of the row, against the end edge.
        Box(Modifier.fillMaxWidth(USER_BUBBLE_WIDTH), contentAlignment = Alignment.TopEnd) {
            // The menu is built when it opens, outside composition: its words are read here.
            val copyLabel = stringResource(Res.string.chat_copy)
            val commentLabel = stringResource(Res.string.chat_select_comment)
            val plainEditLabel = stringResource(Res.string.chat_edit)
            val branchLabel = stringResource(Res.string.chat_branch_here)
            val threadLabel = if (threadCount > 0) stringResource(Res.string.chat_view_thread_button, threadCount)
                else stringResource(Res.string.chat_reply_in_thread)
            val menuItems = {
                listOfNotNull(
                    onOpenReplyThread?.let { RowMenuItem(threadLabel, Lucide.MessageSquare, run = it) },
                    RowMenuItem(copyLabel, Lucide.Copy) { scope.launch { clipboard.setClipEntry(plainTextClipEntry(message.text)) } }
                        .takeIf { message.text.isNotBlank() },
                    // From here the comment is on all of the prompt; a desktop selection's menu comments on part of it.
                    RowMenuItem(commentLabel, Lucide.MessageSquare) {
                        commentHost?.onSelection(
                            SelectionAction.Comment,
                            CommentSource(message.key, "my message that starts “${openingWords(message.text)}”"),
                            SelectionAnchor.whole(message.text),
                        )
                    }.takeIf { commentHost != null && review == null && message.text.isNotBlank() && !message.pending },
                    onEdit?.let { RowMenuItem(editLabel, Lucide.Pencil, run = it) },
                    // A prompt in doubt has only Check and Resend under it; taking it back to edit is here.
                    RowMenuItem(plainEditLabel, Lucide.Pencil) { actions.editMessage(message.key) }
                        .takeIf { onEdit == null && message.check == SendCheck.Unknown },
                    onBranch?.let { RowMenuItem(branchLabel, Lucide.GitBranch, run = it) },
                )
            }
            // A right-click's menu opens at the pointer, as a desktop's context menus do.
            RowContextMenu(contextMenuOpen, onDismiss = { contextMenuOpen = false }, items = menuItems)
            DropdownMenu(
                expanded = menuOpen,
                onExpandedChange = { menuOpen = it },
                items = {
                    for (item in menuItems()) {
                        MenuAction(item.label, item.icon, onClick = { menuOpen = false; item.run() })
                    }
                },
            ) {
                // A prompt still on its way, or whose delivery is in doubt, is a soft tint with plain text:
                // fading the accent fill would fade the white text with it.
                val waiting = message.pending || message.check != null
                val onBubble = Theme[colors][if (waiting) textSecondary else onUserBubble]
                // A prompt whose delivery is in doubt is marked beside it, on the side away from the edge.
                val reaction = message.agentReaction?.takeUnless { waiting }
                Box(Modifier.padding(bottom = if (reaction == null) 0.dp else 12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        message.check?.let { DeliveryMark(it) }
                        Column(
                            Modifier
                                .weight(1f, fill = false)
                                // A sent prompt glows faintly in its own color; one still on its way doesn't.
                                .then(if (waiting) Modifier else Modifier.glow(shape, bubbleGlow(Theme[colors][userBubble])))
                                .clip(shape)
                                .background(Theme[colors][if (waiting) accentSoft else userBubble], shape)
                                // The prompt being edited is outlined in the text color, which shows on the accent fill.
                                .then(if (editing) Modifier.border(2.dp, Theme[colors][textColor], shape) else Modifier)
                                .then(
                                    // A desktop's way to the same actions: a right-click, which leaves a drag to select
                                    // the text as it does in a reply. A phone keeps its long-press.
                                    // With part of it selected, the right-click is the selection's: Copy copies that part.
                                    if (hasMenu && isDesktop) {
                                        Modifier.onSecondaryPress(unless = { selection.hasSelection }) { contextMenuOpen = true }
                                    } else if (hasMenu) {
                                        Modifier.combinedClickable(
                                            onClick = {},
                                            onLongClick = {
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                menuOpen = true
                                            },
                                            onLongClickLabel = stringResource(Res.string.chat_message_actions),
                                            interactionSource = null,
                                            indication = rememberHoverIndication(onBubble),
                                        )
                                    } else Modifier,
                                )
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (message.attachments.isNotEmpty()) SentAttachments(message.attachments, message.key)
                            when {
                                review != null -> SentReviewContent(review, onBubble)
                                // A mouse selects part of a prompt to copy, as it does a reply; a phone's long press is the menu's.
                                // Marked in the bubble's own text color: the accent selection would vanish on the accent fill.
                                // Its selection offers Comment, Explain and Ask aside too, as a reply's does.
                                message.text.isNotEmpty() && isDesktop -> CompositionLocalProvider(
                                    LocalTextSelectionColors provides TextSelectionColors(handleColor = onBubble, backgroundColor = onBubble.copy(alpha = 0.32f)),
                                ) {
                                    val source = remember(message.key, message.text) {
                                        CommentSource(message.key, "my message that starts “${openingWords(message.text)}”")
                                    }
                                    // What a waiting comment is about is marked, in the text color too.
                                    CommentableSelection(source.takeIf { !message.pending }, selection) {
                                        Text(
                                            AnnotatedString(message.text).withHighlights(LocalTextHighlights.current, onBubble.copy(alpha = 0.24f)),
                                            style = Theme[typography][body],
                                            color = onBubble,
                                        )
                                    }
                                }
                                message.text.isNotEmpty() -> Text(message.text, style = Theme[typography][body], color = onBubble)
                            }
                        }
                    }
                    if (reaction != null) {
                        AgentReactionBadge(reaction, Modifier.align(Alignment.BottomStart).offset(x = 4.dp, y = 12.dp))
                    }
                }
            }
        }
        if (!message.pending && isDesktop && message.check == null && hasMenu) {
            // A desktop shows a prompt's tools beside its time under the pointer, as a reply's: they only fade, and
            // stand out of the line's height, so nothing moves as the pointer passes. One with the keyboard in it stays.
            var keysInside by remember { mutableStateOf(false) }
            val alpha by animateFloatAsState(if (hovered || keysInside) 1f else 0f, label = "prompt actions")
            Row(Modifier.height(20.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.alpha(alpha).onFocusChanged { keysInside = it.hasFocus }, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (message.text.isNotBlank()) CopyButton(message.text, Modifier.requiredSize(30.dp))
                    onEdit?.let { ReplyAction(Lucide.Pencil, editLabel, it, Modifier.requiredSize(30.dp)) }
                    onBranch?.let { ReplyAction(Lucide.GitBranch, stringResource(Res.string.chat_branch_here), it, Modifier.requiredSize(30.dp)) }
                }
                MessageTimeLabel(message.timestamp)
            }
        } else if (!message.pending) MessageTimeLabel(message.timestamp)
        // A large file over a slow link takes minutes; how far it has gone shows it isn't stuck.
        message.upload?.let {
            Text(
                stringResource(Res.string.chat_uploading, it.name, it.percent),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
        if (message.queued) {
            Text(stringResource(Res.string.chat_queued), style = Theme[typography][caption], color = Theme[colors][textTertiary])
        }
        if (editing) {
            Text(stringResource(Res.string.chat_editing_in_composer), style = Theme[typography][caption], color = Theme[colors][accentText])
        }
        message.check?.let { UnsettledActions(it, message, actions, connected) }
    }
}

/** A prompt's bubble: round all over but the corner by the sender, which tucks in. */
@Composable
internal fun userBubbleShape(): RoundedCornerShape {
    val round = Theme[radii][radiusLarge]
    return RoundedCornerShape(topStart = round, topEnd = round, bottomEnd = Theme[radii][radiusXSmall], bottomStart = round)
}

/** How much of the row a prompt's bubble may take. */
private const val USER_BUBBLE_WIDTH = 0.84f

/** The design's glow: a soft shadow in the color of what casts it, a little below it. */
internal fun bubbleGlow(color: Color) = Shadow(radius = 18.dp, color = color.copy(alpha = 0.4f), offset = DpOffset(0.dp, 6.dp))

/** The mark beside a prompt whose delivery is in doubt: an alert when Hermes didn't get it, a clock while it's unknown. */
@Composable
private fun DeliveryMark(check: SendCheck) {
    val (icon, tint, soft) = when (check) {
        SendCheck.NotReceived -> Triple(Lucide.CircleAlert, danger, dangerSoft)
        SendCheck.Unknown, SendCheck.UnconfirmedThread, SendCheck.Checking -> Triple(Lucide.Clock, warning, warningSoft)
    }
    Box(Modifier.size(22.dp).background(Theme[colors][soft], CircleShape), contentAlignment = Alignment.Center) {
        UnstyledIcon(icon, contentDescription = null, tint = Theme[colors][tint], modifier = Modifier.size(13.dp))
    }
}

/** What's said under a prompt whose delivery is in doubt. */
internal fun deliveryLabel(check: SendCheck): StringResource = when (check) {
    SendCheck.Checking -> Res.string.chat_delivery_checking
    SendCheck.Unknown, SendCheck.UnconfirmedThread -> Res.string.chat_delivery_unknown
    SendCheck.NotReceived -> Res.string.chat_delivery_not_received
}

/**
 * What to do with a prompt that lost its reply: when it may have arrived, check the transcript again or resend it;
 * when it didn't, resend, edit or dismiss it. Nothing is resent on its own; when it may have arrived,
 * Resend first warns it could run twice.
 */
@Composable
private fun UnsettledActions(
    check: SendCheck,
    message: ChatMessage.User,
    actions: ChatActions,
    connected: Boolean,
    allowEdit: Boolean = true,
    reaction: ReplyReaction? = null,
) {
    val key = message.key
    var confirmResend by remember(key) { mutableStateOf(false) }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        reaction?.let { Text(it.label(), style = Theme[typography][caption], color = Theme[colors][textTertiary]) }
        Text(
            stringResource(deliveryLabel(check)),
            style = Theme[typography][caption],
            color = Theme[colors][textTertiary],
            modifier = Modifier.padding(end = 4.dp),
        )
        when (check) {
            SendCheck.Checking -> {}
            SendCheck.Unknown -> {
                DeliveryChip(stringResource(Res.string.common_check), Lucide.SearchCheck, description = stringResource(Res.string.chat_check_delivery), onClick = { actions.checkDelivery(key) })
                DeliveryChip(stringResource(Res.string.chat_resend), Lucide.RotateCw, enabled = connected, onClick = { confirmResend = true })
            }
            SendCheck.UnconfirmedThread -> {
                DeliveryChip(stringResource(Res.string.chat_dismiss), Lucide.X, onClick = { actions.dismissUnconfirmedSend(key) })
            }
            SendCheck.NotReceived -> {
                DeliveryChip(stringResource(Res.string.chat_resend), Lucide.RotateCw, enabled = connected, onClick = { actions.resend(key) })
                if (allowEdit) {
                    DeliveryChip(stringResource(Res.string.chat_edit), Lucide.Pencil, onClick = { actions.editMessage(key) })
                }
            }
        }
        if (message.canDismissFailedSend) {
            DeliveryChip(stringResource(Res.string.chat_dismiss), Lucide.X, onClick = { actions.dismissFailedSend(message) })
        }
        if (!allowEdit && check != SendCheck.Checking) {
            DeliveryChip(stringResource(Res.string.common_remove), Lucide.X, onClick = { actions.dismissReactionFollowUp(key) })
        }
    }
    Dialog(
        visible = confirmResend,
        onDismissRequest = { confirmResend = false },
        title = stringResource(Res.string.chat_resend_title),
        message = stringResource(if (isDesktop) Res.string.chat_resend_message_click else Res.string.chat_resend_message_tap),
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = { confirmResend = false }, variant = ButtonVariant.Ghost)
            Button(stringResource(Res.string.chat_resend), onClick = { confirmResend = false; actions.resend(key) })
        },
    )
}

/** A small action under an undelivered prompt: drawn 28dp tall, but the full touch height around it takes the tap. */
@Composable
private fun DeliveryChip(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    description: String = text,
) {
    val interaction = remember { MutableInteractionSource() }
    val pill = CircleShape
    Box(
        Modifier
            .heightIn(min = MinTouchTarget)
            .handCursor(enabled)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .clearAndSetSemantics {}
                .alpha(if (enabled) 1f else 0.45f)
                // Grows with large text instead of cutting it off.
                .heightIn(min = 28.dp)
                .clip(pill)
                .background(Theme[colors][surface2], pill)
                .indication(interaction, rememberHoverIndication(Theme[colors][textColor]))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(icon, contentDescription = null, tint = Theme[colors][textColor], modifier = Modifier.size(12.dp))
            Text(text, style = Theme[typography][caption].copy(fontWeight = FontWeight.Medium), color = Theme[colors][textColor])
        }
    }
}

/**
 * The message actions that change the conversation, so they ask first. A regenerate or an edit asks only when it
 * throws away later messages; their key is the reply or the prompt.
 */
private enum class MessageChange { EditLastPrompt, Branch, Regenerate, Edit }

/**
 * Says what a change does before doing it: whether a task starts, and what an edit or a regenerate throws away.
 * Closes itself if the chat stops [allowing][canChange] it while open, or another prompt becomes the last one to edit.
 */
@Composable
private fun ConfirmChange(
    pending: Pair<MessageChange, String>?,
    canChange: Boolean,
    lastPrompt: String?,
    chat: ChatState,
    actions: ChatActions,
    onDismiss: () -> Unit,
) {
    val stale = pending != null &&
        (!canChange || (pending.first == MessageChange.EditLastPrompt && pending.second != lastPrompt))
    LaunchedEffect(stale) { if (stale) onDismiss() }
    // Keeps its words while it fades out, after [pending] has already gone.
    var shown by remember { mutableStateOf(pending) }
    if (pending != null) shown = pending
    // Counted from the prompt a regenerate sends again; kept while the dialog fades out.
    val promptKey = shown?.let { (change, key) -> if (change == MessageChange.Regenerate) chat.regenerateTarget(key)?.key else key }
    var discarded by remember { mutableIntStateOf(0) }
    if (pending != null && promptKey != null) discarded = chat.discardedAfter(promptKey)
    Dialog(
        visible = pending != null,
        onDismissRequest = onDismiss,
        title = stringResource(
            when (shown?.first) {
                MessageChange.Branch -> Res.string.chat_change_branch_title
                MessageChange.Regenerate -> Res.string.chat_change_regenerate_title
                MessageChange.Edit -> Res.string.chat_change_edit_title
                else -> Res.string.chat_change_last_title
            },
        ),
        message = when (shown?.first) {
            MessageChange.Branch -> stringResource(Res.string.chat_change_branch_message)
            MessageChange.Regenerate -> pluralStringResource(Res.plurals.chat_change_regenerate_message, discarded, discarded)
            MessageChange.Edit -> pluralStringResource(Res.plurals.chat_change_edit_message, discarded, discarded)
            else -> stringResource(Res.string.chat_change_last_message)
        },
        actions = {
            Button(stringResource(Res.string.common_cancel), onClick = onDismiss, variant = ButtonVariant.Ghost)
            Button(
                stringResource(
                    when (shown?.first) {
                        MessageChange.Branch -> Res.string.chat_branch
                        MessageChange.Regenerate -> Res.string.chat_regenerate
                        else -> Res.string.chat_edit
                    },
                ),
                onClick = {
                    onDismiss()
                    when (pending?.first) {
                        MessageChange.Branch -> actions.branchFrom(pending.second)
                        MessageChange.EditLastPrompt -> actions.editLastPrompt(pending.second)
                        MessageChange.Regenerate -> actions.regenerate(pending.second)
                        MessageChange.Edit -> actions.startEdit(pending.second)
                        null -> {}
                    }
                },
            )
        },
    )
}

private val ReplyGap = 10.dp

private class ReplyGrowth(
    val row: Modifier = Modifier,
    val paragraph: Modifier = Modifier,
    val followingMedia: Modifier = Modifier,
)

/** Only a completed reply gaining text should move. Streaming, restored and recycled rows open normally. */
@Composable
private fun lateParagraph(text: String, streaming: Boolean, onFrame: () -> Unit): ReplyGrowth {
    if (streaming) return ReplyGrowth()
    var previous by remember { mutableStateOf(text) }
    var textHeight by remember { mutableIntStateOf(0) }
    var emptyHeight by remember { mutableIntStateOf(0) }
    val start = remember(text) {
        if (text.length > previous.length && text.startsWith(previous)) {
            if (previous.isBlank()) 0.takeIf { emptyHeight > 0 } else textHeight.takeIf { it > 0 }
        } else null
    }
    SideEffect { previous = text }
    if (text.isBlank()) return ReplyGrowth(row = Modifier.onSizeChanged { emptyHeight = it.height })

    // Open the text itself so the existing picture and actions stay visible. A first caption
    // also adds spacing and reply controls, so bring those in on the same clock.
    val progress = if (start == null) null else key(text) { revealProgress { onFrame() } }
    val measured = Modifier.onSizeChanged { textHeight = it.height }
    if (progress == null || start == null) return ReplyGrowth(paragraph = measured)
    val paragraph = measured.then(replyReveal(start, progress))
    if (start > 0) return ReplyGrowth(paragraph = paragraph)

    // The paragraph already reports its animated height. Only interpolate the remaining growth.
    val row = replyReveal(emptyHeight, progress) { textHeight }
    val followingMedia = Modifier.offset {
        IntOffset(0, -lerp(ReplyGap.roundToPx(), 0, progress.value))
    }
    return ReplyGrowth(row, paragraph, followingMedia)
}

/** The [revealProgress] under way in the chat, whose rows aren't at their full height yet. */
private val LocalRunningReveals = staticCompositionLocalOf<MutableSet<Any>> { mutableSetOf() }

@Composable
internal fun revealProgress(onFrame: (Float) -> Unit): State<Float>? {
    val progress = remember { Animatable(0f) }
    val anchor by rememberUpdatedState(onFrame)
    val running = LocalRunningReveals.current
    DisposableEffect(progress) {
        running += progress
        onDispose { running -= progress }
    }
    LaunchedEffect(progress) {
        progress.animateTo(1f, tween(440)) { anchor(value) }
        running -= progress
    }
    val finished by remember { derivedStateOf { progress.value == 1f } }
    return if (finished) null else progress.asState()
}

internal fun replyReveal(
    start: Int,
    progress: State<Float>?,
    outer: Boolean = false,
    fromBottom: Boolean = false,
    revealed: () -> Int = { 0 },
): Modifier {
    if (progress == null) return Modifier
    // The exchange rail and search outline extend into the side margins.
    val clip = if (!outer) Modifier.clipToBounds() else Modifier.drawWithContent {
        val margin = 16.dp.toPx()
        clipRect(left = -margin, right = size.width + margin) { this@drawWithContent.drawContent() }
    }
    return clip.layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        val visible = lerp((start + revealed()).coerceAtMost(child.height), child.height, progress.value)
        layout(child.width, visible) {
            child.placeRelativeWithLayer(0, if (fromBottom) visible - child.height else 0) {
                if (start == 0) alpha = progress.value
            }
        }
    }
}

private val ToolActivity.eligiblePluginResult: PluginResultRef?
    get() = if (completed && risk == null && !failed && !earlier) pluginResult else null

/**
 * Tracks a reply's media cache scope so unrelated tool completions during streaming do not trigger
 * repeated re-downloads, while same-turn re-deliveries and turn completion after tools still pick
 * up overwritten gateway images. Once settled, the scope is deterministic for remount cache hits.
 */
internal class ReplyMediaScopeTracker(private val messageKey: String) {
    private var liveTools = -1
    private var liveMentions = 0

    fun scopeFor(streaming: Boolean, hasGatewayImage: Boolean, mentions: Int, completedTools: Int): String {
        val revision = if (!hasGatewayImage) {
            0
        } else if (streaming) {
            if (liveTools < 0) {
                liveTools = completedTools
                liveMentions = mentions
            } else if (mentions > liveMentions) {
                liveMentions = mentions
                if (completedTools > liveTools) liveTools = completedTools
            }
            liveTools
        } else {
            completedTools
        }
        return if (revision == 0) messageKey else "$messageKey#$revision"
    }
}

private fun gatewayMediaDeliveryCount(text: String, media: List<ReplyMedia>): Int {
    val sources = media.filter { it.isImage && it.onGateway && !it.generated }
    if (sources.isEmpty()) return 0
    return sources.sumOf { item ->
        countSubstring(text, "MEDIA:${item.source}") + countMarkdownSource(text, item.source)
    }
}

private fun countMarkdownSource(text: String, source: String): Int {
    if (source.isEmpty()) return 0
    var count = 0
    var index = text.indexOf(source)
    while (index >= 0) {
        var before = index - 1
        if (before >= 0 && text[before] == '<') before--
        while (before >= 0 && (text[before] == ' ' || text[before] == '\t')) before--
        val after = index + source.length
        val endOk = after < text.length &&
            (text[after] == ')' || text[after] == '>' || text[after] == ' ' || text[after] == '\t')
        if (before >= 1 && text[before] == '(' && text[before - 1] == ']' && endOk) count++
        index = text.indexOf(source, after)
    }
    return count
}

private fun countSubstring(text: String, needle: String): Int {
    if (needle.isEmpty()) return 0
    var count = 0
    var index = text.indexOf(needle)
    while (index >= 0) {
        count++
        index = text.indexOf(needle, index + needle.length)
    }
    return count
}

@Composable
private fun PluginResultView(session: ResultSession, tool: ToolActivity, ref: PluginResultRef) {
    if (ref in session.dismissed) return
    val row = remember { Any() }
    DisposableEffect(session, ref) {
        session.attach(ref, tool, row)
        onDispose { session.detach(ref, row) }
    }
    val entry = session.visible[ref] ?: return
    if (entry.rows.isNotEmpty() && entry.rows.first() !== row) return
    val snapshot = entry.snapshot ?: return
    if (snapshot.text.isBlank() && snapshot.media.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(snapshot.owner, style = Theme[typography][caption], color = Theme[colors][textTertiary], modifier = Modifier.weight(1f))
            IconButton(Lucide.X, contentDescription = stringResource(Res.string.chat_dismiss), onClick = { session.dismissed.add(ref) })
        }
        // Literal text cannot open a widget or ask the gateway for a file.
        if (snapshot.text.isNotBlank()) Text(snapshot.text, style = Theme[typography][bodySmall])
        if (snapshot.media.isNotEmpty()) ReplyMediaList(
            snapshot.media,
            imageState = entry.gallery,
            mediaScope = "${ref.tool}:${ref.id}:${snapshot.revision}",
        )
    }
}

@Composable
internal fun AssistantReply(
    message: ChatMessage.Assistant,
    onBranch: (() -> Unit)?,
    /** Drops this reply and what follows and sends its prompt again; null when it can't. */
    onRegenerate: (() -> Unit)?,
    /** The newest reply, which comments call "your last reply". */
    last: Boolean,
    /** Its turn began before the loaded messages, so its tools are only some of those it ran. */
    partial: Boolean = false,
    /** The chat's generated pictures' paths that can't be loaded, taken out wherever they're repeated. */
    unservable: List<GeneratedImage> = emptyList(),
    /** This reply is being read aloud: Stop shows in place of Read aloud. */
    reading: Boolean = false,
    /** This reply's reading is held where it is: Resume shows in place of Pause. */
    readingPaused: Boolean = false,
    /** Reads the reply's text, as shown, aloud; null when it can't be now. */
    onReadAloud: ((String) -> Unit)? = null,
    onStopReading: () -> Unit = {},
    /** Sets or clears the user's reaction on this stored reply; null when it can't be now. */
    onReact: ((ReplyReaction) -> Unit)? = null,
    onPauseReading: () -> Unit = {},
    onResumeReading: () -> Unit = {},
    onOpenReplyThread: (() -> Unit)? = null,
    threadCount: Int = 0,
    showLiveTools: Boolean = true,
    galleryAtEnd: Boolean = last,
    previews: MutableMap<String, ReplyPreviews>? = null,
    following: () -> Boolean = { last },
    onPreviewFrame: (Int) -> Unit = {},
    onRevealFrame: () -> Unit = {},
) {
    val settings = LocalAppSettings.current
    val showReasoning = settings.showReasoning && message.reasoning.isNotBlank()
    // Messages to other bots get their own line below, so they aren't listed again among the tools.
    val listedTools = message.tools.filter { it.name != MESSAGE_AGENT_TOOL }
    val showTools = settings.showToolActivity && listedTools.isNotEmpty() && (!message.streaming || showLiveTools)
    val routine = message.silentRoutine?.event as? TranscriptEvent.Routine
    // Pictures and files the reply delivered show as themselves, not as Markdown a renderer can't load.
    // Pictures image_generate made show where it ran, as on Desktop: the model may never name them.
    val visibleText = if (message.streaming && TranscriptRows.mayBeSilence(message.text)) "" else message.text
    val (text, media, generatedMedia) = remember(visibleText, message.tools, unservable) { message.copy(text = visibleText).replyMedia(unservable) }
    val gallery = remember(generatedMedia, media) { replyGalleryImages(generatedMedia + media) }
    val imageState = remember(message.key) { ReplyImageGalleryState() }
    val scopeTracker = remember(message.key) { ReplyMediaScopeTracker(message.key) }
    val completedTools = message.tools.count { it.completed }
    val hasGatewayImage = remember(media) { media.any { it.isImage && it.onGateway && !it.generated } }
    val mediaMentions = remember(visibleText, hasGatewayImage, media) {
        if (hasGatewayImage) gatewayMediaDeliveryCount(visibleText, media) else 0
    }
    val mediaScope = scopeTracker.scopeFor(message.streaming, hasGatewayImage, mediaMentions, completedTools)
    val reveal = imageState.reveal(gallery.isNotEmpty(), galleryAtEnd, onRevealFrame)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    // A desktop's right-click on a reply offers what its icons do, as a prompt's does; with part of it selected,
    // the right-click is the selection's.
    val selection = remember { SelectionProbe() }
    var contextMenuOpen by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val actionable = !message.streaming && text.isNotBlank()
    val copyText = remember(message.commentary, text) { message.transcriptText(text) }
    val copyable = !message.streaming && copyText.isNotBlank()
    val canMenu = isDesktop && copyable
    // A reply of only code or files has nothing to say, in either menu.
    val speakable = remember(text, actionable) { actionable && readAloudText(text).isNotEmpty() }
    // Said by the menu and the icons alike; read here, as the menu is built outside composition.
    val copyLabel = stringResource(Res.string.chat_copy)
    val regenerateLabel = stringResource(Res.string.chat_regenerate)
    val branchLabel = stringResource(Res.string.chat_branch_here)
    val stopReadingLabel = stringResource(Res.string.chat_stop_reading)
    val pauseReadingLabel = stringResource(Res.string.chat_pause_reading)
    val resumeReadingLabel = stringResource(Res.string.chat_resume_reading)
    val readAloudLabel = stringResource(Res.string.chat_read_aloud)
    val toolsExpanded = rememberSaveable(message.key) { mutableStateOf(false) }
    val hasReply = text.replyTextOrNull() != null || media.isNotEmpty() || generatedMedia.isNotEmpty()
    val threadAction = onOpenReplyThread?.takeIf {
        threadCount > 0 || hasReply || (showTools && toolsExpanded.value)
    }?.let {
        val label = if (threadCount > 0) stringResource(Res.string.chat_view_reply_thread, threadCount)
            else stringResource(Res.string.chat_reply_in_thread)
        RowMenuItem(label, Lucide.MessageSquare, run = it)
    }
    if (canMenu) {
        RowContextMenu(contextMenuOpen, onDismiss = { contextMenuOpen = false }) {
            listOfNotNull(
                threadAction,
                RowMenuItem(copyLabel, Lucide.Copy) { scope.launch { clipboard.setClipEntry(plainTextClipEntry(copyText)) } },
                onRegenerate?.takeIf { actionable }?.let { RowMenuItem(regenerateLabel, Lucide.RefreshCw, run = it) },
                onBranch?.takeIf { actionable }?.let { RowMenuItem(branchLabel, Lucide.GitBranch, run = it) },
                if (reading) RowMenuItem(if (readingPaused) resumeReadingLabel else pauseReadingLabel, if (readingPaused) Lucide.Play else Lucide.Pause, run = if (readingPaused) onResumeReading else onPauseReading)
                else null,
                if (reading) RowMenuItem(stopReadingLabel, Lucide.Square, run = onStopReading)
                else onReadAloud?.takeIf { speakable }?.let { read -> RowMenuItem(readAloudLabel, Lucide.Volume2) { read(text) } },
            )
        }
    }
    val growth = lateParagraph(text, message.streaming, onRevealFrame)
    // Start at the header so the first tool opens as gently as subsequent steps.
    val liveSteps = remember(message.key) { message.streaming }
    val easeTools = message.silentBackground || (liveSteps && text.isBlank() && !showReasoning && generatedMedia.isEmpty())
    Column(
        Modifier.fillMaxWidth()
            .then(if (easeTools) Modifier.animateContentSize(tween(320)) else Modifier)
            .then(growth.row)
            .then(if (isDesktop) Modifier.hoverable(hover) else Modifier)
            .then(if (canMenu) Modifier.onSecondaryPress(unless = { selection.hasSelection }) { contextMenuOpen = true } else Modifier),
        verticalArrangement = Arrangement.spacedBy(ReplyGap),
    ) {
        if (!message.silentBackground) ReplyHeader(message.timestamp.takeUnless { message.streaming })
        // What's happening now is said once, above the composer; the reply keeps only what it's made of.
        if (showReasoning && (!showTools || message.streaming || routine == null)) {
            val openReasoning = LocalOpenThreadReasoning.current
            Reasoning(message.reasoning, message.streaming, message.key, onOpen = openReasoning?.let { open -> { open(message.key) } })
        }
        message.commentary.forEach { update ->
            MarkdownText(remember(update) { linkFileUris(update) })
        }
        // While the turn runs its finished steps are listed as they land; once it ends they fold into the timeline.
        if (showTools) {
            if (message.streaming) LiveSteps(listedTools, message.key, partial)
            else Tools(
                listedTools, message.key, silent = message.silentBackground, routine = routine, expansion = toolsExpanded,
                reasoning = message.reasoning.takeIf { routine != null && showReasoning }, partial = partial,
            )
        }
        LocalResultSession.current?.let { session ->
            message.tools.forEach { tool ->
                tool.eligiblePluginResult?.let { ref ->
                    key(session, tool.id, ref) { PluginResultView(session, tool, ref) }
                }
            }
        }
        if (generatedMedia.isNotEmpty()) ReplyMediaList(
            generatedMedia, gallery, imageState = imageState,
            messageKey = message.key, mediaScope = mediaScope, reveal = reveal,
        )
        // Shown whatever the tool-activity setting: the work happens out of sight, in other agents.
        DelegationActivity(message.tools.filter { it.name == "delegate_task" }, message.key)
        // Messages to other bots, said whatever the tool-activity setting: they're part of the conversation.
        message.tools.filter { it.name == MESSAGE_AGENT_TOOL }.forEach { MessagedLine(it) }
        if (text.isNotBlank()) {
            // Named the way the agent will know it: the newest reply, or an older one by its first words.
            val source = remember(message.key, text, last) {
                CommentSource(
                    messageKey = message.key,
                    label = if (last) LAST_REPLY else "your earlier reply that starts “${openingWords(text)}”",
                    markdown = text,
                )
            }
            // Not while it streams: the text and its blocks are still changing under the selection.
            CommentableSelection(source.takeUnless { message.streaming }, selection) {
                CompositionLocalProvider(LocalDiagramRenderer provides { rememberDiagramRenderer() }) {
                    MarkdownText(
                        remember(text) { linkFileUris(text) },
                        modifier = if (isDesktop) growth.paragraph.pointerHoverIcon(PointerIcon.Text) else growth.paragraph,
                        streaming = message.streaming,
                    )
                }
            }
        }
        // Screens the agent drew, under what it said and whatever the tool-activity setting: they're for the user to answer.
        val screens = LocalScreenViews.current
        message.tools.forEach { call ->
            screens.byCall[call.id]?.let { view ->
                key(call.id) { AgentScreenCard(view, open = call.id in screens.open, askedEarlier = call.id in screens.earlier) }
            }
        }
        if (settings.showLinkPreviews && !message.streaming) {
            LinkPreviewCards(text, message.key, previews, following, onPreviewFrame)
        }
        if (media.isNotEmpty()) ReplyMediaList(
            media, gallery, showGallery = generatedMedia.isEmpty(), imageState = imageState,
            messageKey = message.key, mediaScope = mediaScope, reveal = reveal, modifier = growth.followingMedia,
        )
        when (message.outcome) {
            TurnOutcome.Error -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                UnstyledIcon(Lucide.CircleAlert, contentDescription = null, tint = Theme[colors][danger], modifier = Modifier.size(16.dp))
                val error = message.error ?: stringResource(Res.string.chat_turn_failed)
                CopyableOnDesktop { Text(error, style = Theme[typography][bodySmall], color = Theme[colors][danger]) }
            }
            TurnOutcome.Interrupted -> Text(stringResource(Res.string.chat_stopped), style = Theme[typography][caption], color = Theme[colors][textTertiary])
            else -> Unit
        }
        message.warning?.let { warningText ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                UnstyledIcon(Lucide.TriangleAlert, contentDescription = null, tint = Theme[colors][warning], modifier = Modifier.padding(top = 2.dp).size(14.dp))
                CopyableOnDesktop { Text(warningText, style = Theme[typography][bodySmall], color = Theme[colors][warning]) }
            }
        }
        val usage = message.usage?.takeIf { settings.showUsage && !message.streaming }
        val actions = if (actionable) listOfNotNull(
            onBranch?.let { RowMenuItem(branchLabel, Lucide.GitBranch, run = it) },
            onRegenerate?.let { RowMenuItem(regenerateLabel, Lucide.RefreshCw, run = it) },
            onReadAloud?.takeIf { !reading && speakable }?.let { read -> RowMenuItem(readAloudLabel, Lucide.Volume2) { read(text) } },
        ) else emptyList()
        val react = onReact.takeIf { !message.streaming && message.reactionRowId != null }
        val reaction = message.userReaction.takeUnless { message.streaming }
        val hasMore = actions.isNotEmpty() || react != null
        if (copyable || threadAction != null || usage != null || reaction != null || hasMore) {
            var keysInside by remember { mutableStateOf(false) }
            var moreOpen by remember { mutableStateOf(false) }
            LaunchedEffect(hasMore) { if (!hasMore) moreOpen = false }
            val shown = !isDesktop || last || hovered || keysInside || (moreOpen && hasMore) || reading
            val iconSize = if (isDesktop) 32.dp else MinTouchTarget
            // A desktop shows the row on the newest reply and under the pointer; older replies read without it. It only
            // fades, so nothing moves as the pointer passes and Tab still reaches it (one with the keyboard in it stays
            // shown); faded out, it isn't read out either. The chosen reaction stays shown on every reply.
            val alpha by animateFloatAsState(if (shown) 1f else 0f, label = "reply actions")
            // Faded out, it takes no taps either: a touchscreen never hovers to show it first.
            val hidden = if (shown) Modifier else Modifier.clearAndSetSemantics {}.ignoringPresses()
            val threadLabel = if (threadCount > 0) stringResource(Res.string.chat_view_thread_button, threadCount)
                else stringResource(Res.string.chat_reply_button)
            val moreLabel = stringResource(Res.string.chat_reply_more)
            val usageText = usage?.let { replyUsage(it.input, it.output) }
            val usageStyle = Theme[typography][caption].copy(fontFamily = Theme[typography][code].fontFamily)
            BoxWithConstraints(Modifier.fillMaxWidth().trimEndTop(end = 0.dp, top = 4.dp)) {
                val copyWidth = if (copyable) {
                    val size = ButtonSize.Small
                    maxOf(size.labelledIconWidth(copyLabel), size.labelledIconWidth(LocalDesignWords.current.copied)) + 2.dp
                } else 0.dp
                val moreWidth = if (hasMore) ButtonSize.Small.labelledIconWidth(moreLabel) + 2.dp else 0.dp
                val threadWidth = if (threadAction != null) ButtonSize.Small.labelledIconWidth(threadLabel) + 2.dp else 0.dp
                val usageMeasurer = rememberTextMeasurer()
                val usageWidth = if (usageText != null) with(LocalDensity.current) {
                    usageMeasurer.measure(usageText, style = usageStyle, maxLines = 1, softWrap = false).size.width.toDp()
                } else 0.dp
                // The chosen reaction's icon; one from another client's set with no icon to match shows as its emoji.
                val badgeWidth = when {
                    reaction == null -> 0.dp
                    reactionIcon(reaction) != null -> ReplyReactionBadgeIcon + ReplyReactionBadgePadding * 2 + 2.dp
                    else -> with(LocalDensity.current) {
                        usageMeasurer.measure(reaction, style = Theme[typography][body], maxLines = 1, softWrap = false).size.width.toDp() +
                            ReplyReactionBadgePadding * 2 + 2.dp
                    }
                }
                val playbackWidth = if (reading) (iconSize + 2.dp) * 2 else 0.dp
                val labelled = copyWidth + threadWidth + moreWidth + usageWidth + badgeWidth + playbackWidth <= maxWidth
                Row(
                    Modifier.fillMaxWidth().onFocusChanged { keysInside = it.hasFocus }.focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (usage != null && usageText != null) {
                        val spoken = stringResource(Res.string.chat_reply_tokens_spoken, compactCount(usage.input), compactCount(usage.output))
                        Text(
                            usageText,
                            style = usageStyle,
                            color = Theme[colors][textMuted],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).alpha(alpha)
                                .then(if (shown) Modifier.semantics { contentDescription = spoken } else hidden),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (reading) {
                        if (readingPaused) ReplyAction(Lucide.Play, resumeReadingLabel, onResumeReading, Modifier.size(iconSize))
                        else ReplyAction(Lucide.Pause, pauseReadingLabel, onPauseReading, Modifier.size(iconSize))
                        ReplyAction(Lucide.Square, stopReadingLabel, onStopReading, Modifier.size(iconSize))
                    }
                    if (copyable) Box(hidden.alpha(alpha)) {
                        if (labelled) CopyButton(copyText, visibleLabel = copyLabel)
                        else CopyButton(copyText, modifier = Modifier.size(iconSize), label = copyLabel)
                    }
                    if (threadAction != null) Box(if (threadCount > 0) Modifier else hidden.alpha(alpha)) {
                        if (labelled) {
                            Button(
                                text = threadLabel,
                                onClick = threadAction.run,
                                modifier = if (isDesktop) Modifier else Modifier.heightIn(min = MinTouchTarget),
                                variant = ButtonVariant.Ghost,
                                size = ButtonSize.Small,
                                leadingIcon = threadAction.icon,
                                accessibleLabel = threadAction.label,
                            )
                        } else if (threadCount > 0) {
                            Box(
                                Modifier.size(iconSize).semantics { contentDescription = threadAction.label }
                                    .clickable(role = Role.Button, onClick = threadAction.run),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(threadCount.toString(), style = Theme[typography][caption], color = Theme[colors][textSecondary])
                            }
                        } else ReplyAction(threadAction.icon, threadAction.label, threadAction.run, Modifier.size(iconSize))
                    }
                    if (reaction != null) ReplyReactionBadge(reaction)
                    if (hasMore) Box(hidden.alpha(alpha)) {
                        ReplyMoreMenu(
                            actions, moreLabel, labelled, moreOpen, { moreOpen = it },
                            onReact = react, selectedReaction = reaction,
                        )
                    }
                }
            }
        }
    }
}

/** Swallows presses before the children see them, so a faded-out control can't be tapped unseen. */
private fun Modifier.ignoringPresses(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { if (it.pressed || it.previousPressed) it.consume() }
        }
    }
}

/** Who's speaking above a reply: the chat's bot (or the app's mark and "Hermes"), and when it finished. */
@Composable
internal fun ReplyHeader(epochSeconds: Double?) {
    val speaker = LocalReplySpeaker.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (speaker != null) DecodedBotAvatar(speaker.face, LocalReplySpeakerPicture.current, size = 20.dp) else AppMark(20.dp, glow = false)
        Text(speaker?.name ?: "Hermes", style = Theme[typography][label], color = Theme[colors][textSecondary])
        MessageTimeLabel(epochSeconds)
    }
}

/** One of the quiet icons under a finished reply, at the full touch size. */
@Composable
private fun ReplyAction(icon: ImageVector, contentDescription: String, onClick: () -> Unit, modifier: Modifier) {
    IconButton(icon, contentDescription = contentDescription, onClick = onClick, modifier = modifier, tint = Theme[colors][textTertiary], iconSize = 16.dp)
}

/** A reply's tokens, read in and written out: "18.4k ↓ · 612 ↑". */
internal fun replyUsage(input: Long, output: Long): String = "${compactCount(input)} ↓ · ${compactCount(output)} ↑"

/** When a prompt was sent or a reply finished, in small type; nothing when the setting is off or there's no time. */
@Composable
internal fun MessageTimeLabel(epochSeconds: Double?, modifier: Modifier = Modifier) {
    if (!LocalAppSettings.current.showTimestamps || epochSeconds == null) return
    val use24Hour = uses24HourClock()
    val label = remember(epochSeconds, use24Hour) { messageTime(epochSeconds, use24Hour) }
    if (label.isEmpty()) return
    if (isDesktop) {
        // The short label ("Mon 14:05") in full while the pointer rests on it, as desktop chat apps show it.
        val full = remember(epochSeconds, use24Hour) { fullMessageTime(epochSeconds, use24Hour) }
        Tooltip(full, modifier) { Text(label, style = Theme[typography][caption], color = Theme[colors][textTertiary]) }
    } else {
        Text(label, style = Theme[typography][caption], color = Theme[colors][textTertiary], modifier = modifier)
    }
}

/** A session notice: a centred quiet line between the messages. */
@Composable
private fun NoticeLine(message: ChatMessage.Notice) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.Top,
    ) {
        UnstyledIcon(Lucide.Info, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.padding(top = 2.dp).size(13.dp))
        CopyableOnDesktop { Text(message.text, style = Theme[typography][caption], color = Theme[colors][textTertiary]) }
    }
}

/** "New messages" between hairlines, above the first message that came since the chat was last read. */
@Composable
private fun UnreadDivider(modifier: Modifier = Modifier) {
    val line = Theme[colors][accentText].copy(alpha = 0.45f)
    Row(
        modifier.fillMaxWidth().semantics { heading() },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).height(1.dp).background(line))
        Text(stringResource(Res.string.chat_new_messages), style = Theme[typography][caption], color = Theme[colors][accentText])
        Box(Modifier.weight(1f).height(1.dp).background(line))
    }
}

/**
 * Hide generated follow-ups unless their delivery needs attention, and omit finished replies whose only
 * content is reasoning when the reasoning setting is off.
 */
internal fun List<ChatMessage>.withoutBlankReplies(
    showReasoning: Boolean,
    showTools: Boolean = true,
    cardAnchors: List<String> = emptyList(),
    showUsage: Boolean = true,
): List<ChatMessage> =
    filterIndexed { index, it ->
        if (it is ChatMessage.User) return@filterIndexed !it.hidden || it.check != null
        if (showTools && it is ChatMessage.Event && it.event is TranscriptEvent.Routine) {
            val next = getOrNull(index + 1) as? ChatMessage.Assistant
            if (next?.silentRoutine == it && next.tools.any { tool -> tool.name != MESSAGE_AGENT_TOOL }) {
                return@filterIndexed false
            }
        }
        // With tools hidden the progress panel is enough until there is something to read.
        if (!showTools && it is ChatMessage.Assistant && it.key !in cardAnchors && it.commentary.isEmpty() &&
            (!showUsage || it.usage == null) && it.reactionRowId == null && it.userReaction == null &&
            (it.streaming || it.silentBackground || (it.outcome == TurnOutcome.Complete && it.tools.isNotEmpty())) &&
            (it.text.isBlank() || (it.streaming && TranscriptRows.mayBeSilence(it.text))) &&
            it.error == null && it.warning == null && (!showReasoning || it.reasoning.isBlank()) && it.tools.none { tool ->
                tool.agentScreen != null || tool.generatedImage != null || tool.eligiblePluginResult != null ||
                    tool.name == MESSAGE_AGENT_TOOL || tool.name == "delegate_task"
            }) return@filterIndexed false
        !(!showReasoning && it is ChatMessage.Assistant && !it.streaming && it.text.isBlank() && it.commentary.isEmpty() && it.tools.isEmpty() && it.error == null &&
            it.warning == null && it.outcome != TurnOutcome.Error && it.outcome != TurnOutcome.Interrupted)
    }

/**
 * The first message newer than [readUpTo] (epoch seconds) that the person would call new: a reply, a prompt
 * from elsewhere, or another bot's row. A reply counts once it has words to read (not a silence or only tool steps);
 * one without a time (still streaming) counts as new.
 * Null when every message is older, or when nothing in [messages] is new.
 */
internal fun firstUnreadKey(messages: List<ChatMessage>, readUpTo: Double): String? =
    messages.firstOrNull { it.isNewerThan(readUpTo) }?.key

/**
 * The message the "New messages" line sits on: the one placed for this visit ([unreadFrom]), or the first new message
 * now once that one is gone or no longer new. A running turn's saved step folds into the live reply that repeats it,
 * and splits off the answer before it when its prompt doesn't show, which leaves that answer's key and time.
 */
internal fun unreadLineKey(messages: List<ChatMessage>, unreadFrom: String?, readUpTo: Double?): String? {
    if (unreadFrom == null || readUpTo == null) return unreadFrom
    if (messages.firstOrNull { it.key == unreadFrom }?.isNewerThan(readUpTo) == true) return unreadFrom
    return firstUnreadKey(messages, readUpTo)
}

/**
 * The message the "New messages" line goes above as the chat opens; null for no line. With [moreBefore], the
 * conversation goes back further than [messages]: if all of those are new, the first new message may be further back
 * still, so a line above the oldest of them would be in the wrong place.
 */
internal fun openingUnreadKey(messages: List<ChatMessage>, readUpTo: Double, moreBefore: Boolean): String? {
    val allNew = messages.firstNotNullOfOrNull { it.sentAt }?.let { it > readUpTo } != false
    return if (moreBefore && allNew) null else firstUnreadKey(messages, readUpTo)
}

/**
 * When a prompt, a reply or another bot's message happened (epoch seconds); null for other rows and for a
 * reply still streaming.
 */
internal val ChatMessage.sentAt: Double?
    get() = when (this) {
        is ChatMessage.User -> timestamp
        is ChatMessage.Assistant -> timestamp
        is ChatMessage.Event -> timestamp.takeIf { event is TranscriptEvent.FromBot }
        else -> null
    }

private fun ChatMessage.isNewerThan(readUpTo: Double): Boolean = when (this) {
    is ChatMessage.User -> (timestamp ?: return false) > readUpTo + UNREAD_SLACK_SECONDS
    // Anchor the line before the first streamed word and keep it for finished replies with public text.
    is ChatMessage.Assistant -> (streaming || text.replyTextOrNull() != null || commentary.isNotEmpty()) &&
        (timestamp ?: Double.MAX_VALUE) > readUpTo + UNREAD_SLACK_SECONDS
    // Another bot writing in is news even when this bot stays silent. The machinery's own rows (deliveries,
    // routines, failures) aren't: the line goes above something the person would want to read.
    is ChatMessage.Event -> event is TranscriptEvent.FromBot && (timestamp ?: return false) > readUpTo + UNREAD_SLACK_SECONDS
    else -> false
}

/** Same slack as the sidebar's unread dot: the gateway and the phone round times differently. */
private const val UNREAD_SLACK_SECONDS = 1.0

/** A slash command and what it printed: a quiet outlined card in the terminal face, local to this device. */
@Composable
private fun CommandOutput(message: ChatMessage.Command, onDismiss: () -> Unit) {
    val shape = RoundedCornerShape(Theme[radii][radiusMedium])
    Column(
        Modifier
            .fillMaxWidth()
            .background(Theme[colors][surface], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            UnstyledIcon(Lucide.SquareTerminal, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(14.dp))
            Text(
                message.command,
                style = Theme[typography][code].copy(fontWeight = FontWeight.SemiBold),
                color = Theme[colors][textSecondary],
                modifier = Modifier.weight(1f),
            )
            when {
                message.running -> Box(Modifier.size(MinTouchTarget), contentAlignment = Alignment.Center) {
                    Spinner(Modifier.size(12.dp))
                }
                message.canDismiss -> IconButton(Lucide.X, contentDescription = stringResource(Res.string.chat_dismiss), onClick = onDismiss)
            }
        }
        if (message.output.isNotEmpty()) {
            val source = remember(message.key, message.command) {
                CommentSource(message.key, "the output of `${message.command}`", code = true)
            }
            CommentableSelection(source.takeUnless { message.running }) {
                Text(
                    AnnotatedString(message.output).withHighlights(LocalTextHighlights.current, highlightColor()),
                    style = Theme[typography][code].copy(fontSize = 12.sp, lineHeight = 18.sp),
                    color = if (message.failed) Theme[colors][danger] else Theme[colors][textColor],
                )
            }
        }
    }
}

/**
 * The `/` list over a composer: commands, skills and argument choices, best match first. Frosted over [hazeState]'s
 * content when there is one, else on a plain elevated surface.
 */
@Composable
internal fun SlashSuggestions(
    suggestions: List<SlashSuggestion>,
    hazeState: HazeState?,
    marked: Int,
    onPick: (SlashSuggestion) -> Unit,
    onMark: ((Int) -> Unit)? = null,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val list = rememberLazyListState()
    // The marked row kept in sight as Up and Down move past the list's edge; a group's heading counts as an item.
    LaunchedEffect(marked, suggestions) {
        if (marked !in suggestions.indices) return@LaunchedEffect
        if (marked == 0) return@LaunchedEffect list.scrollToItem(0)
        val headings = (0..marked).count { i -> suggestions[i].group.let { it != null && it != suggestions.getOrNull(i - 1)?.group } }
        val item = marked + headings
        val view = list.layoutInfo
        val row = view.visibleItemsInfo.firstOrNull { it.index == item }
        when {
            row == null || row.offset < view.viewportStartOffset -> list.scrollToItem(item)
            row.offset + row.size > view.viewportEndOffset -> list.scrollBy((row.offset + row.size - view.viewportEndOffset).toFloat())
        }
    }
    val page = Theme[colors][background]
    val frosted = remember(page) {
        HazeBlurStyle {
            blurEnabled(true)
            blurRadius(20.dp)
            backgroundColor(page)
        }
    }
    ScrollbarBox(list, Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp)) { LazyColumn(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 280.dp)
            .frostedPanel(
                shape,
                Theme[colors][surfaceElevated].copy(alpha = if (hazeState != null) 0.85f else 1f),
                Theme[colors][strokeStrong],
                if (hazeState != null) Modifier.hazeBlur(input = HazeInput.Sources(hazeState), style = frosted) else Modifier,
            ),
        state = list,
        contentPadding = PaddingValues(vertical = 6.dp),
    ) {
        suggestions.forEachIndexed { index, row ->
            val group = row.group
            if (group != null && group != suggestions.getOrNull(index - 1)?.group) {
                item(key = "group-$index-$group") {
                    Text(
                        group.uppercase(),
                        style = Theme[typography][caption].copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.06.em),
                        color = Theme[colors][textTertiary],
                        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = if (index == 0) 4.dp else 10.dp, bottom = 2.dp),
                    )
                }
            }
            item(key = "row-$index-${row.text}") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(if (index == marked) Modifier.background(Theme[colors][surface2]) else Modifier)
                        .marksOnHover(index, onMark)
                        .handCursor()
                        .clickable(interactionSource = null, indication = if (onMark != null) null else LocalIndication.current) { onPick(row) }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        row.label,
                        style = Theme[typography][code].copy(fontWeight = FontWeight.SemiBold),
                        color = if (row.kind == SlashKind.Skill) Theme[colors][accentText] else Theme[colors][textColor],
                        maxLines = 1,
                    )
                    if (row.description.isNotBlank()) {
                        Text(
                            row.description,
                            style = Theme[typography][caption],
                            color = Theme[colors][textTertiary],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    } }
}

/**
 * The message the user would likely send next, over the composer: a tap puts [text] in the composer to look
 * over and send, the cross closes it. Frosted over the chat like the `/` list.
 */
@Composable
internal fun SuggestedReplyChip(text: String, hazeState: HazeState?, onUse: () -> Unit, onDismiss: () -> Unit) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val page = Theme[colors][background]
    val frosted = remember(page) {
        HazeBlurStyle {
            blurEnabled(true)
            blurRadius(20.dp)
            backgroundColor(page)
        }
    }
    Row(
        Modifier
            .padding(start = 12.dp, end = 12.dp, top = 6.dp)
            .fillMaxWidth()
            .frostedPanel(
                shape,
                Theme[colors][surfaceElevated].copy(alpha = 0.85f),
                Theme[colors][strokeStrong],
                if (hazeState != null) Modifier.hazeBlur(input = HazeInput.Sources(hazeState), style = frosted) else Modifier,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .heightIn(min = MinTouchTarget)
                .handCursor()
                .clickable(role = Role.Button, onClickLabel = stringResource(Res.string.chat_suggestion_use), onClick = onUse)
                .padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnstyledIcon(Lucide.Lightbulb, contentDescription = stringResource(Res.string.chat_suggestion), tint = Theme[colors][accentText], modifier = Modifier.size(16.dp))
            Text(
                text,
                style = Theme[typography][label],
                color = Theme[colors][textColor],
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(Lucide.X, contentDescription = stringResource(Res.string.chat_suggestion_dismiss), onClick = onDismiss)
    }
}

/**
 * One row of the `@` list: who, the handle a pick inserts, and the bot whose face it shows; with none, [icon]
 * (everyone's, by default).
 */
internal data class MentionChoice(val label: String, val handle: String, val bot: Bot?, val icon: ImageVector? = null)

/** An `@file:` or `@folder:` reference to put in the composer: [insert] in place of the text from [start] to [end]. */
internal data class RefChoice(
    val label: String,
    val shown: String,
    val icon: ImageVector,
    val start: Int,
    val end: Int,
    val insert: String,
    /** Set on a reference kind (A file, A folder), which the list names in the app's language instead of [label]. */
    val kind: PathRefKind? = null,
)

/**
 * The `@` list's file references for what's being typed, on the desktop: the reference kinds while a bare `@`
 * word could still be one, then [entries] of the folder an `@file:` or `@folder:` path is in.
 */
internal fun refChoices(mention: MentionQuery?, ref: PathRefQuery?, entries: List<PathEntry>): List<RefChoice> {
    if (ref != null) {
        val name = ref.path.substringAfterLast('/')
        return entries
            .filter { (it.dir || ref.kind == PathRefKind.File) && it.name.startsWith(name, ignoreCase = true) }
            .take(MAX_REF_CHOICES)
            .map { entry ->
                val insert = ref.completion(entry.name, entry.dir)
                RefChoice(entry.name, insert.trim().removePrefix("@"), if (entry.dir) Lucide.Folder else Lucide.File, ref.start, ref.end, insert)
            }
    }
    if (mention == null) return emptyList()
    return PathRefKind.entries
        .filter { it.prefix.removePrefix("@").startsWith(mention.query, ignoreCase = true) }
        .map { kind ->
            RefChoice(kind.prefix, kind.prefix.removePrefix("@"), if (kind == PathRefKind.File) Lucide.File else Lucide.Folder, mention.start, mention.end, kind.prefix, kind)
        }
}

private const val MAX_REF_CHOICES = 8

/** How wide the desktop's file rail is. */
private val RAIL_WIDTH = 420.dp

/** The narrowest chat that docks a file in the rail: room for the rail and a conversation beside it. */
private val RAIL_MIN_PANE = 880.dp

/** How long typing in a path rests before the gateway is asked for the folder's entries. */
private const val PATH_COMPLETION_DELAY_MS = 150L

/**
 * The `@` list over a composer: who to mention, with faces, names and handles. Frosted over [hazeState]'s
 * content when there is one, else on a plain elevated surface.
 */
@Composable
internal fun MentionSuggestions(
    choices: List<MentionChoice>,
    hazeState: HazeState?,
    marked: Int = -1,
    onPick: (MentionChoice) -> Unit,
    /** The desktop's pointer marking the row it's on, so it and the keys share one highlight. */
    onMark: ((Int) -> Unit)? = null,
) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    val page = Theme[colors][background]
    val faces = LocalBotFaces.current
    val markedRow = remember { BringIntoViewRequester() }
    LaunchedEffect(marked, choices) { if (marked in choices.indices) runCatching { markedRow.bringIntoView() } }
    val frosted = remember(page) {
        HazeBlurStyle {
            blurEnabled(true)
            blurRadius(20.dp)
            backgroundColor(page)
        }
    }
    Column(
        Modifier
            .padding(start = 12.dp, end = 12.dp, top = 6.dp)
            .fillMaxWidth()
            .frostedPanel(
                shape,
                Theme[colors][surfaceElevated].copy(alpha = if (hazeState != null) 0.85f else 1f),
                Theme[colors][strokeStrong],
                if (hazeState != null) Modifier.hazeBlur(input = HazeInput.Sources(hazeState), style = frosted) else Modifier,
            )
            // As tall as the `/` list at most, so eight file references still leave the chat in sight.
            .heightIn(max = 280.dp)
            .verticalScrollWithBar()
            .padding(vertical = 6.dp),
    ) {
        choices.forEachIndexed { index, choice ->
            Row(
                Modifier
                    .fillMaxWidth()
                    // The one Enter takes, marked on the desktop, and kept in sight as Up and Down move it.
                    .then(if (index == marked) Modifier.background(Theme[colors][surface2]).bringIntoViewRequester(markedRow) else Modifier)
                    .marksOnHover(index, onMark)
                    .handCursor()
                    .clickable(
                        interactionSource = null,
                        indication = if (onMark != null) null else LocalIndication.current,
                        onClickLabel = stringResource(Res.string.chat_mention, choice.label),
                    ) { onPick(choice) }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (choice.bot != null) {
                    BotAvatar(choice.bot, faces.picture(choice.bot), size = 24.dp)
                } else {
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        UnstyledIcon(choice.icon ?: Lucide.Users, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(18.dp))
                    }
                }
                Text(choice.label, style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold), color = Theme[colors][textColor], maxLines = 1)
                Text("@${choice.handle}", style = Theme[typography][caption], color = Theme[colors][textTertiary], maxLines = 1, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** A tappable one-line header that opens to show more, as the reply's reasoning does. */
@Composable
internal fun Disclosure(
    icon: @Composable () -> Unit,
    label: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    opensPreview: Boolean = false,
    content: (@Composable () -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.clip(RoundedCornerShape(Theme[radii][radiusMedium])).handCursor().clickable(onClick = onToggle).padding(vertical = 4.dp, horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icon()
            Text(label, style = Theme[typography][bodySmall], color = Theme[colors][textSecondary], maxLines = 1, overflow = TextOverflow.Ellipsis)
            UnstyledIcon(
                when {
                    opensPreview -> Lucide.FileText
                    expanded -> Lucide.ChevronDown
                    else -> Lucide.ChevronRight
                },
                contentDescription = stringResource(when {
                    opensPreview -> Res.string.chat_show_details
                    expanded -> Res.string.chat_collapse
                    else -> Res.string.chat_expand
                }),
                tint = Theme[colors][textTertiary],
                modifier = Modifier.size(14.dp),
            )
        }
        if (expanded && content != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .border(1.dp, Theme[colors][stroke], RoundedCornerShape(Theme[radii][radiusMedium]))
                    .background(Theme[colors][surface], RoundedCornerShape(Theme[radii][radiusMedium]))
                    .padding(12.dp),
            ) { content() }
        }
    }
}

/** The reply's reasoning, folded; live progress is the dock's to show. Opened, it stays open when the activity is made again. */
@Composable
internal fun Reasoning(text: String, streaming: Boolean, messageKey: String? = null, onOpen: (() -> Unit)? = null) {
    if (onOpen != null) {
        Disclosure(
            icon = { UnstyledIcon(Lucide.Brain, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(16.dp)) },
            label = stringResource(Res.string.chat_usage_reasoning),
            expanded = false,
            onToggle = onOpen,
        ) { ReasoningBody(text, streaming) }
        return
    }
    val style = Theme[typography][bodySmall].copy(color = Theme[colors][textSecondary])
    val budget = LocalTranscriptInlineBudget.current
    val contentWidth = LocalTranscriptContentWidth.current
    val density = LocalDensity.current
    val obviouslyOverBudget = remember(text, budget, contentWidth, style.lineHeight, style.fontSize, density) {
        obviouslyExceedsInlineBudget(text, budget, contentWidth, style.lineHeight, style.fontSize, density)
    }
    AdaptiveTranscriptDisclosure(
        icon = { UnstyledIcon(Lucide.Brain, contentDescription = null, tint = Theme[colors][textTertiary], modifier = Modifier.size(16.dp)) },
        label = stringResource(Res.string.chat_usage_reasoning),
        disclosureKey = messageKey,
        obviouslyOverBudget = obviouslyOverBudget,
    ) {
        ReasoningBody(text, streaming)
    }
}

@Composable
internal fun ReasoningBody(text: String, streaming: Boolean) {
    PlatformCommentableSelection(onAction = null) {
        MarkdownText(text.trim(), streaming = streaming, textStyle = Theme[typography][bodySmall].copy(color = Theme[colors][textSecondary]))
    }
}

/** A tool's kind, as a small icon. */
internal fun toolIcon(name: String): ImageVector = when {
    name == "terminal" || name == "process" || name == "execute_code" -> Lucide.SquareTerminal
    name == "patch" || name == "write_file" -> Lucide.FileDiff
    name == "read_file" || name == "search_files" -> Lucide.FileText
    name.startsWith("web_") || name.startsWith("browser_") -> Lucide.Globe
    name == "image_generate" || name == "vision_analyze" -> Lucide.Image
    name == "memory" || name == "session_search" -> Lucide.Brain
    name == "todo" -> Lucide.ListTodo
    name == "delegate_task" -> Lucide.Users
    else -> Lucide.Wrench
}

/** The tool the running turn is in the middle of, if any. Its reply isn't always last: a queued prompt sits after it. */
private fun ChatState.runningTool(): ToolActivity? =
    (messages.lastOrNull { it is ChatMessage.Assistant && it.streaming } as? ChatMessage.Assistant)?.tools?.lastOrNull { it.running }

/** This turn's plan; one left over from an earlier turn isn't what's happening now. */
private fun ChatState.livePlan(): TodoList? = todos?.takeIf { todosLive }

/**
 * The one line that says what the agent is doing now, most specific first: waiting on the user, a tool
 * at work, the plan's step in hand, the gateway's status text, else thinking.
 */
@Composable
internal fun currentAction(state: ChatState): String = currentStep(state).let { step ->
    val title = step.teamProgress?.let { "${step.title.text()} · ${it.text()}" } ?: step.title.text()
    step.detail?.let { stringResource(Res.string.chat_detail_line, title, it) } ?: title
}

/**
 * What the agent is doing now, in words, and what it's doing it to (a path, a command) when a tool says.
 * [team] is how each subagent of the running delegation stands, in task order.
 */
internal data class LiveStep(val title: Words, val detail: String? = null, val team: List<SubagentStatus> = emptyList()) {
    /** "1 of 3 done", while subagents work; "finished" once any of those ended without succeeding. */
    val teamProgress: Words? get() = team.takeIf { it.isNotEmpty() }?.let { all ->
        val ended = all.filterNot { it.live }
        val res = if (ended.all { it == SubagentStatus.Done }) Res.string.chat_team_done else Res.string.chat_team_finished
        Words.Of(res, listOf(ended.size, all.size))
    }
}

/** [currentAction] in its two parts, for the live task card. */
internal fun currentStep(state: ChatState): LiveStep {
    if (state.needsAnswer) return LiveStep(Words.Of(Res.string.chat_screen_waiting))
    state.runningTool()?.let { tool ->
        if (tool.name == "delegate_task") {
            // The same rows the delegation's cards show, tasks not started yet included.
            val team = subagentRows(tool, state.subagents).map { it.status }
            if (team.isNotEmpty()) return LiveStep(tool.name.toolVerb(), team = team)
        }
        return LiveStep(tool.name.toolVerb(), tool.firstDetailLine())
    }
    state.livePlan()?.items?.firstOrNull { it.status == TodoStatus.InProgress }?.let { return LiveStep(Words.Said(it.content)) }
    state.status?.takeIf { it.isNotBlank() }?.let { status ->
        // A turn woken by another bot's reply arriving says so, not the runner's command line.
        return LiveStep(if (BOT_DELIVERY_STATUS.containsMatchIn(status)) Words.Of(Res.string.chat_step_reading_bot_reply) else Words.Said(status))
    }
    return LiveStep(state.thinkingFrame?.let { Words.Said(it) } ?: Words.Of(Res.string.chat_thinking))
}

/** What the tool is working on, in one line: its description, else what it was given when that's plain (a command, a query) rather than JSON. */
private fun ToolActivity.firstDetailLine(): String? =
    (detail?.takeIf { it.isNotBlank() } ?: input?.takeUnless { it.trimStart().let { s -> s.startsWith("{") || s.startsWith("[") } })
        ?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }

/** The step of a live plan in hand, counted from 1; null once nothing is left to do. */
internal fun planStep(plan: TodoList?): Int? = plan?.takeIf { it.total > 0 && it.active }?.let { minOf(it.done + 1, it.total) }

/**
 * The running turn, by its streaming reply's key, for timing it from when it opened here. A prompt's own
 * time won't do: a queued one is stamped when it was queued, and a turn started elsewhere may have none.
 */
internal fun runningTurnKey(state: ChatState): String? =
    if (!state.running) null else state.messages.lastOrNull { it is ChatMessage.Assistant && it.streaming }?.key

/** A finished step in a running reply, said in the past: "Ran" and the command, "Read" and the file. */
internal fun toolDone(tool: ToolActivity): LiveStep {
    val name = tool.name.replace('_', ' ')
    // The verb alone goes before the detail; without one, the verb says which tool did it.
    val (verb, verbWith) = when (tool.name) {
        "terminal", "shell", "bash", "execute_code" -> Res.string.chat_done_ran to Res.string.chat_done_ran_with
        "read_file", "file_read", "web_extract", "browser", "fetch" -> Res.string.chat_done_read to Res.string.chat_done_read_with
        "write_file", "patch", "edit_file" -> Res.string.chat_done_edited to Res.string.chat_done_edited_with
        "web_search", "search", "search_files", "session_search" -> Res.string.chat_done_searched to Res.string.chat_done_searched_with
        "delegate_task" -> Res.string.chat_done_delegated to Res.string.chat_done_delegated_with
        MESSAGE_AGENT_TOOL -> Res.string.chat_done_messaged to Res.string.chat_done_messaged_with
        else -> return LiveStep(Words.Of(Res.string.chat_done_used, listOf(name)), tool.firstDetailLine())
    }
    return tool.firstDetailLine()?.let { LiveStep(Words.Of(verb), it) } ?: LiveStep(Words.Of(verbWith, listOf(name)))
}

/** The status of a turn started by a bot-to-bot delivery finishing (tools/bot_mode_dm.py's runner). */
private val BOT_DELIVERY_STATUS = Regex("""Background Process Finished:.*(?:bot_mode_dm\.py|--run-delivery)""", RegexOption.IGNORE_CASE)

/** What a tool at work is doing, as core's [toolInProgress] says it, in the app's language. */
private fun String.toolVerb(): Words = when (this) {
    "terminal", "shell", "bash" -> Words.Of(Res.string.chat_step_running_command)
    "read_file", "file_read" -> Words.Of(Res.string.chat_step_reading_file)
    "write_file", "patch", "edit_file" -> Words.Of(Res.string.chat_step_editing_file)
    "web_search", "search" -> Words.Of(Res.string.chat_step_searching_web)
    "web_extract", "browser", "fetch" -> Words.Of(Res.string.chat_step_reading_page)
    "delegate_task" -> Words.Of(Res.string.chat_step_delegating)
    MESSAGE_AGENT_TOOL -> Words.Of(Res.string.chat_step_messaging_bot)
    else -> Words.Of(Res.string.chat_step_using, listOf(replace('_', ' ')))
}

/** A passing message, like where a file was saved. */
@Composable
private fun NoticeLine(text: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = Theme[typography][bodySmall],
            color = Theme[colors][textColor],
            modifier = Modifier
                .background(Theme[colors][surfaceElevated], RoundedCornerShape(Theme[radii][radiusMedium]))
                .border(1.dp, Theme[colors][strokeStrong], RoundedCornerShape(Theme[radii][radiusMedium]))
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/** A gateway notice, with its level's icon and color; × hides it. A timed one goes by itself (ChatSession). */
@Composable
private fun NoticeBanner(notice: GatewayNotice, onDismiss: (String) -> Unit) {
    val (icon, tint) = when (notice.level) {
        GatewayNotice.Level.Info -> Lucide.Info to Theme[colors][accentText]
        GatewayNotice.Level.Warning -> Lucide.TriangleAlert to Theme[colors][warning]
        GatewayNotice.Level.Error -> Lucide.CircleAlert to Theme[colors][danger]
        GatewayNotice.Level.Success -> Lucide.CircleCheck to Theme[colors][success]
    }
    Banner(notice.text, actionLabel = null, onAction = { onDismiss(notice.key) }, icon = icon, tint = tint)
}

@Composable
private fun Banner(message: String, actionLabel: String?, onAction: () -> Unit, icon: ImageVector? = null, tint: Color? = null) {
    Surface(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth()) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // A problem by default; [icon] says it's a state instead.
            UnstyledIcon(
                icon ?: Lucide.CircleAlert,
                contentDescription = null,
                tint = tint ?: if (icon == null) Theme[colors][danger] else Theme[colors][accentText],
                modifier = Modifier.size(16.dp),
            )
            Box(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                CopyableOnDesktop { Text(message, style = Theme[typography][bodySmall], color = Theme[colors][textColor]) }
            }
            if (actionLabel != null) {
                Button(actionLabel, onClick = onAction, variant = ButtonVariant.Ghost, size = ButtonSize.Small)
            } else {
                IconButton(Lucide.X, contentDescription = stringResource(Res.string.chat_dismiss), onClick = onAction)
            }
        }
    }
}

/**
 * The composer's editable field: UnstyledTextField and its TextInput, except that the text gets the field's
 * full width. TextInput's Box measured the text at its own width and put it at the start, so a Hebrew line in
 * an English UI sat on the left, and a Hebrew paragraph above an English one lined up with it. The body
 * style already resolves direction per paragraph; at full width each paragraph also goes to its own side.
 * Split out of [Composer] so a host test can measure it.
 */
@Composable
internal fun ComposerTextInput(
    state: TextFieldState,
    modifier: Modifier = Modifier,
    maxHeightInLines: Int = 8,
    onTextLayout: (Density.(getResult: () -> TextLayoutResult?) -> Unit)? = null,
    onSend: (() -> Unit)? = null,
    placeholder: @Composable () -> Unit,
) {
    BasicTextField(
        state = state,
        textStyle = Theme[typography][body].copy(color = Theme[colors][textColor]),
        cursorBrush = SolidColor(Theme[colors][accent]),
        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = maxHeightInLines),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        // A line break after `1. item` or `- item` starts the next item.
        inputTransformation = ContinueLists,
        onTextLayout = onTextLayout,
        modifier = modifier.commitComposingOnEnter(state, ContinueLists).sendOnHardwareCtrlEnter(state, onSend).semantics(mergeDescendants = true) {},
        decorator = { innerTextField ->
            Box(Modifier.fillMaxWidth().pointerHoverIcon(PointerIcon.Text, overrideDescendants = true).clipToBounds()) {
                if (state.text.isEmpty()) {
                    Box(Modifier.matchParentSize(), contentAlignment = Alignment.TopStart) { placeholder() }
                }
                // The text measures at the width it's given as a minimum; without this it shrinks to its widest line.
                Box(Modifier.fillMaxWidth(), propagateMinConstraints = true) { innerTextField() }
            }
        },
    )
}

/**
 * Desktop's composer stood up for a phone: a flat outlined box, the text on top; beneath it +, dictation
 * and voice chat, the model and thinking level as quiet text, and the round send button. While a task runs,
 * Stop is on the live task card above; a message typed mid-task gets a Send that steers, queues or stops and
 * sends as Settings says; holding it picks another way for that message.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Composer(
    hazeState: HazeState,
    reconnectingInBanner: Boolean,
    actions: ChatActions,
    placeholder: String,
    state: ChatState,
    picker: ModelPickerState,
    connected: Boolean,
    attachments: List<OutgoingAttachment>,
    dictation: DictationState,
    comments: List<PendingComment>,
    focusComment: Long?,
    onCommentFocused: () -> Unit,
    focus: FocusRequester,
    /** How near the end the reader is, which folds the composer to one line away from it. */
    fold: ComposerFold,
    hideKeyboard: () -> Unit,
    /** How many px shorter than open the composer stands right now. */
    onShrink: (Int) -> Unit,
    onOpenModels: () -> Unit,
    onAttach: () -> Unit,
    onDictate: () -> Unit,
    onVoiceChat: () -> Unit,
    /** A prompt is being edited: it can't go out mid-turn, as the gateway won't cut the chat while a task runs. */
    editing: Boolean,
    /** A queued prompt is being edited: Send changes it where it waits, so it goes mid-turn, with no Queue or Steer. */
    editingQueued: Boolean = false,
    imagePaste: Modifier,
    /** The desktop's keys in the field before its own: a paste that attaches, a suggestion picked. */
    onKey: (KeyEvent) -> Boolean = { false },
) {
    // Attachments or comments alone are sendable: the gateway gets Desktop's image prompt or the file references.
    val hasText = actions.composer.text.isNotBlank() || attachments.isNotEmpty() || comments.isNotEmpty()
    val runningSend by actions.runningSend.collectAsStateWithLifecycle()
    val shape = RoundedCornerShape(Theme[radii][radiusXLarge])
    val page = Theme[colors][background]
    val frosted = remember(page) {
        HazeBlurStyle {
            blurEnabled(true)
            blurRadius(20.dp)
            backgroundColor(page)
        }
    }
    var focused by remember { mutableStateOf(false) }
    // Up and Down through this chat's earlier prompts, from the desktop's keyboard.
    val recall = remember(state.storedSessionId) { PromptRecall() }
    ReleaseFocusWhenKeyboardPutAway(focused)
    // How open the composer stands, 1 open to 0 folded to a line. It tracks the scroll as it goes, and springs
    // across when a tap, the keyboard or a draft holds it open or lets go.
    val open = remember { Animatable(1f) }
    // Something being written keeps it open: worked out here, where the text is read anyway, not in ChatView,
    // which would then recompose on every keystroke.
    val busyNow by rememberUpdatedState(hasText || dictation.active)
    val range = with(LocalDensity.current) { FOLD_RANGE.toPx() }
    LaunchedEffect(fold, range) {
        snapshotFlow {
            val nearEnd = fold.nearEnd(range)
            // A desktop keeps it open: the window has the room, and its chat apps don't fold the box being typed in.
            nearEnd to if (isDesktop || fold.heldOpen || focused || busyNow) 1f else nearEnd
        }.collectLatest { (nearEnd, target) ->
            // At the end it's open anyway; scrolling up from there folds it again.
            if (nearEnd >= 1f) fold.heldOpen = false
            if (abs(target - open.value) > 0.2f) open.animateTo(target, spring(stiffness = Spring.StiffnessMediumLow)) else open.snapTo(target)
        }
    }
    // The open height while folded, so the dock can report how much it gave back.
    val openHeight = remember { IntArray(1) }
    DisposableEffect(Unit) { onDispose { onShrink(0) } }
    val edge = if (focused) Theme[colors][textTertiary] else Theme[colors][stroke]
    Layout(
        contents = listOf(
            {
                Column(
                    Modifier.padding(start = 4.dp, end = 6.dp, top = if (attachments.isEmpty() && comments.isEmpty()) 14.dp else 8.dp, bottom = 6.dp),
                ) {
                    if (comments.isNotEmpty()) {
                        CommentTray(comments, focusComment = focusComment, onFocused = onCommentFocused, onRemove = actions::removeComment)
                    }
                    if (attachments.isNotEmpty()) ComposerTray(attachments, onRemove = actions::removeAttachment)
                    ComposerTextInput(
                        state = actions.composer,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 28.dp).padding(horizontal = 12.dp).focusRequester(focus)
                            .onFocusChanged { fold.typing = it.hasFocus }
                            .then(imagePaste)
                            .then(
                                if (!enterSends) {
                                    Modifier
                                } else {
                                    Modifier.onPreviewKeyEvent { event ->
                                        onKey(event) ||
                                            onComposerKey(composerKey(event) ?: return@onPreviewKeyEvent false, actions, state, recall, connected, editing, attachments, comments, hideKeyboard)
                                    }
                                },
                            ),
                        maxHeightInLines = if (isDesktop) 14 else 8,
                        onSend = {
                            onComposerKey(ComposerKey.Send, actions, state, recall, connected, editing, attachments, comments, hideKeyboard)
                        },
                        placeholder = {
                            Text(
                                when {
                                    !connected && !reconnectingInBanner -> stringResource(Res.string.chat_composer_reconnecting)
                                    comments.isNotEmpty() -> stringResource(Res.string.chat_composer_anything_else)
                                    // Mid-task a message joins the running task, by Queue or Steer.
                                    state.running -> stringResource(Res.string.chat_composer_add_to_task)
                                    else -> placeholder
                                },
                                style = Theme[typography][body],
                                color = Theme[colors][textTertiary],
                            )
                        },
                    )
                    // The same test send() makes: with attachments, slash text goes out as a prompt, not a command.
                    val command = attachments.isEmpty() && SlashCommand.parse(actions.composer.text.toString().trim()) != null
                    // A steer can't carry files; send() queues those instead, so say that.
                    val runningMode = sendModeFor(running = true, picked = null, setting = runningSend, withAttachments = attachments.isNotEmpty())!!
                    val threadRunning = state.hasRunningReplyThread()
                    // Mid-turn, say what Send will do with the message.
                    if (state.running && editing) {
                        Text(
                            stringResource(Res.string.chat_composer_edit_waits),
                            style = Theme[typography][caption],
                            color = Theme[colors][textTertiary],
                            modifier = Modifier.padding(start = 12.dp, top = 10.dp),
                        )
                    } else if (state.running && hasText && command) {
                        CommandHint()
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        // The buttons are full 48dp targets, which already space their icons apart.
                    ) {
                        AttachButton(onClick = onAttach, enabled = attachments.size < OutgoingAttachment.MAX_COUNT)
                        // Queue and Steer need the room mid-task, so the model pill folds to its sparkle meanwhile.
                        val segments = state.running && hasText && !editing && !editingQueued && !command && !threadRunning
                        Box(Modifier.weight(1f).padding(start = 2.dp), contentAlignment = Alignment.CenterStart) {
                            ModelPill(state, picker, onClick = onOpenModels, compact = segments)
                        }
                        if (showMic(dictation)) Snug { DictationButton(dictation, onClick = onDictate, enabled = connected) }
                        // Voice chat waits for the task to end, so while one runs its place goes to the ways to send.
                        if (hasSpeechPlayback && !state.running) Snug { VoiceChatButton(onClick = onVoiceChat, enabled = connected && !dictation.active) }
                        // Stop is on the live task card above; a message typed meanwhile is queued or steers the task.
                        if (state.running && hasText && !editing && !editingQueued) {
                            if (command) {
                                // A command runs at once; there's nothing to choose.
                                Snug { SendButton(SendIcon.Send, onClick = { actions.send() }, enabled = connected) }
                            } else if (threadRunning) {
                                ComposerButton(
                                    RunningSend.Queue.icon,
                                    stringResource(RunningSend.Queue.summary),
                                    onClick = { actions.send(RunningSend.Queue) },
                                    enabled = connected,
                                )
                            } else {
                                RunningSendSegments(
                                    mode = runningMode,
                                    attachments = attachments.isNotEmpty(),
                                    enabled = connected,
                                    onSend = { actions.send(it, hideKeyboard) },
                                )
                            }
                        } else {
                            // While a task runs this only waits: nothing typed yet, or an edit, which goes once it ends.
                            // A queued prompt's edit goes at once: it changes the prompt where it waits.
                            Snug {
                                SendButton(SendIcon.Send, onClick = { actions.send(hideKeyboard = hideKeyboard) }, enabled = connected && hasText && (!state.running || editingQueued))
                            }
                        }
                    }
                }
            },
            {
                FoldedComposer(
                    placeholder = when {
                        !connected && !reconnectingInBanner -> stringResource(Res.string.chat_composer_reconnecting)
                        state.running -> stringResource(Res.string.chat_composer_add_to_task)
                        else -> placeholder
                    },
                    state = state,
                    connected = connected,
                    dictation = dictation,
                    canAttach = attachments.size < OutgoingAttachment.MAX_COUNT,
                    onOpen = {
                        // Tapping the line means writing: open, and the field (laid out all along) takes focus.
                        fold.heldOpen = true
                        focus.requestFocus()
                    },
                    onAttach = onAttach,
                    onDictate = onDictate,
                    onVoiceChat = onVoiceChat,
                )
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp)
            .onSizeChanged { onShrink((openHeight[0] - it.height).coerceAtLeast(0)) }
            // The dock floats over the chat on a soft shadow.
            .dropShadow(shape, DockShadow)
            // Nearly solid: the conversation beneath only just shows through, blurred.
            .frostedPanel(shape, Theme[colors][surface].copy(alpha = 0.92f), edge, Modifier.hazeBlur(input = HazeInput.Sources(hazeState), style = frosted))
            .onFocusChanged { focused = it.hasFocus },
    ) { (openMeasurables, lineMeasurables), constraints ->
        val loose = constraints.copy(minHeight = 0)
        val full = openMeasurables.first().measure(loose)
        val line = lineMeasurables.first().measure(loose)
        openHeight[0] = full.height
        val progress = open.value
        val height = (line.height + (full.height - line.height) * progress).roundToInt()
        // Both sit on the bottom edge, so + stays put while the field folds away above it. One fades out before
        // the other fades in, so their buttons never show on top of each other.
        layout(constraints.maxWidth, height) {
            full.placeWithLayer(0, height - full.height) { alpha = ((progress - 0.5f) / 0.5f).coerceIn(0f, 1f) }
            // On top, taking the taps, until the composer is half open.
            if (progress < 0.5f) line.placeWithLayer(0, height - line.height) { alpha = (1f - progress / 0.4f).coerceIn(0f, 1f) }
        }
    }
}

/**
 * Runs a [ComposerKey]; false leaves the key to the field (Up and Down with nothing to bring back move the cursor).
 * Enter never starts a line on the desktop, even when there's nothing it may send.
 */
private fun onComposerKey(
    key: ComposerKey,
    actions: ChatActions,
    state: ChatState,
    recall: PromptRecall,
    connected: Boolean,
    editing: Boolean,
    attachments: List<OutgoingAttachment>,
    comments: List<PendingComment>,
    hideKeyboard: () -> Unit,
): Boolean {
    val text = actions.composer.text.toString()
    val prompts = { state.messages.filterIsInstance<ChatMessage.User>().filterNot { it.hidden }.map { it.text }.filter { it.isNotBlank() } }
    when (key) {
        ComposerKey.Send, ComposerKey.Queue -> {
            val sendable = text.isNotBlank() || attachments.isNotEmpty() || comments.isNotEmpty()
            // An edit goes once the reply finishes, as the disabled Send says.
            if (!sendable || !connected || (state.running && editing)) return true
            val command = attachments.isEmpty() && SlashCommand.parse(text.trim()) != null
            actions.send(if (key == ComposerKey.Queue && state.running && !command) RunningSend.Queue else null, hideKeyboard)
            recall.reset()
        }
        ComposerKey.Older -> actions.composer.setTextAndPlaceCursorAtEnd(recall.older(text, prompts()) ?: return false)
        ComposerKey.Newer -> actions.composer.setTextAndPlaceCursorAtEnd(recall.newer(text, prompts()) ?: return false)
    }
    return true
}

/**
 * The composer folded to one line while reading back, as ChatGPT does: + on the left, the placeholder to tap
 * and start writing, dictation, and voice chat. The model and the field
 * come back with the rest when it opens.
 */
@Composable
private fun FoldedComposer(
    placeholder: String,
    state: ChatState,
    connected: Boolean,
    dictation: DictationState,
    canAttach: Boolean,
    onOpen: () -> Unit,
    onAttach: () -> Unit,
    onDictate: () -> Unit,
    onVoiceChat: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AttachButton(onClick = onAttach, enabled = canAttach)
        val writeLabel = stringResource(Res.string.chat_write_message)
        UnstyledButton(
            onClick = onOpen,
            modifier = Modifier.weight(1f).heightIn(min = MinTouchTarget).handCursor().semantics { contentDescription = writeLabel },
            indication = null,
        ) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
                Text(
                    placeholder,
                    style = Theme[typography][body],
                    color = Theme[colors][textTertiary],
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (showMic(dictation)) Snug { DictationButton(dictation, onClick = onDictate, enabled = connected) }
        // Stop is on the live task card above, so this stays voice chat, which waits for the task to end.
        if (hasSpeechPlayback) Snug { VoiceChatButton(onClick = onVoiceChat, enabled = connected && !dictation.active && !state.running) }
    }
}

/** The mic shows with the Dictation setting on, and while a dictation still runs, so it can be finished. */
@Composable
private fun showMic(dictation: DictationState): Boolean = hasVoice && LocalAppSettings.current.dictation || dictation.active

/** Says that a command typed while a task runs goes at once, not into the task. */
@Composable
private fun CommandHint() {
    Text(
        stringResource(Res.string.chat_commands_run_now),
        style = Theme[typography][caption],
        color = Theme[colors][textTertiary],
        modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 10.dp),
    )
}

/** The two ways a message typed mid-task is shown to go: Queue, and Steer or, when that's the setting, Stop & send. */
internal fun runningSegments(mode: RunningSend): List<RunningSend> =
    listOf(RunningSend.Queue, if (mode == RunningSend.StopAndSend) RunningSend.StopAndSend else RunningSend.Steer)

/**
 * Send while a task runs, as a segmented pill: each half sends the message its way, and the one [mode] picks
 * (the setting) is filled. A steer can't carry files, so with [attachments] it's off. Holding either half
 * offers the way that isn't shown.
 */
@Composable
internal fun RunningSendSegments(
    mode: RunningSend,
    attachments: Boolean,
    enabled: Boolean,
    allowStopAndSend: Boolean = true,
    onSend: (RunningSend) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    var menuOpen by remember { mutableStateOf(false) }
    val shown = runningSegments(mode)
    val others = if (!allowStopAndSend) emptyList() else RunningSend.entries.filter { it !in shown && !(it == RunningSend.Steer && attachments) }
    // Read for every mode up front: the semantics below are set outside composition.
    val labels = RunningSend.entries.associateWith { stringResource(it.label) }
    val summaries = RunningSend.entries.associateWith { stringResource(it.summary) }
    val sendLabel = stringResource(Res.string.chat_send)
    val otherWaysLabel = stringResource(Res.string.chat_send_other_ways)
    val noFilesState = stringResource(Res.string.chat_send_no_files)
    DropdownMenu(
        expanded = menuOpen,
        onExpandedChange = { menuOpen = it },
        // The composer sits at the bottom of the screen; the choices open upward, over the chat.
        above = true,
        items = {
            others.forEach { choice ->
                MenuAction(labels.getValue(choice), choice.icon, onClick = {
                    menuOpen = false
                    onSend(choice)
                })
            }
        },
    ) {
        // The pill is drawn 38dp tall behind the halves; each half takes taps over the full touch height.
        val track = Theme[colors][surface3]
        Row(
            Modifier
                .heightIn(min = MinTouchTarget)
                .height(IntrinsicSize.Min)
                .alpha(if (enabled) 1f else 0.45f)
                .drawBehind {
                    // Grows with large text so the filled half stays inside it.
                    val h = maxOf(38.dp.toPx(), size.height - 10.dp.toPx())
                    drawRoundRect(track, topLeft = Offset(0f, (size.height - h) / 2), size = Size(size.width, h), cornerRadius = CornerRadius(h / 2))
                }
                .padding(horizontal = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            shown.forEach { way ->
                val on = way == mode
                val usable = enabled && !(way == RunningSend.Steer && attachments)
                val tint = Theme[colors][if (on) onUserBubble else textTertiary]
                val interaction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .fillMaxHeight()
                        .handCursor(usable)
                        .combinedClickable(
                            enabled = usable,
                            onClick = { onSend(way) },
                            onLongClick = if (others.isEmpty()) null else {
                                {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    menuOpen = true
                                }
                            },
                            onClickLabel = sendLabel,
                            onLongClickLabel = otherWaysLabel,
                            interactionSource = interaction,
                            indication = null,
                        )
                        // A mouse finds the other ways with a right-click, as it can't feel a long press.
                        .then(if (isDesktop && others.isNotEmpty()) Modifier.onSecondaryPress { menuOpen = true } else Modifier)
                        .semantics {
                            contentDescription = "${labels.getValue(way)}: ${summaries.getValue(way)}"
                            role = Role.Button
                            // The filled half is the setting's way; a steer can't carry files.
                            selected = on
                            if (enabled && !usable) stateDescription = noFilesState
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier
                            .clearAndSetSemantics {}
                            .alpha(if (usable || !enabled) 1f else 0.45f)
                            .heightIn(min = 32.dp)
                            .clip(CircleShape)
                            .then(if (on) Modifier.background(Theme[colors][userBubble], CircleShape) else Modifier)
                            .indication(interaction, rememberHoverIndication(tint))
                            .padding(horizontal = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        UnstyledIcon(way.icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
                        Text(
                            labels.getValue(way),
                            style = Theme[typography][label].copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
                            color = tint,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** The dock's shadow: soft and wide, a little below it, so it floats over the chat. */
internal val DockShadow =Shadow(radius = 24.dp, color = Color.Black.copy(alpha = 0.18f), offset = DpOffset(0.dp, 8.dp))

/** The composer's +. */
@Composable
private fun AttachButton(onClick: () -> Unit, enabled: Boolean) =
    DiscButton(Lucide.Plus, contentDescription = stringResource(Res.string.chat_add_files), onClick = onClick, enabled = enabled, iconSize = 20.dp)

/** Voice chat, on a disc like + and Send so the row reads as three round buttons and the mic. */
@Composable
private fun VoiceChatButton(onClick: () -> Unit, enabled: Boolean) =
    DiscButton(Lucide.AudioLines, contentDescription = stringResource(Res.string.chat_start_voice), onClick = onClick, enabled = enabled, iconSize = 19.dp)

/** A composer button drawn as a 36dp disc, with the full touch target around it. */
@Composable
private fun DiscButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit, enabled: Boolean, iconSize: Dp) {
    val tint = if (enabled) Theme[colors][textSecondary] else Theme[colors][textTertiary].copy(alpha = 0.5f)
    DiscTarget(onClick = onClick, enabled = enabled, tint = tint, label = contentDescription) {
        UnstyledIcon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(iconSize))
    }
}

/** A grey disc in the full touch target; a press shows on the disc itself, as on Send. [disc] draws over its fill. */
@Composable
private fun DiscTarget(
    onClick: () -> Unit,
    enabled: Boolean,
    tint: Color,
    /** Said on hover on the desktop, as the bar's buttons do. */
    label: String,
    disc: Modifier = Modifier,
    content: @Composable () -> Unit,
) = Tooltip(label) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(MinTouchTarget)
            .handCursor(enabled)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(ComposerDisc)
                .background(Theme[colors][surface3], CircleShape)
                .then(disc)
                .clip(CircleShape)
                .indication(interaction, rememberHoverIndication(tint)),
            contentAlignment = Alignment.Center,
        ) { content() }
    }
}

/**
 * The size the composer's round buttons are drawn at: +, the mic, voice chat and Send. Smaller on the desktop, in
 * its smaller touch target, so the discs keep a gap between them.
 */
private val ComposerDisc: Dp get() = if (isDesktop) 30.dp else 36.dp

/**
 * Sets a round button [SNUG_TRIM] narrower on each side, so neighbouring discs sit 8dp apart instead of 12dp;
 * each still takes taps over its full touch target, which only overlap at their edges.
 */
@Composable
private fun Snug(button: @Composable () -> Unit) {
    Layout(button) { measurables, constraints ->
        val placeable = measurables.first().measure(constraints)
        // The desktop's targets are already tight around their discs.
        val trim = if (isDesktop) 0 else SNUG_TRIM.roundToPx()
        // In a window too narrow for the button at all, there's nothing to trim.
        layout((placeable.width - 2 * trim).coerceAtLeast(0), placeable.height) { placeable.place(-trim, 0) }
    }
}

private val SNUG_TRIM = 2.dp

/** A round button for another composer, like the assistant's lasso, on the same disc as the chat's. */
@Composable
internal fun ComposerButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit, enabled: Boolean) =
    DiscButton(icon, contentDescription = contentDescription, onClick = onClick, enabled = enabled, iconSize = 19.dp)

internal enum class SendIcon { Send, Stop }

/**
 * The round send: an accent disc that glows when there's something to send, a quiet grey one otherwise.
 * The disc is drawn at [ComposerDisc], like +; the button around it takes taps over the full [MinTouchTarget].
 */
@Composable
internal fun SendButton(icon: SendIcon, onClick: () -> Unit, enabled: Boolean) {
    val (fill, tint) = sendColors(enabled)
    val interaction = remember { MutableInteractionSource() }
    // With its key on the desktop, where Enter sends and Esc stops.
    Tooltip(
        stringResource(
            when (icon) {
                SendIcon.Send -> Res.string.chat_send_tooltip
                SendIcon.Stop -> Res.string.chat_stop_task_tooltip
            },
        ),
    ) {
    Box(
        Modifier
            .size(MinTouchTarget)
            .handCursor(enabled)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SendDisc(fill, tint, glow = enabled, interaction) {
            UnstyledIcon(
                when (icon) {
                    SendIcon.Send -> Lucide.ArrowUp
                    SendIcon.Stop -> Lucide.Square
                },
                contentDescription = stringResource(
                    when (icon) {
                        SendIcon.Send -> Res.string.chat_send
                        SendIcon.Stop -> Res.string.chat_stop_task
                    },
                ),
                tint = tint,
                modifier = Modifier.size(if (icon == SendIcon.Stop) 15.dp else 19.dp),
            )
        }
    }
    }
}

/** Send's disc and icon colors: the accent when it can send, a quiet grey when it can't. */
@Composable
private fun sendColors(enabled: Boolean): Pair<Color, Color> =
    if (enabled) Theme[colors][accent] to Theme[colors][onAccent] else Theme[colors][surface3] to Theme[colors][textMuted]

/** Send's disc, which glows in its own color when it can send; a press on the button around it shows on the disc. */
@Composable
private fun SendDisc(fill: Color, tint: Color, glow: Boolean, interaction: MutableInteractionSource, content: @Composable () -> Unit) {
    Box(
        Modifier
            .size(ComposerDisc)
            // Tighter than the bubble's glow: Send sits near the dock's edge, which would cut a wider one off.
            .then(if (glow) Modifier.glow(CircleShape, Shadow(radius = 10.dp, color = fill.copy(alpha = 0.45f), offset = DpOffset(0.dp, 3.dp))) else Modifier)
            .background(fill, CircleShape)
            .clip(CircleShape)
            .indication(interaction, rememberHoverIndication(tint)),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** The composer's microphone: tap to dictate, tap again to finish; the ring follows your voice. */
@Composable
internal fun DictationButton(state: DictationState, onClick: () -> Unit, enabled: Boolean) {
    if (state.transcribing) {
        // The spinner sits on the mic's disc while the words are written down.
        Box(Modifier.size(MinTouchTarget), contentAlignment = Alignment.Center) {
            Box(Modifier.size(ComposerDisc).background(Theme[colors][surface3], CircleShape), contentAlignment = Alignment.Center) {
                Spinner(Modifier.size(16.dp))
            }
        }
        return
    }
    val recording = state.recording
    val tint = when {
        recording -> Theme[colors][danger]
        enabled -> Theme[colors][textSecondary]
        else -> Theme[colors][textTertiary].copy(alpha = 0.5f)
    }
    DiscTarget(
        onClick = onClick,
        enabled = enabled,
        tint = tint,
        label = stringResource(if (recording) Res.string.chat_finish_dictating else Res.string.chat_dictate),
        disc = if (recording) Modifier.border(2.dp, tint.copy(alpha = 0.25f + 0.75f * state.level), CircleShape) else Modifier,
    ) {
        UnstyledIcon(
            if (recording) Lucide.Square else Lucide.Mic,
            contentDescription = stringResource(if (recording) Res.string.chat_finish_dictating else Res.string.chat_dictate),
            tint = tint,
            modifier = Modifier.size(if (recording) 15.dp else 19.dp),
        )
    }
}

private class ResultSession(
    private val chat: ChatSession,
    private val scope: CoroutineScope,
    private val lifecycle: Lifecycle,
    val dismissed: MutableSet<PluginResultRef>,
) {
    inner class Entry(tool: ToolActivity) {
        val rows = mutableStateListOf<Any>()
        val gallery = ReplyImageGalleryState()
        var snapshot by mutableStateOf<PluginResult?>(null)
        val observation = scope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                chat.pluginResults(tool).collect { snapshot = it }
            }
        }
    }

    val visible = mutableStateMapOf<PluginResultRef, Entry>()

    fun attach(ref: PluginResultRef, tool: ToolActivity, row: Any) {
        visible.getOrPut(ref) { Entry(tool) }.rows.add(row)
    }

    fun detach(ref: PluginResultRef, row: Any) {
        val entry = visible[ref] ?: return
        entry.rows.remove(row)
        if (entry.rows.isNotEmpty()) return
        // A history replacement can dispose the live row before attaching its successor.
        scope.launch {
            yield()
            if (entry.rows.isEmpty() && visible[ref] === entry) {
                visible.remove(ref)
                entry.observation.cancel()
            }
        }
    }
}

private val LocalResultSession = staticCompositionLocalOf<ResultSession?> { null }

/** Where the composer's model pill is in the window, for the desktop's model picker to open over. */
private val LocalModelPillBounds = staticCompositionLocalOf<MutableState<Rect?>?> { null }

/** "✦ Opus 5.5 | Medium ⌄" in a pill, the model and thinking level; opens the model sheet. */
@Composable
private fun ModelPill(
    state: ChatState,
    picker: ModelPickerState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Just the sparkle in a disc, when the row needs the room. */
    compact: Boolean = false,
) {
    val selection = ModelSelection.of(state, picker.catalog)
    val model = selection.model ?: return
    val effort = state.effort(selection.option)
    val fast = state.fastShown(selection.option)
    val name = displayModelName(model)
    val interaction = remember { MutableInteractionSource() }
    val bounds = LocalModelPillBounds.current
    // Gone (no model, a question in the composer's place), the picker opens centred rather than over where it was.
    if (bounds != null) DisposableEffect(bounds) { onDispose { bounds.value = null } }
    val effortName = effort?.let { effortLabel(it) }
    val changeModel = stringResource(Res.string.chat_change_model)
    val spoken = stringResource(
        Res.string.chat_model_pill_spoken,
        listOfNotNull(name, effortName, stringResource(Res.string.chat_model_fast_spoken).takeIf { fast }).joinToString(", "),
        changeModel,
    )
    // Drawn 36dp tall; the full touch height around it takes the tap.
    Tooltip("$changeModel (${keysLabel("Ctrl+Shift+M")})", modifier) { Box(
        Modifier
            .then(if (bounds != null) Modifier.onGloballyPositioned { bounds.value = it.boundsInWindow() } else Modifier)
            .heightIn(min = MinTouchTarget)
            .handCursor()
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = spoken
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier
                .clearAndSetSemantics {}
                // As tall as the discs beside it.
                .heightIn(min = ComposerDisc)
                .then(if (compact) Modifier.widthIn(min = ComposerDisc) else Modifier)
                .clip(CircleShape)
                .background(Theme[colors][surface3], CircleShape)
                .indication(interaction, rememberHoverIndication(Theme[colors][textSecondary]))
                .padding(horizontal = if (compact) 0.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            // Fast mode takes the sparkle's place.
            UnstyledIcon(
                if (fast) Lucide.Zap else Lucide.Sparkles,
                contentDescription = null,
                tint = Theme[colors][if (fast) warning else accentText],
                modifier = Modifier.size(if (compact) 16.dp else 13.dp),
            )
            if (compact) return@Row
            Text(
                name,
                style = Theme[typography][caption],
                color = Theme[colors][textSecondary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (effort != null) {
                Text("|", style = Theme[typography][caption], color = Theme[colors][textMuted])
                Text(effortName.orEmpty(), style = Theme[typography][caption], color = Theme[colors][textTertiary], maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            UnstyledIcon(Lucide.ChevronDown, contentDescription = null, tint = Theme[colors][textMuted], modifier = Modifier.size(12.dp))
        }
    } }
}

/**
 * Lays the element out [end] and [top] smaller, drawn up and past its end by as much: empty padding inside
 * it stops pushing it away from the edge, while it still takes taps over its whole size.
 */
private fun Modifier.trimEndTop(end: Dp, top: Dp) = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val dy = top.roundToPx()
    val size = trimmedSize(placeable.width, placeable.height, end.roundToPx(), dy)
    layout(size.width, size.height) { placeable.placeRelative(0, -dy) }
}

/** What [trimEndTop] leaves of a [width] by [height] element, never below nothing: the largest text can squeeze one narrower than its trim. */
internal fun trimmedSize(width: Int, height: Int, end: Int, top: Int): IntSize =
    IntSize((width - end).coerceAtLeast(0), (height - top).coerceAtLeast(0))
