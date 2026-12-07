package dev.hermeskotlin.core.projects

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.JsonRpcClient
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.sessions.SessionSummary
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * A project as Desktop's sidebar groups chats: one the user made ([isAuto] false), a git root or folder the
 * gateway found chats in ([isAuto]), or Home ([isNoProject]) for chats with no folder. [path] is the folder a
 * new chat in the project starts in; Home has none.
 */
data class Project(
    val id: String,
    val label: String,
    val path: String?,
    val sessionCount: Int,
    val isAuto: Boolean = false,
    val isNoProject: Boolean = false,
    /** The chats the project holds in the gateway's window (`sessionIds`), by stored id. */
    val sessionIds: Set<String> = emptySet(),
) {
    /** A stored project (`projects.db`), which can be renamed and deleted; the others are only groupings. */
    val isUserMade: Boolean get() = !isAuto && !isNoProject
}

/** One folder's subfolders on the gateway; [more] when the gateway's page was full, so some may be missing. */
data class FolderListing(val folders: List<String>, val more: Boolean = false)

/**
 * The project [sessionId] is in: the tree's own membership (including earlier [lineageIds] of a compressed chat), or
 * else the folder the chat works in. Null when neither says (a chat older than the tree's window, in a folder no
 * project groups).
 */
fun List<Project>.projectOf(sessionId: String, cwd: String?, lineageIds: List<String>? = null): Project? =
    firstOrNull { sessionId in it.sessionIds }
        ?: lineageIds?.firstNotNullOfOrNull { id -> firstOrNull { id in it.sessionIds } }
        ?: firstOrNull { cwd != null && it.path != null && sameProjectPath(it.path, cwd) }

/** The project [session] is in, checking its id, compression lineage, and working folder. */
fun List<Project>.projectOf(session: SessionSummary): Project? = projectOf(session.id, session.cwd, session.lineageIds)

/**
 * Where a chat can be moved to: the projects with a folder, other than the one it is in already. Home has no folder to
 * move into, and a project the chat is in is no move.
 */
fun List<Project>.moveTargetsFor(sessionId: String, cwd: String?, lineageIds: List<String>? = null): List<Project> {
    val current = projectOf(sessionId, cwd, lineageIds)
    return filter { !it.isNoProject && it.path != null && it.id != current?.id }
}

/** Where [session] can be moved to: every folder-backed project other than its current one and Home. */
fun List<Project>.moveTargetsFor(session: SessionSummary): List<Project> =
    moveTargetsFor(session.id, session.cwd, session.lineageIds)

private fun sameProjectPath(a: String, b: String): Boolean {
    fun norm(path: String) = path.trimEnd('/', '\\').ifEmpty { path.take(1) }
    return norm(a) == norm(b)
}

/** A file or folder ([dir]) on the gateway's machine, by its [name] in the folder listed. */
data class PathEntry(val name: String, val dir: Boolean)

/**
 * One folder's files and folders on the gateway, folders first. [more] when a folder holds so much that even
 * asking a page per first letter ran past `complete.path`'s cap, so some entries may be missing.
 */
data class FolderContents(val entries: List<PathEntry> = emptyList(), val more: Boolean = false)

/**
 * The gateway's projects (`projects.*`, tui_gateway/methods_config.py and methods_projects.py), per profile.
 * Chats belong to a project by their working folder (`cwd`, `git_repo_root`); there is no event for a change,
 * so callers ask again when the list refreshes.
 */
class ProjectsApi(private val connection: GatewayConnection) {

