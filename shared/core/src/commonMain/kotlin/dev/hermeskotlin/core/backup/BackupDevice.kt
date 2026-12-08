package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.io.encoding.Base64
import kotlin.random.Random

/**
 * What a backup says about the device that made it, from the platform: [platform] (`android`, `linux`, `macos`,
 * `windows`), the app's version, and [name], the Android model or the desktop's host name. [name] is asked for late
 * and off the main thread, as a host name can take a lookup. [fileStamp] writes a time (epoch milliseconds) as
 * `yyyy-MM-dd-HHmm` on this device's clock, for the file's name.
 */
class BackupDevice(
    val platform: String,
    val appVersion: String,
    name: () -> String,
    val fileStamp: (epochMillis: Long) -> String,
) {
    /** [name] as backups carry it: lowercase, only `a-z`, `0-9` and `-`. Only a label, shared by every phone of a model. */
    val label: String by lazy { backupDeviceLabel(name()) }
}

/** What the platform knows about this device that decides whether a restored setting can be turned on here. */
interface BackupDeviceChecks {
    /** The device has a PIN, pattern or password, which App lock falls back to. */
    fun hasScreenLock(): Boolean

    /** The app may post notifications; always true where there's no such permission. */
    fun notificationsAllowed(): Boolean
}

/**
 * This install's random id, made the first time it's needed and kept on the device. It's what tells one install's
 * backups from another's, since two phones of a model share a label; a reinstall gets a new one, so its old backups
 * count as another device's. Never derived from anything else on the device.
 */
class BackupInstall(private val store: KeyValueStore, private val random: Random = Random.Default) {

    private val lock = Mutex()

    suspend fun id(): String = lock.withLock {
        store.get(KEY) ?: Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(random.nextBytes(16)).also { store.put(KEY, it) }
    }

    private companion object {
        const val KEY = "backup.install.v1"
    }
}

/** [name] reduced to `[a-z0-9-]`, for a backup's `device` and its file name; `device` when nothing of it is left. */
fun backupDeviceLabel(name: String): String =
    name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(MAX_LABEL).trimEnd('-').ifEmpty { "device" }

/** `kyllene-backup-<device>-<yyyy-MM-dd-HHmm>.json`: what an export from [deviceLabel] at [stamp] is saved as. */
fun backupFileName(deviceLabel: String, stamp: String): String = "$FILE_PREFIX$deviceLabel-$stamp$FILE_SUFFIX"

/** Whether a file called [name] is a backup, by its name alone. */
fun isBackupFileName(name: String): Boolean = FILE_NAME.matches(name)

/**
 * The device label in a backup's file [name], or null when it isn't one. A second backup made the same minute has
 * `-2` after its time.
 */
fun backupFileDevice(name: String): String? = FILE_NAME.matchEntire(name)?.groupValues?.get(1)

private const val MAX_LABEL = 40
private const val FILE_PREFIX = "kyllene-backup-"
private const val FILE_SUFFIX = ".json"
private val FILE_NAME = Regex("""kyllene-backup-([a-z0-9-]+)-\d{4}-\d{2}-\d{2}-\d{4}(?:-\d+)?\.json""")
