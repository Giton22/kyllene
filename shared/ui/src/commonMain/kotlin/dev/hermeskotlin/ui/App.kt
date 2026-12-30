package dev.hermeskotlin.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composeunstyled.theme.ColorScheme
import com.composeunstyled.theme.Theme
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.ThemeMode
import dev.hermeskotlin.designsystem.AccentPalette
import dev.hermeskotlin.designsystem.LocalAccentPalette
import dev.hermeskotlin.designsystem.LocalDesktopLayout
import dev.hermeskotlin.designsystem.LocalDesignWords
import dev.hermeskotlin.ui.components.rememberDesignWords
import dev.hermeskotlin.designsystem.PureBlack
import dev.hermeskotlin.designsystem.hermesTheme
import dev.hermeskotlin.designsystem.components.LocalCodeWrap
import dev.hermeskotlin.designsystem.components.LocalGlow
import dev.hermeskotlin.designsystem.components.LocalOpenModals
import dev.hermeskotlin.designsystem.components.OpenModals
import dev.hermeskotlin.designsystem.background
import dev.hermeskotlin.designsystem.colors
import dev.hermeskotlin.designsystem.components.SidebarLayout
import dev.hermeskotlin.designsystem.components.Spinner
import dev.hermeskotlin.designsystem.components.rememberSidebarState
import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.chat.DraftStart
import dev.hermeskotlin.ui.bots.BotEditor
import dev.hermeskotlin.ui.bots.BotFaces
import dev.hermeskotlin.designsystem.components.Dialog
import dev.hermeskotlin.designsystem.components.Button
import dev.hermeskotlin.ui.bots.StartOverDialog
import dev.hermeskotlin.ui.bots.BotsViewModel
import dev.hermeskotlin.ui.bots.LocalBotFaces
import dev.hermeskotlin.ui.chat.ChatScreen
import dev.hermeskotlin.ui.chat.ShareTargetSheet
import dev.hermeskotlin.ui.chat.GreetingPlaces
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.hermeskotlin.ui.rooms.RoomScreen
import dev.hermeskotlin.ui.rooms.DesktopRoomScreen
import dev.hermeskotlin.ui.rooms.RoomsViewModel
import dev.hermeskotlin.ui.rooms.RoomFileLink
import dev.hermeskotlin.core.media.GatewayFile
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.ui.chat.GatewayFileViewer
import dev.hermeskotlin.ui.chat.ChatViewModel
import dev.hermeskotlin.ui.chat.ModelConfirmDialog
import dev.hermeskotlin.ui.chat.ModelSheet
import dev.hermeskotlin.ui.chat.ProvideReplySpeaker
import dev.hermeskotlin.ui.chat.ReplySpeakerSource
import dev.hermeskotlin.ui.chat.replySpeaker
import dev.hermeskotlin.ui.sessions.CapabilitiesPage
import dev.hermeskotlin.ui.sessions.ConfigPage
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.core.chat.StoredChat
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import dev.hermeskotlin.ui.backup.BackupOfferCard
import dev.hermeskotlin.ui.backup.BackupViewModel
import dev.hermeskotlin.ui.backup.LocalBackupOffer
import dev.hermeskotlin.ui.connect.ConnectScreen
import dev.hermeskotlin.ui.gateways.FailoverToast
import dev.hermeskotlin.ui.gateways.GatewaysSheet
import dev.hermeskotlin.ui.sessions.AllChatsViewModel
import dev.hermeskotlin.ui.sessions.ArchiveUndoToast
import dev.hermeskotlin.ui.sessions.drawerOver
import dev.hermeskotlin.ui.sessions.ChatMenu
import dev.hermeskotlin.ui.sessions.SessionsSidebar
import dev.hermeskotlin.ui.sessions.ShownChats
import dev.hermeskotlin.core.sessions.SessionSummary
import dev.hermeskotlin.ui.settings.AppLockCover
import dev.hermeskotlin.ui.settings.PhoneQuestion
import dev.hermeskotlin.ui.settings.PhoneQuestionDialog
import dev.hermeskotlin.ui.settings.SettingsScreen
import dev.hermeskotlin.core.auth.pluginPageUrl
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.ui.plugins.LocalWebappGateway
import dev.hermeskotlin.ui.plugins.PluginWebView
import dev.hermeskotlin.ui.signin.SignInScreen
import dev.hermeskotlin.ui.update.LocalSupportOffer
import dev.hermeskotlin.ui.update.LocalUpdateOffer
import dev.hermeskotlin.ui.update.rememberSupportOffer
import dev.hermeskotlin.ui.update.rememberUpdateOffer
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.inbox.InboxLink
import dev.hermeskotlin.core.inbox.InboxLinks
import dev.hermeskotlin.core.rooms.RoomLinks
import org.koin.compose.currentKoinScope
import org.koin.compose.koinInject
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import dev.hermeskotlin.ui.sessions.ListedProfiles
import dev.hermeskotlin.ui.sessions.OtherChat
import dev.hermeskotlin.ui.sessions.OtherChatEvent
import dev.hermeskotlin.ui.sessions.OtherChatRow
import dev.hermeskotlin.ui.sessions.OtherChatsViewModel
import dev.hermeskotlin.ui.sessions.SessionsBadge
import dev.hermeskotlin.ui.sessions.SessionsViewModel
import dev.hermeskotlin.ui.sessions.rememberMenuList
import dev.hermeskotlin.ui.sessions.rememberProfileFaces
import dev.hermeskotlin.ui.sessions.rememberUndoList
import dev.hermeskotlin.ui.sessions.openIdIn
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.ui.components.CommandPalette
import dev.hermeskotlin.ui.components.ProvideAppWords
import dev.hermeskotlin.ui.components.TimeWords
import dev.hermeskotlin.ui.components.rememberTimeWords
import dev.hermeskotlin.ui.inbox.Words
import dev.hermeskotlin.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/** The conversation currently in sight on screen, or [None] when the list, a page, a cover, or nothing is showing. */
sealed interface VisibleConversation {
    data object None : VisibleConversation

    /** A chat is on screen; [sessionIds] holds every stored id it goes by, [botName] the bot when it is a bot chat. */
    data class Chat(val sessionIds: Set<String>, val botName: String? = null) : VisibleConversation

    /** A hosted room is on screen. */
    data class Room(val roomId: String) : VisibleConversation
}

@Composable
internal fun ReportVisibleConversation(
    conversation: VisibleConversation,
    onVisibleConversation: (VisibleConversation) -> Unit,
) {
    val report by rememberUpdatedState(onVisibleConversation)
    val lifecycleOwner = LocalLifecycleOwner.current
    var startEpoch by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> startEpoch++
                Lifecycle.Event.ON_STOP -> report(VisibleConversation.None)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            report(VisibleConversation.None)
        }
    }
    LaunchedEffect(conversation, startEpoch) { report(conversation) }
}

/** The current [AppSettings], for screens that change how they draw. */
val LocalAppSettings = compositionLocalOf { AppSettings() }

/** The app's own version name, shown in Settings; null when the platform didn't pass one. */
val LocalAppVersion = staticCompositionLocalOf<String?> { null }

/**
 * Root composable shared by every platform. Koin must be started by the platform host first.
 * [onDarkTheme] tells the host which theme is showing, e.g. to color the system bar icons. [onBackground] tells it
 * the color behind the screens, for a window that shows its own until the first frame and between resizes.
 * [releasesRepo] is the GitHub `owner/name` the build was released from, to look for newer releases.
 * While [locked] (App lock), a cover hides everything until [onUnlock] lets the user back in.
 * [phoneQuestion] is a phone tool asking before it changes something, shown over any screen.
 * [titleBar] is the desktop's own title bar, whose row the screens share.
 * [onSessionEnded] is told the gateway (its saved URL) whose signed-in session the desktop's main window just left,
 * for the windows of its chats.
 */
