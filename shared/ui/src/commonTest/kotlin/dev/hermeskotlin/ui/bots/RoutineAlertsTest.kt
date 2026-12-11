package dev.hermeskotlin.ui.bots

import dev.hermeskotlin.core.bots.Bot
import dev.hermeskotlin.core.cron.CronJob
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RoutineAlertsTest {
    private val bot = Bot(name = "scout")
    private val failed = CronJob(
        id = "brief", profile = "scout", lastStatus = "error",
        lastRunAt = "2026-12-11T09:00:00Z", lastError = "Script exited with code 1",
    )

    @Test
    fun aDismissalReadFromGatewayMetadataOnlyHidesThatFailure() {
        val otherDevice = bot.copy(uiMeta = JsonObject(mapOf(
            "kyllene-routine-dismissals" to JsonObject(mapOf(
                "scout:brief" to JsonPrimitive("run:2026-12-11T09:00:00Z"),
            )),
        )))
        val nextRun = failed.copy(lastRunAt = "2026-12-11T10:00:00Z")
        val otherJob = failed.copy(id = "reminder")

        assertEquals(failed, failingRoutines(listOf(bot), listOf(failed))["scout"])
        assertEquals(emptyMap(), failingRoutines(listOf(otherDevice), listOf(failed)))
        assertEquals(otherJob, failingRoutines(listOf(otherDevice), listOf(failed, otherJob))["scout"])
        assertEquals(nextRun, failingRoutines(listOf(otherDevice), listOf(nextRun))["scout"])
        val legacyJob = failed.copy(profile = "default", name = "[bot:scout] Brief")
        assertEquals(legacyJob, failingRoutines(listOf(otherDevice), listOf(legacyJob))["scout"])
    }

    @Test
    fun successfulRunsAndManualPausesClearTheAlert() {
        assertEquals(emptyMap(), failingRoutines(listOf(bot), listOf(failed.copy(lastStatus = "ok"))))
        assertEquals(emptyMap(), failingRoutines(listOf(bot), listOf(failed.copy(state = "paused"))))
        val autoPaused = failed.copy(state = "paused", pausedReason = "Configuration needs attention")
        assertEquals(autoPaused, failingRoutines(listOf(bot), listOf(autoPaused))["scout"])
    }

    @Test
    fun missedRunsUseTheMissedFireTimestamp() {
        val missed = failed.copy(fireError = JsonObject(mapOf("at" to JsonPrimitive("2026-12-11T10:00:00Z"))))
        assertEquals("missed:2026-12-11T10:00:00Z", missed.routineFailureOccurrence)
        assertNull(failed.copy(lastRunAt = null).routineFailureOccurrence)
    }

    @Test
    fun aPauseWithAReasonIsANewAlertEvenWhenTheLastRunWasAcknowledged() {
        val dismissedRun = bot.copy(uiMeta = JsonObject(mapOf(
            "kyllene-routine-dismissals" to JsonObject(mapOf(
                "scout:brief" to JsonPrimitive("run:2026-12-11T09:00:00Z"),
            )),
        )))
        val paused = failed.copy(
            state = "paused", pausedReason = "Scheduler stopped this routine",
            pausedAt = "2026-12-11T11:00:00Z",
        )
        val stopped = failed.copy(state = "error")

        assertEquals(paused, failingRoutines(listOf(dismissedRun), listOf(paused))["scout"])
        assertEquals("paused:2026-12-11T11:00:00Z", paused.routineFailureOccurrence)
        assertEquals(stopped, failingRoutines(listOf(dismissedRun), listOf(stopped))["scout"])
        val previouslyHealthy = paused.copy(lastStatus = "ok", lastError = null)
        assertEquals(emptyMap(), failingRoutines(listOf(dismissedRun), listOf(previouslyHealthy)))
        val dismissedPause = dismissedRun.copy(uiMeta = JsonObject(mapOf(
            "kyllene-routine-dismissals" to JsonObject(mapOf(
                "scout:brief:paused" to JsonPrimitive("paused:2026-12-11T11:00:00Z"),
            )),
        )))
        assertEquals(emptyMap(), failingRoutines(listOf(dismissedPause), listOf(paused)))
        val nextPause = paused.copy(pausedAt = "2026-12-11T12:00:00Z")
        assertEquals(nextPause, failingRoutines(listOf(dismissedPause), listOf(nextPause))["scout"])
    }

    @Test
    fun dismissingAMissedFireKeepsTheOlderRunDismissal() {
        val botWithDismissals = bot.copy(uiMeta = JsonObject(mapOf(
            "kyllene-routine-dismissals" to JsonObject(mapOf(
                "scout:brief" to JsonPrimitive("run:2026-12-11T09:00:00Z"),
                "scout:brief:missed" to JsonPrimitive("missed:2026-12-11T10:00:00Z"),
            )),
        )))
        val missed = failed.copy(fireError = JsonObject(mapOf("at" to JsonPrimitive("2026-12-11T10:00:00Z"))))

        assertEquals(emptyMap(), failingRoutines(listOf(botWithDismissals), listOf(missed)))
        assertEquals(emptyMap(), failingRoutines(listOf(botWithDismissals), listOf(failed)))
    }

    @Test
    fun aNewerLegacyDismissalIsReadAlongsideKindSpecificDismissals() {
        val otherDevice = bot.copy(uiMeta = JsonObject(mapOf(
            "kyllene-routine-dismissals" to JsonObject(mapOf(
                "scout:brief:run" to JsonPrimitive("run:2026-12-11T08:00:00Z"),
                "scout:brief" to JsonPrimitive("run:2026-12-11T10:00:00Z"),
            )),
        )))

        assertEquals(emptyMap(), failingRoutines(listOf(otherDevice), listOf(failed)))
        val nextRun = failed.copy(lastRunAt = "2026-12-11T11:00:00Z")
        assertEquals(nextRun, failingRoutines(listOf(otherDevice), listOf(nextRun))["scout"])
    }
}