    /**
     * `projects.tree`: every project that has chats or that the user made, the busiest first, Home last. Projects the gateway only
     * discovered on disk, or that only old, cron or helper sessions used, are left out: their chip would
     * open an empty list.
     */
    suspend fun projects(profile: String?): List<Project> {
        val reply = client().request(
            "projects.tree",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("session_limit", SESSION_LIMIT)
            },
        ) as? JsonObject
        return parseProjects(reply?.get("projects"))
    }

    /** `projects.project_sessions`: the chats in project [id], newest first. */
    suspend fun sessions(profile: String?, id: String): List<SessionSummary> {
        val reply = client().request(
            "projects.project_sessions",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("project_id", id)
                // The same window as the tree, so a chip's count matches what it opens.
                put("session_limit", SESSION_LIMIT)
            },
        ) as? JsonObject
        return parseProjectSessions(reply?.get("project"))
    }

    /**
     * `projects.create`: a project named [name] over [folder] (its primary path; none for a project that only
     * groups chats later). The gateway refuses a folder another project already has, with a message saying so.
     * Answers the new project's id, or null when the reply leaves it out.
     */
    suspend fun create(profile: String?, name: String, folder: String?): String? {
        val reply = client().request(
            "projects.create",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("name", name.trim())
                folder?.trim()?.takeIf { it.isNotEmpty() }?.let { put("folders", JsonArray(listOf(JsonPrimitive(it)))) }
            },
        ) as? JsonObject
        return (reply?.get("project") as? JsonObject)?.text("id")
    }

    /** `projects.update`: renames project [id]. */
    suspend fun rename(profile: String?, id: String, name: String) {
        client().request(
            "projects.update",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("id", id)
                put("name", name.trim())
            },
        )
    }

    /** `projects.delete`: forgets project [id] and its folders. Its chats stay, and group by their folder again. */
    suspend fun delete(profile: String?, id: String) {
        client().request(
            "projects.delete",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("id", id)
            },
        )
    }

    /**
     * Re-homes the stored chat [sessionKey] to [cwd], replacing its git branch and root with that folder's, which is
     * how a chat changes project (the projects group chats by where they work).
     *
     * On a session-authority gateway (`hermes gateway run`, v0.22.1+), `session.workspace.move` is blocked from legacy
     * fallback (`tui_gateway/ws_legacy_fallback.py`), so this resumes the chat without history to resolve its owner
     * and fences, sends a fenced `session.mutate` (`operation: "workspace"`, retrying once on stale fences), and
     * detaches if this call was the one that attached it. A chat whose turn is running is refused with
     * [RpcException.reason] `session_busy`, and moves once it stops. Legacy `hermes dashboard` keeps
     * `session.workspace.move`.
     */
    suspend fun moveSession(profile: String?, sessionKey: String, cwd: String) {
        val rpc = client()
        if (!rpc.sessionAuthority) {
            rpc.request(
                "session.workspace.move",
                buildJsonObject {
                    profile?.let { put("profile", it) }
                    put("session_key", sessionKey)
                    put("cwd", cwd)
                },
            )
            return
        }
        val alreadySubscribed = rpc.subscribedSessions()
        val resumed = rpc.request(
            "session.resume",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("session_id", sessionKey)
                put("defer_history", true)
                put("omit_messages", true)
            },
        ) as? JsonObject ?: throw RpcException(0, "Empty session.resume reply")
        val runtimeId = resumed.text("session_id") ?: sessionKey
        val subscriptionId = resumed.text("subscription_id")
        val attachedHere = runtimeId !in alreadySubscribed && subscriptionId != null
        try {
            mutateWorkspace(
                rpc = rpc,
                profile = profile,
                runtimeId = runtimeId,
                cwd = cwd,
                revision = resumed.number("revision") ?: 0L,
                generation = resumed.number("execution_generation") ?: 0L,
            )
        } finally {
            if (attachedHere) {
                withContext(NonCancellable) {
                    runCatching {
                        rpc.request(
                            "session.detach",
                            buildJsonObject {
                                profile?.let { put("profile", it) }
                                put("session_id", runtimeId)
                                put("subscription_id", subscriptionId)
                            },
                        )
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun mutateWorkspace(
        rpc: JsonRpcClient,
        profile: String?,
        runtimeId: String,
        cwd: String,
        revision: Long,
        generation: Long,
    ) {
        suspend fun send(expectedRevision: Long, expectedGeneration: Long) {
            rpc.request(
                "session.mutate",
                buildJsonObject {
                    profile?.let { put("profile", it) }
                    put("session_id", runtimeId)
                    put("request_id", Uuid.random().toString())
                    put("expected_revision", expectedRevision)
                    put("expected_generation", expectedGeneration)
                    put("operation", "workspace")
                    putJsonObject("payload") { put("cwd", cwd) }
                },
            )
        }
        try {
            send(revision, generation)
        } catch (e: RpcException) {
            if (e.reason !in FENCE_REFUSALS) throw e
            val freshRevision = e.data?.number("revision")
            val freshGeneration = e.data?.number("execution_generation")
            if (freshRevision == null || freshGeneration == null) throw e
            send(freshRevision, freshGeneration)
        }
    }

    /**
     * `complete.path`, as a folder picker: the folders in [dir] on the gateway's machine (`~/`, or a path ending
     * in `/`) whose names start with [prefix]. The gateway lists only the first [FOLDER_PAGE] entries, files and
     * folders mixed, dot-files first. So a full page with no [prefix] is asked again once per first character, a
     * few at a time, and the pages put together; with a [prefix], a full page is left for a longer one to narrow.
     */
    suspend fun folders(profile: String?, dir: String, prefix: String = ""): FolderListing {
        val first = folderPage(profile, dir, prefix)
        if (!first.more || prefix.isNotEmpty()) return first
        val gate = Semaphore(FOLDER_ASKS_AT_ONCE)
        val pages = coroutineScope {
            NAME_STARTS.map { c ->
                async {
                    gate.withPermit {
                        // One letter's page failing leaves the rest to show.
                        try {
                            folderPage(profile, dir, c.toString())
                        } catch (e: RpcException) {
                            FolderListing(emptyList())
                        }
                    }
                }
            }.awaitAll()
        }
        // Names starting with anything else (`@`, a space, a letter with an accent) weren't asked for.
        return FolderListing((first.folders + pages.flatMap { it.folders }).distinct().sortedBy { it.lowercase() }, more = true)
    }

    private suspend fun folderPage(profile: String?, dir: String, prefix: String): FolderListing {
        val reply = client().request(
            "complete.path",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("word", dir + prefix)
            },
        ) as? JsonObject
        return parseFolders(reply?.get("items"))
    }

    /**
     * A folder on the gateway as a file browser: every file and folder in [dir] (an absolute path, or `~/…`).
     * `complete.path` lists at most [FOLDER_PAGE] entries, dot-files first, so a full page is asked again once
     * per first character, a few at a time, and the pages put together. [FolderContents.more] says a page still
     * filled up that way, so some entries may be missing.
     */
    suspend fun browse(profile: String?, dir: String): FolderContents {
        val folder = dir.trimEnd('/').ifEmpty { "/" }
        val first = browsePage(profile, folder + "/")
        if (!first.more) return first
        val gate = Semaphore(FOLDER_ASKS_AT_ONCE)
        val pages = coroutineScope {
            (BROWSE_STARTS).map { c ->
                async {
                    gate.withPermit {
                        // One letter's page failing leaves the rest to show.
                        try {
                            browsePage(profile, folder + "/" + c)
                        } catch (e: RpcException) {
                            FolderContents()
                        }
                    }
                }
            }.awaitAll()
        }
        // Names starting with anything else (`@`, a space) weren't asked for; the summary says so.
        val merged = (first.entries + pages.flatMap { it.entries })
            .distinctBy { it.name }
            .sortedWith(compareBy<PathEntry> { !it.dir }.thenBy { it.name.lowercase() })
        return FolderContents(merged, more = true)
    }

    private suspend fun browsePage(profile: String?, word: String): FolderContents {
        val reply = client().request(
            "complete.path",
            buildJsonObject {
                profile?.let { put("profile", it) }
                // A trailing slash asks for the folder itself, every entry in it.
                put("word", word)
            },
        ) as? JsonObject
        val items = reply?.get("items")
        val entries = parsePaths(items)
        val count = (items as? JsonArray)?.size ?: 0
        return FolderContents(entries, more = count >= FOLDER_PAGE)
    }

    /**
     * `complete.path` for an `@file:` or `@folder:` reference being typed: the entries of the folder [word] is in
     * (relative to where the gateway's agent works, or `~/`, or absolute) whose names start with its last part.
     * An empty [word] asks for `./`: the gateway lists nothing for an empty one.
     */
    suspend fun completePath(profile: String?, word: String): List<PathEntry> {
        val reply = client().request(
            "complete.path",
            buildJsonObject {
                profile?.let { put("profile", it) }
                put("word", word.ifEmpty { "./" })
            },
        ) as? JsonObject
        return parsePaths(reply?.get("items"))
    }

    private fun client(): JsonRpcClient = (connection.state.value as? ConnectionState.Connected)?.client
        ?: throw RpcException(0, "Not connected to the gateway.")

    companion object {
        /** The id of Home, the bucket for chats with no project folder. */
        const val NO_PROJECT_ID = "__no_project__"

        /** How many entries `complete.path` lists at most. */
        const val FOLDER_PAGE = 30

        /** What a folder name usually starts with; the gateway matches without case, so lowercase is enough. */
        private const val NAME_STARTS = "abcdefghijklmnopqrstuvwxyz0123456789_-"

        /** The same for a folder's files, dot-files included: a browser shows `.gitignore` as well as `README.md`. */
        private val BROWSE_STARTS = NAME_STARTS + "."

        /** How many of those pages are asked for together; each is a directory read (a shell on a remote backend). */
        private const val FOLDER_ASKS_AT_ONCE = 4

        /** `complete.path` items: the folders by name (`display`, without its `/`), files left out. */
        internal fun parseFolders(element: JsonElement?): FolderListing {
            val items = (element as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            val folders = items
                .filter { it.text("meta") == "dir" }
                .mapNotNull { it.text("display")?.removeSuffix("/")?.takeIf { name -> name.isNotEmpty() } }
            return FolderListing(folders, more = items.size >= FOLDER_PAGE)
        }

        /** `complete.path` items as names in their folder (`display`), folders marked by `meta`. */
        internal fun parsePaths(element: JsonElement?): List<PathEntry> =
            (element as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { item ->
                val dir = item.text("meta") == "dir"
                val name = item.text("display")?.removeSuffix("/")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                PathEntry(name, dir)
            }

        /** The newest sessions the gateway groups; it reads 2000 by default, which is a lot for a phone to ask often. */
        const val SESSION_LIMIT = 500

        internal fun parseProjects(element: JsonElement?): List<Project> =
            (element as? JsonArray).orEmpty().mapNotNull { node ->
                val o = node as? JsonObject ?: return@mapNotNull null
                val id = o.text("id") ?: return@mapNotNull null
                // `sessionIds` are the chats the project really holds in the window; a discovered repo's
                // `sessionCount` counts all history (cron runs, helpers, years back) and opens on nothing.
                val ids = (o["sessionIds"] as? JsonArray)?.mapNotNullTo(LinkedHashSet()) {
                    (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull?.takeIf { s -> s.isNotBlank() }
                }
                Project(
                    id = id,
                    label = o.text("label") ?: id,
                    path = o.text("path"),
                    sessionCount = ids?.size ?: (o["sessionCount"] as? JsonPrimitive)?.intOrNull ?: 0,
                    // Every node says `isAuto`; one that doesn't is taken as found, not made, so it never
                    // shows empty or offers Rename and Delete.
                    isAuto = (o["isAuto"] as? JsonPrimitive)?.booleanOrNull != false,
                    isNoProject = (o["isNoProject"] as? JsonPrimitive)?.booleanOrNull == true || id == NO_PROJECT_ID,
                    sessionIds = ids.orEmpty(),
                )
            }
                // A project the user made shows with no chats yet, as on Desktop: it was made to start chats in.
                .filter { it.sessionCount > 0 || it.isUserMade }
                .sortedWith(compareBy<Project> { it.isNoProject }.thenByDescending { it.sessionCount })

        /** Every lane's rows of a hydrated project node, once each, newest first. */
        internal fun parseProjectSessions(element: JsonElement?): List<SessionSummary> {
            val project = element as? JsonObject ?: return emptyList()
            val rows = (project["repos"] as? JsonArray).orEmpty()
                .flatMap { repo -> ((repo as? JsonObject)?.get("groups") as? JsonArray).orEmpty() }
                .flatMap { lane -> ((lane as? JsonObject)?.get("sessions") as? JsonArray).orEmpty() }
                .mapNotNull { row -> runCatching { HermesJson.decodeFromJsonElement(SessionSummary.serializer(), row) }.getOrNull() }
            return rows.distinctBy { it.id }.sortedByDescending { it.activityAt ?: 0.0 }
        }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

        private fun JsonObject.number(key: String): Long? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

        private val FENCE_REFUSALS = setOf("revision_conflict", "stale_generation")
    }
}
