package dev.hermeskotlin.ui.assistant

import dev.hermeskotlin.ui.ReleaseFocusWhenKeyboardPutAway
import dev.hermeskotlin.ui.hideKeyboardOnSend
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.LassoSelect
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Maximize2
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.ScanText
import com.composables.icons.lucide.X
import com.composeunstyled.Text
import com.composeunstyled.TextInput
import com.composeunstyled.UnstyledIcon
import com.composeunstyled.UnstyledTextField
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.InputRequest
import dev.hermeskotlin.core.chat.InstallState
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.ThemeMode
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalAccentPalette
import dev.hermeskotlin.designsystem.PureBlack
import dev.hermeskotlin.designsystem.accent
import dev.hermeskotlin.designsystem.accentSoft
import dev.hermeskotlin.designsystem.accentText
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.body
import dev.hermeskotlin.designsystem.bodySmall
import dev.hermeskotlin.designsystem.caption
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.designsystem.components.ButtonSize
import dev.hermeskotlin.designsystem.components.ButtonVariant
import dev.hermeskotlin.designsystem.components.IconButton
import dev.hermeskotlin.designsystem.components.LocalCodeWrap
import dev.hermeskotlin.designsystem.components.LocalGlow
import dev.hermeskotlin.designsystem.components.glow
import dev.hermeskotlin.designsystem.components.MarkdownText
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.halo
import dev.hermeskotlin.designsystem.danger
import dev.hermeskotlin.designsystem.hermesTheme
import dev.hermeskotlin.designsystem.label
import dev.hermeskotlin.designsystem.onUserBubble
import dev.hermeskotlin.designsystem.radii
import dev.hermeskotlin.designsystem.radiusLarge
import dev.hermeskotlin.designsystem.radiusMedium
import dev.hermeskotlin.designsystem.radiusXLarge
import dev.hermeskotlin.designsystem.stroke
import dev.hermeskotlin.designsystem.surface
import dev.hermeskotlin.designsystem.surface2
import dev.hermeskotlin.designsystem.text as textColor
import dev.hermeskotlin.designsystem.textSecondary
import dev.hermeskotlin.designsystem.textTertiary
import dev.hermeskotlin.designsystem.typography
import dev.hermeskotlin.designsystem.userBubble
import dev.hermeskotlin.ui.LocalAppSettings
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource
import dev.hermeskotlin.ui.chat.AppMark
import dev.hermeskotlin.ui.chat.BarButton
import dev.hermeskotlin.ui.chat.BarStatus
import dev.hermeskotlin.ui.chat.ComposerButton
import dev.hermeskotlin.ui.chat.ContinueLists
import dev.hermeskotlin.designsystem.components.commitComposingOnEnter
import dev.hermeskotlin.ui.chat.DictationButton
import dev.hermeskotlin.ui.chat.DockShadow
import dev.hermeskotlin.ui.chat.InputRequestPanel
import dev.hermeskotlin.ui.KeepScreenOn
import dev.hermeskotlin.ui.chat.ProvideReplySpeaker
import dev.hermeskotlin.ui.chat.ReplyHeader
import dev.hermeskotlin.ui.chat.SendButton
import dev.hermeskotlin.ui.chat.SendIcon
import dev.hermeskotlin.ui.chat.SentAttachments
import dev.hermeskotlin.ui.chat.StatusLine
import dev.hermeskotlin.ui.chat.StatusTone
import dev.hermeskotlin.ui.chat.bubbleGlow
import dev.hermeskotlin.ui.chat.chatStatus
import dev.hermeskotlin.ui.chat.connectionLabel
import dev.hermeskotlin.ui.chat.currentAction
import dev.hermeskotlin.ui.chat.rememberImageBitmap
import dev.hermeskotlin.ui.chat.userBubbleShape
import dev.hermeskotlin.ui.components.ProvideAppWords
import dev.hermeskotlin.ui.voice.DictationState
import dev.hermeskotlin.ui.voice.briefError
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import org.koin.compose.koinInject

