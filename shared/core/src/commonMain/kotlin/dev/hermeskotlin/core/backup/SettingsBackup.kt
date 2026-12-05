package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.settings.BlobFile
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.settings.WallpaperStore
import dev.hermeskotlin.core.storage.KeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock
import kotlin.time.Instant

/** A backup ready to save: the file's [bytes] and the name to offer for it. */
class BackupExport(val bytes: ByteArray, val fileName: String)

/**
 * What a restore of a backup would do, for the user to look over first: where it's from, what each of its sections
 * would change, the sections this version doesn't know ([unknownSections]) and the ones it can't read
 * ([unreadableSections]).
 */
data class BackupPreview(
    val header: BackupHeader,
    val sections: Map<String, SectionPreview>,
    val unknownSections: List<String> = emptyList(),
    val unreadableSections: List<String> = emptyList(),
)

/** What a restore did. */
data class RestoreSummary(
    /** How many things changed in each section that was restored: settings, gateways added, one for the chat background. */
    val applied: Map<String, Int>,
    /** What was left as it is here, and why. A section that failed whole has a null key. */
    val skipped: List<SkippedItem> = emptyList(),
    /** What the backup had on that the user has to turn on again here. */
    val turnBackOn: List<TurnBackOn> = emptyList(),
    /** Notifications were restored on and the app isn't allowed to post any: ask for the permission. */
    val notificationPermissionWanted: Boolean = false,
    /** Sections a newer version wrote that this one doesn't know. */
    val unknownSections: List<String> = emptyList(),
    /** Settings a newer version wrote that this one doesn't know. */
    val unknownKeys: List<String> = emptyList(),
)

/**
 * The sections the app's backups hold, in the order they're restored. The one list of them: the app's graph and the
 * tests that check what a backup carries both build theirs here, so a store that isn't named here is in no backup.
 */
fun appBackupSections(
    settings: SettingsStore,
    checks: BackupDeviceChecks,
    gateways: GatewayRepository,
    /** Whether this device is signed in to a gateway (see [GatewaysSection]). */
    holdsSignIn: suspend (GatewayUrl) -> Boolean,
    wallpaper: WallpaperStore,
    /** Where the chat background a restore replaced waits for its undo. */
    undoFile: BlobFile,
): List<BackupSection> = listOf(
    SettingsSection(settings, checks, gateways),
    GatewaysSection(gateways, holdsSignIn),
    WallpaperSection(wallpaper, undoFile),
)

/**
 * Backs up the app's settings to a file and restores them: what Settings › Backup and the connect page call. Only
 * what has a [BackupSection] is in a backup, so sign-ins, keys and per-device caches never are.
 *
 * Just before a restore changes anything, the sections it's about to change are saved on the device (never in a
 * backup), and [undo] puts them back until the next restore.
 */
