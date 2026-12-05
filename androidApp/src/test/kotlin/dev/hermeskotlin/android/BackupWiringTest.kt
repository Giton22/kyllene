package dev.hermeskotlin.android

import android.app.Application
import dev.hermeskotlin.core.backup.BackupResult
import dev.hermeskotlin.core.backup.GatewayBackups
import dev.hermeskotlin.core.backup.SettingsBackup
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.ui.di.sharedModules
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The backup pieces the platform module supplies resolve in the app's graph, and work together. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupWiringTest {

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun theAppGraphMakesABackupAndReadsItBack() = runBlocking {
        val koin = startKoin {
            androidContext(RuntimeEnvironment.getApplication())
            // Robolectric has no Android Keystore for the real store to seal with.
            modules(sharedModules + module { single<KeyValueStore> { InMemoryKeyValueStore() } })
        }.koin
        val backup = koin.get<SettingsBackup>()
        // The app's graph backs up these and nothing else: the sections the never-in-a-backup test exports from.
        assertEquals(listOf("settings", "gateways", "wallpaper"), backup.sectionIds)

        val export = (backup.export() as BackupResult.Success).value
        val header = (backup.readHeader(export.bytes) as BackupResult.Success).value
        assertEquals("android", header.platform)
        assertFalse(header.encrypted)
        assertTrue(export.fileName, export.fileName.startsWith("kyllene-backup-${header.device}-"))

        val preview = (backup.preview(export.bytes) as BackupResult.Success).value
        // Nothing differs from what was just exported, and there's no chat background to carry.
        assertEquals(setOf("settings", "gateways"), preview.sections.keys)
        assertEquals(listOf(0, 0), preview.sections.values.map { it.changes })

        assertTrue(koin.get<GatewayBackups>().shouldOffer(GatewayUrl.parse("https://gateway.test")))
    }
}
