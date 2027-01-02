package dev.hermeskotlin.core.di

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.BrowserSignIn
import dev.hermeskotlin.core.auth.SignInKeepAlive
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.auth.WebCookieJar
import dev.hermeskotlin.core.backup.BackupCodec
import dev.hermeskotlin.core.backup.BackupInstall
import dev.hermeskotlin.core.backup.GatewayBackups
import dev.hermeskotlin.core.backup.SettingsBackup
import dev.hermeskotlin.core.backup.appBackupSections
import dev.hermeskotlin.core.cache.OfflineCache
import dev.hermeskotlin.core.cache.OfflineDatabase
import dev.hermeskotlin.core.chat.AttentionTracker
import dev.hermeskotlin.core.phone.AgentScreens
import dev.hermeskotlin.core.chat.BotReplyThreadJournal
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatLinks
import dev.hermeskotlin.core.chat.DraftStore
import dev.hermeskotlin.core.chat.SessionWatcher
import dev.hermeskotlin.core.sessions.ActiveSessions
import dev.hermeskotlin.core.sessions.SeenStore
import io.ktor.util.date.getTimeMillis
import dev.hermeskotlin.core.chat.LastChatStore
import dev.hermeskotlin.core.chat.ToolRiskStore
import dev.hermeskotlin.core.capabilities.CapabilitiesApi
import dev.hermeskotlin.core.capabilities.SkillsHubApi
import dev.hermeskotlin.core.plugins.NextPromptApi
import dev.hermeskotlin.core.plugins.PluginsApi
import dev.hermeskotlin.core.cron.CronApi
import dev.hermeskotlin.core.insights.InsightsApi
import dev.hermeskotlin.core.config.ConfigApi
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.AccessTokens
import dev.hermeskotlin.core.gateway.ConnectionCheck
import dev.hermeskotlin.core.gateway.GatewayFailover
import dev.hermeskotlin.core.gateway.GatewayProbe
import dev.hermeskotlin.core.gateway.ClientCertAliases
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.mtlsEngine
import dev.hermeskotlin.core.media.LinkPreviews
import dev.hermeskotlin.core.media.MediaApi
import dev.hermeskotlin.core.media.publicWebEngine
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.push.NtfyClient
import dev.hermeskotlin.core.inbox.InboxLinks
import dev.hermeskotlin.core.inbox.InboxStore
import dev.hermeskotlin.core.push.PushApi
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.startInstruction
import dev.hermeskotlin.core.rpc.openGatewaySocket
import dev.hermeskotlin.core.sessions.ChatListPrefsStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.slash.SlashApi
import dev.hermeskotlin.core.update.SupportNotice
import dev.hermeskotlin.core.update.UpdateChecker
import dev.hermeskotlin.core.journey.JourneyApi
import dev.hermeskotlin.core.pet.PetApi
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotHealth
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.projects.ProjectsApi
import dev.hermeskotlin.core.threads.ThreadsApi
import dev.hermeskotlin.core.threads.ThreadsRepository
import dev.hermeskotlin.core.vault.VaultApi
import dev.hermeskotlin.core.bots.SidebarModeStore
import dev.hermeskotlin.core.rooms.RoomLinks
import dev.hermeskotlin.core.rooms.RoomSeenStore
import dev.hermeskotlin.core.rooms.RoomsApi
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.GatewaySpeechStreams
import dev.hermeskotlin.core.voice.SpeechStreams
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

private const val OUTSIDE_CLIENT = "outside"

/** The platform's file for the chat background a restore replaced, kept for its undo (a [dev.hermeskotlin.core.settings.BlobFile]). */
internal const val UNDO_WALLPAPER_FILE = "backup.undo.wallpaper"

/**
 * Platform bindings: a [dev.hermeskotlin.core.storage.KeyValueStore] implementation, the file behind the
 * [dev.hermeskotlin.core.settings.WallpaperStore], and what backups need of the device (its cipher, its name and
 * version, its checks, and the [UNDO_WALLPAPER_FILE]).
 */
expect val platformModule: Module

