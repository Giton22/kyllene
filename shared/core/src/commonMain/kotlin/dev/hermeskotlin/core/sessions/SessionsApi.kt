package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.chat.visiblePromptSnippet
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.network.apiCall
import dev.hermeskotlin.core.network.map
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@Serializable
private data class SessionPatch(
    val title: String? = null,
    val archived: Boolean? = null,
    val pinned: Boolean? = null,
    val unread: Boolean? = null,
    val profile: String? = null,
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("expected_revision") val expectedRevision: Long? = null,
    @SerialName("expected_generation") val expectedGeneration: Long? = null,
)

/** `GET /api/sessions/{id}/mutation-snapshot`: the counters a write to the row must name. */
@Serializable
private data class MutationSnapshot(
    val exists: Boolean = false,
    @SerialName("runtime_revision") val revision: Long = 0,
    @SerialName("runtime_generation") val generation: Long? = null,
)

/**
 * What a write names so the gateway applies it once and only over the row as read: a fresh [requestId], and the
 * [revision] and [generation] the row had.
 */
private class MutationIdentity(val requestId: String, val revision: Long, val generation: Long?)

@Serializable
private data class SearchResponse(val results: List<SessionSummary> = emptyList())

/**
 * Stored-session REST surface of the dashboard (hermes_cli/web_routers/sessions.py) — the same
 * endpoints Hermes Desktop uses for its sidebar and transcript paging. Live sessions go over `/api/ws`.
 *
 * Every call takes the [dev.hermeskotlin.core.profiles.Profile] whose state.db it reads; null is the
 * profile the gateway was launched as.
 */
class SessionsApi(private val client: HttpClient) {

    /** Where a chat's large attachments go up before they're attached, on the same signed-in client. */
    val uploads = dev.hermeskotlin.core.chat.AttachmentUploads(client)

    /** `GET /api/sessions`, most recent activity first. Pinned rows past the window are appended by the server. */
    suspend fun list(
        url: GatewayUrl,
        limit: Int = PAGE_SIZE,
        offset: Int = 0,
        filter: SessionListFilter = SessionListFilter.Recent,
        profile: String? = null,
    ): ApiResult<SessionPage> = listPage(
        url = url,
        limit = limit,
        offset = offset,
        archived = filter.archived,
        source = filter.source,
        excludeSources = filter.excludeSources,
        minMessages = filter.minMessages,
        profile = profile,
    )

    private suspend fun listPage(
        url: GatewayUrl,
        limit: Int,
        offset: Int,
        archived: ArchiveFilter,
        source: String?,
        excludeSources: List<String>,
        minMessages: Int,
        profile: String?,
    ): ApiResult<SessionPage> = apiCall {
        client.get(url.resolve("api/sessions")) {
            profile?.let { parameter("profile", it) }
            parameter("limit", limit.coerceIn(1, 100))
            parameter("offset", offset)
            if (minMessages > 0) parameter("min_messages", minMessages)
            parameter("archived", archived.wire)
            parameter("order", "recent")
            source?.let { parameter("source", it) }
            if (excludeSources.isNotEmpty()) parameter("exclude_sources", excludeSources.joinToString(","))
        }
    }.map { it.body<SessionPage>() }

    /**
     * `GET /api/sessions/search` — id prefix and full-text message matches. The gateway merges hits per compression
     * lineage, but an older gateway (one row per matching message) or two lineages that resolve to the same newest
     * segment can still repeat an id; the list keys rows by id, so a repeat would crash it. The first one is kept, as
     * the gateway ranks it first.
     */
    suspend fun search(url: GatewayUrl, query: String, limit: Int = 30, profile: String? = null): ApiResult<List<SessionSummary>> = apiCall {
        client.get(url.resolve("api/sessions/search")) {
            profile?.let { parameter("profile", it) }
            parameter("q", query)
            parameter("limit", limit)
        }
    }.map { response ->
        response.body<SearchResponse>().results
            .distinctBy { it.id }
            .map { it.copy(snippet = it.snippet?.stripMatchMarkers()?.visiblePromptSnippet()) }
    }

