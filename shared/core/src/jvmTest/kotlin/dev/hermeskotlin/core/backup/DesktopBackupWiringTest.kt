package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.di.UNDO_WALLPAPER_FILE
import dev.hermeskotlin.core.di.coreModule
import dev.hermeskotlin.core.di.platformModule
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.settings.BlobFile
import dev.hermeskotlin.core.settings.InMemoryBlobFile
import dev.hermeskotlin.core.settings.WallpaperStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.runBlocking
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.qualifier.named
import org.koin.dsl.module
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopBackupWiringTest {

    @AfterTest
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun theDesktopGraphMakesAnEncryptedBackupItCanReadBack() = runBlocking {
        val koin = startKoin {
            // The desktop's own modules, with nothing of this computer's real app data behind them.
            modules(platformModule, coreModule, module {
                single<KeyValueStore> { InMemoryKeyValueStore() }
                single { WallpaperStore(InMemoryBlobFile(byteArrayOf(1, 2, 3)), get()) }
                single<BlobFile>(named(UNDO_WALLPAPER_FILE)) { InMemoryBlobFile() }
            })
        }.koin
        val backup = koin.get<SettingsBackup>()
        // The app's graph backs up these and nothing else: the sections the never-in-a-backup test exports from.
        assertEquals(listOf("settings", "gateways", "wallpaper"), backup.sectionIds)

        val export = backup.export(passphrase = "correct horse battery").value()
        val header = backup.readHeader(export.bytes).value()
        assertEquals(AesGcmBackupCipher.DEFAULT_ITERATIONS, header.encryption?.iterations)
        assertTrue(header.platform in setOf("linux", "macos", "windows"), header.platform)
        assertTrue(Regex("[a-z0-9-]+").matches(header.device), header.device)
        assertTrue(isBackupFileName(export.fileName), export.fileName)
        assertEquals(header.device, backupFileDevice(export.fileName))

        val preview = backup.preview(export.bytes, "correct horse battery").value()
        assertEquals(setOf("settings", "gateways", "wallpaper"), preview.sections.keys)
        assertEquals(BackupError.WrongPassphraseOrDamaged, backup.preview(export.bytes, "another passphrase").error())

        // The desktop app has no App lock, so a restore doesn't turn it on here.
        val summary = backup.restore(backupFile("""{"settings":{"appLock":true}}""")).value()
        assertEquals(listOf(SkippedItem("settings", "appLock", SkipReason.NoScreenLock)), summary.skipped)
        assertFalse(summary.notificationPermissionWanted)

        assertTrue(koin.get<GatewayBackups>().shouldOffer(GatewayUrl.parse("https://gateway.test")))
    }
}