class SettingsBackup(
    private val codec: BackupCodec,
    private val sections: List<BackupSection>,
    private val device: BackupDevice,
    private val install: BackupInstall,
    private val store: KeyValueStore,
    scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    /**
     * Where files are parsed, sealed and opened and the sections read and written, off the caller's thread: a
     * backup can be tens of megabytes, and deriving a key from a passphrase takes a moment.
     */
    private val work: CoroutineDispatcher = Dispatchers.Default,
) {

    /** The sections a backup can hold, in the order they're restored. */
    val sectionIds: List<String> = sections.map { it.id }

    private val _canUndo = MutableStateFlow(false)

    /** There's a restore to take back with [undo]. */
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    /** One restore or undo at a time; also held while the stored undo is first looked for. */
    private val lock = Mutex()

    init {
        scope.launch { lock.withLock { _canUndo.value = store.get(UNDO_KEY) != null } }
    }

    /**
     * A backup of the [include]d sections that have something in them, encrypted when there's a [passphrase] (at
     * least [BACKUP_MIN_PASSPHRASE] characters; it's never kept).
     */
    suspend fun export(include: Set<String> = sectionIds.toSet(), passphrase: String? = null): BackupResult<BackupExport> {
        if (passphrase != null && passphrase.length < BACKUP_MIN_PASSPHRASE) return BackupResult.Failure(BackupError.PassphraseTooShort)
        return withContext(work) {
            val contents = LinkedHashMap<String, JsonElement>()
            for (section in sections) if (section.id in include) section.export()?.let { contents[section.id] = it }
            val now = Instant.fromEpochSeconds(clock.now().epochSeconds)
            val installId = install.id()
            val header = BackupHeader(
                appVersion = device.appVersion,
                platform = device.platform,
                device = device.label,
                installId = installId,
                createdAt = now.toString(),
            )
            val name = backupFileName(device.label, device.fileStamp(now.toEpochMilliseconds()))
            BackupResult.Success(BackupExport(codec.encode(header, JsonObject(contents), passphrase), name))
        }
    }

    /** Where and when [bytes] is from, and whether opening it takes a passphrase ([BackupHeader.encrypted]). */
    suspend fun readHeader(bytes: ByteArray): BackupResult<BackupHeader> = withContext(work) { reading { codec.readHeader(bytes) } }

    /** What restoring [bytes] would change here. Changes nothing. */
    suspend fun preview(bytes: ByteArray, passphrase: String? = null): BackupResult<BackupPreview> {
        val contents = when (val opened = open(bytes, passphrase)) {
            is BackupResult.Success -> opened.value
            is BackupResult.Failure -> return opened
        }
        return withContext(work) {
            val previews = LinkedHashMap<String, SectionPreview>()
            val unreadable = mutableListOf<String>()
            for (section in sections) {
                val backup = contents.sections[section.id] ?: continue
                try {
                    previews[section.id] = section.preview(backup, contents.header)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    unreadable += section.id
                }
            }
            BackupResult.Success(BackupPreview(contents.header, previews, unknownSections(contents), unreadable))
        }
    }

    /**
     * Restores the [chosen] sections of [bytes]. A section that fails is skipped and the others still apply. What
     * was here before can be put back with [undo] until the next restore.
     */
    suspend fun restore(bytes: ByteArray, passphrase: String? = null, chosen: Set<String> = sectionIds.toSet()): BackupResult<RestoreSummary> {
        val contents = when (val opened = open(bytes, passphrase)) {
            is BackupResult.Success -> opened.value
            is BackupResult.Failure -> return opened
        }
        return withContext(work) { restore(contents, chosen) }
    }

    private suspend fun restore(contents: BackupContents, chosen: Set<String>): BackupResult<RestoreSummary> =
        lock.withLock {
            val restoring = sections.filter { it.id in chosen && it.id in contents.sections }
            val skipped = mutableListOf<SkippedItem>()
            // Everything is saved for the undo before anything changes; a section that can't be saved isn't touched.
            val snapshots = LinkedHashMap<String, JsonElement>()
            val safe = restoring.filter { section ->
                if (section !is UndoableSection) return@filter true
                attempt { section.snapshot(contents.sections.getValue(section.id)) }
                    ?.also { snapshots[section.id] = it } != null
            }
            (restoring - safe.toSet()).forEach { skipped += SkippedItem(it.id, null, SkipReason.SectionFailed) }

            val results = LinkedHashMap<String, SectionResult>()
            for (section in safe) {
                val result = attempt { section.restore(contents.sections.getValue(section.id), contents.header) }
                if (result == null) skipped += SkippedItem(section.id, null, SkipReason.SectionFailed) else results[section.id] = result
            }
            val succeededSnapshots = snapshots.filterKeys { it in results }
            if (succeededSnapshots.isNotEmpty()) {
                store.put(UNDO_KEY, JsonObject(succeededSnapshots).toString())
                _canUndo.value = true
                // The last restore's undo is replaced: what it kept for a section this one left alone or failed goes with it.
                for (section in sections) if (section is UndoableSection && section.id !in succeededSnapshots) attempt { section.discardSnapshot() }
            } else if (snapshots.isNotEmpty()) {
                // Snapshots ran (and may have replaced sidecar files like the wallpaper undo) before every section failed.
                for (section in safe) if (section is UndoableSection && section.id in snapshots) attempt { section.discardSnapshot() }
                val prior = store.get(UNDO_KEY)?.let { runCatching { HermesJson.parseToJsonElement(it).jsonObject }.getOrNull() }
                val remaining = prior?.filterKeys { it !in snapshots }
                if (remaining.isNullOrEmpty()) {
                    store.remove(UNDO_KEY)
                    _canUndo.value = false
                } else {
                    store.put(UNDO_KEY, JsonObject(remaining).toString())
                }
            }
            BackupResult.Success(
                RestoreSummary(
                    applied = results.mapValues { it.value.applied },
                    skipped = skipped + results.values.flatMap { it.skipped },
                    turnBackOn = results.values.flatMap { it.turnBackOn }.distinct(),
                    notificationPermissionWanted = results.values.any { it.notificationPermissionWanted },
                    unknownSections = unknownSections(contents),
                    unknownKeys = results.values.flatMap { it.unknownKeys },
                ),
            )
        }

    /** Puts back what the last restore changed. False when there was nothing to take back. */
    suspend fun undo(): Boolean = withContext(work) {
        lock.withLock {
            val snapshots = store.get(UNDO_KEY)?.let { runCatching { HermesJson.parseToJsonElement(it).jsonObject }.getOrNull() }
            store.remove(UNDO_KEY)
            _canUndo.value = false
            if (snapshots == null) return@withLock false
            for (section in sections) {
                val snapshot = snapshots[section.id] ?: continue
                if (section is UndoableSection) attempt { section.revert(snapshot) }
            }
            true
        }
    }

    private suspend fun open(bytes: ByteArray, passphrase: String?): BackupResult<BackupContents> =
        withContext(work) { reading { codec.decode(bytes, passphrase) } }

    private inline fun <T> reading(read: () -> T): BackupResult<T> = try {
        BackupResult.Success(read())
    } catch (e: BackupException) {
        BackupResult.Failure(e.error)
    }

    private fun unknownSections(contents: BackupContents): List<String> = contents.sections.keys.filter { it !in sectionIds }

    /** [block]'s value, or null when it failed: one section's trouble doesn't stop the others. */
    private suspend fun <T : Any> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val UNDO_KEY = "backup.undo.v1"
    }
}
