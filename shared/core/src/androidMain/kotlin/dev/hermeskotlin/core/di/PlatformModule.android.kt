package dev.hermeskotlin.core.di

import dev.hermeskotlin.core.voice.LiveTranscriptDatabase
import dev.hermeskotlin.core.voice.LiveTranscripts
import dev.hermeskotlin.core.auth.VerifiedAccounts
import dev.hermeskotlin.core.voice.liveTranscriptDatabase
import dev.hermeskotlin.core.auth.LoopbackHttpReceiver
import dev.hermeskotlin.core.backup.AesGcmBackupCipher
import dev.hermeskotlin.core.backup.BackupCipher
import dev.hermeskotlin.core.backup.BackupDevice
import dev.hermeskotlin.core.backup.BackupDeviceChecks
import dev.hermeskotlin.core.backup.backupFileStamp
import dev.hermeskotlin.core.settings.BlobFile
import dev.hermeskotlin.core.auth.LoopbackReceiver
import dev.hermeskotlin.core.cache.KeystoreSealer
import dev.hermeskotlin.core.cache.Sealer
import dev.hermeskotlin.core.cache.offlineDatabase
import dev.hermeskotlin.core.gateway.MtlsAppContext
import dev.hermeskotlin.core.network.AndroidDeviceNetwork
import dev.hermeskotlin.core.network.DeviceNetwork
import dev.hermeskotlin.core.settings.WallpaperStore
import dev.hermeskotlin.core.storage.FileBlobFile
import dev.hermeskotlin.core.storage.EncryptedKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.core.voice.AndroidDeviceDictation
import dev.hermeskotlin.core.voice.AndroidLiveCall
import dev.hermeskotlin.core.voice.DeviceDictation
import dev.hermeskotlin.core.voice.DeviceLock
import android.app.KeyguardManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import dev.hermeskotlin.core.voice.AndroidSpeechPlayer
import dev.hermeskotlin.core.voice.ChatAudioRoute
import dev.hermeskotlin.core.voice.ReadAloudVoices
import dev.hermeskotlin.core.voice.FileReadAloudVoices
import dev.hermeskotlin.core.voice.LiveCalls
import dev.hermeskotlin.core.voice.AndroidVoiceRecorder
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.VoiceRecorder
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.io.File

actual val platformModule: Module = module {
    single<KeyValueStore> { EncryptedKeyValueStore(androidContext()) }
    single<DeviceNetwork> { AndroidDeviceNetwork(androidContext()) }
    // The gateway engine's KeyChain lookup needs an application context at handshake time.
    single<Unit>(createdAtStart = true) { MtlsAppContext.context = androidContext() }
    // The browser sign-in comes back through this link; the app's manifest gives it to HeraldActivity.
    single<LoopbackReceiver> { LoopbackHttpReceiver("${androidContext().packageName}:/signed-in") }
    single { WallpaperStore(FileBlobFile(File(androidContext().filesDir, "wallpaper.jpg")), get()) }
    // The recorder opens the call microphone while the player holds a chained chat's call routing (#408).
    single { ChatAudioRoute() }
    factory<VoiceRecorder> { AndroidVoiceRecorder(route = get()) }
    single<SpeechPlayer> { AndroidSpeechPlayer(androidContext(), get()) }
    single<ReadAloudVoices> { FileReadAloudVoices(File(androidContext().cacheDir, "read-aloud")) }
    // One per screen, like the recorder: the chat and the assistant panel each stop only their own.
    factory<DeviceDictation> { AndroidDeviceDictation(androidContext()) }
    single { LiveCalls { AndroidLiveCall(androidContext()) } }
    single {
        val keyguard = androidContext().getSystemService(KeyguardManager::class.java)
        DeviceLock { keyguard?.isKeyguardLocked == true }
    }
    single { offlineDatabase(androidContext()) }
    single<Sealer> { KeystoreSealer(get()) }
    // Live call transcripts, kept by verified account, gateway and session, in their own sealed database.
    single { liveTranscriptDatabase(androidContext()) }
    single {
        val accounts = get<VerifiedAccounts>()
        LiveTranscripts(get<LiveTranscriptDatabase>().dao(), get(), owner = { gateway -> accounts.verified(gateway) }, now = { System.currentTimeMillis() })
    }
    single<BackupCipher> { AesGcmBackupCipher() }
    single {
        val context = androidContext()
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        BackupDevice(platform = "android", appVersion = version ?: "unknown", name = { Build.MODEL.orEmpty() }, fileStamp = ::backupFileStamp)
    }
    single<BackupDeviceChecks> {
        val context = androidContext()
        object : BackupDeviceChecks {
            // The same check as the App lock switch in Settings, read each time: a lock may have been set up since.
            override fun hasScreenLock() = context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
            override fun notificationsAllowed() = NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }
    single<BlobFile>(named(UNDO_WALLPAPER_FILE)) { FileBlobFile(File(androidContext().filesDir, "wallpaper-undo.jpg")) }
}
