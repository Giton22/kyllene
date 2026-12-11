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
}
