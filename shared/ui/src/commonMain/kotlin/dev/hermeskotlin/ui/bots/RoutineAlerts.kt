package dev.hermeskotlin.ui.bots

import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.ROUTINE_DISMISSALS_META_KEY
import dev.hermeskotlin.core.cron.CronJob
import dev.hermeskotlin.core.cron.isRoutineOf
import dev.hermeskotlin.core.cron.missedLastFire
import dev.hermeskotlin.core.cron.problem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal val CronJob.routineDismissalKey: String get() = "${profile ?: Bot.DEFAULT}:$id"

/** Only hide a failure when the gateway identifies which occurrence it belongs to. */
internal val CronJob.routineFailureOccurrence: String?
    get() = if (missedLastFire) {
        if (missedFireEpochSeconds != null) {
            val at = (fireError as? JsonObject)?.get("at") as? JsonPrimitive
            at?.contentOrNull?.let { "missed:$it" }
        } else null
    } else {
        lastRunAt?.takeIf { lastRunEpochSeconds != null }?.let { "run:$it" }
    }

internal fun failingRoutines(bots: List<Bot>, jobs: List<CronJob>): Map<String, CronJob> = bots.mapNotNull { bot ->
    val dismissed = bot.uiMeta?.get(ROUTINE_DISMISSALS_META_KEY) as? JsonObject
    jobs.firstOrNull { job ->
        val occurrence = job.routineFailureOccurrence
        val acknowledged = (dismissed?.get(job.routineDismissalKey) as? JsonPrimitive)?.contentOrNull
        job.isRoutineOf(bot.name) && job.problem != null && (!job.paused || !job.pausedReason.isNullOrBlank()) &&
            (occurrence == null || acknowledged != occurrence)
    }?.let { bot.name to it }
}.toMap()
