package dev.hermeskotlin.android

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalUriHandler
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.core.content.pm.ShortcutManagerCompat
import dev.hermeskotlin.android.notify.BotNotifier
import dev.hermeskotlin.android.notify.BotShortcuts
import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.android.phone.PhoneConfirmations
import dev.hermeskotlin.ui.settings.AppIconRestart
import dev.hermeskotlin.ui.settings.PhoneQuestion
import dev.hermeskotlin.core.chat.AppLink
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.inbox.InboxLinks
import dev.hermeskotlin.core.rooms.RoomLinks
import dev.hermeskotlin.core.chat.ComposeDraft
import dev.hermeskotlin.core.chat.SharedContent
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.ui.App
import dev.hermeskotlin.ui.chat.readAttachments
import dev.hermeskotlin.ui.voice.isVoiceChatActiveOrStarting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * The app. The launcher doesn't start it by this name but through one alias per app icon (AppIcons), and the
 * default icon's alias is called MainActivity, this activity's old name, so home-screen icons from before stay.
 * A FragmentActivity because BiometricPrompt (App lock) needs one.
 */
class HeraldActivity : FragmentActivity() {

    // The last theme shown, read synchronously so the window behind the first frame already matches it.
    private val windowPrefs by lazy { getSharedPreferences("window", MODE_PRIVATE) }

    private val host: ChatHost by inject()
    private val connection: GatewayConnection by inject()
    private val links: ChatLinks by inject()
    private val roomLinks: RoomLinks by inject()
    private val inboxLinks: InboxLinks by inject()
    private val settings: SettingsStore by inject()
    private val appScope: CoroutineScope by inject()
    private val bots: BotNotifier by inject()
    private val notifications: ChatNotifications by inject()
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val app get() = application as HermesApplication
    private val appLock get() = app.appLock
    private val lockGate by lazy {
        AppLockGate(
            this,
            appLock,
            onUnlocked = ::openHeldIntent,
            onCancelled = ::clearCancelledFreshVoiceIntent,
        )
    }

    /** Set when the lock closes, so the unlock prompt shows by itself once, not again after a cancel. */
    private var promptOnResume = false