@Composable
fun App(
    appVersion: String? = null,
    releasesRepo: String? = null,
    onDarkTheme: (Boolean) -> Unit = {},
    onBackground: (Color) -> Unit = {},
    locked: Boolean = false,
    onUnlock: () -> Unit = {},
    phoneQuestion: PhoneQuestion? = null,
    titleBar: TitleBar? = null,
    onSessionEnded: (gatewayUrl: String) -> Unit = {},
    onVisibleConversation: (VisibleConversation) -> Unit = {},
) {
    // Nothing is drawn until the stored settings are read, so the first frame has the right theme.
    val settingsStore = koinInject<SettingsStore>()
    // The words dates and times are built from, in the app's language, for code that runs outside composition.
    TimeWords.current = rememberTimeWords()
    val settings = settingsStore.settings.collectAsStateWithLifecycle().value ?: return
    if (isDesktop) EndVoiceWithSession(onSessionEnded)
    val dark = isDark(settings)
    LaunchedEffect(dark) { onDarkTheme(dark) }
    val density = LocalDensity.current
    val palette = AccentPalette.named(settings.accent)
    // The desktop's zoom (Ctrl+= and Ctrl+-), saved with the settings.
    ShortcutHandler { shortcut ->
        val zoom = zoomAfter(shortcut, settings.zoom) ?: return@ShortcutHandler false
        settingsStore.update { it.copy(zoom = zoom) }
        true
    }
    ProvideAppLanguage(settings.language) { hermesTheme(palette, settings.fontFamily)(schemeFor(settings, dark)) {
        val ground = Theme[colors][background]
        LaunchedEffect(ground) { onBackground(ground) }
        CompositionLocalProvider(
            LocalAccentPalette provides palette,
            LocalAppSettings provides settings,
            LocalCodeWrap provides settings.wrapCode,
            LocalGlow provides settings.glow,
            LocalAppVersion provides appVersion,
            LocalUpdateOffer provides rememberUpdateOffer(releasesRepo, appVersion, settings.checkForUpdates),
            LocalSupportOffer provides rememberSupportOffer(),
            LocalDensity provides Density(density.density, density.fontScale * settings.textSize.scale),
            LocalDesktopLayout provides isDesktop,
            LocalDesignWords provides rememberDesignWords(),
        ) {
            // The screens leave composition rather than sit under the cover, so their sheets and dialogs
            // (windows of their own) can't show over it. View models and drafts outlive this.
            val reportVisible by rememberUpdatedState(onVisibleConversation)
            LaunchedEffect(locked) { if (locked) reportVisible(VisibleConversation.None) }
            AppScreens(titleBar, zoom = if (isDesktop) settings.zoom / 100f else 1f) {
                PlatformTextContextMenu {
                    if (locked) {
                        AppLockCover(onUnlock)
                    } else {
                        Routes(onVisibleConversation = { reportVisible(it) })
                        PhoneQuestionDialog(phoneQuestion)
                    }
                }
            }
        }
    } }
}

/** Draws the screens at the app zoom while keeping the window's frame and controls at their original scale. */
@Composable
internal fun AppScreens(titleBar: TitleBar?, zoom: Float, content: @Composable () -> Unit) {
    val text = LocalDensity.current
    val screens = @Composable {
        CompositionLocalProvider(LocalDensity provides Density(text.density * zoom, text.fontScale), content = content)
    }
    if (titleBar == null) {
        screens()
    } else {
        // The sidebar and chat headers share the title bar's row, clear of the system buttons.
        val controls = with(text) {
            WindowControls(
                start = if (titleBar.start > 0.dp) (titleBar.start + WINDOW_CONTROLS_GAP).roundToPx() else 0,
                end = if (titleBar.end > 0.dp) (titleBar.end + WINDOW_CONTROLS_GAP).roundToPx() else 0,
                height = titleBar.height.roundToPx(),
            )
        }
        Box(Modifier.fillMaxSize().background(Theme[colors][background]).then(titleBar.frame)) {
            CompositionLocalProvider(LocalWindowControls provides controls) {
                screens()
            }
        }
    }
}

/** The zoom levels Ctrl+= and Ctrl+- step through, in percent, as a browser's. */
private val ZOOM_STEPS = listOf(50, 67, 75, 80, 90, 100, 110, 125, 150, 175, 200)

/** The zoom [shortcut] goes to from [current], in percent; null for a shortcut that isn't a zoom. Any window's. */
fun zoomAfter(shortcut: Shortcut, current: Int): Int? = when (shortcut) {
    Shortcut.ZoomIn -> ZOOM_STEPS.firstOrNull { it > current } ?: ZOOM_STEPS.last()
    Shortcut.ZoomOut -> ZOOM_STEPS.lastOrNull { it < current } ?: ZOOM_STEPS.first()
    Shortcut.ZoomReset -> 100
    else -> null
}

/** A desktop window narrower than this (only at a large zoom) gets the sidebar as a drawer. */
private val DESKTOP_DOCKED_FROM = 600.dp

/** The widest a sidebar page gets in the chat's place on a desktop. */
private val MAIN_PAGE_WIDTH = 880.dp

/** A page of panes side by side (a list and what's open in it) stretches further before it centres. */
private val WIDE_PAGE_WIDTH = 1240.dp

/** A page drawn over another: every press, wheel turn and hover stops here, whatever the page leaves untaken. */
private fun Modifier.coverPointer(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent().changes.forEach { it.consume() }
    }
}

private fun isDark(settings: AppSettings, systemDark: Boolean): Boolean = when (settings.theme) {
    ThemeMode.System -> systemDark
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}

@Composable
private fun isDark(settings: AppSettings): Boolean = isDark(settings, SystemColorScheme.dark ?: isSystemInDarkTheme())

private fun schemeFor(settings: AppSettings, dark: Boolean): ColorScheme = when {
    !dark -> ColorScheme.Light
    settings.pureBlack -> PureBlack
    else -> ColorScheme.Dark
}

/**
 * The app's theme from the stored settings, for a window of its own beside the app's (the desktop's quick entry).
 * Nothing is drawn until the settings are read.
 */
@Composable
fun HeraldTheme(content: @Composable () -> Unit) {
    val settings = koinInject<SettingsStore>().settings.collectAsStateWithLifecycle().value ?: return
    val palette = AccentPalette.named(settings.accent)
    val density = LocalDensity.current
    // Each window's own count of its open dialogs.
    val modals = remember { OpenModals() }
    ProvideAppLanguage(settings.language) { hermesTheme(palette, settings.fontFamily)(schemeFor(settings, isDark(settings))) {
        // As the app's own window has them: text size, code wrap, glow and the desktop's layout. The zoom is the
        // caller's to put under its title bar.
        CompositionLocalProvider(
            LocalAccentPalette provides palette,
            LocalAppSettings provides settings,
            LocalCodeWrap provides settings.wrapCode,
            LocalGlow provides settings.glow,
            LocalDesktopLayout provides isDesktop,
            LocalDensity provides Density(density.density, density.fontScale * settings.textSize.scale),
            LocalOpenModals provides modals,
        ) {
            ProvideAppWords { PlatformTextContextMenu(content) }
        }
    } }
}

/** Why a call didn't start, in the app's language; the gateway's or the error's own words as they are. */
@Composable
private fun callErrorText(error: CallError): String = when (error) {
    CallError.InvalidTarget -> stringResource(Res.string.app_call_invalid_target)
    CallError.BotUnavailable -> stringResource(Res.string.app_call_bot_unavailable)
    is CallError.OpenFailed -> stringResource(Res.string.app_call_open_failed, error.detail).trim()
    CallError.BotUnreachable -> stringResource(Res.string.app_call_bot_unreachable)
    is CallError.Failed -> error.message ?: stringResource(Res.string.app_call_open_retry)
}

