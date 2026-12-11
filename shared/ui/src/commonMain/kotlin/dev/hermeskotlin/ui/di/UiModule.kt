package dev.hermeskotlin.ui.di

import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.chat.LatestInput
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.ui.isDesktop
import dev.hermeskotlin.ui.voice.LatestVoiceReplies
import dev.hermeskotlin.ui.voice.VoiceController
import dev.hermeskotlin.core.di.coreModule
import dev.hermeskotlin.core.di.platformModule
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.ui.AppViewModel
import dev.hermeskotlin.ui.backup.BackupViewModel
import dev.hermeskotlin.ui.backup.EngineBackupOps
import dev.hermeskotlin.ui.bots.BotsViewModel
import dev.hermeskotlin.ui.chat.ChatViewModel
import dev.hermeskotlin.ui.chat.ReplySpeakerSource
import dev.hermeskotlin.ui.connect.ConnectViewModel
import dev.hermeskotlin.ui.sessions.CapabilitiesViewModel
import dev.hermeskotlin.ui.sessions.SkillsHubViewModel
import dev.hermeskotlin.ui.sessions.ConfigViewModel
import dev.hermeskotlin.ui.plugins.PluginsViewModel
import dev.hermeskotlin.ui.sessions.InsightsViewModel
import dev.hermeskotlin.ui.inbox.InboxViewModel
import dev.hermeskotlin.core.inbox.InboxNotices
import dev.hermeskotlin.core.inbox.NoInboxNotices
import dev.hermeskotlin.ui.sessions.ScheduledViewModel
import dev.hermeskotlin.ui.rooms.RoomsViewModel
import dev.hermeskotlin.ui.sessions.OtherChatsViewModel
import dev.hermeskotlin.ui.sessions.SessionsViewModel
import dev.hermeskotlin.ui.settings.PhoneToolsViewModel
import dev.hermeskotlin.ui.settings.SettingsViewModel
import dev.hermeskotlin.ui.settings.VaultViewModel
import dev.hermeskotlin.ui.signin.SignInViewModel
import dev.hermeskotlin.core.phone.NoWatchedPlaces
import dev.hermeskotlin.core.phone.WatchedPlaces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.core.qualifier.named
import org.koin.dsl.module