/**
 * The assistant panel, drawn over whatever app was in front: a card at the bottom with the chat so far,
 * the screen it will ask about, and a composer. Tapping above the card closes it, as with any assistant.
 * Themed like the app, since it is Herald, whatever the app behind looks like.
 */
@Composable
fun AssistantPanel(
    model: AssistantPanelModel,
    /** Whether the app may record; without it the microphone asks first ([onAllowMicrophone]). */
    microphoneAllowed: Boolean,
    onOpenHerald: (storedSessionId: String?) -> Unit,
    onAllowMicrophone: () -> Unit,
    /** The system's assistant settings, where the screen is shared with the assistant or not. */
    onOpenScreenSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val settings = koinInject<SettingsStore>().settings.collectAsState().value ?: return
    val dark = when (settings.theme) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    val scheme = when {
        !dark -> ColorScheme.Light
        settings.pureBlack -> PureBlack
        else -> ColorScheme.Dark
    }
    val density = LocalDensity.current
    val palette = AccentPalette.named(settings.accent)
    hermesTheme(palette, settings.fontFamily)(scheme) {
        CompositionLocalProvider(
            LocalAccentPalette provides palette,
            LocalAppSettings provides settings,
            LocalCodeWrap provides settings.wrapCode,
            LocalGlow provides settings.glow,
            LocalDensity provides Density(density.density, density.fontScale * settings.textSize.scale),
        ) {
            ProvideAppWords { Panel(model, microphoneAllowed, onOpenHerald, onAllowMicrophone, onOpenScreenSettings, onClose) }
        }
    }
}

/** The panel inside the app's theme: the backdrop, and the card or the circle to search. */
@Composable
private fun Panel(
    model: AssistantPanelModel,
    microphoneAllowed: Boolean,
    onOpenHerald: (storedSessionId: String?) -> Unit,
    onAllowMicrophone: () -> Unit,
    onOpenScreenSettings: () -> Unit,
    onClose: () -> Unit,
) {
    AssistantBackdrop(onClose) {
        val circling by model.circling.collectAsState()
        if (circling) {
            val screen by model.screen.collectAsState()
            CircleOverlay(screen, onCircled = model::circled, onCancel = model::cancelCircling)
            MessengerEdge(model, Modifier.fillMaxSize())
        } else {
            MessengerEdge(model, Modifier.fillMaxSize())
            Card(model, microphoneAllowed, onOpenHerald, onAllowMicrophone, onOpenScreenSettings, onClose)
        }
    }
}

/** The dimmed screen behind the card, which closes the panel when tapped. */
@Composable
internal fun AssistantBackdrop(onClose: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.18f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose),
        contentAlignment = Alignment.BottomCenter,
    ) { content() }
}

/** What the card shows, read off [AssistantPanelModel]; previews draw it from samples. */
internal data class AssistantCardState(
    val phase: AssistantPhase,
    val chat: ChatState = ChatState(),
    val connected: Boolean = false,
    /** What the status line says while the link is down. */
    val linkLabel: String = "",
    val screen: ScreenCapture = ScreenCapture(),
    val includeScreen: Boolean = false,
    val circled: ScreenContext? = null,
    val dictation: DictationState = DictationState(),
    val shows: Int = 0,
)

/**
 * Over the lock screen, Android puts the screen out five seconds after the key press, and the panel with it: what was
 * being said is lost. The screen stays on while the panel listens, and when the panel is ready on its chat's gateway:
 * while a question is on its way ([sending], which covers the wait for a picture and for the gateway to take the
 * prompt), and while the answer is being written. It goes back to the normal timeout while the turn waits on the
 * person (an approval, a question, or a connection request), and when the connection is gone or on another gateway,
 * which can leave a turn marked running.
 */
internal fun holdsScreen(
    phase: AssistantPhase,
    listening: Boolean,
    sending: Boolean,
    chat: ChatState,
    sessionGateway: GatewayUrl?,
    connection: ConnectionState,
): Boolean =
    listening || phase == AssistantPhase.Ready &&
        sessionGateway != null &&
        connection is ConnectionState.Connected &&
        connection.gateway == sessionGateway &&
        (sending || chat.running && !chat.waitingOnPerson())