@Composable
private fun Routes(onVisibleConversation: (VisibleConversation) -> Unit = {}) {
    val app: AppViewModel = koinViewModel()
    val route by app.route.collectAsStateWithLifecycle()
    LaunchedEffect(route !is Route.Chat) { if (route !is Route.Chat) onVisibleConversation(VisibleConversation.None) }
    val callError by app.callError.collectAsStateWithLifecycle()
    val openingCall by app.openingCall.collectAsStateWithLifecycle()

    val choices by app.gatewayChoices.collectAsStateWithLifecycle()
    var gatewaysOpen by remember { mutableStateOf(false) }
    val shortcuts = LocalShortcuts.current
    val boundChat = remember { mutableStateOf<ChatViewModel?>(null) }
    var pendingReveal by remember { mutableStateOf<Shortcut.RevealChat?>(null) }
    var pendingNotice by remember { mutableStateOf<Shortcut.RevealNotice?>(null) }
    fun revealChat() {
        gatewaysOpen = false
        app.cancelPendingCall()
    }
    ShortcutHandler { shortcut ->
        if (shortcut is Shortcut.RevealNotice) {
            if (route is Route.Chat) return@ShortcutHandler false
            if (!shortcut.current()) return@ShortcutHandler true
            val source = shortcut.source
            val target = source?.let { boundChat.value?.targetFor(it) }
            if (source != null && target != null && app.returnToChat(source, target)) revealChat()
            pendingReveal = null
            pendingNotice = shortcut
            true
        } else if (shortcut is Shortcut.RevealChat) {
            pendingNotice = null
            val target = boundChat.value?.targetFor(shortcut.source)
            if (shortcut.current() && target != null && (route as? Route.SignIn)?.adding == true) {
                pendingReveal = shortcut
                true
            } else if (shortcut.current() && target != null && app.returnToChat(shortcut.source, target)) {
                revealChat()
                pendingReveal = shortcut
                true
            } else false
        } else false
    }
    LaunchedEffect((route as? Route.Chat)?.target) {
        if ((route as? Route.Chat)?.target?.draft?.start == DraftStart.VoiceChat) gatewaysOpen = false
    }

    PlatformBackHandler(enabled = (route as? Route.SignIn)?.adding == true || (route as? Route.Connect)?.canCancel == true) { app.back() }

    when (val r = route) {
        Route.Loading -> Box(
            Modifier.fillMaxSize().background(Theme[colors][background]),
            contentAlignment = Alignment.Center,
        ) { Spinner() }

        is Route.Connect -> ConnectScreen(
            onContinue = app::onGatewayChosen,
            onCancel = if (r.canCancel) app::cancelAddGateway else null,
            onBackupRestored = app::onBackupRestored,
        )

        is Route.SignIn -> {
            // Signing out or losing a session clears any open backup page and typed passphrases for the old session.
            val backup: BackupViewModel = koinViewModel()
            LaunchedEffect(Unit) { backup.bind(null) }
            SignInScreen(
                gateway = r.gateway,
                notice = when (r.notice) {
                    SignInNotice.SessionExpired -> stringResource(Res.string.app_sign_in_again)
                    null -> null
                },
                onSignedIn = { app.onSignedIn(r.gateway) },
                // With nothing else saved, the sheet would only offer "Add a gateway".
                onChangeGateway = {
                    when {
                        r.adding -> app.back()
                        choices.list.gateways.any { it.url != r.gateway.url } -> gatewaysOpen = true
                        else -> app.addGateway()
                    }
                },
            )
        }

        is Route.Chat -> {
            val chat: ChatViewModel = koinViewModel()
            SideEffect { boundChat.value = chat }
            // The backup found on this gateway after the sign-in, offered on a card in the chat list. Restore opens
            // its preview over Settings, where what it turns up can be set up.
            val backup: BackupViewModel = koinViewModel()
            val offer by app.backupOffers.offer.collectAsStateWithLifecycle()
            var restoreAsked by remember { mutableStateOf(false) }
            val here = r.gateway.gatewayUrl
            val card = BackupOfferCard(
                entry = offer?.takeIf { it.gateway == here }?.entry,
                onRestore = {
                    app.backupOffers.answer()?.takeIf { it.gateway == here }?.let { answered ->
                        backup.openOffered(answered.gateway, answered.entry)
                        restoreAsked = true
                    }
                },
                onDismiss = { app.backupOffers.answer() },
            )
            CompositionLocalProvider(LocalBackupOffer provides card) {
                Home(
                    r, app, onOpenGateways = { gatewaysOpen = true }, onRevealChat = ::revealChat, chat = chat,
                    openSettings = restoreAsked, onSettingsOpened = { restoreAsked = false }, onCloseBackup = backup::close,
                    onVisibleConversation = onVisibleConversation,
                )
            }
        }
    }

    LaunchedEffect(route, pendingReveal) {
        val pending = pendingReveal ?: return@LaunchedEffect
        if (!pending.current()) {
            pendingReveal = null
        } else if (route is Route.Chat) {
            pendingReveal = null
            shortcuts.fire(pending)
        }
    }

    LaunchedEffect(route, pendingNotice) {
        val pending = pendingNotice ?: return@LaunchedEffect
        if (!pending.current()) pendingNotice = null
        else if (route is Route.Chat) {
            pendingNotice = null
            shortcuts.fire(pending)
        }
    }

    val dismissCall = if (openingCall) app::cancelPendingCall else app::dismissCallError
    Dialog(
        visible = openingCall || callError != null, onDismissRequest = dismissCall,
        title = stringResource(if (openingCall) Res.string.app_call_opening else Res.string.app_call_failed),
        message = if (openingCall) null else callError?.let { callErrorText(it) },
        actions = { Button(stringResource(if (openingCall) Res.string.common_cancel else Res.string.app_ok), onClick = dismissCall) },
        content = {
            PlatformBackHandler(enabled = openingCall) { app.cancelPendingCall() }
            if (openingCall) Spinner()
        },
    )
    GatewaysSheet(
        visible = gatewaysOpen,
        choices = choices,
        activeUrl = (route as? Route.Chat)?.gateway?.url ?: (route as? Route.SignIn)?.gateway?.url,
        onDismiss = { gatewaysOpen = false },
        onSwitch = app::switchGateway,
        onAdd = app::addGateway,
        onSetPrimary = app::setPrimaryGateway,
        onRename = app::renameGateway,
        onRemove = app::removeGateway,
        onSetClientCert = app::setClientCert,
        onSetSameMachine = app::setSameMachine,
    )
}

/** Adding a gateway: the current one stays signed in, and Back returns to it. */
private val Route.addingGateway: Boolean
    get() = this is Route.Connect && canCancel || this is Route.SignIn && adding

/**
 * Desktop: a voice call ends with the signed-in session it was made in, on sign-out, an expired session, or
 * another gateway or profile, even while the window is hidden and draws nothing. Adding a gateway keeps it, and
 * so does changing the language. [onSessionEnded] is told the gateway left, as [App] says.
 */
@Composable
private fun EndVoiceWithSession(onSessionEnded: (gatewayUrl: String) -> Unit) {
    val app: AppViewModel = koinViewModel()
    // Its own scope: a route change redraws this, not the whole app.
    val route by app.route.collectAsState()
    if (route !is Route.Chat && !route.addingGateway) return
    val chat: ChatViewModel = koinViewModel()
    val ended by rememberUpdatedState(onSessionEnded)
    // A hidden window doesn't draw, so the route is watched here rather than waiting for a frame.
    LaunchedEffect(app, chat) {
        var session: Pair<String, String?>? = null
        app.route.collect { next ->
            if (next.addingGateway) return@collect
            val now = (next as? Route.Chat)?.let { it.gateway.url to it.target.profile }
            val was = session
            session = now
            if (was == null || was == now) return@collect
            chat.voice.stopAll()
            if (was.first != now?.first) ended(was.first)
        }
    }
    DisposableEffect(chat) { onDispose { chat.voice.stopAll() } }
}

/** The bot editor's subject: [bot] to change, or null for a new one. */
private class BotEditing(val bot: Bot?)

