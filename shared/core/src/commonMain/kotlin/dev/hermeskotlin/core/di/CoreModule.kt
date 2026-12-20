package dev.hermeskotlin.core.di

import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.bots.BotsHubApi
import dev.hermeskotlin.core.bots.BrainApi
import dev.hermeskotlin.core.bots.RoomsApi
import dev.hermeskotlin.core.bots.SessionsApi
import dev.hermeskotlin.core.builtins.BuiltinsApi
import dev.hermeskotlin.core.chat.ActiveReplyApi
import dev.hermeskotlin.core.chat.ChatPropagator
import dev.hermeskotlin.core.chat.ChatsApi
import dev.hermeskotlin.core.chat.CommandApi
import dev.hermeskotlin.core.chat.MessageComposer
import dev.hermeskotlin.core.chat.NextPromptApi
import dev.hermeskotlin.core.chat.RepliesApi
import dev.hermeskotlin.core.chat.SessionHistoryApi
import dev.hermeskotlin.core.connect.NotificationsApi
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.cron.CronApi
import dev.hermeskotlin.core.files.GatewayFiles
import dev.hermeskotlin.core.insights.InsightsApi
import dev.hermeskotlin.core.inbox.InboxApi
import dev.hermeskotlin.core.inbox.NativeInboxApi
import dev.hermeskotlin.core.pairing.PairingApi
import dev.hermeskotlin.core.plugins.PluginsApi
import dev.hermeskotlin.core.push.PushRegistrar
import dev.hermeskotlin.core.push.PushSubscriptions
import dev.hermeskotlin.core.secrets.SecretStore
import dev.hermeskotlin.core.sessions.SessionsApi as ChatSessionsApi
import dev.hermeskotlin.core.sessions.SessionsWindowApi
import dev.hermeskotlin.core.settings.SettingsApi
import dev.hermeskotlin.core.setup.SetupApi
import dev.hermeskotlin.core.skills.SkillsApi
import dev.hermeskotlin.core.update.UpdateChecker
import dev.hermeskotlin.core.update.UpdateConfig
import dev.hermeskotlin.core.update.UpdateInstallSource
import dev.hermeskotlin.core.update.UpdatePackage
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.ReadAloud
import dev.hermeskotlin.core.voice.ReadAloudSettings
import dev.hermeskotlin.core.voice.ReadAloudVoices
import org.koin.dsl.module

/**
 * The shared core: the gateway connection and every API on it. The platform supplies the stores and the
 * connection, and may add its own modules after this one.
 */
val coreModule = module {
    single { GatewayConnection(get(), getOrNull(), getOrNull(), getOrNull()) }
    single { ChatsApi(get()) }
    single { SessionsApi(get()) }
    single { ChatSessionsApi(get()) }
    single { BotsApi(get()) }
    single { BrainApi(get()) }
    single { RoomsApi(get()) }
    single { BotsHubApi(get()) }
    single { SessionsWindowApi(get()) }
    single { SkillsApi(get()) }
    single { PluginsApi(get()) }
    single { BuiltinsApi(get()) }
    single { CronApi(get()) }
    single { InboxApi(get()) }
    single { NativeInboxApi(get()) }
    single { NotificationsApi(get()) }
    single { InsightsApi(get()) }
    single { SettingsApi(get()) }
    single { SetupApi(get()) }
    single { PairingApi(get()) }
    single { ActiveReplyApi(get()) }
    single { RepliesApi(get()) }
    single { SessionHistoryApi(get()) }
    single { CommandApi(get()) }
    single { MessageComposer(get()) }
    single { NextPromptApi(get()) }
    single { GatewayFiles(get()) }
    single { PushRegistrar(get(), get()) }
    single { PushSubscriptions(get()) }
    single { UpdateChecker(get(), get<UpdateConfig>(), get<SecretStore>(), get<UpdateInstallSource>()) }
}

/**
 * The pieces a platform supplies: the sealed stores, the reader that finds and reads a file and the
 * [UpdatePackage] handler. Android and desktop each offer one; a target without one gets an in-memory store
 * and an update source that says updates need the app store.
 */
val platformModule = module {
    single { SecretStore.Memory() }
    single { ReadAloudSettings.Memory() }
    single { DeviceLock.None }
    single { ReadAloudVoices.NoOp }
    single { ReadAloud.NoOp }
    single { ChatPropagator.NoOp }
    single<UpdateInstallSource> { UpdateInstallSource.StoreOnly }
}
