package dev.hermeskotlin.core.chat

import dev.hermeskotlin.core.rpc.GatewayEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthorityReplayAdmissionTest {
    @Test
    fun replayedQueuedCancellationKeepsItsAdmissionWithoutClaimingAnExecution() {
        val replay = Json.parseToJsonElement("""{
            "epoch":"epoch","truncated":false,"latest_seq":2,"events":[
                {"type":"message.complete","session_id":"chat","seq":1,"replay_epoch":"epoch",
                 "admission_id":"queued","authority_epoch":7,"payload":{"admission_id":"queued","outcome":"cancelled"}},
                {"type":"message.start","session_id":"chat","seq":2,"replay_epoch":"epoch",
                 "admission_id":"started","authority_epoch":7,"execution_generation":3,"payload":{}}
            ]
        }""").jsonObject
        val (cancelled, started) = assertNotNull(EventReplay.parse(replay, "chat", 0, "epoch"))
        assertEquals("queued", cancelled.admissionId)
        assertTrue(cancelled.isQueuedSettlement(emptyList()))
        assertFalse(cancelled.isQueuedSettlement(listOf("queued")))
        assertEquals("started", started.admissionId)
        assertEquals(3L, started.executionGeneration)
        assertEquals("epoch", started.replayEpoch)
        // A replayed start keeps its claim's whole stamp; a settlement without a generation claims no execution.
        assertEquals(GatewayEvent.Execution("started", 7, 3), started.execution)
        assertNull(cancelled.execution)
    }
}