val uiModule = module {
    viewModelOf(::AppViewModel)
    viewModelOf(::ConnectViewModel)
    viewModelOf(::SignInViewModel)
    viewModelOf(::SessionsViewModel)
    // Handed the sidebar's list view model, whose list it reads.
    viewModel { params -> OtherChatsViewModel(params.get(), get(), get(), get()) }
    viewModelOf(::BotsViewModel)
    // A message sent in a room is text sent: no spoken request's chat is read aloud after it.
    viewModel { RoomsViewModel(get(), get(), get(), latestInput = if (isDesktop) null else get<LatestVoiceReplies>()) }
    viewModelOf(::ScheduledViewModel)
    viewModel { InboxViewModel(get(), get(), get(), get(), get(), get(), getOrNull<InboxNotices>() ?: NoInboxNotices) }
    viewModelOf(::CapabilitiesViewModel)
    viewModelOf(::SkillsHubViewModel)
    viewModelOf(::ConfigViewModel)
    viewModelOf(::PluginsViewModel)
    viewModelOf(::InsightsViewModel)
    // Spelled out: past 22 parameters viewModelOf has no overload, and the last two are optional.
    viewModel {
        ChatViewModel(
            get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
            get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
            seen = getOrNull(),
            threads = getOrNull(),
            linkPreviews = get(),
            readAloudVoices = getOrNull(),
            // Only Android says whether the phone is locked.
            deviceLock = getOrNull() ?: DeviceLock.None,
            nextPromptApi = get(),
            readAloudKeepAlive = getOrNull(),
            latestVoiceReplies = if (isDesktop) null else get<LatestVoiceReplies>(),
        )
    }
    // A chat in a window of its own (the desktop's Open in new window), with the host it's handed: the app's one
    // host holds only the main window's chat.
    viewModel(named(CHAT_WINDOW)) { params ->
        ChatViewModel(
            get(), params.get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
            get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
            seen = getOrNull(),
            threads = getOrNull(),
            linkPreviews = get(),
            readAloudVoices = getOrNull(),
            deviceLock = getOrNull() ?: DeviceLock.None,
            nextPromptApi = get(),
            readAloudKeepAlive = getOrNull(),
            latestVoiceReplies = if (isDesktop) null else get<LatestVoiceReplies>(),
        )
    }
    // One for the app, on the phone: reads the replies of the chat the latest spoken request went to, once the person
    // turns it on. It reads and calls with a voice controller of its own on the main thread, where Read aloud is
    // driven, so no chat has to be on screen.
    single {
        val auth = get<AuthApi>()
        val audio = get<AudioApi>()
        val connection = get<GatewayConnection>()
        val sessions = get<SessionsApi>()
        val host = get<ChatHost>()
        val active = getOrNull<ActiveSessions>()
        val liveCalls = getOrNull<LiveCalls>()
        val settings = get<SettingsStore>().settings
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val koin = getKoin()
        // What's said in a call it opens is spoken input too, told to the reader itself.
        lateinit var reader: LatestVoiceReplies
        val said = object : LatestInput {
            override fun voiceInput() = reader.voiceInput()
            override fun voiceSent(order: Long, chat: ChatSession, gateway: GatewayUrl, profile: String?, watch: String?) =
                reader.voiceSent(order, chat, gateway, profile, watch)
            override fun textInput() = reader.textInput()
            override fun textRefused(order: Long) = reader.textRefused(order)
        }
        reader = LatestVoiceReplies(
            VoiceController(
                audio, get(), get(), main, get(), keepAlive = getOrNull(), readAloudKeepAlive = getOrNull(), liveCalls = liveCalls,
                // A call it opens takes no spoken approval from a locked phone, as any call doesn't.
                deviceLock = getOrNull() ?: DeviceLock.None, latestInput = said,
            ),
            main,
            enabled = settings.map { it?.readBackgroundCompletions == true }
                .stateIn(main, SharingStarted.Eagerly, settings.value?.readBackgroundCompletions == true),
            // Out of reach or rate-limited: not known now (throws); signed out or refused: none.
            account = { url ->
                when (val me = auth.me(url)) {
                    is ApiResult.Success -> LatestVoiceReplies.accountOf(me.value)
                    is ApiResult.Unavailable, ApiResult.RateLimited -> throw IllegalStateException("The account can't be told now")
                    else -> null
                }
            },
            talksLive = { url, profile -> liveCalls != null && (audio.voiceLiveStatus(url, profile) as? ApiResult.Success)?.value?.live == true },
            // Built after this one (it tells this one of the watch's input), so looked up when needed.
            watch = { koin.getOrNull<WatchRelay>()?.laterReplies },
            host = host,
            // The chat followed once the screen and the watch let it go, as the host opens one, on the gateway connected now.
            // On another gateway now: not followed. Not connected a moment: followed, and attached once it is.
            reopen = { url, storedId, profile ->
                if ((connection.state.value as? ConnectionState.Connected)?.gateway?.let { it != url } == true) {
                    null
                } else {
                    val ownScope = CoroutineScope(main.coroutineContext + SupervisorJob(main.coroutineContext[Job]))
                    val own = ChatSession(url, storedId, null, connection, sessions, ownScope, profile, startInstruction = host.startInstruction, ownerVersion = host.ownerVersion.value, active = active)
                    own.start()
                    LatestVoiceReplies.OwnChat(own) {
                        own.stop()
                        ownScope.cancel()
                    }
                }
            },
        )
        reader
    }
    viewModelOf(::SettingsViewModel)
    viewModelOf(::VaultViewModel)
    viewModel { BackupViewModel(EngineBackupOps(get(), get(), get())) }
    single { ReplySpeakerSource() }
    // Watched places are the platform's; one without them shows none.
    viewModel { PhoneToolsViewModel(get(), get(), getOrNull<WatchedPlaces>() ?: NoWatchedPlaces) }
}

/** The [ChatViewModel] of a chat in its own window, made with that window's `ChatHost` as its parameter. */
const val CHAT_WINDOW = "chat-window"

/** Every shared module, in dependency order. */
val sharedModules = listOf(platformModule, coreModule, uiModule)