/** The signed-in home: the chat, with the sessions sidebar to its left (a drawer on phones, docked on wide screens). */
@Composable
private fun Home(
    route: Route.Chat,
    app: AppViewModel,
    onOpenGateways: () -> Unit,
    onRevealChat: () -> Unit,
    chat: ChatViewModel,
    /** Settings is asked for from outside the screens (the backup card's Restore); [onSettingsOpened] once it's open. */
    openSettings: Boolean = false,
    onSettingsOpened: () -> Unit = {},
    onCloseBackup: () -> Unit = {},
    onVisibleConversation: (VisibleConversation) -> Unit = {},
) {
    val chatState by chat.state.collectAsStateWithLifecycle()
    val untitled = stringResource(Res.string.app_untitled_session)
    val settings = LocalAppSettings.current
    val settingsStore = koinInject<SettingsStore>()
    val sidebar = rememberSidebarState(settings.dockedSidebarOpen) { open ->
        settingsStore.update { it.copy(dockedSidebarOpen = open) }
    }
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    // Open again after a language picked in Settings redraws the screens.
    var settingsOpen by rememberSaveable { mutableStateOf(LanguagePageReturn.pending) }
    var closeVaultForm by remember { mutableStateOf<(() -> Unit)?>(null) }
    LaunchedEffect(openSettings) {
        if (openSettings) {
            settingsOpen = true
            onSettingsOpened()
        }
    }
    // A plugin's page open over everything, served by the gateway itself; null when none is open.
    var pluginUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var pluginLabel by rememberSaveable { mutableStateOf<String?>(null) }
    // Remember whether this gateway is a gateway-hosted Webapp across transient WebSocket reconnects.
    val homeKoinScope = currentKoinScope()
    val gatewayConnection = remember(homeKoinScope) { homeKoinScope.getOrNull<GatewayConnection>() }
    var knownWebappGateway by rememberSaveable(route.gateway.url) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(gatewayConnection, route.gateway.url) {
        gatewayConnection?.state?.collect { state ->
            if (state is ConnectionState.Connected && state.gateway == route.gateway.gatewayUrl) {
                knownWebappGateway = state.client.sessionAuthority
            }
        }
    }
    var menuOpen by remember { mutableStateOf(false) }
    // The chat bar's options button, which the desktop's menu hangs from when it opened the menu.
    var menuAnchor by remember { mutableStateOf<Rect?>(null) }
    val chatsProfile by app.chatsProfile.collectAsStateWithLifecycle()
    val bots: BotsViewModel = koinViewModel()
    val rooms: RoomsViewModel = koinViewModel()

    // The hosted room filling the content area; null shows the chat. The view model owns it, so a
    // gateway switch (which closes the room) brings the chat back on its own.
    val openRoom by rooms.opened.collectAsStateWithLifecycle()
    val roster by bots.state.collectAsStateWithLifecycle()
    val pictures by bots.avatars.collectAsStateWithLifecycle()
    val faces = remember(roster.all, pictures) { BotFaces(roster.all, pictures) }
    // The bot whose model `/model @member` in a room is picking, keyed to gateway and open room so switching
    // either clears it, and saved across rotation. Kept through the close animation so ModelSheet records Recent.
    val roomModelKey = openRoom?.room?.roomId
    var roomModelProfile by rememberSaveable(route.gateway.url, roomModelKey) { mutableStateOf<String?>(null) }
    var roomModelLabel by rememberSaveable(route.gateway.url, roomModelKey) { mutableStateOf<String?>(null) }
    var lastRoomModelBot by remember(route.gateway.url, roomModelKey) { mutableStateOf<Bot?>(null) }
    val activeRoomModelBot = roomModelProfile?.let { name ->
        roster.all.firstOrNull { it.name == name } ?: Bot(name = name, displayName = roomModelLabel)
    }
    if (activeRoomModelBot != null) lastRoomModelBot = activeRoomModelBot
    LaunchedEffect(route.gateway.url, roomModelKey) { bots.dismissModelConfirm() }
    // A Desktop room open from the sidebar's "On Desktop" group: read-only, so it is only local state.
    var openDesktopRoom by rememberSaveable { mutableStateOf<String?>(null) }
    val desktopRoom = openDesktopRoom?.let { key -> roster.desktopRooms.firstOrNull { it.key == key } }
    // A file a room's bot linked to, open over the room; it closes when the gateway or the room changes.
    val roomKey = RoomFileLink.roomKey(openRoom?.room?.roomId, desktopRoom?.key)
    var roomFile by rememberSaveable(route.gateway.url, roomKey, stateSaver = RoomFileLink.Saver) { mutableStateOf<RoomFileLink?>(null) }
    val openRoomFile: (String?, GatewayFile) -> Unit = { profile, file ->
        if (roomKey != null) roomFile = RoomFileLink(route.gateway.gatewayUrl, roomKey, profile, file)
    }
    // The bot whose chat is open, as the roster knows it now.
    val openBot = route.target.bot?.let { open -> roster.all.firstOrNull { it.name == open.name } }
    var startOver by remember { mutableStateOf<Bot?>(null) }
    var editing by remember { mutableStateOf<BotEditing?>(null) }

    // The open chat, once it exists on the gateway (a new chat gets its row with the first prompt).
    val openSessionId = chatState.storedSessionId?.takeIf { route.target.storedSessionId != null || chatState.hasConversation }
    val filesSessionId = route.target.storedSessionId ?: openSessionId
    val filesOpen = key(route.target.gateway.gatewayUrl.value, route.target.profile, filesSessionId, route.target.nonce) {
        rememberSaveable { mutableStateOf(false) }
    }

    // The open bot's chat was started over elsewhere (Desktop, another phone): follow it to the new one,
    // as Desktop does. Never mid-turn. A chat that only moved on by compression is still this one.
    val liveChat = openBot?.canonicalSession
    LaunchedEffect(liveChat?.id, liveChat?.openId, route.target.takeIf { it.draft?.start == DraftStart.VoiceChat }) {
        val bot = openBot ?: return@LaunchedEffect
        val next = liveChat?.openId ?: return@LaunchedEffect
        if (!app.shouldFollowBotChat(route.target, liveChat)) return@LaunchedEffect
        val open = openSessionId ?: return@LaunchedEffect
        // Just opened, the chat's state is still the previous chat's; the route already has the live one.
        if (next == route.target.storedSessionId) return@LaunchedEffect
        if (open != liveChat.id && open != next && !chatState.running) {
            app.openBotChat(bot, next, preferLocalRead = route.target.preferLocalRead)
        }
    }

    // On a desktop, the sidebar's pages open in the chat's place while it's docked beside it.
    val mainPage = remember { MainPageSlot() }
    mainPage.enabled = isDesktop && sidebar.docked

    /** Whatever the sidebar opened next (a chat, a room) takes the place of a page beside it. */
    fun closeDrawer() {
        mainPage.close()
        if (!sidebar.docked) scope.launch { sidebar.close() }
    }

    /** Picking a chat in the sidebar leaves the open room, so the chat is what shows. */
    fun closeDrawerToChat() {
        rooms.close()
        openDesktopRoom = null
        closeDrawer()
    }

    // A phone's open drawer is the chat list, whose Back leaves the app (ChatListBackHandler); a desktop's closes.
    PlatformBackHandler(enabled = isDesktop && sidebar.isOpen && !sidebar.docked) { closeDrawer() }
    // A hosted room closes back to the chat before anything else.
    PlatformBackHandler(enabled = openRoom != null) { rooms.close() }
    // A Desktop room's read-only copy closes back to the chat too.
    PlatformBackHandler(enabled = desktopRoom != null) { openDesktopRoom = null }
    // A chat opened from anywhere else (a notification, a link, the share sheet, a new bot) leaves the
    // room too. Only a change counts: coming back to the same chat, e.g. after a rotation, keeps it open.
    var shownTarget by remember { mutableStateOf(route.target) }
    LaunchedEffect(route.target) {
        val showCall = app.consumeCallNavigation(route.target)
        if (route.target != shownTarget || showCall) {
            shownTarget = route.target
            if (showCall) {
                closeDrawer()
                closeVaultForm?.invoke()
                settingsOpen = false
                onCloseBackup()
                menuOpen = false
                startOver = null
                pluginUrl = null
                pluginLabel = null
                editing = null
            }
            rooms.close()
            openDesktopRoom = null
        }
    }
    // Another gateway has other rooms, and its own mirror. Only a change counts here too: the effect also
    // runs when Home is composed again (a rotation), and the open copy must survive that.
    var shownGateway by remember { mutableStateOf(route.gateway.url) }
    LaunchedEffect(route.gateway.url) {
        if (route.gateway.url != shownGateway) {
            shownGateway = route.gateway.url
            openDesktopRoom = null
        }
    }
    // The open copy is read from the roster, so the roster keeps refreshing while it shows, sidebar closed or not.
    LaunchedEffect(openDesktopRoom != null) { bots.setDesktopRoomOpen(openDesktopRoom != null) }
    // A room deleted on Desktop (or a mirror that went away) closes its copy here; a switched gateway
    // clears it through the roster reset too, once the first read comes back.
    LaunchedEffect(desktopRoom, roster.loading) {
        if (openDesktopRoom != null && desktopRoom == null && !roster.loading) openDesktopRoom = null
    }
    // A tapped Inbox notification: the drawer opens here, then the sidebar takes the link and consumes it.
    // Only one of them consumes, after the drawer has settled, so the opening isn't cut short. A touch that
    // stops the opening halfway still hands the link on: kept pending, the same notification tapped again
    // would change nothing and open nothing.
    val inboxLinks = koinInject<InboxLinks>()
    val inboxLink by inboxLinks.pending.collectAsStateWithLifecycle()
    var shownInboxLink by remember { mutableStateOf<InboxLink?>(null) }
    LaunchedEffect(inboxLink) {
        val link = inboxLink ?: return@LaunchedEffect
        if (!link.current()) { inboxLinks.consume(link); return@LaunchedEffect }
        app.cancelPendingCall()
        try {
            sidebar.open()
        } finally {
            if (link.current()) shownInboxLink = link else inboxLinks.consume(link)
        }
    }
    // A room asked for from outside the screens (a tapped notification) opens over the chat.
    val roomLinks = koinInject<RoomLinks>()
    val roomLink by roomLinks.pending.collectAsStateWithLifecycle()
    LaunchedEffect(roomLink) {
        val link = roomLink ?: return@LaunchedEffect
        app.cancelPendingCall()
        rooms.openById(link.roomId, link.name)
        openDesktopRoom = null
        roomLinks.consume(link)
        closeDrawer()
    }
    // Another gateway's plugins are other plugins. Only a change counts: a rotation brings the same
    // gateway back, and the open page with it.
    var pluginGateway by rememberSaveable { mutableStateOf(route.gateway.url) }
    LaunchedEffect(route.gateway.url) {
        if (route.gateway.url != pluginGateway) {
            pluginGateway = route.gateway.url
            pluginUrl = null
            pluginLabel = null
        }
    }
    // Other chats that need the user: the Sessions badge, the banner over the chat, Next and the buzz, with
    // "Alerts for other chats" on (off by default). Watched only while the chat itself is on screen with Herald in
    // the foreground; that keeps the gateway's live list polled then (every 10 s, as while the sidebar shows), and
    // never in the background.
    val sessions: SessionsViewModel = koinViewModel()
    val all: AllChatsViewModel = koinViewModel()
    // The chats as the sidebar lists them: deleting the open chat, from there or its options, opens the one listed
    // in its place, and a new chat only when none is left.
    val shownChats = remember { ShownChats() }
    val leaveDeleted: (next: SessionSummary?) -> Unit = { next ->
        if (next != null) app.openInPlace(next.id, next.displayTitle, sessions.readUpTo(next)) else app.newInPlace()
    }
    val profileRoster by sessions.roster.collectAsStateWithLifecycle()
    // The bot answering in the open chat, named above its replies. Only a launch profile the gateway named counts:
    // a guessed `default` could name the wrong bot. Equal unless what's drawn changed, so a roster refresh doesn't
    // redraw the chat.
    val launchProfile = profileRoster?.takeIf { it.launchKnown }?.launch
    val speaker = replySpeaker(faces, route.target.bot?.name, route.target.profile, launchProfile)
    val listedOpenId = openIdIn(chatsProfile, openSessionId, route.target.profile, launchProfile)
    // Chats in windows of their own name their bots from this roster too.
    val speakerSource = koinInject<ReplySpeakerSource>()
    SideEffect {
        speakerSource.faces.value = faces
        speakerSource.launchProfile.value = launchProfile
    }
    val others: OtherChatsViewModel = koinViewModel { parametersOf(sessions) }
    // Only its profiles: the list itself changes with every status poll.
    val listed by remember(all) { all.state.map(::ListedProfiles).distinctUntilChanged() }.collectAsStateWithLifecycle(ListedProfiles())
    val launchName = listed.launchName(route.gateway.gatewayUrl)
    LaunchedEffect(launchName, route.target) {
        if (launchName == null) return@LaunchedEffect
        // It opens anew under its name, which would drop a picture still being pasted and words being dictated.
        chat.composerSettled()
        app.nameNewChat(launchName)
    }
    val chatOwner = remember(listed, route.target, launchProfile) { listed.ownerOf(route.target, launchProfile) }
    val ownerUnknown = listed.isOwnerUnknown(route.target)
    // What an empty new chat's greeting offers to start it in instead: the list's projects, when they're this chat's
    // gateway and profile, the profiles, and the saved gateways. Not for a chat outside the list's profile (a bot's
    // throwaway chat): a profile picked there could be the one the list is already on.
    val listedFor by sessions.listedFor.collectAsStateWithLifecycle()
    // Only the projects: the list itself changes every few seconds while it's polled.
    val listedProjects by remember(sessions) { sessions.state.map { it.projects }.distinctUntilChanged() }.collectAsStateWithLifecycle(emptyList())
    val gatewayChoices by app.gatewayChoices.collectAsStateWithLifecycle()
    val greetingPlaces = remember(listedFor, listedProjects, profileRoster, gatewayChoices, route.target.gateway, route.target.profile, chatsProfile, listed, chatOwner, ownerUnknown, roster.all, pictures) {
        val target = route.target
        if (target.keptIn != chatsProfile) return@remember if (ownerUnknown) GreetingPlaces(ownerUnknown = true) else null
        val gateways = gatewayChoices.list
        val here = (gateways.sameMachine(target.gateway.url) + target.gateway).mapTo(HashSet()) { it.url }
        val owners = listed.offeredTo(target)
        GreetingPlaces(
            projects = listedProjects.takeIf { listedFor == target.gateway.gatewayUrl to target.keptIn }.orEmpty(),
            // Not while the sidebar lists all of them: [owners] says which one by name, where this may guess the launch profile.
            profiles = if (listed.on) emptyList() else profileRoster?.profiles.orEmpty(),
            profile = target.profile ?: profileRoster?.launch,
            // The listed profiles are this gateway's, so it needs no row of its own.
            gateways = if (owners.isEmpty()) gateways.gateways else gateways.gateways.filterNot { it.url in here },
            gateway = target.gateway.url,
            onProject = app::pickProject,
            // The launch profile is stored as "none picked", as the sidebar's profile picker does.
            onProfile = { picked -> app.switchProfile(picked.name.takeIf { it != profileRoster?.launch }, fresh = true) },
            onGateway = { picked -> app.switchGateway(picked, fresh = true) },
            owner = chatOwner,
            owners = owners,
            ownerUnknown = ownerUnknown,
            face = { profile, size -> rememberProfileFaces(listOf(profile), roster.all, pictures).Face(profile, size) },
            onOwner = { picked -> chat.give { from -> app.openOf(all.target(from.gateway, picked, null, null), inPlaceOf = from) } },
        )
    }
    val alerts = settings.otherChatsAlerts
    LaunchedEffect(alerts, settings.otherChatsBanner) { others.setOtherChats(alerts, banner = settings.otherChatsBanner) }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    // A page drawn over the chat (Settings, a plugin, the bot editor) hides it too: a banner there would time out unseen.
    val pageShown = mainPage.content != null
    val chatShown = lifecycleState.isAtLeast(Lifecycle.State.STARTED) && openRoom == null && desktopRoom == null &&
        !settingsOpen && pluginUrl == null && editing == null && !pageShown
    LaunchedEffect(chatShown) { others.setChatShown(chatShown) }
    ChatListBackHandler(sidebar, chatShown)
    // The phone's drawer over the chat: the sidebar says it all there, so the banner waits until it closes.
    val drawerOver by remember { derivedStateOf { sidebar.drawerOver } }
    DisposableEffect(others) { onDispose { others.setChatShown(false) } }
    // Every id the open chat goes by (a bot's chat moves on after /compress), so it never counts as another.
    val openIds = setOfNotNull(openSessionId, route.target.storedSessionId, openBot?.canonicalSession?.id, openBot?.canonicalSession?.openId)
    LaunchedEffect(openIds) { others.setOpenChat(openIds) }
    val chatLinks = koinInject<ChatLinks>()
    val chatLink by chatLinks.pending.collectAsStateWithLifecycle()
    val openingLink by app.openingLink.collectAsStateWithLifecycle()
    val boundTarget by remember(chat) { chat.transcript.map { it.owner }.distinctUntilChanged() }.collectAsStateWithLifecycle(null)
    val drawerCovering by remember { derivedStateOf { sidebar.drawerOver || (sidebar.isOpen && !sidebar.docked) } }
    val pendingLink = chatLink != null || openingLink || roomLink != null || inboxLink != null || shownInboxLink != null
    val visibleConversation = when {
        !lifecycleState.isAtLeast(Lifecycle.State.STARTED) || settingsOpen || pluginUrl != null || editing != null || pageShown || drawerCovering || pendingLink ->
            VisibleConversation.None
        openRoom != null -> VisibleConversation.Room(openRoom!!.room.roomId)
        desktopRoom != null -> VisibleConversation.None
        else -> {
            val boundSessionId = openSessionId.takeIf { boundTarget?.sameChatIdentity() == route.target.sameChatIdentity() }
            val visibleChatIds = setOfNotNull(boundSessionId, route.target.storedSessionId, openBot?.canonicalSession?.id, openBot?.canonicalSession?.openId)
            val botName = openBot?.name ?: route.target.bot?.name
            VisibleConversation.Chat(visibleChatIds, botName)
        }
    }
    ReportVisibleConversation(visibleConversation, onVisibleConversation)
    // Bot Chats are hidden sessions, so the chat list doesn't have them; the roster does, with what's unread.
    LaunchedEffect(roster.all, roster.unread) {
        others.setBotChats(
            roster.all.filterNot { it.meta.hidden }.mapNotNull { bot ->
                val chat = bot.canonicalSession ?: return@mapNotNull null
                val id = chat.openId ?: return@mapNotNull null
                OtherChatRow(
                    OtherChat(id, bot.label, unread = bot.name in roster.unread, activityAt = chat.lastActive, bot = bot.name),
                    ids = setOfNotNull(chat.id, id),
                )
            },
        )
    }
    val sessionsBadge by others.badge.collectAsStateWithLifecycle()
    val banner by others.banner.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    val vibrate = alerts && settings.otherChatsVibrate
    LaunchedEffect(others, vibrate) {
        if (!vibrate) return@LaunchedEffect
        others.otherChatEvents.collect { if (it.waiting) haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
    }

    /** Opens another chat as a sidebar tap does, with where its new messages start. */
    fun openOther(id: String, title: String, bot: String?) {
        val botOf = bot?.let { name -> roster.all.firstOrNull { it.name == name } }
        // A bot's chat opens as its sidebar row does, which finds where its new messages start.
        if (botOf != null) bots.open(botOf) { storedId, readUpTo -> app.openBotChat(botOf, storedId, readUpTo) }
        else app.openSession(id, title, others.openListed(id))
        closeDrawerToChat()
    }

    // The desktop's keys for the app around the chat.
    var paletteOpen by remember { mutableStateOf(false) }
    var shortcutsOpen by remember { mutableStateOf(false) }
    val bus = LocalShortcuts.current
    val openModals = LocalOpenModals.current
    var pendingReveal by remember { mutableStateOf<Shortcut.RevealChat?>(null) }
    var pendingNotice by remember { mutableStateOf<Shortcut.RevealNotice?>(null) }
    LaunchedEffect(pendingReveal, openModals.any, editing, pluginUrl) {
        val pending = pendingReveal ?: return@LaunchedEffect
        if (!pending.current()) {
            pendingReveal = null
        } else if (!openModals.any && editing == null && pluginUrl == null) {
            pendingReveal = null
            closeVaultForm?.invoke()
            settingsOpen = false
            menuOpen = false
            closeDrawerToChat()
        }
    }
    LaunchedEffect(pendingNotice, openModals.any, editing, pluginUrl) {
        val pending = pendingNotice ?: return@LaunchedEffect
        if (!pending.current()) pendingNotice = null
        else if (!openModals.any && editing == null && pluginUrl == null) {
            pendingNotice = null
            closeVaultForm?.invoke()
            settingsOpen = false
            menuOpen = false
            closeDrawerToChat()
            if (pending.current()) {
                onRevealChat()
                pending.open()
            }
        }
    }
    ShortcutHandler { shortcut ->
        when (shortcut) {
            // The open chat moves to a window of its own; this one goes on with a new chat.
            Shortcut.NewWindow -> {
                val id = openSessionId ?: return@ShortcutHandler false
                val title = chatState.title?.takeIf { it.isNotBlank() } ?: route.target.title
                bus.fire(Shortcut.PopOut(route.target.copy(storedSessionId = id, title = title, draft = null, readUpTo = null))).also { if (it) app.newChat() }
            }
            Shortcut.CommandPalette -> true.also { paletteOpen = !paletteOpen }
            Shortcut.ShortcutsHelp -> true.also { shortcutsOpen = true }
            // The sidebar has opened the page already; it has to show to be used.
            is Shortcut.Go -> true.also { scope.launch { sidebar.open() } }
            Shortcut.NewChat -> true.also {
                app.newChat()
                closeDrawerToChat()
            }
            Shortcut.Settings -> true.also { settingsOpen = true }
            is Shortcut.RevealNotice -> true.also {
                pendingReveal = null
                if (shortcut.current()) pendingNotice = shortcut
            }
            is Shortcut.RevealChat -> true.also {
                pendingNotice = null
                if (shortcut.current()) {
                    onRevealChat()
                    pendingReveal = shortcut
                }
            }
            Shortcut.ToggleSidebar -> true.also { scope.launch { sidebar.toggle() } }
            // The sidebar has opened its search already; it has to show to be used.
            Shortcut.SearchChats -> true.also { scope.launch { sidebar.open() } }
            else -> false
        }
    }

    // On phones the keyboard makes way for the drawer.
    LaunchedEffect(sidebar) {
        snapshotFlow { sidebar.fraction > 0f && !sidebar.docked }.filter { it }.collect { focusManager.clearFocus() }
    }

    SidebarLayout(
        state = sidebar,
        // A desktop window keeps its sidebar docked down to the window's smallest size: a phone's drawer, with a
        // scrim and the chat dragged aside, has no place in one. A phone or tablet docks it where the chat keeps a
        // phone's width beside it.
        dockedBreakpoint = if (isDesktop) DESKTOP_DOCKED_FROM else null,
        // A desktop's sidebar is as wide as its edge was last dragged.
        dockedWidth = settings.sidebarWidth.dp,
        onDockedWidthChange = if (isDesktop) { width -> settingsStore.update { it.copy(sidebarWidth = width.value.roundToInt()) } } else null,
        sidebar = {
            SessionsSidebar(
                gateway = route.gateway,
                profile = chatsProfile,
                // A page in the chat's place: no chat is showing, so none is marked.
                selectedId = openSessionId.takeIf { mainPage.content == null },
                openSessionId = openSessionId,
                visible = sidebar.isOpen,
                // Over the chat, the drawer shows the archive's Undo itself (ArchiveUndoToast waits): the window's
                // would reach past its edge.
                undoToast = drawerOver,
                docked = sidebar.docked,
                onOpenSession = { session, readUpTo ->
                    if (session.id != listedOpenId) app.openSession(session.id, session.displayTitle, readUpTo)
                    closeDrawerToChat()
                },
                onOpenOf = { target ->
                    val open = target.storedSessionId?.let { it == openSessionId && target.profile == route.target.profile } ?: false
                    if (!open) app.openOf(target)
                    closeDrawerToChat()
                },
                openProfile = route.target.profile,
                onNewChat = { project ->
                    // Home, or a project made without a folder, is a pick too: a chat with no project.
                    app.newChat(cwd = project?.path?.takeIf { !project.isNoProject }, picked = project != null)
                    closeDrawerToChat()
                },
                onDeleted = { deleted, next -> if (deleted.id == openSessionId) leaveDeleted(next) },
                onSessionExpired = app::onSessionExpired,
                onSignOut = app::signOut,
                onOpenGateways = onOpenGateways,
                onOpenSettings = { settingsOpen = true },
                onSwitchProfile = {
                    app.switchProfile(it)
                    // The sidebar stays open on the new profile's chats, to pick one from; what was open in the
                    // chat's place belonged to the old profile.
                    rooms.close()
                    openDesktopRoom = null
                    mainPage.close()
                },
                onOpenBot = { bot, storedSessionId, readUpTo ->
                    if (storedSessionId != openSessionId || route.target.bot == null) {
                        app.openBotChat(bot, storedSessionId, readUpTo, preferLocalRead = isDesktop)
                    }
                    closeDrawerToChat()
                },
                onOpenBotSession = { bot, id, title ->
                    app.openBotSession(bot, id, title)
                    closeDrawerToChat()
                },
                onNewBotChat = { bot ->
                    app.newBotChat(bot)
                    closeDrawerToChat()
                },
                onEditBot = { bot -> editing = BotEditing(bot) },
                onBotDeleted = { bot -> if (route.target.bot?.name == bot.name || route.target.profile == bot.name) app.newChat() },
                onOpenRoom = { room ->
                    rooms.open(room)
                    closeDrawer()
                },
                onOpenDesktopRoom = { room ->
                    rooms.close()
                    openDesktopRoom = room.key
                    closeDrawer()
                },
                onOpenPlugin = { plugin ->
                    // The page lives on the gateway the app is signed in to; view it there.
                    plugin.openPath?.let { path ->
                        pluginUrl = pluginPageUrl(route.gateway.gatewayUrl, path)
                        pluginLabel = plugin.label
                    }
                },
                selectedRunning = chatState.running,
                inboxLink = shownInboxLink,
                onInboxLinkTaken = { link ->
                    // A newer link may be handed on already: it is left for the sidebar to take.
                    if (shownInboxLink == link) shownInboxLink = null
                    inboxLinks.consume(link)
                },
                onOpenReportChat = { chat ->
                    if (app.openReportChat(chat, launch = profileRoster?.takeIf { it.launchKnown }?.launch)) closeDrawerToChat()
                },
                mainPage = mainPage,
                onRestoreSubscriptionUsage = { if (!sidebar.isOpen) sidebar.open() },
                shownChats = shownChats,
            )
        },
    ) {
        CompositionLocalProvider(LocalBotFaces provides faces) {
            val page = mainPage.content
            when {
                // A list a desktop window would stretch past reading stays a page's width, in the middle.
                page != null -> Box(Modifier.fillMaxSize().background(Theme[colors][background]), contentAlignment = Alignment.TopCenter) {
                    // By its kind alone: a bot's routines are "routines", not the bot's name.
                    key(mainPage.key) { TimeOpening(mainPage.key?.substringBefore(':') ?: "page") }
                    Box(Modifier.widthIn(max = if (mainPage.wide) WIDE_PAGE_WIDTH else MAIN_PAGE_WIDTH).fillMaxSize()) { page() }
                }
                openRoom != null -> RoomScreen(
                    viewModel = rooms,
                    onOpenSidebar = { scope.launch { sidebar.toggle() } },
                    onBack = rooms::close,
                    onOpenFile = openRoomFile,
                    onPickModel = { member ->
                        val profile = member.profile ?: member.memberId
                        if (profile.isNullOrBlank()) {
                            rooms.noBotFor(member)
                        } else {
                            val bot = roster.all.firstOrNull { it.name == profile }
                            if (bot != null || roster.loading || roster.error != null) {
                                roomModelProfile = profile
                                roomModelLabel = bot?.label ?: member.label
                            } else {
                                rooms.noBotFor(member)
                            }
                        }
                    },
                    keysEnabled = !settingsOpen && pluginUrl == null && editing == null && roomModelProfile == null,
                )
                desktopRoom != null -> DesktopRoomScreen(
                    room = desktopRoom,
                    onOpenSidebar = { scope.launch { sidebar.toggle() } },
                    onBack = { openDesktopRoom = null },
                    onOpenFile = openRoomFile,
                )
                // Rooms draw their own transcripts, each bot under its own name; only the chat has one speaker.
                else -> ProvideReplySpeaker(speaker) {
                    ChatScreen(
                        target = route.target,
                        onOpenSidebar = { scope.launch { sidebar.toggle() } },
                        onNewChat = app::newChat,
                        onOpenMenu = openSessionId?.let {
                            { button ->
                                menuAnchor = button
                                menuOpen = true
                            }
                        },
                        onOpenChat = app::openInPlace,
                        onSwitchProfile = app::switchProfile,
                        viewModel = chat,
                        filesOpen = filesOpen.value,
                        onCloseFiles = { filesOpen.value = false },
                        // Not while a page or the chat's menu covers it: typing there mustn't land in the composer.
                        keysEnabled = chatShown && !menuOpen,
                        sessionsBadge = if (alerts) sessionsBadge else SessionsBadge(),
                        otherChatBanner = banner.takeIf { alerts && settings.otherChatsBanner && !drawerOver },
                        onOpenOtherChat = { event: OtherChatEvent ->
                            others.dismissBanner(event)
                            openOther(event.chatId, event.title, event.bot)
                        },
                        onDismissOtherChat = others::dismissBanner,
                        onNextChat = if (!alerts) null else fun(): Boolean {
                            val next = others.nextChat()
                            if (next != null) {
                                banner?.let(others::dismissBanner)
                                openOther(next.id, next.title, next.bot)
                            }
                            return next != null
                        },
                        greetingPlaces = greetingPlaces,
                        profileLabel = chatOwner?.label,
                    )
                }
            }
        }
    }

    roomFile?.shownIn(roomKey, roster.all)?.let { target ->
        // Keyed by the whole link: the viewer caches by path, and the same path is another file for another bot.
        key(target) {
            val media = koinInject<MediaApi>()
            GatewayFileViewer(target.file, onDismiss = { roomFile = null },
                load = { target.preview(media, it) }, download = { target.download(media, it) })
        }
    }

    ArchiveUndoToast(sidebar, rememberUndoList(sessions, all))
    val failedOver by app.failedOver.collectAsStateWithLifecycle()
    // Over the chat, as the archive's Undo is: not out across the drawer's scrim.
    if (!drawerOver) FailoverToast(failedOver, onDismiss = app::dismissFailover)

    val shortcutBus = LocalShortcuts.current
    // Read only while the palette is open: the list changes on every status poll, which would recompose the app.
    val listedChats = if (paletteOpen) sessions.state.collectAsStateWithLifecycle().value.sessions else emptyList()
    CommandPalette(
        visible = paletteOpen,
        items = if (!paletteOpen) emptyList() else paletteItems(
            chats = listedChats,
            bots = roster.all,
            modeSwitch = settings.sidebarModeSwitch,
            commands = HomeCommands(
                newChat = {
                    app.newChat()
                    closeDrawerToChat()
                },
                settings = { settingsOpen = true },
                gateways = onOpenGateways,
                openChat = { session ->
                    // The sidebar opens it as a click does (marked read, or brought forward in its own window);
                    // with no sidebar to take it, it opens here.
                    if (session.id != listedOpenId && !shortcutBus.fire(Shortcut.OpenListed(session.id))) {
                        app.openSession(session.id, session.displayTitle)
                    }
                    closeDrawerToChat()
                },
                openBot = { bot ->
                    bots.open(bot) { storedId, readUpTo ->
                        if (storedId != openSessionId || route.target.bot == null) {
                            app.openBotChat(bot, storedId, readUpTo, preferLocalRead = isDesktop)
                        }
                    }
                    closeDrawerToChat()
                },
                chatMenu = openSessionId?.let {
                    {
                        // Not from the button: at the pointer, not from where the button was last clicked.
                        menuAnchor = null
                        menuOpen = true
                    }
                },
                usage = chat::openUsage.takeIf { openSessionId != null },
                processes = chat::openProcesses.takeIf { openSessionId != null },
                checkpoints = chat::openCheckpoints.takeIf { openSessionId != null },
                theme = { mode -> settingsStore.update { it.copy(theme = mode) } },
                fire = { shortcutBus.fire(it) },
            ),
        ),
        onDismiss = { paletteOpen = false },
        onSearchAll = { text ->
            shortcutBus.fire(Shortcut.SearchChats)
            sessions.query.setTextAndPlaceCursorAtEnd(text)
        },
    )
    ShortcutsDialog(visible = shortcutsOpen, quickEntry = settings.quickEntry, onDismiss = { shortcutsOpen = false })

    // Something shared from another app waits here for its chat: one already open, or a new one. The list is read
    // only while the sheet is up, as the palette's is: it changes on every status poll.
    val pendingShare by app.sharePicker.collectAsStateWithLifecycle()
    val shareList = if (pendingShare != null) sessions.state.collectAsStateWithLifecycle().value else null
    val shareUnread = if (pendingShare == null) emptySet() else remember(sessions) {
        sessions.checkedChats(sessions.state.map { it.sessions }).map { it.unread.keys }
    }.collectAsStateWithLifecycle(emptySet()).value
    ShareTargetSheet(
        visible = pendingShare != null,
        chats = shareList?.sessions.orEmpty(),
        loading = shareList?.loading ?: false,
        // As from the list: the chat shows (not the drawer left open over it), with its "New messages" line.
        onPick = { chosen ->
            app.shareInto(chosen.id, chosen.displayTitle, sessions.readUpTo(chosen))
            closeDrawerToChat()
        },
        onNewChat = {
            app.shareToNewChat()
            closeDrawerToChat()
        },
        onDismiss = app::dismissShare,
        unreadIds = shareUnread,
    )

    val menuList = rememberMenuList(sessions, all, route.target, chatsProfile)
    LaunchedEffect(menuOpen) { if (menuOpen) all.readAgain(route.target.profile) }
    if (menuList != null) {
        ChatMenu(
            visible = menuOpen && openSessionId != null,
            anchor = menuAnchor.takeIf { isDesktop },
            chat = openSessionId?.let { StoredChat(route.target.gateway.gatewayUrl, route.target.profile, it) },
            title = route.target.bot?.label ?: chatState.title?.takeIf { it.isNotBlank() } ?: route.target.title ?: untitled,
            messages = chatState.messages,
            onDismiss = { menuOpen = false },
            onRenamed = chat::showTitle,
            onDeleted = leaveDeleted,
            onFiles = { filesOpen.value = true },
            onUsage = chat::openUsage,
            onProcesses = chat::openProcesses,
            onCheckpoints = chat::openCheckpoints,
            // Only a chat carrying a goal, loop or heartbeat gets the row.
            onControl = chat::openControl.takeIf { chatState.control != null },
            botChat = route.target.bot != null,
            onStartFresh = openBot?.let { bot -> { startOver = bot } },
            onOpenChat = app::openInPlace,
            shownChats = shownChats,
            viewModel = menuList,
        )
    }
    StartOverDialog(startOver, onDismiss = { startOver = null }) { bot ->
        bots.startFresh(bot) { id -> app.openBotChat(bot, id) }
    }

    editing?.let { target ->
        var saveError by remember(target) { mutableStateOf<Words?>(null) }
        val busy by bots.busy.collectAsStateWithLifecycle()
        val modelPicker by bots.modelPicker.collectAsStateWithLifecycle()
        var pickingModel by remember { mutableStateOf(false) }
        var capabilitiesOpen by remember { mutableStateOf(false) }
        var configOpen by remember { mutableStateOf(false) }
        val live = target.bot?.let { edited -> roster.all.firstOrNull { it.name == edited.name } ?: edited }
        BotEditor(
            bot = target.bot,
            taken = roster.all.map { it.name }.toSet(),
            busy = busy,
            saveError = saveError,
            loadDetails = { target.bot?.let { bots.details(it) } },
            onBack = { editing = null },
            onCreate = { draft ->
                bots.create(draft, onDone = { editing = null }) { bot, id ->
                    app.openBotChat(bot, id)
                    closeDrawer()
                }
            },
            onSave = { description, soul, look, photo ->
                target.bot?.let { bot ->
                    saveError = null
                    bots.save(bot, description, soul, look, photo, onError = { saveError = it }) { editing = null }
                }
            },
            live = live,
            onPickModel = { pickingModel = true },
            onCapabilities = { capabilitiesOpen = true },
            onConfig = { configOpen = true },
            picture = target.bot?.let { edited -> faces.picture(live ?: edited) },
            keysEnabled = !pickingModel && modelPicker.confirm == null && !capabilitiesOpen && !configOpen && !settingsOpen && pluginUrl == null,
        )
        live?.let { bot ->
            ModelSheet(
                visible = pickingModel,
                onDismiss = { pickingModel = false },
                state = ChatState(model = bot.model, provider = bot.provider),
                picker = modelPicker,
                onRefresh = { bots.loadModels(bot) },
                onSelectModel = { model -> bots.setModel(bot, model) { pickingModel = false } },
                onSelectEffort = {},
                onFast = {},
                modelOnly = true,
                note = stringResource(Res.string.app_bot_model_note, bot.label),
            )
            ModelConfirmDialog(
                modelPicker.confirm,
                onConfirm = { model -> bots.setModel(bot, model, confirmed = true) { pickingModel = false } },
                onDismiss = bots::dismissModelConfirm,
            )
            if (capabilitiesOpen) {
                PlatformBackHandler(enabled = true) { capabilitiesOpen = false }
                // As the sidebar's pages: a page's width in the middle of a wide window. The sides beside it take the
                // pointer too, so nothing in the bot editor under them can be clicked, scrolled or hovered.
                Box(Modifier.fillMaxSize().background(Theme[colors][background]).coverPointer().windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = MAIN_PAGE_WIDTH).fillMaxSize()) {
                        CapabilitiesPage(
                            gateway = route.gateway,
                            profile = bot.name,
                            profileLabel = bot.label,
                            onBack = { capabilitiesOpen = false },
                            onSessionExpired = app::onSessionExpired,
                            title = stringResource(Res.string.app_bot_capabilities, bot.label),
                            // Hermes fixes a chat's tools when it starts (#124211).
                            note = stringResource(Res.string.app_bot_capabilities_note, bot.label),
                            viewModel = koinViewModel(key = "capabilities-${bot.name}"),
                        )
                    }
                }
            }
            if (configOpen) {
                PlatformBackHandler(enabled = true) { configOpen = false }
                Box(Modifier.fillMaxSize().background(Theme[colors][background]).coverPointer().windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = MAIN_PAGE_WIDTH).fillMaxSize()) {
                        ConfigPage(
                            gateway = route.gateway,
                            profile = bot.name,
                            onBack = { configOpen = false },
                            onSessionExpired = app::onSessionExpired,
                            title = stringResource(Res.string.app_bot_config, bot.label),
                            note = stringResource(Res.string.app_bot_config_note, bot.label),
                            viewModel = koinViewModel(key = "config-${bot.name}"),
                        )
                    }
                }
            }
        }
    }

    lastRoomModelBot?.let { picked ->
        key(picked.name) {
            val modelPicker by bots.modelPicker.collectAsStateWithLifecycle()
            val bot = roster.all.firstOrNull { it.name == picked.name } ?: picked
            val sheetOpen = roomModelProfile == picked.name
            ModelSheet(
                visible = sheetOpen,
                onDismiss = {
                    roomModelProfile = null
                    bots.dismissModelConfirm()
                },
                state = ChatState(model = bot.model, provider = bot.provider),
                picker = modelPicker,
                onRefresh = { bots.loadModels(bot) },
                onSelectModel = { model -> bots.setModel(bot, model) { roomModelProfile = null } },
                onSelectEffort = {},
                onFast = {},
                modelOnly = true,
                note = stringResource(Res.string.app_bot_model_note, bot.label),
            )
            ModelConfirmDialog(
                modelPicker.confirm.takeIf { sheetOpen },
                onConfirm = { model -> bots.setModel(bot, model, confirmed = true) { roomModelProfile = null } },
                onDismiss = bots::dismissModelConfirm,
            )
        }
    }

    if (settingsOpen) {
        TimeOpening("settings")
        SettingsScreen(
            gateway = route.gateway,
            botFaces = faces,
            onBack = { settingsOpen = false },
            onSignOut = app::signOut,
            onOpenGateways = onOpenGateways,
            profile = chatsProfile,
            onRegisterVaultClose = { closeVaultForm = it },
        )
    }

    val openPluginUrl = pluginUrl
    val openPluginTitle = pluginLabel
    if (openPluginUrl != null && openPluginTitle != null) {
        CompositionLocalProvider(LocalWebappGateway provides knownWebappGateway) {
            PluginWebView(
                url = openPluginUrl,
                gateway = route.gateway.url,
                title = openPluginTitle,
                onClose = { pluginUrl = null; pluginLabel = null },
            )
        }
    }
}
