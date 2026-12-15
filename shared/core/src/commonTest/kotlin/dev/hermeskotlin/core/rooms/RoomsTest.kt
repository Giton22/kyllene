package dev.hermeskotlin.core.rooms

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomsTest {

    private val members = listOf(
        RoomMember(memberId = "ops", profile = "ops", handle = "ops", displayName = "Ops Bot"),
        RoomMember(memberId = "scribe", profile = "scribe", handle = "scribe"),
    )

    private fun event(seq: Int, kind: String, payload: JsonObject = JsonObject(emptyMap()), actor: RoomActor = RoomActor("gateway", "gw-1")) =
        RoomEvent(roomId = "r1", seq = seq, eventId = "e:$seq", kind = kind, actor = actor, payload = payload, createdAt = 0.0)

    @Test
    fun attachmentOnlyUserMessagesSurviveHistoryWithoutDisplayingStorageFields() {
        val payload = kotlinx.serialization.json.Json.parseToJsonElement("""{"text":"","attachments":[{"attachment_id":"att_one","kind":"file","name":"report.csv","mime":"text/csv","size":3}]}""") as JsonObject
        val line = roomLine(event(1, "message.user", payload), members) as RoomLine.Message
        assertEquals("", line.text)
        assertEquals("report.csv", line.attachments.single().name)
        assertEquals("att_one", line.attachments.single().attachmentId)
    }

    @Test
    fun oneOddAttachmentEntryLosesOnlyItself() {
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"attachments":[{"kind":"file","name":"no-id.csv"},{"attachment_id":"att_two","kind":"image","name":"photo.jpg","mime":"image/jpeg","size":3.0},{"attachment_id":"att_three"},"junk"]}""",
        ) as JsonObject
        val line = roomLine(event(1, "message.user", payload), members) as RoomLine.Message
        assertEquals("", line.text)
        assertEquals(listOf("att_two", "att_three"), line.attachments.map { it.attachmentId })
        assertEquals(3, line.attachments[0].size)
        assertEquals("Attachment", line.attachments[1].name)
    }

    @Test
    fun theTranscriptDrawsMessagesFailuresAndRenamesAndHidesTheMachinery() {
        val user = event(
            1, "message.user",
            buildJsonObject { put("text", "hello everyone"); put("thread_id", "thread-1") },
            RoomActor("user", "desktop"),
        )
        val member = event(2, "message.member", buildJsonObject { put("text", "on it"); put("member_id", "ops") })
        val started = event(3, "turn.started", buildJsonObject { put("member_id", "ops") })
        val failed = event(4, "turn.failed", buildJsonObject { put("member_id", "scribe"); put("error", "the model said no") })
        val renamed = event(5, "room.renamed", buildJsonObject { put("name", "Release room") })

        val lines = roomLines(listOf(user, member, started, failed, renamed), members)

        assertEquals(4, lines.size)
        assertEquals(RoomLine.Message(1, fromUser = true, speaker = null, text = "hello everyone", eventId = "e:1"), lines[0])
        // The member's profile comes along, for its face and color.
        assertEquals(RoomLine.Message(2, fromUser = false, speaker = "Ops Bot", text = "on it", eventId = "e:2", profile = "ops"), lines[1])
        assertEquals(RoomLine.System(4, RoomNote.TurnFailed("scribe", "the model said no")), lines[2])
        assertEquals(RoomLine.System(5, RoomNote.Renamed("Release room")), lines[3])
    }

    @Test
    fun aNoteLeavesWhatTheGatewayDidntSayToTheScreen() {
        val unknown = event(1, "turn.failed", buildJsonObject { put("member_id", "gone") })
        val stopped = event(2, "turn.cancelled", buildJsonObject { put("reason", "") })
        assertEquals(
            listOf(RoomLine.System(1, RoomNote.TurnFailed(null, null)), RoomLine.System(2, RoomNote.TurnStopped(null))),
            roomLines(listOf(unknown, stopped), members),
        )
    }

    @Test
    fun aBotsPicturesAndFilesComeOutOfItsTextAsTheyDoInAChat() {
        // The gateway logs a bot's reply as text only: a picture is a MEDIA: path or a Markdown image in it.
        val text = "Here's the chart:\n\n![chart](/opt/data/out/chart.png)\n\nMEDIA:/opt/data/out/report.pdf\nMEDIA:/opt/data/out/photo.jpg"
        val member = event(1, "message.member", buildJsonObject { put("text", text); put("member_id", "ops") })
        val line = roomLines(listOf(member), members).single() as RoomLine.Message
        assertEquals("Here's the chart:", line.body)
        assertEquals(
            listOf("/opt/data/out/chart.png" to true, "/opt/data/out/report.pdf" to false, "/opt/data/out/photo.jpg" to true),
            line.media.map { it.source to it.isImage },
        )
        // Copy keeps what the bot wrote; the profile reads the files.
        assertEquals(text, line.text)
        assertEquals("ops", line.profile)
    }

    @Test
    fun aBotLineOfOnlyAPictureStillDrawsAndAPathInCodeStaysText() {
        val only = event(1, "message.member", buildJsonObject { put("text", "MEDIA:/opt/data/out/cat.webp"); put("member_id", "scribe") })
        val code = event(2, "message.member", buildJsonObject { put("text", "Write `MEDIA:/tmp/x.png` to send one"); put("member_id", "scribe") })
        val (picture, sample) = roomLines(listOf(only, code), members).map { it as RoomLine.Message }
        assertEquals("", picture.body)
        assertEquals("cat.webp", picture.media.single().name)
        assertEquals("Write `MEDIA:/tmp/x.png` to send one", sample.body)
        assertTrue(sample.media.isEmpty())
    }

    @Test
    fun theUsersOwnLineIsNotSearchedForMedia() {
        val user = event(1, "message.user", buildJsonObject { put("text", "see MEDIA:/opt/data/a.png") }, RoomActor("user", "phone"))
        val line = roomLines(listOf(user), members).single() as RoomLine.Message
        assertEquals("see MEDIA:/opt/data/a.png", line.body)
        assertTrue(line.media.isEmpty())
    }

    @Test
    fun aMemberWithNoDisplayNameFallsBackToItsProfile() {
        val member = event(1, "message.member", buildJsonObject { put("text", "hi"); put("member_id", "scribe") })
        val line = roomLines(listOf(member), members).single() as RoomLine.Message
        assertEquals("scribe", line.speaker)
    }

    @Test
    fun aMessageKeepsItsTimeAndAMemberOffTheRosterStillHasAFace() {
        val late = RoomEvent(
            roomId = "r1", seq = 1, eventId = "e:1", kind = "message.member", actor = RoomActor("member", "ghost"),
            payload = buildJsonObject { put("text", "still here"); put("member_id", "ghost") }, createdAt = 1_700_000_000.0,
        )
        val line = roomLines(listOf(late), members).single() as RoomLine.Message
        assertEquals(1_700_000_000.0, line.createdAt)
        // Not on the roster any more: its id is the best guess at its profile.
        assertEquals("ghost", line.profile)
    }

    @Test
    fun unknownAndBlankLinesDrawNothing() {
        assertNull(roomLine(event(1, "room.activity", buildJsonObject { put("status", "idle") }), members))
        assertNull(roomLine(event(2, "message.user", buildJsonObject { put("text", "  ") }), members))
    }

    @Test
    fun mergingPagesKeepsOneCopyOfEverythingInOrder() {
        val a = event(1, "message.user")
        val b = event(2, "message.member")
        val c = event(3, "turn.failed")
        assertEquals(listOf(a, b, c), mergeRoomEvents(listOf(a, b), listOf(b, c)))
        assertEquals(listOf(a, b), mergeRoomEvents(listOf(a, b), listOf(a, b)))
        assertEquals(listOf(a, b), mergeRoomEvents(listOf(a, b), emptyList()))
    }
}