private fun ChatState.waitingOnPerson(): Boolean =
    inputRequests.isNotEmpty() || connectionRequest?.let { request ->
        request.sending == null &&
            request.installs.none { it.state == InstallState.Installing } &&
            request.installs.any { it.state == InstallState.Pending || it.state == InstallState.Failed || it.browser != null }
    } == true

/** What the card does: [AssistantPanelModel]'s calls, or nothing in a preview. */
internal interface AssistantActions {
    val composer: TextFieldState
    fun send(hideKeyboard: () -> Unit)
    fun stop()
    fun answer(request: InputRequest, result: JsonObject)
    fun claimListening(show: Int): Boolean
    fun toggleDictation(hideKeyboard: () -> Unit)
    fun setIncludeScreen(include: Boolean)
    fun startCircling()
    fun dropCircled()
}

@Composable
private fun Card(
    model: AssistantPanelModel,
    microphoneAllowed: Boolean,
    onOpenHerald: (String?) -> Unit,
    onAllowMicrophone: () -> Unit,
    onOpenScreenSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val phase by model.phase.collectAsState()
    val session by model.session.collectAsState()
    val chat by (session?.state ?: remember { emptyFlow() }).collectAsState(ChatState())
    val connection by model.connectionState.collectAsState()
    val screen by model.screen.collectAsState()
    val includeScreen by model.includeScreen.collectAsState()
    val circled by model.circledPart.collectAsState()
    val dictation by model.voice.dictation.collectAsState()
    val shows by model.shows.collectAsState()
    val speaker by model.speaker.collectAsState()
    val sending by model.sending.collectAsState()
    KeepScreenOn(holdsScreen(phase, dictation.active, sending > 0, chat, session?.gateway, connection))

    val actions = remember(model) {
        object : AssistantActions {
            override val composer get() = model.composer
            override fun send(hideKeyboard: () -> Unit) = model.send(hideKeyboard)
            override fun stop() = model.stop()
            override fun answer(request: InputRequest, result: JsonObject) = model.answer(request, result)
            override fun claimListening(show: Int) = model.claimListening(show)
            override fun toggleDictation(hideKeyboard: () -> Unit) = model.toggleDictation(hideKeyboard)
            override fun setIncludeScreen(include: Boolean) = model.setIncludeScreen(include)
            override fun startCircling() = model.startCircling()
            override fun dropCircled() = model.dropCircled()
        }
    }
    // The bot answering, named above its replies; null leaves them to the mark and "Hermes".
    ProvideReplySpeaker(speaker) {
        AssistantCard(
            state = AssistantCardState(
                phase, chat, connection is ConnectionState.Connected, connectionLabel(connection), screen, includeScreen, circled, dictation, shows,
            ),
            actions = actions,
            microphoneAllowed = microphoneAllowed,
            onOpenHerald = { onOpenHerald(model.storedSessionId()) },
            onSignIn = { onOpenHerald(null) },
            onAllowMicrophone = onAllowMicrophone,
            onOpenScreenSettings = onOpenScreenSettings,
            onClose = onClose,
        )
    }
}

/**
 * The card itself, a small chat page: the app's halo on its background, the chat's top bar with its status
 * line, replies under the Hermes header, and the chat's composer floating at the bottom.
 */
