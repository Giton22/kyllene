package dev.hermeskotlin.ui.backup

import dev.hermeskotlin.core.backup.GatewaysSection
import dev.hermeskotlin.core.backup.RestoreSummary
import dev.hermeskotlin.core.backup.SettingsSection
import dev.hermeskotlin.core.backup.SkipReason
import dev.hermeskotlin.core.backup.SkippedItem
import dev.hermeskotlin.core.backup.TurnBackOn
import dev.hermeskotlin.core.backup.WallpaperSection
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.ui.components.LocalMoment
import dev.hermeskotlin.ui.components.TimeWords
import kotlin.test.Test
import kotlin.test.assertEquals

class BackupWordsTest {

    @Test
    fun thePreviewCountsWhatDiffersAndListsNewGatewaysByAddress() {
        val lines = previewLines(samplePreview)
        assertEquals(
            listOf(
                PreviewLine(SettingsSection.ID, changes = 12),
                PreviewLine(GatewaysSection.ID, changes = 2, hosts = listOf("gateway.test", "other.gateway.test:9119")),
                PreviewLine(WallpaperSection.ID, changes = 1),
            ),
            lines,
        )
        assertEquals(2, unknownKeyCount(samplePreview))
    }

    @Test
    fun aSectionThatCannotBeReadIsListedAsUnreadable() {
        val lines = previewLines(samplePreview.copy(unreadableSections = listOf(WallpaperSection.ID), sections = samplePreview.sections - WallpaperSection.ID))
        assertEquals(PreviewLine(WallpaperSection.ID, changes = 0, readable = false), lines.last())
    }

    private val summary = RestoreSummary(
        applied = linkedMapOf(SettingsSection.ID to 12, GatewaysSection.ID to 2),
        skipped = listOf(
            SkippedItem(SettingsSection.ID, "appLock", SkipReason.NoScreenLock),
            SkippedItem(GatewaysSection.ID, "not a url", SkipReason.Unreadable),
            SkippedItem(WallpaperSection.ID, null, SkipReason.SectionFailed),
        ),
        turnBackOn = listOf(TurnBackOn.PhoneTools, TurnBackOn.PushAnywhere, TurnBackOn.LiveUpdates),
        unknownSections = listOf("stickers"),
        unknownKeys = listOf("futureToggle", "futureMode"),
    )

    @Test
    fun theSummaryListsWhatWasAppliedSkippedAndLeftToTurnBackOn() {
        val lists = summaryLists(summary, phone = true, pushAvailable = true)
        assertEquals(listOf(SettingsSection.ID to 12, GatewaysSection.ID to 2), lists.applied)
        assertEquals(summary.skipped, lists.skipped)
        assertEquals(2, lists.unknownKeys)
        assertEquals(listOf("stickers"), lists.unknownSections)
        assertEquals(listOf(TurnBackOn.PhoneTools, TurnBackOn.PushAnywhere, TurnBackOn.LiveUpdates), lists.turnBackOn)
    }

    @Test
    fun aDesktopIsNotAskedToTurnOnWhatOnlyAPhoneHas() {
        assertEquals(listOf(TurnBackOn.PushAnywhere), summaryLists(summary, phone = false, pushAvailable = true).turnBackOn)
        assertEquals(emptyList(), summaryLists(summary, phone = false, pushAvailable = false).turnBackOn)
    }

    @Test
    fun aDesktopIsNotToldItHasNoScreenLockForAnAppLockItDoesNotHave() {
        val skipped = summary.skipped.filter { it.reason != SkipReason.NoScreenLock }
        assertEquals(2, skipped.size)
        assertEquals(skipped, summaryLists(summary, phone = false, pushAvailable = true).skipped)
        // A phone is: there the lock is a setting it has.
        assertEquals(summary.skipped, summaryLists(summary, phone = true, pushAvailable = true).skipped)
    }

    @Test
    fun theSwitchesTurnedBackOnShowAsOnAndPhoneToolsKeepsItsPage() {
        assertEquals(emptySet(), turnedBackOn(AppSettings()))
        assertEquals(setOf(TurnBackOn.LiveUpdates), turnedBackOn(AppSettings(liveUpdates = true)))
        assertEquals(
            setOf(TurnBackOn.PushAnywhere, TurnBackOn.LiveUpdates),
            turnedBackOn(AppSettings(pushAnywhere = true, liveUpdates = true, phoneTools = true)),
        )
    }

    @Test
    fun aGatewaysBackupIsNamedByItsDeviceAndDated() {
        val listed = entry()
        assertEquals("pixel-8", listed.deviceLabel())
        assertEquals("laptop", listed.copy(header = header(device = "laptop")).deviceLabel())
        assertEquals("notes.json", listed.copy(name = "notes.json").deviceLabel())
        assertEquals(1_796_292_900_000, listed.madeAtMillis())
        // Without the file's time, the time its header says.
        assertEquals(1_796_292_900_000, listed.copy(mtime = null, header = header()).madeAtMillis())
        assertEquals(null, listed.copy(mtime = null).madeAtMillis())
    }

    @Test
    fun aBackupsDayHasItsYearOnlyWhenItIsAnotherOne() {
        val words = TimeWords()
        // Epoch days as the year, so the fake calendar needs no arithmetic.
        fun moment(millis: Long) = LocalMoment(epochDay = 0, year = millis.toInt(), month = 12, day = 3, dayOfWeek = 4, hour = 10, minute = 15)
        assertEquals("Dec 3", backupDay(2026, nowMillis = 2026, words = words, moment = ::moment))
        assertEquals("Dec 3, 2025", backupDay(2025, nowMillis = 2026, words = words, moment = ::moment))
        assertEquals("", backupDay(null, nowMillis = 2026, words = words, moment = ::moment))
    }

    @Test
    fun aBackupsMomentIncludesTimeOfDayToTellSameDayBackupsApart() {
        val words = TimeWords()
        fun moment(millis: Long) = LocalMoment(
            epochDay = 0,
            year = (millis / 10_000).toInt(),
            month = 12,
            day = 5,
            dayOfWeek = 6,
            hour = ((millis % 10_000) / 100).toInt(),
            minute = (millis % 100).toInt(),
        )
        assertEquals("Dec 5, 14:05", backupMoment(2026_1405, use24Hour = true, nowMillis = 2026_1800, words = words, moment = ::moment))
        assertEquals("Dec 5, 2:05 PM", backupMoment(2026_1405, use24Hour = false, nowMillis = 2026_1800, words = words, moment = ::moment))
        assertEquals("Dec 5, 2025, 09:30", backupMoment(2025_0930, use24Hour = true, nowMillis = 2026_1800, words = words, moment = ::moment))
        assertEquals("", backupMoment(null, use24Hour = true, nowMillis = 2026_1800, words = words, moment = ::moment))
    }
}