val coreModule = module {
    single { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    single { PersistentCookiesStorage(get(), get()) }
    single { WebCookieJar(get(), get(), get(), get()) }
    single { AccessTokens(get()) }
    single { NativeTokens(get()) }
    single { ClientCertAliases() }
    // One engine for the REST calls and the /api/ws upgrade, presenting each gateway's client certificate.
    single { createHttpClient(engine = mtlsEngine(get(), get(), get()), cookies = get<PersistentCookiesStorage>(), access = get(), bearer = get()) }
    single { GatewayProbe(get()) }
    single {
        val client = get<HttpClient>()
        ConnectionCheck(get(), get(), openSocket = { url, ticket -> client.openGatewaySocket(url, ticket) })
    }
    single { AuthApi(get(), get(), get()) }
    // The Android app holds itself up while the browser is in front; nothing needs to on the desktop.
    single { BrowserSignIn(get(), get(), getOrNull() ?: SignInKeepAlive.None) }
    single { GatewayRepository(get()) }
    // Each app view model keeps its own window of misses.
    factory { GatewayFailover() }
    single { SessionsApi(get()) }
    single { CronApi(get()) }
    single { CapabilitiesApi(get()) }
    single { SkillsHubApi(get()) }
    single { PluginsApi(get()) }
    single { NextPromptApi(get(), get(), get()) }
    single { InsightsApi(get()) }
    single { ConfigApi(get()) }
    single { LastChatStore(get()) }
    single { AgentScreens() }
    single { DraftStore(get()) }
    single { ProfilesApi(get()) }
    single { ProfileStore(get()) }
    single { SettingsStore(get(), get()) }
    single {
        val client = get<HttpClient>()
        GatewayConnection(
            auth = get(),
            openSocket = { url, ticket -> client.openGatewaySocket(url, ticket) },
            scope = get(),
            network = get(),
        )
    }
    // A chat window's own connection to its gateway, beside the app's: each window keeps streaming while the
    // main window shows another gateway's chat. Named for [dev.hermeskotlin.desktop.ChatWindow].
    factory(named("window")) {
        val client = get<HttpClient>()
        GatewayConnection(
            auth = get(),
            openSocket = { url, ticket -> client.openGatewaySocket(url, ticket) },
            scope = get(),
            network = get(),
        )
    }
    single { ToolRiskStore(get()) }
    single { OfflineCache(get<OfflineDatabase>().dao(), get()) { getTimeMillis() } }
    single { ActiveSessions(get(), get(), profiles = get()) }
    single { BotReplyThreadJournal(get()) }
    single { ChatHost(get(), get(), get(), get(), get(), get(), active = get(), replyThreadJournal = get()) }
    single(createdAtStart = true) { AttentionTracker(get(), get(), get(), get()) }
    single(createdAtStart = true) { SessionWatcher(get(), get(), get(), get(), get()) }
    single { SeenStore(get()) { getTimeMillis() / 1000.0 } }
    single { ChatListPrefsStore(get()) }
    single { ChatLinks() }
    single { ModelsApi(get()) }
    single { SlashApi(get()) }
    single { PetApi(get()) }
    single { BotsApi(get()) }
    single { ProjectsApi(get(), get()) }
    single { ThreadsApi(get()) }
    single { VaultApi(get()) }
    single {
        val settings = get<SettingsStore>()
        ThreadsRepository(get(), get(), get(), get(), startInstruction = { settings.startInstruction() })
    }
    single { BotChats(get<BotsApi>()) }
    single { RoomsApi(get()) }
    single { RoomSeenStore(get()) }
    single { RoomLinks() }
    single {
        val bots = get<BotsApi>()
        BotHealth(get(), get(), get()) { bots.runtimeCheck(it) }
    }
    single { SidebarModeStore(get()) }
    single { JourneyApi(get()) }
    single { AudioApi(get()) }
    single<SpeechStreams> { GatewaySpeechStreams(get(), get()) }
    // Outside requests (pictures from the web, GitHub) get a client without the gateway's cookies.
    single(named(OUTSIDE_CLIENT)) { createHttpClient() }
    single { MediaApi(get(), get(named(OUTSIDE_CLIENT))) }
    // Previews fetch without a tap, so their client also refuses addresses on the user's own networks.
    single { LinkPreviews(createHttpClient(publicWebEngine())) }
    single { UpdateChecker(get(named(OUTSIDE_CLIENT)), get()) }
    single { SupportNotice(get(), get()) }
    // ntfy is someone else's server: never send it the gateway's cookies.
    single { NtfyClient(get(named(OUTSIDE_CLIENT))) }
    single { PushApi(get()) }
    single { InboxStore(get()) }
    single { InboxLinks() }
    single { BackupCodec(get()) }
    single { BackupInstall(get()) }
    single {
        val auth = get<AuthApi>()
        // An undo keeps a restored gateway that was signed in to since: only removing it in Gateways signs out of it.
        val sections = appBackupSections(get(), get(), get(), auth::hasStoredSession, get(), get(named(UNDO_WALLPAPER_FILE)))
        SettingsBackup(get(), sections, get(), get(), get(), get())
    }
    // Backups go to the gateway beside the chat's uploads, whose folder lookup they share.
    single { GatewayBackups(get(), get<SessionsApi>().uploads, get(), get(), get(), get()) }
}