@Composable
internal fun AssistantCard(
    state: AssistantCardState,
    actions: AssistantActions,
    microphoneAllowed: Boolean,
    onOpenHerald: () -> Unit,
    onSignIn: () -> Unit,
    onAllowMicrophone: () -> Unit,
    onOpenScreenSettings: () -> Unit,
    onClose: () -> Unit,
) {
    // Rounded as the composer is, the app's largest radius.
    val shape = RoundedCornerShape(topStart = Theme[radii][radiusXLarge], topEnd = Theme[radii][radiusXLarge])
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val maxCard = maxHeight * 0.75f
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxCard)
                .clip(shape)
                .background(Theme[colors][background], shape)
                .halo()
                .border(1.dp, Theme[colors][stroke], shape)
                // The card itself doesn't close the panel.
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .windowInsetsPadding(WindowInsets.navigationBars)
                .imePadding()
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
        ) {
            val connected = state.connected
            Header(
                status = when (state.phase) {
                    AssistantPhase.Loading -> null
                    AssistantPhase.SignedOut -> BarStatus(stringResource(Res.string.assistant_not_signed_in), StatusTone.Neutral)
                    AssistantPhase.Ready -> chatStatus(state.chat, connected, state.linkLabel, place = null)
                },
                // A question from Hermes takes the composer's place, and circling with it; the bar keeps it then.
                onCircle = actions::startCircling.takeIf {
                    state.phase == AssistantPhase.Ready && state.chat.inputRequests.isNotEmpty() && state.screen.screenshot != null
                },
                onOpenHerald = onOpenHerald,
                onClose = onClose,
            )
            when (state.phase) {
                AssistantPhase.Loading -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    // A call-up reads the saved pick, which takes a moment: the spinner only for a wait long enough to see.
                    val shown by produceState(false) {
                        delay(SPINNER_DELAY_MS)
                        value = true
                    }
                    if (shown) Spinner() else Spacer(Modifier.size(20.dp))
                }
                AssistantPhase.SignedOut -> SignedOut(onSignIn)
                AssistantPhase.Ready -> Ready(state, actions, connected, microphoneAllowed, onAllowMicrophone, onOpenScreenSettings)
            }
        }
    }
}

/** The chat's top bar in small: the mark, "Kyllene" over its status line, and Open and Close in a ringed pill. */
@Composable
private fun Header(status: BarStatus?, onCircle: (() -> Unit)?, onOpenHerald: () -> Unit, onClose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, top = 2.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppMark(28.dp, glow = false)
        Column(Modifier.weight(1f)) {
            Text(
                "Kyllene",
                style = Theme[typography][body].copy(fontWeight = FontWeight.SemiBold, lineHeight = 19.sp),
                color = Theme[colors][textColor],
                maxLines = 1,
            )
            if (status != null && status.text.isNotBlank()) StatusLine(status)
        }
        val shape = RoundedCornerShape(Theme[radii][radiusMedium])
        Row(
            Modifier
                .clip(shape)
                .background(Theme[colors][surface], shape)
                .border(1.dp, Theme[colors][stroke], shape),
        ) {
            onCircle?.let { BarButton(Lucide.LassoSelect, stringResource(Res.string.assistant_circle_part), onClick = it) }
            BarButton(Lucide.Maximize2, stringResource(Res.string.assistant_open_in_app), onClick = onOpenHerald)
            BarButton(Lucide.X, stringResource(Res.string.assistant_close), onClick = onClose)
        }
    }
}

