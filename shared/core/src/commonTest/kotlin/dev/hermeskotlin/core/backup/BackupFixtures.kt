package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.settings.InMemoryBlobFile
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.WallpaperStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Stands in for the real cipher: scrambles the bytes so nothing reads in the clear, and refuses another passphrase
 * or a header that isn't the one it sealed under, as AES-GCM would.
 */
class FakeBackupCipher : BackupCipher {

    override fun seal(plain: ByteArray, passphrase: String, header: BackupHeader): SealedBackup {
        val encryption = BackupEncryption(iterations = 7, salt = "c2FsdA==", nonce = "bm9uY2U=")
        return SealedBackup(encryption, lock(passphrase, header.copy(encryption = encryption)) + scramble(plain))
    }

    override fun open(ciphertext: ByteArray, passphrase: String, header: BackupHeader): ByteArray {
        val lock = lock(passphrase, header)
        if (ciphertext.size < lock.size || !ciphertext.copyOf(lock.size).contentEquals(lock)) {
            throw BackupException(BackupError.WrongPassphraseOrDamaged)
        }
        return scramble(ciphertext.copyOfRange(lock.size, ciphertext.size))
    }

    private fun lock(passphrase: String, header: BackupHeader): ByteArray {
        val hash = (passphrase.encodeToByteArray() + header.associatedData()).contentHashCode()
        return ByteArray(4) { (hash ushr (it * 8)).toByte() }
    }

    private fun scramble(bytes: ByteArray) = ByteArray(bytes.size) { (bytes[it].toInt() xor 0x5a).toByte() }
}

class FakeDeviceChecks(var screenLock: Boolean = true, var notifications: Boolean = true) : BackupDeviceChecks {
    override fun hasScreenLock() = screenLock
    override fun notificationsAllowed() = notifications
}

class FixedClock(var now: Instant = Instant.parse("2026-12-04T10:15:42Z")) : Clock {
    override fun now(): Instant = now
}

/** One made-up install: its stores over one key/value store, and the backup facade over them. */
class TestInstall(scope: TestScope, deviceName: String = "Test Phone 8", val disk: InMemoryKeyValueStore = InMemoryKeyValueStore()) {
    val checks = FakeDeviceChecks()
    val wallpaperFile = InMemoryBlobFile()
    val undoFile = InMemoryBlobFile()
    val settings = SettingsStore(disk, scope.backgroundScope)
    val gateways = GatewayRepository(disk)
    val wallpaper = WallpaperStore(wallpaperFile, scope.backgroundScope)
    val codec = BackupCodec(FakeBackupCipher())
    val device = BackupDevice("android", "1.42.0", { deviceName }) { "2026-12-04-1115" }
    val installs = BackupInstall(disk)

    /** The gateways this install is signed in to, by address. */
    val signedIn = mutableSetOf<String>()

    /** Where the facade does its work; only the test's scheduler runs it. */
    val work = StandardTestDispatcher(scope.testScheduler)

    /** The app's own list of sections, over this install's stores. */
    val sections = appBackupSections(settings, checks, gateways, { it.value in signedIn }, wallpaper, undoFile)
    val backup = SettingsBackup(
        codec = codec,
        sections = sections,
        device = device,
        install = installs,
        store = disk,
        scope = scope.backgroundScope,
        clock = FixedClock(),
        work = work,
    )

    suspend fun current() = settings.settings.filterNotNull().first()
}

/** The header of a backup made on [platform], for a section asked on its own. */
fun headerFrom(platform: String = "android") =
    BackupHeader(appVersion = "1.50.0", platform = platform, device = "test-device", installId = "b3RoZXItaW5zdGFsbA", createdAt = "2026-12-01T08:00:00Z")

fun <T> BackupResult<T>.value(): T = when (this) {
    is BackupResult.Success -> value
    is BackupResult.Failure -> error("failed: $error")
}

fun <T> BackupResult<T>.error(): BackupError = (this as BackupResult.Failure).error

fun ByteArray.json(): JsonObject = Json.parseToJsonElement(decodeToString()).jsonObject

/** A plain backup file holding [sections], as another install would have written it. */
fun backupFile(sections: String, formatVersion: Int = 1, platform: String = "linux"): ByteArray = """
    {"format":"kyllene-backup","formatVersion":$formatVersion,"appVersion":"1.50.0","platform":"$platform","device":"test-laptop",
     "installId":"b3RoZXItaW5zdGFsbA","createdAt":"2026-12-01T08:00:00Z","sections":$sections}
""".trimIndent().encodeToByteArray()
