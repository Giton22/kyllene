package dev.hermeskotlin.ui.backup

import dev.hermeskotlin.core.backup.BackupHeader
import dev.hermeskotlin.core.backup.BackupPreview
import dev.hermeskotlin.core.backup.GatewayBackupEntry
import dev.hermeskotlin.core.backup.RestoreSummary
import dev.hermeskotlin.core.backup.SkipReason
import dev.hermeskotlin.core.backup.SkippedItem
import dev.hermeskotlin.core.backup.TurnBackOn
import dev.hermeskotlin.core.backup.backupFileDevice
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.ui.components.LocalMoment
import dev.hermeskotlin.ui.components.TimeWords
import dev.hermeskotlin.ui.components.clockTime
import dev.hermeskotlin.ui.components.fill
import dev.hermeskotlin.ui.components.localMoment
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * One section of a backup in the restore preview: how many things it would change, the gateways it would add by
 * address, and whether it can be read at all. Kept apart from the words so a test can check it without Compose.
 */
internal data class PreviewLine(val section: String, val changes: Int, val hosts: List<String> = emptyList(), val readable: Boolean = true)

/** The preview's sections in the backup's order, then the ones this version can't read. */
internal fun previewLines(preview: BackupPreview): List<PreviewLine> =
    preview.sections.map { (id, section) -> PreviewLine(id, section.changes, section.added) } +
        preview.unreadableSections.map { PreviewLine(it, changes = 0, readable = false) }

/** How many settings a newer version wrote that this one doesn't know. */
internal fun unknownKeyCount(preview: BackupPreview): Int = preview.sections.values.sumOf { it.unknownKeys.size }

/** What the restore summary lists, in the order it shows them. */
internal data class SummaryLists(
    /** Each restored section and how many things changed in it. */
    val applied: List<Pair<String, Int>>,
    val skipped: List<SkippedItem>,
    val unknownKeys: Int,
    val unknownSections: List<String>,
    val turnBackOn: List<TurnBackOn>,
)

/**
 * [summary] as the page lists it. Only what this device has is offered to turn back on: the phone's tools and
 * live updates on a [phone], notifications anywhere where [pushAvailable]. Nor is a desktop told that App lock
 * wasn't turned on for want of a screen lock: it has no App lock to turn on.
 */
internal fun summaryLists(summary: RestoreSummary, phone: Boolean, pushAvailable: Boolean): SummaryLists = SummaryLists(
    applied = summary.applied.toList(),
    skipped = summary.skipped.filter { phone || it.reason != SkipReason.NoScreenLock },
    unknownKeys = summary.unknownKeys.size,
    unknownSections = summary.unknownSections,
    turnBackOn = summary.turnBackOn.filter {
        when (it) {
            TurnBackOn.PhoneTools, TurnBackOn.LiveUpdates -> phone
            TurnBackOn.PushAnywhere -> pushAvailable
        }
    },
)

/**
 * What a summary's **Turn these back on** shows as on by now, from the [settings] as they are: the switches among
 * them. The phone's tools are a page of several, so their line keeps its button.
 */
internal fun turnedBackOn(settings: AppSettings): Set<TurnBackOn> = buildSet {
    if (settings.pushAnywhere) add(TurnBackOn.PushAnywhere)
    if (settings.liveUpdates) add(TurnBackOn.LiveUpdates)
}

/** The device a gateway's backup is from: its header's when the file was read, else the one in its name. */
internal fun GatewayBackupEntry.deviceLabel(): String = header?.device ?: backupFileDevice(name) ?: name

/** When a gateway's backup was made, in epoch milliseconds: the file's time, else its header's; null without either. */
internal fun GatewayBackupEntry.madeAtMillis(): Long? =
    mtime?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() } ?: header?.madeAtMillis()

/** [BackupHeader.createdAt] in epoch milliseconds; null when it isn't a time. */
internal fun BackupHeader.madeAtMillis(): Long? = runCatching { Instant.parse(createdAt).toEpochMilliseconds() }.getOrNull()

/** A backup's day on this device's calendar: "Dec 3", with the year when it isn't this one; "" without a time. */
internal fun backupDay(
    epochMillis: Long?,
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
    words: TimeWords = TimeWords.current,
    moment: (Long) -> LocalMoment = ::localMoment,
): String {
    val at = moment(epochMillis ?: return "")
    val day = fill(words.monthDay, words.monthsShort[at.month - 1], at.day)
    return if (at.year == moment(nowMillis).year) day else fill(words.withYear, day, at.year)
}

/**
 * A backup's date and clock time on this device's calendar: "Dec 3, 10:15" (or "Dec 3, 10:15 AM"), with the year
 * when it isn't this one; "" without a time. Distinguishes backups made the same day on the same device.
 */
internal fun backupMoment(
    epochMillis: Long?,
    use24Hour: Boolean,
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
    words: TimeWords = TimeWords.current,
    moment: (Long) -> LocalMoment = ::localMoment,
): String {
    val at = moment(epochMillis ?: return "")
    val day = fill(words.monthDay, words.monthsShort[at.month - 1], at.day)
    val date = if (at.year == moment(nowMillis).year) day else fill(words.withYear, day, at.year)
    return fill(words.withClock, date, clockTime(at, use24Hour, words))
}