@Composable
private fun SignedOut(onOpenHerald: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            stringResource(Res.string.assistant_sign_in),
            style = Theme[typography][body],
            color = Theme[colors][textSecondary],
        )
        Button(stringResource(Res.string.assistant_open_app), onClick = onOpenHerald, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun ColumnScope.Ready(
    state: AssistantCardState,
    actions: AssistantActions,
    connected: Boolean,
    microphoneAllowed: Boolean,
    onAllowMicrophone: () -> Unit,
    onOpenScreenSettings: () -> Unit,
) {
    val chat = state.chat
    val messages = chat.messages.filter { (it is ChatMessage.User && !it.hidden) || it is ChatMessage.Assistant }
    if (messages.isNotEmpty()) {
        val scroll = rememberScrollState()
        LaunchedEffect(messages.lastOrNull()?.let { (it as? ChatMessage.Assistant)?.text?.length ?: it.key }) {
            scroll.animateScrollTo(scroll.maxValue)
        }
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll).padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            messages.forEach { message ->
                when (message) {
                    is ChatMessage.User -> Prompt(message)
                    is ChatMessage.Assistant -> if (message.text.isNotBlank()) Reply(message)
                    else -> Unit
                }
            }
        }
    }
    if (chat.running) {
        Row(
            Modifier.padding(start = 6.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The action beside it says it all; "Loading" on top would only be read twice.
            Spinner(Modifier.size(14.dp).clearAndSetSemantics {})
            Text(currentAction(chat), style = Theme[typography][caption], color = Theme[colors][textSecondary], maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    (chat.error ?: state.dictation.error?.let(::briefError))?.let {
        Text(it, style = Theme[typography][bodySmall], color = Theme[colors][danger], modifier = Modifier.padding(start = 6.dp, end = 6.dp, bottom = 10.dp))
    }

    if (chat.inputRequests.isNotEmpty()) {
        InputRequestPanel(chat.inputRequests, connected, onAnswer = actions::answer, onStop = actions::stop.takeIf { chat.running })
        return
    }
    Composer(state, actions, connected, microphoneAllowed, onAllowMicrophone, onOpenScreenSettings)
}

/** The user's prompt in the chat's bubble: the accent fill with its glow, the screen it took along above it. */
@Composable
private fun Prompt(message: ChatMessage.User) {
    val shape = userBubbleShape()
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (message.attachments.isNotEmpty()) SentAttachments(message.attachments)
        Box(Modifier.fillMaxWidth(0.84f).wrapContentWidth(Alignment.End)) {
            Text(
                message.text,
                style = Theme[typography][body],
                color = Theme[colors][onUserBubble],
                modifier = Modifier
                    .glow(shape, bubbleGlow(Theme[colors][userBubble]))
                    .clip(shape)
                    .background(Theme[colors][userBubble], shape)
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            )
        }
    }
}

/** A reply as the chat shows one: the bot answering (or the mark and "Hermes") above the text. */
@Composable
private fun Reply(message: ChatMessage.Assistant) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ReplyHeader(message.timestamp.takeUnless { message.streaming })
        MarkdownText(message.text, streaming = message.streaming)
    }
}

