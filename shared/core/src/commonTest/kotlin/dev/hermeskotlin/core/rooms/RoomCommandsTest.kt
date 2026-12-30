package dev.hermeskotlin.core.rooms

import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionTotals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomCommandsTest {

    private val ops = RoomMember(memberId = "ops", profile = "ops", handle = "ops", displayName = "Ops")
    private val scribe = RoomMember(memberId = "scribe", profile = "scribe", handle = "Scribe")
    private val legacy = RoomMember(handle = "old")
    private val members = listOf(ops, scribe, legacy)

    @Test
    fun statusNamesEveryMemberWithAnIdUnlessItNamesSome() {
        assertEquals(RoomCommand.Status(listOf(ops, scribe)), RoomCommand.parse("/status", members))
        assertEquals(RoomCommand.Status(listOf(scribe)), RoomCommand.parse("  /STATUS @scribe\r\n", members))
        assertEquals(RoomCommand.Status(listOf(ops, scribe)), RoomCommand.parse("/status ops scribe", members))
        assertEquals(RoomCommand.Status(listOf(ops, scribe)), RoomCommand.parse("/status @everyone", members))
        // A name the room doesn't know is no one: everyone, as the room's own @ rule has it.
        assertEquals(RoomCommand.Status(listOf(ops, scribe)), RoomCommand.parse("/status @nobody", members))
        // Trailing punctuation after a handle still matches that member.
        assertEquals(RoomCommand.Status(listOf(ops, scribe)), RoomCommand.parse("/status @ops, @scribe", members))
    }

    @Test
    fun modelTakesExactlyOneMember() {
        assertEquals(RoomCommand.Model(ops), RoomCommand.parse("/model @ops", members))
        assertEquals(RoomCommand.Model(ops), RoomCommand.parse("/model @ops,", members))
        assertEquals(RoomCommand.Model(null), RoomCommand.parse("/model", members))
        assertEquals(RoomCommand.Model(null), RoomCommand.parse("/model @ops @scribe", members))
        assertEquals(RoomCommand.Model(null), RoomCommand.parse("/model @all", members))
    }

    @Test
    fun anythingElseIsAMessageForTheRoom() {
        assertNull(RoomCommand.parse("/help", members))
        assertNull(RoomCommand.parse("check /status later", members))
        assertNull(RoomCommand.parse("/usr/local/status", members))
        assertNull(RoomCommand.parse("", members))
        assertNull(RoomCommand.parse("/statuses", members))
    }

    @Test
    fun aMembersRoomSessionIsTitledAfterTheRoom() {
        assertEquals("Group: room-86c8", roomSessionTitle("room-86c8"))
    }

    @Test
    fun usageReadsTheRowWithMissingCountsAsZero() {
        val usage = RoomUsage.of(SessionTotals(inputTokens = null, outputTokens = 3, actualCostUsd = 1.0, model = "m"))
        assertEquals(0, usage.inputTokens)
        assertEquals(3, usage.outputTokens)
        assertEquals(1.0, usage.costUsd)
        assertFalse(usage.costIsEstimate)
        assertFalse(usage.costIncluded)
        assertEquals("m", usage.model)
        assertTrue(RoomUsage.of(SessionTotals(estimatedCostUsd = 0.5)).costIsEstimate)
        assertNull(RoomUsage.of(SessionTotals(inputTokens = 1, model = " ")).model)
        assertNull(RoomUsage.of(SessionTotals(inputTokens = 1)).costUsd)
        // Unpriced or subscription-included rows must not show "$0.00".
        val unknown = RoomUsage.of(SessionTotals(estimatedCostUsd = 0.0, costStatus = "unknown"))
        assertNull(unknown.costUsd)
        assertFalse(unknown.costIncluded)
        val included = RoomUsage.of(SessionTotals(estimatedCostUsd = 0.0, costStatus = "included"))
        assertNull(included.costUsd)
        assertTrue(included.costIncluded)
    }

    @Test
    fun aMembersTurnFollowsWhoTheRoomWaitsOn() {
        assertEquals(RoomTurn.Replying, roomTurn(ops, listOf(ops, scribe), working = true))
        assertEquals(RoomTurn.Queued(1), roomTurn(scribe, listOf(ops, scribe), working = true))
        assertEquals(RoomTurn.Idle, roomTurn(scribe, listOf(ops), working = true))
        assertEquals(RoomTurn.Idle, roomTurn(ops, listOf(ops), working = false))
        assertEquals(RoomTurn.Idle, roomTurn(legacy, listOf(legacy), working = true))
    }

    @Test
    fun theLastTurnSaysWhyItFailed() {
        fun event(seq: Int, kind: String, member: String?, error: String? = null) = RoomEvent(
            "a", seq, "e$seq", kind, RoomActor("system", "g"),
            JsonObject(buildMap {
                member?.let { put("member_id", JsonPrimitive(it)) }
                error?.let { put("error", JsonPrimitive(it)) }
            }),
            createdAt = seq.toDouble(),
        )
        val events = listOf(
            event(1, "turn.failed", "ops", "Rate limited"),
            event(2, "message.member", "scribe"),
            // Room-level cancel without a member_id must not match a legacy member whose memberId is null.
            event(3, "turn.cancelled", null),
        )
        assertEquals(RoomLastTurn(failed = true, error = "Rate limited"), lastTurn(events, ops))
        assertEquals(RoomLastTurn(failed = false, error = null), lastTurn(events, scribe))
        assertNull(lastTurn(events, legacy))
        assertEquals(RoomLastTurn(failed = true, error = null), lastTurn(events + event(4, "turn.failed", "ops", "  "), ops))
    }

    @Test
    fun newStartsOverWhateverFollowsIt() {
        assertEquals(RoomCommand.New, RoomCommand.parse("/new", members))
        assertEquals(RoomCommand.New, RoomCommand.parse("/new @ops please", members))
    }

    @Test
    fun aRosterIsMadeOnlyFromRowsThatHaveABotAndAHandle() {
        assertEquals(
            listOf(RoomMemberInput("ops", "ops", "ops", "Ops"), RoomMemberInput("scribe", "scribe", "Scribe")),
            rosterOf(listOf(ops, scribe)),
        )
        assertEquals(listOf(RoomMemberInput("x", "x", "x")), rosterOf(listOf(RoomMember(profile = "x", handle = "x"))))
        assertNull(rosterOf(members))
        assertNull(rosterOf(emptyList()))
    }

    @Test
    fun contextIsEstimatedFromTextAndToolCallsAtFourCharactersAToken() {
        val messages = listOf(
            SessionMessage(role = "user", content = JsonPrimitive("a".repeat(400))),
            // Parts: only text counts, not a picture.
            SessionMessage(role = "user", content = Json.parseToJsonElement("""[{"type":"text","text":"${"b".repeat(40)}"},{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}]""")),
            SessionMessage(role = "assistant", content = null, toolCalls = Json.parseToJsonElement("""[{"id":"1"}]""")),
            SessionMessage(role = "tool", content = JsonPrimitive("ok"), toolName = "shell"),
        )
        // 400 + 40 + 12 + 2 + 5 = 459 characters, rounded up.
        assertEquals(115, estimateContextTokens(messages))
        assertEquals(0, estimateContextTokens(emptyList()))
        assertEquals(0, estimateContextTokens(listOf(SessionMessage(role = "user", content = JsonPrimitive(3)))))
    }
}
