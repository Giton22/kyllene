package dev.hermeskotlin.ui.bots

import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.bots.ROUTINE_DISMISSALS_META_KEY
import dev.hermeskotlin.core.bots.coversRoutineFailure
import dev.hermeskotlin.core.cron.CronJob
import dev.hermeskotlin.core.cron.isRoutineOf
import dev.hermeskotlin.core.cron.missedLastFire
import dev.hermeskotlin.core.cron.problem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

internal val CronJob.routineDismissalKey: String get() = "${profile ?: Bot.DEFAULT}:$id"

/** Only hide a failure when the gateway identifies which occurrence it belongs to. */
internal val CronJob.routineFailureOccurrence: String?
    @OptIn(ExperimentalTime::class)
    get() {
        val (kind, at) = when {
            paused -> "paused" to pausedAt
            state == "error" -> "stopped" to lastRunAt
            missedLastFire -> "missed" to ((fireError as? JsonObject)?.get("at") as? JsonPrimitive)?.contentOrNull
            else -> "run" to lastRunAt
        }
        return at?.takeIf { runCatching { Instant.parse(it) }.isSuccess }?.let { "$kind:$it" }
    }

internal fun failingRoutines(bots: List<Bot>, jobs: List<CronJob>): Map<String, CronJob> = bots.mapNotNull { bot ->
    val dismissed = bot.uiMeta?.get(ROUTINE_DISMISSALS_META_KEY) as? JsonObject
    jobs.firstOrNull { job ->
        job.isRoutineOf(bot.name) && job.problem != null && (!job.paused || !job.pausedReason.isNullOrBlank()) &&
            job.routineFailureOccurrence?.let { dismissed?.coversRoutineFailure(job.routineDismissalKey, it) } != true
    }?.let { bot.name to it }
}.toMap()