/**
 * The chat's composer: what goes along on top (the screen or the part circled), the field, and a row of
 * buttons under it, circling on the left, the microphone and Send on the right.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Composer(
    state: AssistantCardState,
    actions: AssistantActions,
    connected: Boolean,
    canDictate: Boolean,
    onAllowMicrophone: () -> Unit,
    onOpenScreenSettings: () -> Unit,
) {
    val chat = state.chat
    val screen = state.screen
    val circled = state.circled
    val dictation = state.dictation
    // The whole screen goes with the first question only.
    val includeScreen = state.includeScreen && !chat.hasConversation
    val hasText = actions.composer.text.isNotBlank()
    val shape = RoundedCornerShape(Theme[radii][radiusXLarge])
    var focused by remember { mutableStateOf(false) }
    // As in the chat: a focused field also lights the edge.
    ReleaseFocusWhenKeyboardPutAway(focused)
    val hideKeyboard = hideKeyboardOnSend { focused && actions.composer.text.isEmpty() }
    // Start listening with this composer's lifetime, only once per call-up even after circling.
    LaunchedEffect(actions, state.shows, canDictate) {
        if (canDictate && !chat.hasConversation && !dictation.active && actions.claimListening(state.shows)) {
            actions.toggleDictation(hideKeyboard)
        }
    }
    val tray: (@Composable () -> Unit)? = when {
        circled != null -> { { CircledChip(circled, onCircleAgain = actions::startCircling, onRemove = actions::dropCircled) } }
        !chat.hasConversation && screen.missed -> { { ScreenUnavailable(onOpenScreenSettings) } }
        !chat.hasConversation && !(screen.context.isEmpty && screen.pending == 0) -> {
            { ScreenChip(screen, included = state.includeScreen, onIncluded = actions::setIncludeScreen) }
        }
        else -> null
    }
    Column(
        Modifier
            .fillMaxWidth()
            .dropShadow(shape, DockShadow)
            .clip(shape)
            .background(Theme[colors][surface], shape)
            .border(1.dp, if (focused) Theme[colors][textTertiary] else Theme[colors][stroke], shape)
            .onFocusChanged { focused = it.hasFocus }
            .padding(start = 4.dp, end = 6.dp, top = if (tray == null) 14.dp else 8.dp, bottom = 6.dp),
    ) {
        tray?.let { Box(Modifier.padding(start = 4.dp, bottom = 10.dp)) { it() } }
        UnstyledTextField(
            state = actions.composer,
            textStyle = Theme[typography][body],
            textColor = Theme[colors][textColor],
            cursorBrush = SolidColor(Theme[colors][accent]),
            selectionColors = LocalTextSelectionColors.current,
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            // Lists go on as in the chat's composer.
            inputTransformation = ContinueLists,
            modifier = Modifier.fillMaxWidth().heightIn(min = 28.dp).padding(horizontal = 12.dp).commitComposingOnEnter(actions.composer, ContinueLists),
        ) {
            TextInput(
                placeholder = {
                    Text(
                        stringResource(
                            when {
                                dictation.recording -> Res.string.assistant_listening
                                dictation.transcribing -> Res.string.assistant_transcribing
                                !connected -> Res.string.assistant_connecting
                                circled != null -> Res.string.assistant_ask_circled
                                chat.hasConversation -> Res.string.assistant_ask_follow_up
                                includeScreen -> Res.string.assistant_ask_screen
                                else -> Res.string.assistant_ask_hermes
                            },
                        ),
                        style = Theme[typography][body],
                        color = Theme[colors][textTertiary],
                    )
                },
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            // Circling a part works from a screenshot, before the first question or after it.
            if (screen.screenshot != null && circled == null) {
                ComposerButton(Lucide.LassoSelect, stringResource(Res.string.assistant_circle_part), onClick = actions::startCircling, enabled = true)
            }
            Spacer(Modifier.weight(1f))
            if (canDictate) {
                DictationButton(dictation, onClick = { actions.toggleDictation(hideKeyboard) }, enabled = !chat.running || dictation.active)
            } else {
                DictationButton(dictation, onClick = onAllowMicrophone, enabled = true)
            }
            if (chat.running && !hasText) {
                SendButton(SendIcon.Stop, onClick = actions::stop, enabled = connected)
            } else {
                // Something shown is sendable alone: it asks "What's this?" or about the screen.
                SendButton(SendIcon.Send, onClick = { actions.send(hideKeyboard) }, enabled = connected && (hasText || circled != null || includeScreen))
            }
        }
    }
}

/**
 * The screen, offered for the first question in the composer's tray: sent only once the user says yes.
 * Shows the screenshot's thumbnail and the app it came from either way.
 */