    /**
     * Every chat whose title contains [query], ignoring case, newest first. Older gateways search only ids and
     * message text, so this pages through the stored list (archived chats and every source included, as the search
     * endpoint does) and matches the titles on this side instead. Pages stop once the whole list has been read;
     * a gateway with a very long list is capped at [TITLE_SEARCH_MAX_PAGES] pages.
     */
    suspend fun searchTitles(url: GatewayUrl, query: String, profile: String? = null): ApiResult<List<SessionSummary>> {
        val needle = query.trim()
        if (needle.isEmpty()) return ApiResult.Success(emptyList())
        val found = LinkedHashMap<String, SessionSummary>()
        var offset = 0
        repeat(TITLE_SEARCH_MAX_PAGES) {
            val result = listPage(
                url = url,
                limit = TITLE_SEARCH_PAGE_SIZE,
                offset = offset,
                archived = ArchiveFilter.Include,
                source = null,
                excludeSources = emptyList(),
                minMessages = 0,
                profile = profile,
            )
            val page = (result as? ApiResult.Success)?.value ?: return result.failureOrNull()!!
            page.sessions.forEach { row ->
                if (row.title?.contains(needle, ignoreCase = true) == true && row.id !in found) found[row.id] = row
            }
            offset += TITLE_SEARCH_PAGE_SIZE
            if (page.sessions.isEmpty() || offset >= page.total) return ApiResult.Success(found.values.toList())
        }
        return ApiResult.Success(found.values.toList())
    }

    /**
     * `GET /api/sessions/{id}/messages` — the newest [limit] rows, in chronological order, skipping the newest
     * [offset] (`order=latest` counts the offset back from the end, so a larger one reaches older rows).
     */
    suspend fun messages(
        url: GatewayUrl,
        sessionId: String,
        limit: Int = 200,
        profile: String? = null,
        offset: Int = 0,
        inlineImages: Boolean = true,
        /** Rows a compression archived too, as a transcript shows them; false for only what the model still holds. */
        includeCompacted: Boolean = true,
    ): ApiResult<SessionMessagesPage> = apiCall {
        client.get(url.resolve("api/sessions/${sessionId.encodeURLPathPart()}/messages")) {
            profile?.let { parameter("profile", it) }
            parameter("limit", limit)
            if (offset > 0) parameter("offset", offset)
            parameter("order", "latest")
            parameter("include_compacted", includeCompacted)
            if (!inlineImages) parameter("inline_images", false)
        }
    }.map { it.body<SessionMessagesPage>() }

    /**
     * Hermes's timeline route verifies the exact stored ID and continuation under [profile].
     * A 404 means that ownership could not be verified. Resuming the supplied ID would skip that check.
     */
    suspend fun callSession(url: GatewayUrl, sessionId: String, profile: String): ApiResult<CallSession> = apiCall {
        client.get(url.resolve("api/sessions/${sessionId.encodeURLPathPart()}/timeline")) {
            parameter("profile", profile)
            parameter("limit", 1)
        }
    }.map { it.body<CallSession>() }

    /** `GET /api/sessions/{id}` — the stored row, including token/cost totals and the shared read watermark. */
    suspend fun totals(url: GatewayUrl, sessionId: String, profile: String? = null): ApiResult<SessionTotals> = apiCall {
        client.get(url.resolve("api/sessions/${sessionId.encodeURLPathPart()}")) {
            profile?.let { parameter("profile", it) }
        }
    }.map {
        val row = it.body<JsonObject>()
        val totals = HermesJson.decodeFromJsonElement<SessionTotals>(row)
        // Older gateways omit the field. Only an explicit null means tracking can start here.
        // Resuming a bridge can change source to desktop while created_source retains its origin.
        fun native(field: String): Boolean {
            val source = (row[field] as? JsonPrimitive)?.content?.trim()?.lowercase()
            return source in LOCAL_SOURCES && source !in MACHINE_SOURCES
        }
        val origin = row["created_source"]
        if (row["last_read_at"] == JsonNull && native("source") && (origin == null || origin == JsonNull || native("created_source"))) {
            totals.copy(canStartReadTracking = true)
        } else totals
    }

