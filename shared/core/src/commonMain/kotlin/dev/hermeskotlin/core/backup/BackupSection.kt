package dev.hermeskotlin.core.backup

import kotlinx.serialization.json.JsonElement

/**
 * One store's part of a backup. A store is in a backup only when it has a section, so a key a later change adds
 * stays out until someone writes a section for it.
 */
interface BackupSection {
    val id: String

    /** This device's copy, or null when there's nothing to back up (no chat background). */
    suspend fun export(): JsonElement?

    /** What restoring [backup] would change here, without changing it. [from] is the header of the file it's in. */
    suspend fun preview(backup: JsonElement, from: BackupHeader): SectionPreview

    /** Applies [backup]; a section that can't be read at all throws, and the others still apply. */
    suspend fun restore(backup: JsonElement, from: BackupHeader): SectionResult
}

/** A section whose restore can be taken back. */
interface UndoableSection : BackupSection {

    /**
     * What [revert] needs to put this section back as it is now, taken just before [backup] is restored. Kept on
     * the device only.
     */
    suspend fun snapshot(backup: JsonElement): JsonElement

    suspend fun revert(snapshot: JsonElement)

    /** A restore that leaves this section alone replaced the last one: what [snapshot] kept outside its value goes. */
    suspend fun discardSnapshot() = Unit
}

/**
 * What a restore of one section would do: [changes] counts what differs (settings, gateways to add, one for another
 * chat background), [added] lists each gateway to add by its address without the scheme, and [unknownKeys] the
 * settings a newer version wrote that this one doesn't know.
 */
data class SectionPreview(
    val changes: Int,
    val added: List<String> = emptyList(),
    val unknownKeys: List<String> = emptyList(),
)

/** What a restore of one section did. */
data class SectionResult(
    /** How many things changed: settings, gateways added, one for the chat background. */
    val applied: Int,
    val skipped: List<SkippedItem> = emptyList(),
    val turnBackOn: List<TurnBackOn> = emptyList(),
    val unknownKeys: List<String> = emptyList(),
    val notificationPermissionWanted: Boolean = false,
)

/** Something a restore left as it was here: [key] in [section], or the whole section when [key] is null. */
data class SkippedItem(val section: String, val key: String?, val reason: SkipReason)

enum class SkipReason {
    /** App lock needs a screen lock, and this device has none. Not said on the desktop, which has no App lock. */
    NoScreenLock,

    /** The value doesn't read as this version's setting, or the gateway's address isn't one. */
    Unreadable,

    /** The section couldn't be read or applied at all. */
    SectionFailed,
}

/**
 * What the backup had on and a restore never turns on, because it needs the user to act on this device again: the
 * agent's access to the phone needs its Android permissions, and push needs an identity paired from this install.
 */
enum class TurnBackOn { PhoneTools, PushAnywhere, LiveUpdates }
