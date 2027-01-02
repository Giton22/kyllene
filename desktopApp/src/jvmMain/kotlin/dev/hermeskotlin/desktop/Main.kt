package dev.hermeskotlin.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.loadSvgPainter
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.unit.LayoutDirection
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.AppLink
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.chat.InputAnswers
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.inbox.InboxLinks
import dev.hermeskotlin.core.inbox.InboxRun
import dev.hermeskotlin.core.inbox.InboxStore
import dev.hermeskotlin.core.push.NtfyClient
import dev.hermeskotlin.core.push.PushApi
import dev.hermeskotlin.core.push.PushKeys
import dev.hermeskotlin.core.push.PushMessage
import dev.hermeskotlin.core.phone.PhoneToolsBridge
import dev.hermeskotlin.core.push.PushSetup
import dev.hermeskotlin.core.push.linuxPushInbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import dev.hermeskotlin.ui.applyAppLanguage
import dev.hermeskotlin.core.chat.ComposeDraft
import dev.hermeskotlin.core.chat.DraftStart
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.appDataDir
import dev.hermeskotlin.ui.update.LocalManagedUpdateOffer
import dev.hermeskotlin.ui.update.ManagedUpdateOffer
import dev.hermeskotlin.ui.update.ManagedUpdateState
import dev.hermeskotlin.core.storage.desktopStorageFolder
import dev.hermeskotlin.core.storage.prepareDesktopStorage
import dev.hermeskotlin.core.storage.startDesktopStorageFresh
import dev.hermeskotlin.desktop.web.Jcef
import dev.hermeskotlin.ui.App
import dev.hermeskotlin.ui.DesktopBack
import dev.hermeskotlin.ui.LocalDesktopBack
import dev.hermeskotlin.ui.LocalFocusHeld
import dev.hermeskotlin.ui.QuickEntryHotkey
import dev.hermeskotlin.ui.SystemColorScheme
import dev.hermeskotlin.ui.keepFocusHeld
import dev.hermeskotlin.ui.LocalShortcuts
import dev.hermeskotlin.ui.Shortcut
import dev.hermeskotlin.ui.ShortcutBus
import dev.hermeskotlin.ui.ShortcutHandler
import dev.hermeskotlin.ui.chat.ChatTarget
import dev.hermeskotlin.ui.chat.dialogOwner
import dev.hermeskotlin.ui.di.sharedModules
import dev.hermeskotlin.ui.update.LocalUpdateInstaller
import dev.hermeskotlin.ui.useAppTextContextMenu
import dev.hermeskotlin.desktop.resources.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.getString
import org.koin.core.context.startKoin
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import kotlinx.coroutines.delay
import java.awt.Desktop
import java.io.File
import java.time.Instant
import java.awt.Frame
import java.awt.Taskbar
import java.awt.desktop.AppReopenedListener
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private const val TITLE = "Kyllene"

/** ⌘ stands where Ctrl does elsewhere. */
private val mac = System.getProperty("os.name").orEmpty().startsWith("Mac")

/**
 * macOS's own dialogs (+ attach, Export's Save) stay light Aqua unless told otherwise, whatever the screens show:
 * they follow the system's appearance instead. AWT reads this once as it starts, so it's set before anything else.
 * Kyllene's own theme can't be read that early: it's in storage that may first ask to be unlocked, with a dialog.
 */
internal fun followSystemAppearance(osName: String?) {
    if (osName.orEmpty().startsWith("Mac")) System.setProperty("apple.awt.application.appearance", "system")
}

/** A chat in a window of its own; [raise] goes up when it's asked for again. */
private data class PoppedChat(val target: ChatTarget, val key: Int, val raise: Int = 0, val raiseGuard: (() -> Boolean)? = null)