    /** Sets a title; an empty [title] clears it. Titles are unique per profile, so a clash is a 400 with a message. */
    suspend fun rename(url: GatewayUrl, sessionId: String, title: String, profile: String? = null): ApiResult<Unit> =
        patch(url, sessionId, SessionPatch(title = title, profile = profile))

    suspend fun setPinned(url: GatewayUrl, sessionId: String, pinned: Boolean, profile: String? = null): ApiResult<Unit> =
        patch(url, sessionId, SessionPatch(pinned = pinned, profile = profile))

    suspend fun setArchived(url: GatewayUrl, sessionId: String, archived: Boolean, profile: String? = null): ApiResult<Unit> =
        patch(url, sessionId, SessionPatch(archived = archived, profile = profile))

    /** Sets the gateway's read state (`last_read_at`), which every client shares; the chat's lineage follows. */
    suspend fun setUnread(url: GatewayUrl, sessionId: String, unread: Boolean, profile: String? = null,
        stillCurrent: () -> Boolean = { true },
    ): ApiResult<Unit> = patch(url, sessionId, SessionPatch(unread = unread, profile = profile), stillCurrent)

    /**
     * Changes several of a chat's fields in one call; null leaves a field as it is. The gateway sets the title
     * first, so a title another chat has (a 400 saying it is already in use) changes nothing.
     */
    suspend fun update(
        url: GatewayUrl,
        sessionId: String,
        title: String? = null,
        archived: Boolean? = null,
        pinned: Boolean? = null,
        profile: String? = null,
    ): ApiResult<Unit> = patch(url, sessionId, SessionPatch(title = title, archived = archived, pinned = pinned, profile = profile))

    /** `DELETE /api/sessions/{id}`; an already-deleted session also succeeds. */
    suspend fun delete(url: GatewayUrl, sessionId: String, profile: String? = null): ApiResult<Unit> =
        mutate(url, sessionId, profile, gone = ApiResult.Success(Unit)) { identity ->
            client.delete(url.resolve("api/sessions/${sessionId.encodeURLPathPart()}")) {
                profile?.let { parameter("profile", it) }
                identity?.let {
                    parameter("request_id", it.requestId)
                    parameter("expected_revision", it.revision)
                    it.generation?.let { generation -> parameter("expected_generation", generation) }
                }
            }
        }

    // A new title isn't sent again over a race: it could overwrite one another device just gave the chat.
    private suspend fun patch(url: GatewayUrl, sessionId: String, body: SessionPatch, stillCurrent: () -> Boolean = { true }): ApiResult<Unit> =
        mutate(url, sessionId, body.profile, gone = ApiResult.Failed(404, GONE_MESSAGE), retry = body.title == null, stillCurrent = stillCurrent) { identity ->
            client.patch(url.resolve("api/sessions/${sessionId.encodeURLPathPart()}")) {
                contentType(ContentType.Application.Json)
                setBody(
                    body.copy(
                        requestId = identity?.requestId,
                        expectedRevision = identity?.revision,
                        expectedGeneration = identity?.generation,
                    ),
                )
            }
        }

