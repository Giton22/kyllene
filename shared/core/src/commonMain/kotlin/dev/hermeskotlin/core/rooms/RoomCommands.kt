package dev.hermeskotlin.core.rooms

import dev.hermeskotlin.core.sessions.SessionMessage
import dev.hermeskotlin.core.sessions.SessionTotals
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import dev.hermeskotlin.core.slash.SlashCommand

/**
 * A command typed into a room's composer that the app answers itself instead of posting it to the room. A room
 * has no one session to run a slash command in (each member's turns run in sessions the room's driver holds),
 * so these read and change what the app can reach on its own: the room's log and state, the members' stored
 * turn sessions, and the members' bot profiles. Anything else starting with `/` goes to the room as typed.
 */
sealed interface RoomCommand {
    /** `/status`: how [members] are doing, every member when the command names none. */
    data class Status(val members: List<RoomMember>) : RoomCommand

    /** `/model @member`: changes the model of [member]'s bot; null when the command names no one, or more than one. */
    data class Model(val member: RoomMember?) : RoomCommand

    /**
     * `/new`: every member starts over, in a new room with this one's name and members. A member's context is its
     * turn session in the room, which the room's driver holds, so a new room is the way to new sessions; this one
     * stays as it is.
     */
    data object New : RoomCommand

    companion object {
        /** The commands a room takes, as the `/` list offers them. */
        val NAMES = listOf("status", "model", "new")

        /** The command [text] is, or null when it's a message for the room. */
        fun parse(text: String, members: List<RoomMember>): RoomCommand? {
            val command = SlashCommand.parse(text.trim()) ?: return null
            if (command.name !in NAMES) return null
            val named = if (command.name == "new") null else namedMembers(command.arg, members)
            return when (command.name) {
                // A roster row with no member id (a legacy room) can't be told apart in the log: left out.
                "status" -> Status(named ?: members.filter { it.memberId != null })
                "model" -> Model(named?.singleOrNull())
                else -> New
            }
        }

        /**
         * The members [arg] names, by handle with or without `@` and without regard to case; every member for
         * `all` or `everyone`; null when it names no one the room knows.
         */
        private fun namedMembers(arg: String, members: List<RoomMember>): List<RoomMember>? {
            val words = arg.split(WHITESPACE)
                .map { it.removePrefix("@").trimEnd { ch -> ch in TRAILING_PUNCTUATION }.lowercase() }
                .filter { it.isNotEmpty() }
            if (words.any { it == "all" || it == "everyone" }) return members.filter { it.memberId != null }
            return members.filter { member -> member.memberId != null && member.handle?.lowercase() in words }.ifEmpty { null }
        }

        private val WHITESPACE = Regex("\\s+")
        private const val TRAILING_PUNCTUATION = ",.;:!?)"
    }
}

/** Where a member stands with the user's newest message. */
sealed interface RoomTurn {
    data object Replying : RoomTurn

    /** It answers after [ahead] others. */
    data class Queued(val ahead: Int) : RoomTurn

    data object Idle : RoomTurn
}

/** Where [member] stands, from who the room still waits on ([waitingFor]) and whether its driver is [working]. */
fun roomTurn(member: RoomMember, waiting: List<RoomMember>, working: Boolean): RoomTurn {
    val id = member.memberId ?: return RoomTurn.Idle
    val index = waiting.indexOfFirst { it.memberId == id }
    return when {
        index < 0 || !working -> RoomTurn.Idle
        index == 0 -> RoomTurn.Replying
        else -> RoomTurn.Queued(index)
    }
}

/** How [member]'s latest turn in the read part of the log ended, and the gateway's reason when it failed. */
data class RoomLastTurn(val failed: Boolean, val error: String?)

/** [member]'s latest message or turn ending in [events], or null when the read part of the log has none. */
fun lastTurn(events: List<RoomEvent>, member: RoomMember): RoomLastTurn? {
    val id = member.memberId ?: return null
    val last = events.lastOrNull { it.kind in TURN_ENDS && it.payload.payloadText("member_id") == id } ?: return null
    val failed = last.kind == "turn.failed"
    return RoomLastTurn(
        failed = failed,
        error = last.payload.payloadText("error")?.takeIf { failed && it.isNotBlank() },
    )
}

private val TURN_ENDS = setOf("message.member", "turn.settled", "turn.failed", "turn.cancelled")

/**
 * The title of the session a member's turns in the room [roomId] run in, under the member's own profile: the room's
 * driver finds it by this exact title (hermes-agent `tui_gateway/hosted_room_driver.py`, `room_session_title`) and
 * keeps it hidden, so the session list leaves it out and only a title lookup finds it.
 */
fun roomSessionTitle(roomId: String): String = "Group: $roomId"

/** What a member's turns in a room have used, from its room session's stored row ([totals]). */
data class RoomUsage(
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    /** Null when the gateway has no price for the model or the model is included in a subscription. */
    val costUsd: Double?,
    val costIsEstimate: Boolean,
    val costIncluded: Boolean = false,
    val model: String?,
) {
    companion object {
        fun of(totals: SessionTotals): RoomUsage {
            val included = totals.costStatus == "included"
            val unpriced = totals.costStatus == "unknown" || included
            return RoomUsage(
                inputTokens = totals.inputTokens ?: 0,
                outputTokens = totals.outputTokens ?: 0,
                cacheReadTokens = totals.cacheReadTokens ?: 0,
                costUsd = if (unpriced) null else totals.costUsd?.takeIf { it.isFinite() && it >= 0 },
                costIsEstimate = totals.costIsEstimate,
                costIncluded = included,
                model = totals.model?.takeIf(String::isNotBlank),
            )
        }
    }
}

/**
 * [members] as a new room's roster ([RoomMemberInput]), or null when a row lacks what a roster needs: a bot
 * profile and a handle (a legacy room's looser rows may have neither).
 */
fun rosterOf(members: List<RoomMember>): List<RoomMemberInput>? = members.map { member ->
    val profile = member.profile?.takeIf { it.isNotBlank() } ?: return null
    val handle = member.handle?.takeIf { it.isNotBlank() } ?: return null
    RoomMemberInput(memberId = member.memberId?.takeIf { it.isNotBlank() } ?: profile, profile = profile, handle = handle, displayName = member.displayName)
}.takeIf { it.isNotEmpty() }

/**
 * A rough count of the tokens [messages] take in a model's context: about four characters a token, over each
 * message's text and tool calls. Pictures, reasoning, the system prompt and the tools' definitions aren't counted,
 * so the real context is larger. For a member's room session, whose live counts only its driver holds in memory.
 */
fun estimateContextTokens(messages: List<SessionMessage>): Long {
    var chars = 0L
    for (message in messages) {
        chars += textLength(message.content)
        chars += message.toolCalls?.takeUnless { it is JsonNull }?.toString()?.length ?: 0
        chars += message.toolName?.length ?: 0
    }
    return (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
}

/** The characters of text in a message's content: a string, or the `text` of each part of a parts array. */
private fun textLength(content: JsonElement?): Long = when (content) {
    is JsonPrimitive -> if (content.isString) content.content.length.toLong() else 0
    is JsonArray -> content.sumOf { part -> ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.takeIf { it.isString }?.content?.length?.toLong() ?: 0L }
    else -> 0
}

private const val CHARS_PER_TOKEN = 4L