@Composable
private fun ScreenChip(screen: ScreenCapture, included: Boolean, onIncluded: (Boolean) -> Unit) {
    val context = screen.context
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Row(
        Modifier
            .clip(shape)
            .background(if (included) Theme[colors][accentSoft] else Theme[colors][surface2], shape)
            .border(if (included) 1.5.dp else 1.dp, if (included) Theme[colors][accentText] else Theme[colors][stroke], shape)
            .clickable(
                role = Role.Checkbox,
                onClickLabel = stringResource(if (included) Res.string.assistant_leave_screen_out else Res.string.assistant_include_screen),
            ) { onIncluded(!included) }
            .padding(start = 6.dp, top = 6.dp, bottom = 6.dp, end = if (included) 0.dp else 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val thumb = screen.screenshot?.let { rememberImageBitmap(it, maxEdge = 160) }
        Box(
            Modifier.size(width = 28.dp, height = 44.dp).clip(RoundedCornerShape(Theme[radii][radiusMedium])).background(Theme[colors][surface]),
            contentAlignment = Alignment.Center,
        ) {
            when {
                thumb != null -> Image(thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                screen.pending > 0 -> Spinner(Modifier.size(16.dp))
                else -> UnstyledIcon(Lucide.ScanText, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(18.dp))
            }
        }
        Column(Modifier.weight(1f, fill = false)) {
            Text(
                stringResource(if (included) Res.string.assistant_this_screen else Res.string.assistant_include_this_screen),
                style = Theme[typography][label].copy(fontWeight = FontWeight.Medium),
                color = Theme[colors][textColor],
            )
            Text(
                when {
                    screen.pending > 0 && context.isEmpty -> stringResource(Res.string.assistant_reading_screen)
                    context.screenshot == null -> listOfNotNull(screen.app, stringResource(Res.string.assistant_text_only)).joinToString(" · ")
                    else -> screen.app ?: stringResource(Res.string.assistant_screenshot)
                },
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (included) {
            IconButton(Lucide.X, contentDescription = stringResource(Res.string.assistant_leave_screen_out), onClick = { onIncluded(false) })
        } else {
            Button(stringResource(Res.string.assistant_add), onClick = { onIncluded(true) }, variant = ButtonVariant.Secondary, size = ButtonSize.Small, leadingIcon = Lucide.Plus)
        }
    }
}

/**
 * Android said the screen was coming and sent none of it: the assistant settings don't share the screen.
 * Says so and where to change it, instead of a chip that waits forever.
 */
@Composable
private fun ScreenUnavailable(onOpenSettings: () -> Unit) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Row(
        Modifier
            .clip(shape)
            .background(Theme[colors][surface2], shape)
            .border(1.dp, Theme[colors][stroke], shape)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(width = 28.dp, height = 44.dp), contentAlignment = Alignment.Center) {
            UnstyledIcon(Lucide.ScanText, contentDescription = null, tint = Theme[colors][textSecondary], modifier = Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f, fill = false)) {
            Text(stringResource(Res.string.assistant_cant_see_screen), style = Theme[typography][label].copy(fontWeight = FontWeight.Medium), color = Theme[colors][textColor])
            Text(
                stringResource(Res.string.assistant_turn_on_screen_text),
                style = Theme[typography][caption],
                color = Theme[colors][textTertiary],
                // Two lines: the setting's name runs longer in most languages than in English.
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Button(stringResource(Res.string.common_settings), onClick = onOpenSettings, variant = ButtonVariant.Secondary, size = ButtonSize.Small)
    }
}

/** The part the user circled, held for their question: the crop as it is, to circle again or drop. */
@Composable
private fun CircledChip(part: ScreenContext, onCircleAgain: () -> Unit, onRemove: () -> Unit) {
    val shape = RoundedCornerShape(Theme[radii][radiusLarge])
    Row(
        Modifier
            .clip(shape)
            .background(Theme[colors][accentSoft], shape)
            .border(1.5.dp, Theme[colors][accentText], shape)
            .padding(start = 6.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val crop = part.screenshot?.let { rememberImageBitmap(it, maxEdge = 320) }
        Box(Modifier.heightIn(max = 56.dp).width(96.dp), contentAlignment = Alignment.Center) {
            // Whole, not cropped again: a wide strip should still read as the strip that was circled.
            if (crop != null) {
                Image(crop, contentDescription = stringResource(Res.string.assistant_what_you_circled), contentScale = ContentScale.Fit, modifier = Modifier.clip(RoundedCornerShape(Theme[radii][radiusMedium])))
            } else {
                Spinner(Modifier.size(16.dp))
            }
        }
        Column(Modifier.weight(1f, fill = false)) {
            Text(stringResource(Res.string.assistant_circled), style = Theme[typography][label].copy(fontWeight = FontWeight.Medium), color = Theme[colors][textColor])
            part.app?.let {
                Text(it, style = Theme[typography][caption], color = Theme[colors][textTertiary], maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        IconButton(Lucide.LassoSelect, contentDescription = stringResource(Res.string.assistant_circle_again), onClick = onCircleAgain)
        IconButton(Lucide.X, contentDescription = stringResource(Res.string.assistant_remove_circled), onClick = onRemove)
    }
}

/** How long Loading waits before it shows its spinner: a call-up's read of the saved pick is usually done by then. */
private const val SPINNER_DELAY_MS = 400L
