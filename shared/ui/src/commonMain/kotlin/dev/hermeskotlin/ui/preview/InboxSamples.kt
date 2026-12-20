package dev.hermeskotlin.ui.preview

import dev.hermeskotlin.core.cron.CronRun
import dev.hermeskotlin.core.inbox.InboxRun
import dev.hermeskotlin.core.inbox.NativeInbox
import dev.hermeskotlin.core.inbox.NativeInboxItem

/**
 * Sample Inbox content for previews and screenshots: a couple of finished reports (one unread, one read) and
 * a run still going, all made up — job names, times and texts are invented here, never a real gateway's.
 */
object InboxSamples {
    val runs: List<InboxRun> = listOf(
        InboxRun(
            sessionId = "sample-run-1",
            jobId = "sample-job-1",
            jobName = "Sample daily briefing",
            finishedAt = PREVIOUS_DAY,
            text = "Your sample briefing is ready: three headlines worth a look before the day starts.\n\nThis is made-up preview text, not a real report.",
            unread = true,
            running = false,
        ),
        InboxRun(
            sessionId = "sample-run-2",
            jobId = "sample-job-2",
            jobName = "Sample weekly tidy-up",
            finishedAt = PREVIOUS_DAY - 3_600_000,
            text = "Sample tidy-up done: the summary file was checked and everything is in its place.",
            unread = false,
            running = false,
        ),
        InboxRun(
            sessionId = "sample-run-3",
            jobId = "sample-job-3",
            jobName = "Sample numbers check",
            finishedAt = PREVIOUS_DAY - 7_200_000,
            text = "",
            unread = false,
            running = true,
        ),
    )

    /** The same made-up runs as the gateway's own Inbox holds them: one unread, one read, one still running. */
    val gatewayInbox: NativeInbox = NativeInbox(
        items = runs.map { run ->
            NativeInboxItem(
                sessionId = run.sessionId,
                jobId = run.jobId,
                jobName = run.jobName,
                deliveredAt = run.finishedAt / 1000.0,
                preview = run.text.lineSequence().firstOrNull().orEmpty(),
                unread = run.unread,
                running = run.running,
            )
        },
        unreadCount = runs.count { it.unread },
    )

    /** A cron run to show in the Jobs list, in the same made-up world as [runs]. */
    val job: CronRun = CronRun(
        sessionId = "sample-run-1",
        jobId = "sample-job-1",
        jobName = "Sample daily briefing",
        status = "ok",
        error = null,
        startedAt = PREVIOUS_DAY,
        finishedAt = PREVIOUS_DAY,
        durationMs = 42_000,
        outputPath = null,
        source = "cron",
        deliver = "inbox",
        summary = "Your sample briefing is ready: three headlines worth a look.",
    )

    private const val PREVIOUS_DAY: Long = 1_769_990_400_000
}