fun main(args: Array<String>) {
    followSystemAppearance(System.getProperty("os.name"))
    // An error that ends the app ends the process too: Compose exits only when the app closes normally, and the
    // gateway's socket would otherwise keep Herald running with no window, its tray icon and the one-Herald lock
    // still held, so the next launch could only ask it to come forward. What went wrong goes to crash.log.
    Thread.currentThread().setUncaughtExceptionHandler { _, error ->
        runCatching { File(appDataDir, "crash.log").appendText("${Instant.now()} ${error.stackTraceToString()}\n") }
        error.printStackTrace()
        exitProcess(1)
    }
    if (ClassArchive.recording) ClassArchive.record()
    // A `herald://` link Windows started this launch with: a notification's, or one from a browser.
    val launchLink = args.firstOrNull { it.startsWith("${AppLink.DESKTOP_SCHEME}:", ignoreCase = true) }
    // A second launch brings the running Herald forward, with its link, instead of opening another.
    val flatpak = inFlatpak
    val restartWait = if (flatpak && args.contentEquals(arrayOf("--restart"))) 30_000L else 0L
    val quietLaunch = backgroundInvocation(args, flatpak)
    val instance = SingleInstance.claim(appDataDir, launchLink, restartWait, foreground = !quietLaunch) ?: exitProcess(if (restartWait > 0) 1 else 0)
    // Before the first window (the unlock dialog can be one), and after the hand-off, as it starts AWT.
    useX11WindowClass(x11WindowClass(System.getenv("FLATPAK_ID"), flatpak))
    // Asked after the hand-off: a launch that only reaches the running one needn't start AWT.
    val startupCapable = flatpak && java.awt.SystemTray.isSupported()
    // Linux's light or dark preference, which Compose reads only once there: this follows it as it changes. Asked
    // for now, so the answer comes in while the storage and the settings are read.
    val colorScheme = if (System.getProperty("os.name") == "Linux") LinuxColorScheme({ SystemColorScheme.dark = it }) else null
    val koin = startKoin {
        modules(sharedModules + desktopModule)
        if (!unlockDesktopStorage(
                prepare = { prepareDesktopStorage(this.koin.get()) },
                startFresh = { startDesktopStorageFresh(this.koin.get()) },
                folder = desktopStorageFolder(this.koin.get()),
            )) exitProcess(1) // Quit: the app didn't start, which a launcher or script can tell from the status.
    }.koin
    val settingsStore = koin.get<SettingsStore>()
    // The language picked in Settings, before anything reads a string, so the first window is already in it.
    // The read is a file's; were it ever stuck, the window opens in the system's language and switches once it's in.
    applyAppLanguage(runBlocking { withTimeoutOrNull(2_000) { settingsStore.settings.filterNotNull().first() } }?.language)
    useAppTextContextMenu()
    // Waited for briefly, so the first frame is in the right theme; a desktop that can't say leaves it to Compose.
    colorScheme?.awaitFirst(1_000)
    val links = koin.get<ChatLinks>()
    koin.get<PushSetup>().start()
    if (Jcef.available) koin.get<PhoneToolsBridge>().start()
    val portal = BackgroundPortal()
    // The choice the desktop last confirmed, from the app's own store: a portal still starting at login doesn't hold
    // up the window or decide whether it shows.
    val startup = if (startupCapable) runBlocking { BackgroundStartup.load(koin.get(), portal::request) } else null
    val startHidden = startup != null && backgroundLaunch(args, startup.state.value.choice, startupCapable)
    val saved = WindowMemory.read(koin.get())
    WindowMemory.preload(koin.get(), WindowMemory.CHAT_KEY)
    // The same mark as docs/logo.svg, for the title bar, the taskbar and the tray.
    val icon = Thread.currentThread().contextClassLoader.getResourceAsStream("herald.svg")!!.use { loadSvgPainter(it, Density(1f)) }
    WindowsToasts.register(icon.toAwtImage(Density(1f), LayoutDirection.Ltr, Size(256f, 256f)), appDataDir)
    // Pages met for the first time open as quickly as they do the second time.
    Warmup.start()
    // And launches after this one open sooner.
    ClassArchive.refreshLater()
    application(exitProcessOnExit = false) {
        val shortcuts = remember { ShortcutBus() }
        val back = remember { DesktopBack() }
        val settings = settingsStore.settings.collectAsState().value ?: AppSettings()
        var windowShown by remember { mutableStateOf(!startHidden) }
        // Offered once the portal answers. At login it may still be starting, and a later launch only reaches this
        // instance, so it's asked again for a while rather than leaving no way to turn startup off until Quit.
        var startupControl by remember { mutableStateOf<BackgroundStartup?>(null) }
        val startupState = startupControl?.state?.collectAsState()?.value
        LaunchedEffect(Unit) {
            if (startup != null && awaitPortal(portal::available)) startupControl = startup
        }
        var frame by remember { mutableStateOf<Frame?>(null) }
        val focused = remember { MutableStateFlow(false) }
        var quickOpen by remember { mutableStateOf(false) }
        var quickRaise by remember { mutableStateOf(0) }
        // Bumped by every show(): once the window is visible, Linux asks the window manager to activate it.
        var windowRaise by remember { mutableStateOf(0) }
        var launcherRaiseGuard by remember { mutableStateOf<(() -> Boolean)?>(null) }
        val tray = rememberTrayState()
        // The chat the last notification was about, which a click on it opens.
        var lastNotice by remember { mutableStateOf<DesktopNotice?>(null) }
        var lastLinuxOwner by remember { mutableStateOf<LinuxNoticeOwner?>(null) }

        fun show() {
            launcherRaiseGuard = null
            windowShown = true
            windowRaise++
            frame?.let {
                if (it.extendedState and Frame.ICONIFIED != 0) it.extendedState = it.extendedState and Frame.ICONIFIED.inv()
                // Raised once Compose has made it visible again, after this pass: a hidden window can't come forward.
                SwingUtilities.invokeLater {
                    it.toFront()
                    it.requestFocus()
                }
            }
        }

        val scope = rememberCoroutineScope()
        val updates = remember {
            if (flatpak) FlatpakUpdateController(scope, open = { FlatpakUpdatePortal.open(onEvent = it) },
                onRestartAccepted = { exitApplication() }) else null
        }
        val updateState = updates?.state?.collectAsState()?.value
        LaunchedEffect(updates, settings.checkForUpdates) { updates?.setEnabled(settings.checkForUpdates) }
        DisposableEffect(updates) { onDispose { updates?.close() } }
        val managedUpdate = updates?.let { controller ->
            ManagedUpdateOffer(updateState ?: ManagedUpdateState(), onUpdate = { controller.update() },
                onCancel = controller::cancel, onRestart = controller::restart, onDismiss = controller::dismiss)
        }
        val host = remember { koin.get<ChatHost>() }
        val approveOnce = stringResource(Res.string.notice_approve_once)
        val deny = stringResource(Res.string.notice_deny)
        val noticeLabels = rememberUpdatedState(approveOnce to deny)
        val pushInbox = remember { linuxPushInbox(koin.get<PushKeys>()) }
        val linuxNotices = remember {
            if (System.getProperty("os.name") != "Linux") null else {
                lateinit var notices: LinuxNotifications
                val delivery = PortalNotificationDelivery(
                    onAction = { id, action -> notices.action(id, action) },
                    onFailure = { id, action -> notices.failed(id, action) },
                    onUnavailable = { notices.unavailable() },
                )
                notices = LinuxNotifications(delivery, order = LinuxReplyOrder(pushInbox, koin.get()), actionLabels = { noticeLabels.value }, fallback = { notice, owner ->
                    lastLinuxOwner = owner
                    tray.sendNotification(Notification(notice.title, notice.body, Notification.Type.None))
                }) { settingsStore.settings.value ?: AppSettings() }
                notices
            }
        }
        DisposableEffect(linuxNotices) { onDispose { linuxNotices?.close() } }
        LaunchedEffect(settings) { linuxNotices?.reconcile() }
        LaunchedEffect(Unit) { host.ownerVersion.collectLatest { linuxNotices?.reconcile() } }
        LaunchedEffect(Unit) { koin.get<PushApi>().registrations.collectLatest { linuxNotices?.reconcile() } }

        val connection = remember { koin.get<GatewayConnection>() }
        LaunchedEffect(pushInbox) {
            val inbox = pushInbox ?: return@LaunchedEffect
            val gateways = koin.get<GatewayRepository>()
            val api = koin.get<PushApi>()
            val ntfy = koin.get<NtfyClient>()
            val watches = combine(settingsStore.settings, gateways.list, host.ownerVersion, api.registrations) { prefs, saved, version, registration ->
                saved.current?.takeIf { prefs?.pushAnywhere == true }?.let { PushWatch(it.gatewayUrl.value, version, registration) }
            }.stateIn(this, SharingStarted.Eagerly, null)
            val bots = koin.get<BotsApi>()
            val hiddenBots = DesktopPushBots(koin.get())
            launch {
                combine(watches, connection.state) { watch, state ->
                    watch?.takeIf { state is ConnectionState.Connected && connection.isConnectedTo(it.gatewayUrl) }?.gatewayUrl
                }.distinctUntilChanged().collectLatest { url ->
                    if (url != null) {
                        val socket = connection.state.value
                        hiddenBots.refresh(url, bots) { watches.value?.gatewayUrl == url && connection.isConnectedTo(url) && connection.state.value === socket }
                    }
                }
            }
            DesktopPush(watches, inbox, { sub, connected ->
                ntfy.subscribe(sub.server, sub.topic, sub.sinceSeconds, connected)
            }, { watch, sub, message, title ->
                fun owned() = watches.value == watch && settingsStore.settings.value?.pushAnywhere == true &&
                    gateways.list.value.current?.gatewayUrl?.value == watch.gatewayUrl &&
                    host.ownerVersion.value == watch.ownerVersion && api.registrations.value == watch.registration
                val isReply = message.type == PushMessage.BOT_MESSAGE
                fun current() = owned() && (!isReply || settingsStore.settings.value?.notifyReplies == true)
                fun foreground() = focused.value && connection.isConnectedTo(watch.gatewayUrl)
                val hidden = if (isReply && !foreground() && current()) {
                    val socket = connection.state.value
                    if (connection.isConnectedTo(watch.gatewayUrl)) {
                        hiddenBots.refresh(watch.gatewayUrl, bots) { current() && connection.isConnectedTo(watch.gatewayUrl) && connection.state.value === socket }
                    }
                    hiddenBots.names(watch.gatewayUrl)
                } else null
                val projected = desktopPushNotice(message, ::current, title, foreground(), hiddenBots = hidden)
                    ?: return@DesktopPush
                val owner = LinuxNoticeOwner(watch.gatewayUrl, projected.profile, ::current, open = {
                    val source = host.session.value
                    scope.launch {
                        val trusted = withContext(Dispatchers.IO) { runCatching { inbox.current(sub) }.getOrDefault(false) }
                        if (!trusted || !current()) return@launch
                        val mapped = frame?.takeIf { windowShown && it.isShowing && it.extendedState and Frame.ICONIFIED == 0 }
                        show()
                        if (mapped != null) LinuxWindowActivation.request(mapped) else launcherRaiseGuard = ::current
                        if (projected.destination != null) shortcuts.fire(Shortcut.RevealNotice(source, ::current) {
                            if (current()) when (val destination = projected.destination) {
                                is PushDestination.Bot -> links.openOwnedBot(destination.name, destination.label, destination.session, ::current)
                                is PushDestination.Inbox -> koin.get<InboxLinks>().open(destination.key, ::current)
                            }
                        })
                    }
                }, usesReplyPreference = isReply, answer = {})
                linuxNotices?.post(projected.notice, owner, fromPush = isReply, source = sub) { !isReply || !foreground() }
            }, persist = { url, message ->
                InboxRun.from(message)?.let { run -> koin.get<InboxStore>().receive(url, run).nameOf(run) }
            }, status = { detail ->
                koin.get<PushSetup>().reportReceiver(detail)
                linuxNotices?.reconcile()
            }).start(this)
        }

        // The taskbar button flashes (the Dock icon bounces once) until the user comes back.
        fun askForAttention() {
            if (!focused.value) runCatching {
                if (Taskbar.isTaskbarSupported()) {
                    val taskbar = Taskbar.getTaskbar()
                    val window = frame
                    when {
                        window != null && taskbar.isSupported(Taskbar.Feature.USER_ATTENTION_WINDOW) -> taskbar.requestWindowUserAttention(window)
                        taskbar.isSupported(Taskbar.Feature.USER_ATTENTION) -> taskbar.requestUserAttention(true, false)
                    }
                }
            }
        }
        fun linuxPost(notice: DesktopNotice, owned: () -> Boolean, open: (ChatSession, () -> Boolean) -> Unit) {
            val origin = notice.origin ?: return
            val source = origin.session
            fun valid() = owned() && origin.current() && (settingsStore.settings.value ?: AppSettings()).let {
                if (notice.request == null) it.notifyReplies else it.notifyRequests
            } &&
                (notice.request == null || source.state.value.inputRequests.any { it == notice.request })
            val owner = LinuxNoticeOwner(source.gateway.value, source.profile, ::valid, { open(source, ::valid) }) { choice ->
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    if (valid()) notice.request?.let { source.answer(it, InputAnswers.approval(choice)) }
                }
            }
            val api = koin.get<PushApi>()
            val registration = api.registrations.value
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val shown = linuxNotices?.post(notice, owner) {
                        liveNoticeEligible(notice, origin.unfocused) { api.registrations.value == registration }
                    }
                    if (shown == true) askForAttention()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (valid() && pushInbox != null) koin.get<PushSetup>().reportReceiver(getString(Res.string.push_notice_failed))
                }
            }
        }

        /**
         * Follows a `herald://` link. A notification's Approve or Deny answers its approval where it waits, without
         * the window; one that can't be answered there any more (answered, or another chat open) opens its chat.
         */
        fun follow(link: String) {
            val answer = WindowsToasts.takeAnswer(link)
            if (answer != null) {
                val session = host.session.value?.takeIf { s ->
                    s.state.value.storedSessionId == answer.sessionId && s.state.value.inputRequests.any { it.id == answer.request.id }
                }
                if (session != null) {
                    scope.launch { session.answer(answer.request, InputAnswers.approval(answer.choice)) }
                    return
                }
                show()
                answer.sessionId?.let { links.open(it, title = null) }
                return
            }
            if (handleQuickEntryLink(link) { quickOpen = true; quickRaise++ }) return
            show()
            AppLink.parse(link)?.let(links::follow)
        }

        LaunchedEffect(Unit) {
            launchLink?.let(::follow)
            instance.listen { link -> SwingUtilities.invokeLater { if (link == null) show() else follow(link) } }
        }
        // A Mac's Dock icon brings back a window put away to the menu bar, and the app menu's Settings… opens Settings.
        LaunchedEffect(Unit) {
            if (!mac || !Desktop.isDesktopSupported()) return@LaunchedEffect
            val desktop = Desktop.getDesktop()
            runCatching { desktop.addAppEventListener(AppReopenedListener { SwingUtilities.invokeLater(::show) }) }
            // A herald:// link, which the app's Info.plist claims.
            runCatching { desktop.setOpenURIHandler { event -> SwingUtilities.invokeLater { follow(event.uri.toString()) } } }
            runCatching {
                desktop.setPreferencesHandler {
                    SwingUtilities.invokeLater {
                        show()
                        shortcuts.fire(Shortcut.Settings)
                    }
                }
            }
        }
        // Back from sleep (the clock jumped) or back at the window, a connection waiting out its backoff tries now.
        LaunchedEffect(Unit) {
            var last = System.currentTimeMillis()
            while (true) {
                delay(5_000)
                val now = System.currentTimeMillis()
                if (now - last > 20_000 && connection.state.value is ConnectionState.Reconnecting) connection.retry()
                last = now
            }
        }
        // Chats opened in windows of their own, each with its own key so closing one keeps the others' state.
        val chatWindows = remember { mutableStateListOf<PoppedChat>() }
        var nextWindow by remember { mutableStateOf(0) }
        val post: (DesktopNotice) -> Unit = { notice ->
            lastNotice = notice
            // Windows' own notification where it can be had (it has buttons and stays in the Action Center);
            // otherwise the tray's.
            if (linuxNotices != null) linuxPost(notice, { host.session.value === notice.origin?.session }) { source, current ->
                // Activate during this user action, before revealing its chat dismisses another page.
                val mapped = frame?.takeIf { windowShown && it.isShowing && it.extendedState and Frame.ICONIFIED == 0 }
                show()
                if (mapped != null) {
                    if (current()) LinuxWindowActivation.request(mapped)
                } else {
                    launcherRaiseGuard = current
                    // show() already requested activation.
                }
                shortcuts.fire(Shortcut.RevealChat(source, current))
            }
            else {
                if (!WindowsToasts.show(notice, approveOnce, deny)) tray.sendNotification(Notification(notice.title, notice.body, Notification.Type.None))
                askForAttention()
            }
        }
        LaunchedEffect(Unit) { DesktopNotifier(koin.get(), settingsStore, focused, post) { linuxNotices?.reconcile() }.start(this) }
        // The global shortcut from any app, while the setting is on.
        DisposableEffect(settings.quickEntry) {
            var disposed = false
            // Turning it on starts a request at once, so the row says so rather than "when this is on" next to an on switch.
            QuickEntryHotkey.status = if (System.getProperty("os.name") == "Linux") {
                QuickEntryHotkey.Status(if (settings.quickEntry) QuickEntryHotkey.State.Binding else QuickEntryHotkey.State.Off)
            } else null
            val hotkey = if (settings.quickEntry) GlobalHotkey.register(onStatus = { status ->
                SwingUtilities.invokeLater { if (!disposed) QuickEntryHotkey.status = status }
            }) { SwingUtilities.invokeLater { if (!disposed) quickOpen = true } } else null
            // Off where Windows has none for us (another platform) is no news; held by another app, Settings says so.
            QuickEntryHotkey.taken = settings.quickEntry && hotkey == null && System.getProperty("os.name").orEmpty().startsWith("Windows")
            onDispose { disposed = true; hotkey?.unregister() }
        }

        Tray(
            icon = icon,
            state = tray,
            tooltip = TITLE,
            // A double-click on the icon, or a click on a notification: the window, at that notification's chat.
            onAction = {
                // A Linux notice's own open shows the window it came from: this one, or its chat's own, which the
                // main window mustn't then come forward over.
                val linuxOwner = lastLinuxOwner?.takeIf { linuxNotices != null && it.current() }
                if (linuxOwner != null) linuxOwner.open() else show()
                if (linuxNotices == null) lastNotice?.sessionId?.let { links.open(it, lastNotice?.chatTitle) }
                lastNotice = null
                lastLinuxOwner = null
            },
            menu = {
                Item(stringResource(Res.string.tray_open), onClick = ::show)
                Item(stringResource(Res.string.tray_new_chat)) {
                    show()
                    links.newChat()
                }
                Item(stringResource(Res.string.tray_quick_entry), onClick = { quickOpen = true; quickRaise++ })
                Separator()
                val control = startupControl
                if (control != null && startupState != null) {
                    CheckboxItem(stringResource(Res.string.startup_at_login), checked = startupState.choice != StartupChoice.Off,
                        enabled = !startupState.busy, onCheckedChange = { on -> scope.launch { control.set(on) } })
                    startupState.message?.let { Item(stringResource(it.text), enabled = false, onClick = {}) }
                    Separator()
                }
                Item(stringResource(Res.string.tray_quit), onClick = ::exitApplication)
            },
        )

        val (placement, position, size) = WindowMemory.initial(saved, DpSize(1280.dp, 820.dp))
        // Only where there's a tray to come back from: without one, a hidden window could only be found by launching again.
        val toTray = settings.closeToTray && java.awt.SystemTray.isSupported()
        val windowState = rememberWindowState(placement = placement, position = position, size = size)
        WindowMemory.Remember(windowState, koin.get(), saved)
        Window(
            // Closed, it stays in the tray when the setting says so; otherwise Herald quits.
            onCloseRequest = { if (toTray) windowShown = false else exitApplication() },
            visible = windowShown,
            title = TITLE,
            icon = icon,
            state = windowState,
            // The app's shortcuts go before anything focused, so Ctrl+N is a new chat even from the composer.
            onPreviewKeyEvent = { event -> Shortcut.of(event, mac)?.let(shortcuts::fire) ?: false },
            onKeyEvent = { event ->
                when {
                    // Escape is the desktop's back; with nothing to close, it stops the reply.
                    event.type == KeyEventType.KeyDown && event.key == Key.Escape -> back.back() || shortcuts.fire(Shortcut.Escape)
                    // Typing or pasting that nothing focused took goes to the composer.
                    else -> Shortcut.unhandled(event, mac)?.let(shortcuts::fire) ?: false
                }
            },
        ) {
            dialogOwner = window
            frame = window
            KeepX11CanvasAligned(window)
            LaunchedEffect(windowRaise) {
                if (windowRaise != 0) {
                    val current = launcherRaiseGuard
                    SwingUtilities.invokeLater { if (current?.invoke() != false) LinuxWindowActivation.request(window) }
                }
            }
            // Narrow enough for Windows' snap layouts (a third of a screen), where the sidebar folds into a drawer;
            // past that, things would only be cut off.
            LaunchedEffect(Unit) { window.minimumSize = java.awt.Dimension(500, 520) }
            val windowFocused = LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(windowFocused, windowShown) {
                focused.value = windowFocused && windowShown
                // Back in the window, the user has seen what's new: a later tray click shouldn't jump to an old chat.
                if (focused.value) {
                    lastNotice = null
                    lastLinuxOwner = null
                }
                if (focused.value && connection.state.value is ConnectionState.Reconnecting) connection.retry()
            }
            val titleBar = DesktopTitleBar.rememberFor(window)
            val focusHeld = remember { mutableStateOf(false) }
            CompositionLocalProvider(
                desktopScrolling(window),
                LocalShortcuts provides shortcuts,
                LocalDesktopBack provides back,
                LocalClipboard provides rememberPatientClipboard(),
                LocalFocusHeld provides focusHeld,
            ) {
                // Under the app's handlers, so a page open over the chat sees Ctrl+W first.
                ShortcutHandler { shortcut ->
                    when (shortcut) {
                        is Shortcut.PopOut -> {
                            val id = shortcut.target.storedSessionId ?: return@ShortcutHandler false
                            val open = chatWindows.indexOfFirst { it.target.storedSessionId == id }
                            if (open >= 0) chatWindows[open] = chatWindows[open].let { it.copy(raise = it.raise + 1, raiseGuard = null) }
                            else chatWindows += PoppedChat(shortcut.target, nextWindow++)
                            true
                        }
                        Shortcut.CloseWindow -> {
                            if (toTray) windowShown = false else exitApplication()
                            true
                        }
                        else -> false
                    }
                }
                Box(Modifier.fillMaxSize().keepFocusHeld(focusHeld)) {
                    CompositionLocalProvider(LocalUpdateInstaller provides DesktopUpdater, LocalManagedUpdateOffer provides managedUpdate) {
                        App(
                            appVersion = System.getProperty("herald.version"),
                            releasesRepo = System.getProperty("herald.releasesRepo"),
                            onDarkTheme = { titleBar?.dark(it) },
                            onBackground = { paintWindowBackground(window, it) },
                            titleBar = titleBar?.forScreens(),
                            // A chat window holds its own connection, so switching the main window to another
                            // gateway (to open one of its chats) leaves the windows up. Signed out of a gateway:
                            // its chats' windows close, calls and all.
                            onSessionEnded = { url ->
                                val auth = koin.get<AuthApi>()
                                scope.launch {
                                    if (!auth.hasStoredSession(GatewayUrl.parse(url))) {
                                        chatWindows.removeAll { it.target.gateway.url == url }
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }

        for (popped in chatWindows) {
            key(popped.key) {
                ChatWindow(
                    shown = popped.target,
                    onShown = { next ->
                        val at = chatWindows.indexOfFirst { it.key == popped.key }
                        // A chat already in a window of its own comes forward there rather than open twice.
                        val other = next.storedSessionId?.let { id -> chatWindows.indexOfFirst { it.target.storedSessionId == id } } ?: -1
                        when {
                            other >= 0 -> chatWindows[other] = chatWindows[other].let { it.copy(raise = it.raise + 1, raiseGuard = null) }
                            at >= 0 -> chatWindows[at] = chatWindows[at].copy(target = next)
                        }
                    },
                    koin = koin,
                    icon = icon,
                    mac = mac,
                    onShowMain = ::show,
                    onPost = { notice ->
                        if (linuxNotices == null) post(notice) else {
                            linuxPost(notice,
                                // The window outlives a profile switch in the main window, so its notices do too: it
                                // closes with its gateway, and its own host says when its chat is replaced.
                                owned = { host.session.value?.gateway == notice.origin?.session?.gateway && chatWindows.any { it.key == popped.key } },
                                open = { _, current ->
                                    val at = chatWindows.indexOfFirst { it.key == popped.key }
                                    if (at >= 0) chatWindows[at] = chatWindows[at].let { it.copy(raise = it.raise + 1, raiseGuard = current) }
                                },
                            )
                        }
                    },
                    onClose = { chatWindows.removeAll { it.key == popped.key }; linuxNotices?.reconcile() },
                    onNoticeChange = { linuxNotices?.reconcile() },
                    raise = popped.raise,
                    raiseGuard = popped.raiseGuard,
                )
            }
        }

        QuickEntryWindow(
            visible = quickOpen,
            raise = quickRaise,
            onDismiss = { quickOpen = false; quickRaise = 0 },
            onSend = { text, target ->
                quickOpen = false
                quickRaise = 0
                // The open chat takes it if it can; one it can't reach (Settings over it, still connecting) gets a new chat.
                if (target == QuickTarget.NewChat || !shortcuts.fire(Shortcut.Prompt(text))) {
                    links.newChat(ComposeDraft(text = text, start = DraftStart.Send))
                }
            },
        )
    }
    // The windows are gone; Chromium's helper processes go with the app, not after it.
    try { Jcef.shutdown() } finally { instance.close(); colorScheme?.close() }
    exitProcess(0)
}