    /** Between onResume and onPause: what the user is looking at. */
    private val resumed = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (windowPrefs.contains(KEY_DARK)) applyWindowTheme(windowPrefs.getBoolean(KEY_DARK, false))
        // The stored setting is read asynchronously; this copy decides the very first frame.
        val lockOn = windowPrefs.getBoolean(KEY_APP_LOCK, false)
        // Switching the app icon restarts Herald in a new task: that's no fresh open, so it stays unlocked.
        appLock.onLaunch(lockOn, fresh = savedInstanceState == null && !AppIconRestart.take())
        lockGate.hideFromRecents(lockOn)
        promptOnResume = appLock.locked.value
        followAppLockSetting()
        askForNotificationsOnFirstTurn()
        if (savedInstanceState == null) handleIntent(intent)
        val browser = InAppBrowser(
            this,
            dark = { windowPrefs.getBoolean(KEY_DARK, false) },
            openWebLinksInBrowser = { settings.settings.value?.openWebLinksInBrowser == true },
        )
        askPhoneQuestionsInApp()
        bots.republishIfIconChanged()
        setContent {
            val locked by appLock.locked.collectAsState()
            val asked by PhoneConfirmations.asking.collectAsState()
            val question = asked.firstOrNull()?.let { q ->
                PhoneQuestion(
                    key = q.key,
                    title = q.title,
                    what = q.what,
                    allow = { PhoneConfirmations.allow(q.key, this) },
                    deny = { PhoneConfirmations.deny(q.key) },
                )
            }
            CompositionLocalProvider(LocalUriHandler provides remember { browser }) {
                App(
                    appVersion = BuildConfig.VERSION_NAME,
                    releasesRepo = BuildConfig.RELEASES_REPO,
                    onDarkTheme = { dark ->
                        applyWindowTheme(dark)
                        windowPrefs.edit { putBoolean(KEY_DARK, dark) }
                    },
                    locked = locked,
                    onUnlock = lockGate::ask,
                    phoneQuestion = question,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** A link, shortcut, notification or share, opened now or once App lock lets the user in. */
    private fun handleIntent(intent: Intent?) {
        intent ?: return
        // A call's Answer: it stops ringing at once, App lock or not; the chat it names opens below.
        intent.getStringExtra(ChatNotifications.EXTRA_ANSWERED_CALL)?.let {
            notifications.answered(it)
            intent.removeExtra(ChatNotifications.EXTRA_ANSWERED_CALL)
        }
        if (appLock.locked.value) {
            app.heldIntent = intent
            return
        }
        val shared = sharedContent(this, intent)
        if (shared != null) share(shared, sharedToBot(intent)) else openLinkedChat(intent)
    }

    /** The bot a share was aimed at from the share sheet (its conversation shortcut), or null for a new chat. */
    private fun sharedToBot(intent: Intent): String? =
        intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)
            ?.takeIf { it.startsWith(BotShortcuts.ID_PREFIX) }
            ?.removePrefix(BotShortcuts.ID_PREFIX)
            ?.takeIf { it.isNotBlank() }

    private fun openHeldIntent() {
        val intent = app.heldIntent
        app.heldIntent = null
        if (intent != null) {
            handleIntent(intent)
        }
        consumePendingAssistantFreshVoice()
    }

    /** Drops a held assistant fresh-voice launch if unlock is cancelled or the user leaves while locked. */
    private fun clearCancelledFreshVoiceIntent() {
        app.pendingAssistantFreshVoice = false
        if (app.heldIntent?.getBooleanExtra(EXTRA_ASSISTANT_FRESH_VOICE, false) == true) {
            app.heldIntent = null
        }
    }

    /** Consumes the in-process fresh-voice handoff flag once the activity is unlocked and foregrounded. */
    private fun consumePendingAssistantFreshVoice() {
        if (!appLock.locked.value && app.pendingAssistantFreshVoice) {
            app.pendingAssistantFreshVoice = false
            startFreshVoiceAfterUnlock()
        }
    }

    /**
     * Starts a fresh voice conversation from the Android assistant only after the device keyguard is
     * dismissed and no voice call is already active or starting. Cancelling keyguard dismissal drops it.
     */
    private fun startFreshVoiceAfterUnlock() {
        if (isVoiceChatActiveOrStarting()) return
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked != true) {
            links.startFreshVoiceChat()
            return
        }
        keyguard.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    if (!isFinishing && !isDestroyed && !appLock.locked.value && !isVoiceChatActiveOrStarting()) {
                        links.startFreshVoiceChat()
                    }
                }
            },
        )
    }

    /**
     * A tapped notification about a chat opens that chat, not just the last one; a bot's notification or
     * shortcut opens that bot's chat; a room's notification opens that room; a `hermes://` link opens what it
     * names (a new chat, a stored one, a bot).
     */
    private fun openLinkedChat(intent: Intent) {
        val bot = intent.getStringExtra(ChatNotifications.EXTRA_OPEN_BOT)
        val room = intent.getStringExtra(ChatNotifications.EXTRA_OPEN_ROOM)
        val sessionId = intent.getStringExtra(ChatNotifications.EXTRA_OPEN_SESSION)
        val title = intent.getStringExtra(ChatNotifications.EXTRA_OPEN_TITLE)
        val link = intent.data?.let { AppLink.parse(it.toString()) }
        val inbox = intent.getStringExtra(ChatNotifications.EXTRA_OPEN_INBOX)
        val freshVoice = intent.getBooleanExtra(EXTRA_ASSISTANT_FRESH_VOICE, false)
        when {
            freshVoice -> {
                app.pendingAssistantFreshVoice = false
                intent.removeExtra(EXTRA_ASSISTANT_FRESH_VOICE)
                startFreshVoiceAfterUnlock()
                return
            }
            inbox != null -> inboxLinks.open(inbox)
            room != null -> roomLinks.open(room, title)
            bot != null -> links.openBot(bot, title, sessionId)
            sessionId != null -> links.open(sessionId, title)
            link != null -> links.follow(link)
            else -> return
        }
        // Handled once: a recreated activity must not jump back to it.
        intent.removeExtra(ChatNotifications.EXTRA_OPEN_SESSION)
        intent.removeExtra(ChatNotifications.EXTRA_OPEN_BOT)
        intent.removeExtra(ChatNotifications.EXTRA_OPEN_ROOM)
        intent.removeExtra(ChatNotifications.EXTRA_OPEN_INBOX)
        intent.data = null
    }

    /**
     * Shared text and files become a draft for the user to look over and send: in a new chat, or in [bot]'s chat
     * when the share sheet aimed it at a bot. With neither, the app asks which chat first (an open one or a new
     * one), so a share into a chat already running doesn't start another. The files are read through the
     * composer's own pipeline (photos scaled down, size limits). Before sign-in the draft waits and opens once
     * signed in.
     */
    private fun share(shared: SharedContent, bot: String?) {
        if (shared.isEmpty) return
        // The app's scope, so a rotation mid-read doesn't drop the share.
        appScope.launch {
            val (files, error) = readAttachments(applicationContext, shared.filesToAttach.map(Uri::parse))
            val draft = ComposeDraft(text = shared.draftText, attachments = files, notice = error ?: shared.leftOverNotice)
            if (bot != null) links.shareToBot(bot, draft) else links.share(draft)
        }
    }

    /** Mirrors the App lock setting into the lock, the Recents privacy and the copy read at launch. */
    private fun followAppLockSetting() {
        lifecycleScope.launch {
            settings.settings.filterNotNull().map { it.appLock }.distinctUntilChanged().collect { on ->
                windowPrefs.edit { putBoolean(KEY_APP_LOCK, on) }
                appLock.setEnabled(on)
                lockGate.hideFromRecents(on)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        appLock.onForeground(SystemClock.elapsedRealtime())
        if (appLock.locked.value) promptOnResume = true
        // Android cuts a background app's network once no turn keeps it in the foreground; coming back
        // shouldn't sit out the rest of a reconnect backoff.
        if (connection.state.value is ConnectionState.Reconnecting) connection.retry()
    }

    override fun onResume() {
        super.onResume()
        resumed.value = true
        // In front, so the user sees the chats: a call ringing for an answer is answered by looking.
        notifications.hangUp()
        if (promptOnResume) {
            promptOnResume = false
            lockGate.ask()
        }
        consumePendingAssistantFreshVoice()
    }

    override fun onPause() {
        super.onPause()
        resumed.value = false
    }

    /** Phone tools ask in a dialog here while the app is in front and unlocked, else in a notification. */
    private fun askPhoneQuestionsInApp() {
        lifecycleScope.launch {
            combine(resumed, appLock.locked) { front, locked -> front && !locked }
                .collect { PhoneConfirmations.inApp.value = it }
        }
    }

    override fun onStop() {
        super.onStop()
        // A rotation isn't leaving the app.
        if (!isChangingConfigurations) {
            clearCancelledFreshVoiceIntent()
            appLock.onBackground(SystemClock.elapsedRealtime())
        }
    }

    /** The app theme can differ from the system's, so the window and bar icons follow the app. */
    private fun applyWindowTheme(dark: Boolean) {
        window.setBackgroundDrawableResource(if (dark) R.color.window_background_dark else R.color.window_background_light)
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    /** Asked once, when the first turn starts: that is when "tell me when it's done" makes sense. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun askForNotificationsOnFirstTurn() {
        if (Build.VERSION.SDK_INT < 33 || windowPrefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) return
        lifecycleScope.launch {
            host.session.flatMapLatest { it?.state ?: emptyFlow() }.first { it.running }
            windowPrefs.edit { putBoolean(KEY_ASKED_NOTIFICATIONS, true) }
            notificationPermission.launch(permission)
        }
    }

    companion object {
        /** Internal extra from [dev.hermeskotlin.android.assist.HeraldAssistSession] for direct fresh voice mode. */
        const val EXTRA_ASSISTANT_FRESH_VOICE = "dev.hermeskotlin.assistant.FRESH_VOICE"
        private const val KEY_DARK = "dark"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
        private const val KEY_APP_LOCK = "app_lock"
    }
}