    /**
     * Sends a write to the row [sessionId] the way the gateway takes one: its mutation snapshot is read first, and
     * [send] names it. A row that is gone answers [gone]. A gateway too old to have snapshots (the route is missing,
     * or something in front of it answers with a page rather than JSON) gets the write with no identity. A write
     * that lost a race with another change to the row is read and sent again, once, when [retry]. The gateway's
     * refusal codes are said in words.
     */
    private suspend fun mutate(
        url: GatewayUrl,
        sessionId: String,
        profile: String?,
        gone: ApiResult<Unit>,
        retry: Boolean = true,
        stillCurrent: () -> Boolean = { true },
        send: suspend (MutationIdentity?) -> HttpResponse,
    ): ApiResult<Unit> {
        var result: ApiResult<Unit> = gone
        repeat(if (retry) MUTATION_ATTEMPTS else 1) {
            val snapshot = apiCall {
                client.get(url.resolve("api/sessions/${sessionId.encodeURLPathPart()}/mutation-snapshot")) {
                    profile?.let { parameter("profile", it) }
                }
            }
            val identity = when {
                snapshot.isMissingRoute() -> null
                snapshot !is ApiResult.Success -> return snapshot.map { }.inWords()
                snapshot.value.contentType()?.match(ContentType.Application.Json) != true -> null
                else -> when (val read = snapshot.map { it.body<MutationSnapshot>() }) {
                    is ApiResult.Success -> {
                        if (!read.value.exists) return gone
                        val generation = read.value.generation
                            ?: return ApiResult.Failed(0, "The gateway didn't say which version of the chat it has. Try again.")
                        MutationIdentity(newRequestId(), read.value.revision, generation)
                    }
                    else -> return read.map { }
                }
            }
            // An obsolete automatic read is a successful no-op, including after a retry snapshot.
            if (!stillCurrent()) return ApiResult.Success(Unit)
            result = apiCall { send(identity) }.map { }
            if (identity == null || !result.lostRace()) return result.inWords()
        }
        return result.inWords()
    }

    companion object {
        const val PAGE_SIZE = 50

        /** How many chats a title lookup reads per page; the list endpoint's own maximum. */
        private const val TITLE_SEARCH_PAGE_SIZE = 100

        /** A title lookup stops after this many pages, so a huge or misbehaving list can't hold a search open. */
        private const val TITLE_SEARCH_MAX_PAGES = 50

        /** How many times a write that keeps losing races with other changes to its row is sent. */
        private const val MUTATION_ATTEMPTS = 2
    }
}

/**
 * A 404 for a route the gateway doesn't have: the dashboard's "No such API endpoint", or FastAPI's own "Not Found".
 * Any other 404 (a profile that doesn't exist) is the answer.
 */
private fun ApiResult<*>.isMissingRoute(): Boolean =
    this is ApiResult.Failed && status == 404 && (message == "Not Found" || message.startsWith("No such API endpoint"))

private fun ApiResult<*>.lostRace(): Boolean =
    this is ApiResult.Failed && status == 409 && (message.contains("revision_conflict") || message.contains("stale_generation"))

/** The same failure without its (empty) value type, for a caller that returns another result instead. */
private fun ApiResult<*>.failureOrNull(): ApiResult<Nothing>? = when (this) {
    is ApiResult.Success -> null
    ApiResult.InvalidCredentials -> ApiResult.InvalidCredentials
    ApiResult.SessionExpired -> ApiResult.SessionExpired
    ApiResult.RateLimited -> ApiResult.RateLimited
    is ApiResult.Unavailable -> this
    is ApiResult.Failed -> this
}

/** The gateway's session-write refusal codes, said for the user; other messages (a taken title) pass as they are. */
private fun ApiResult<Unit>.inWords(): ApiResult<Unit> {
    val message = when (this) {
        is ApiResult.Failed -> message
        is ApiResult.Unavailable -> message
        else -> return this
    }
    val words = when (message.substringBefore(':').trim()) {
        "revision_conflict", "stale_generation" -> "The chat changed somewhere else meanwhile. Try again."
        "session_busy" -> "The chat is busy right now. Try again in a moment."
        "not_found" -> GONE_MESSAGE
        "permission_denied", "profile_mismatch" -> "The gateway didn't allow this change to the chat."
        "client_upgrade_required", "mutation_identity_required" -> "The gateway refused the change. Update Kyllene and try again."
        "owner_unreachable", "runtime_draining", "storage_unavailable" -> "The gateway can't change the chat right now. Try again in a moment."
        else -> return this
    }
    // As a Failed, so the words aren't put after "Can't reach the gateway": it was reached, and refused.
    return ApiResult.Failed((this as? ApiResult.Failed)?.status ?: 503, words)
}

private const val GONE_MESSAGE = "This chat no longer exists."

@OptIn(ExperimentalUuidApi::class)
private fun newRequestId(): String = Uuid.random().toString()

private fun String.stripMatchMarkers(): String = replace(">>>", "").replace("<<<", "")
