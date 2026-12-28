package dev.hermeskotlin.core.rpc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Rewrites requests for a gateway whose `/api/ws` runs on its session authority (`gateway.ready`
 * `session_authority`, the gateway-hosted Webapp listener). It checks each request against
 * tui_gateway/contracts/canonical_sessions.py, where every key is closed, so this does what Hermes Desktop's own
 * client does there (apps/desktop/src/api/canonical-protocol.ts):
 *
 * - `session.create` names the `gui` surface (stored as `desktop`), sends the reasoning pick as `reasoning` and the
 *   fast pick as `service_tier`, carries a `request_id` and drops what the contract has no field for (`cols`, and the
 *   start instruction's `messages`: such a chat starts without it).
 * - `prompt.submit` carries a `submission_id`.
 * - Every request about a chat opened with a `profile` carries that profile. The gateway routes a named profile's
 *   chat to that profile's own connection, which is the only one that holds it: a send without the profile is
 *   `permission_denied`.
 *
 * It also keeps the `subscription_id` each chat was attached to this socket with, which `session.detach` (the
 * authority's `session.close`) names.
 *
 * And it keeps two chats of one id apart. An id is a chat's own only within its profile: a profile imported from
 * another's export has all of that one's chats, by the same ids, and the authority says no more of a chat than that. The
 * app knows a live chat by its id alone, so the second of two goes by one of the app's own ([ChatNames]): what is asked
 * about it goes out with the gateway's id and its profile, and what the gateway says about it comes in with the app's.
 */
internal class AuthorityRequests(private val names: ChatNames = ChatNames(), private val newId: () -> String = ::randomId) {
    private val lock = Mutex()

    /** A chat opened on this socket, the gateway's [sessionId]. */
    private class OpenChat(val sessionId: String) {
        /** The profile it was opened with; null for the launch profile's opened without its name. */
        var profile: String? = null

        /** What `session.create` or `session.resume` attached it to this socket with; null once it let go of it. */
        var subscription: String? = null

        /** The `replay_epoch` of its events, its own for as long as it is attached (gateway/session_events.py); null once it isn't. */
        var epoch: String? = null
    }

    /** The chats opened on this socket, by the app's id. */
    private val chats = mutableMapOf<String, OpenChat>()

    /** The calls that open a chat and aren't answered yet, by request id: what they were sent with. */
    private val opening = MutableStateFlow<Map<String, JsonObject>>(emptyMap())

    /** Events of a chat that is still being opened, as far as can be told. */
    private val waiting = mutableListOf<JsonObject>()

    /** The subscription the chat [id] is attached to this socket with; null if none is known. */
    suspend fun subscription(id: String): String? = lock.withLock { chats[id]?.subscription }

    /** Every chat id currently attached to this socket on the session authority. */
    suspend fun subscribedSessions(): Set<String> = lock.withLock { chats.filterValues { it.subscription != null }.keys.toSet() }

    /** [params] for [method] as this gateway takes them. */
    suspend fun prepare(method: String, params: JsonObject): JsonObject {
        val id = params.text("session_id")
        val own = if (id == null) params else params.renamed(id, ChatNames.gatewayId(id))
        // A call that opens a chat says itself whose it is: with no profile it is the launch profile's, whoever has one open.
        val profile = id?.let { ChatNames.owner(it) ?: if (method in OPENS) null else lock.withLock { chats[it]?.profile } }
        return when (method) {
            "session.create" -> create(params)
            "prompt.submit" -> own.withProfile(profile) {
                if (params.text("submission_id") == null && params.text("input_id") == null) put("submission_id", newId())
            }
            else -> own.withProfile(profile) {}
        }
    }

    /** Notes that request [requestId], about to go out with [params], opens a chat. */
    suspend fun opening(requestId: String, params: JsonObject) = lock.withLock {
        params.text("session_id")?.let { names.asked(it, params.text("profile")) }
        opening.update { it + (requestId to params) }
    }

    /** The gateway's answer to a request as the app gets it, and the events that had to wait for it. */
    class Answer(val result: JsonElement?, val events: List<JsonObject>)

    /**
     * Takes the answer to request [requestId] (null: refused) as it is read, whether or not anyone still waits for it:
     * the chat is attached to this socket either way, and its events come right behind.
     */
    suspend fun replied(requestId: String, result: JsonElement?): Answer = lock.withLock {
        val params = opening.value[requestId] ?: return Answer(result, emptyList())
        opening.update { it - requestId }
        val reply = (result as? JsonObject)?.let { opened(params, it) }
        val told = waiting.toList().also { waiting.clear() }.mapNotNull(::toldApart)
        Answer(reply ?: result, told)
    }

    private fun opened(params: JsonObject, reply: JsonObject): JsonObject {
        val sessionId = reply.text("session_id") ?: return reply
        val profile = params.text("profile")
        names.asked(sessionId, profile)
        val epoch = reply.text("replay_epoch")
        // One attached already, whatever it was opened by: only of its own chats does the gateway say whose they are, not
        // of a messaging app's.
        val id = chats.entries.firstOrNull { it.value.sessionId == sessionId && epoch != null && it.value.epoch == epoch }?.key
            ?: names.of(sessionId, owner = (reply["info"] as? JsonObject)?.text("profile_name") ?: profile)
        chats.getOrPut(id) { OpenChat(sessionId) }.apply {
            this.profile = profile ?: this.profile
            subscription = reply.text("subscription_id") ?: subscription
            this.epoch = epoch
        }
        return reply.renamed(sessionId, id)
    }

    /** The answer [result] to [method], called with [params], as the app gets it. */
    suspend fun answered(method: String, params: JsonObject, result: JsonElement): JsonElement {
        val id = params.text("session_id") ?: return result
        if (method == "session.detach") lock.withLock {
            chats[id]?.takeIf { it.subscription == params.text("subscription_id") }?.apply {
                subscription = null
                epoch = null
            }
        }
        return (result as? JsonObject)?.renamed(ChatNames.gatewayId(id), id) ?: result
    }

    /** The event [params] as the app gets it; null when it has to wait for an answer, which [replied] returns it with. */
    suspend fun event(params: JsonObject): JsonObject? = lock.withLock { toldApart(params) }

    private fun toldApart(params: JsonObject): JsonObject? {
        val sessionId = params.text("session_id") ?: return params
        // A `session.replay_gap` has it in its payload.
        val epoch = params.text("replay_epoch") ?: (params["payload"] as? JsonObject)?.text("replay_epoch") ?: return params
        val chat = chats.entries.firstOrNull { it.value.sessionId == sessionId && it.value.epoch == epoch }
        return when {
            chat != null -> params.renamed(sessionId, chat.key)
            !mayBeAnothers(sessionId) -> params
            opening.value.isNotEmpty() -> null.also { waiting += params }
            // Nobody's: better lost, and read again with the transcript, than shown in another agent's chat.
            else -> null
        }
    }

    /** Whether what the gateway says about [sessionId] may be about another chat than the one the app knows by that id. */
    suspend fun isShared(sessionId: String): Boolean = lock.withLock { mayBeAnothers(sessionId) }

    private fun mayBeAnothers(sessionId: String): Boolean {
        val profiles = names.profiles(sessionId)
        // One being opened may turn out to go by this id too: a chat compressed since is answered with its newest one's.
        return profiles.size > 1 ||
            (profiles.isNotEmpty() && opening.value.values.any { it.text("session_id") != null && it.text("profile") !in profiles })
    }

    /**
     * A chat attached to this socket as the gateway's [sessionId], by the app's id and other than those in [except]; waits
     * for one that is still being opened. Null when there is no more.
     */
    suspend fun attached(sessionId: String, except: Collection<String>): String? {
        while (true) {
            val stillOpening = lock.withLock {
                chats.entries.firstOrNull { it.value.sessionId == sessionId && it.value.epoch != null && it.key !in except }?.let { return it.key }
                opening.value
            }
            if (stillOpening.isEmpty()) return null
            opening.first { it != stillOpening }
        }
    }

    private fun create(params: JsonObject): JsonObject = buildJsonObject {
        params.forEach { (key, value) -> if (key in CREATE_KEYS) put(key, value) }
        put("source", GUI_SOURCE)
        params.text("reasoning_effort")?.let { put("reasoning", it) }
        val fast = (params["fast"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        if (params["service_tier"] == null && fast != null) put("service_tier", if (fast) "priority" else "normal")
        if (params["request_id"] == null) put("request_id", newId())
    }

    /** [this] with [profile] added when it has none, then [more]. */
    private inline fun JsonObject.withProfile(profile: String?, more: JsonObjectBuilder.() -> Unit): JsonObject {
        val addProfile = profile != null && this["profile"] == null
        return buildJsonObject {
            this@withProfile.forEach { (key, value) -> put(key, value) }
            if (addProfile) put("profile", profile)
            more()
        }
    }

    companion object {
        /** The calls that open a chat, attached to the socket they are made on (gateway/session_controls.py). */
        val OPENS = setOf("session.create", "session.resume")

        /** The surface label a graphical client creates its chats with (gateway/session_policy.py SURFACES). */
        private const val GUI_SOURCE = "gui"

        /**
         * The `session.create` keys sent on as they are: `CanonicalCreateParams` with ProfileParams' `profile`, less
         * those set here. The rest (`cols`, the start instruction's `messages`) it has no field for.
         */
        private val CREATE_KEYS = setOf(
            "profile", "cwd", "row_cwd", "model", "provider", "base_url", "api_key", "toolsets", "reasoning",
            "max_turns", "ignore_rules", "yolo", "safe_mode", "ignore_user_config", "skills", "checkpoints",
            "accept_hooks", "pass_session_id", "editor", "title", "hidden", "follow_profile_config", "service_tier",
            "cwd_explicit", "run_budget", "verbose", "client_env", "client", "request_id",
        )
    }
}

/** [this] with the chat [from] as [to] wherever it is named, however deep: an event's payload may name its chat again. */
private fun JsonObject.renamed(from: String, to: String): JsonObject =
    if (from == to) this else JsonObject(mapValues { (key, value) -> value.renamed(key, from, to) })

private fun JsonElement.renamed(key: String?, from: String, to: String): JsonElement = when {
    this is JsonObject -> renamed(from, to)
    this is JsonArray -> JsonArray(map { it.renamed(null, from, to) })
    key == "session_id" && this == JsonPrimitive(from) -> JsonPrimitive(to)
    else -> this
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }

@OptIn(ExperimentalUuidApi::class)
private fun randomId(): String = Uuid.random().toString()
