package dev.hermeskotlin.ui.di

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.ui.voice.LatestVoiceReplies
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
    viewModelOf(::RoomsViewModel)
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
            latestVoiceReplies = getOrNull(),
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
            latestVoiceReplies = getOrNull(),
        )
    }
    // One for the app: reads a Talk request's later finals while it's the latest input, once the person turns it on.
    single {
        val auth = get<AuthApi>()
        val settings = get<SettingsStore>().settings
        LatestVoiceReplies(
            get(), get(), get(),
            enabled = { settings.value?.readBackgroundCompletions == true },
            account = { url -> LatestVoiceReplies.accountOf((auth.me(url) as? ApiResult.Success)?.value) },
        )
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
