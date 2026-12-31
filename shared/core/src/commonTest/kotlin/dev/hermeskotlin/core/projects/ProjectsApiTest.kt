package dev.hermeskotlin.core.projects

import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.RpcException
import dev.hermeskotlin.core.rpc.json
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectsApiTest {

    // Shaped like project_tree._project_node in hermes-agent v2026.9.24.
    private val tree = HermesJson.parseToJsonElement(
        """[
          {"id":"__no_project__","label":"Home","path":null,"isAuto":false,"isNoProject":true,"sessionCount":7,"repos":[]},
          {"id":"p1","label":"herald","path":"/srv/herald","color":"blue","isAuto":false,"isNoProject":false,"sessionCount":3,"repos":[]},
          {"id":"/srv/scratch","label":"scratch","path":"/srv/scratch","isAuto":true,"isNoProject":false,"sessionCount":12,"repos":[]},
          {"id":"/srv/empty","label":"empty","path":"/srv/empty","isAuto":true,"sessionCount":0,"repos":[]},
          {"id":"/srv/cron-only","label":"cron-only","path":"/srv/cron-only","isAuto":true,"sessionCount":14,"sessionIds":[],"repos":[]},
          {"id":"/srv/real","label":"real","path":"/srv/real","isAuto":true,"sessionCount":40,"sessionIds":["x","y"],"repos":[]},
          {"label":"no id"}
        ]""",
    )

    @Test
    fun aChatsProjectIsItsMembershipElseItsFolderAndAMoveSkipsIt() {
        val projects = ProjectsApi.parseProjects(tree)
        // Held by the tree's own window...
        assertEquals("/srv/real", projects.projectOf("x", cwd = null)?.id)
        // ...or, for a chat the window doesn't reach, by the folder it works in.
        assertEquals("p1", projects.projectOf("unknown", cwd = "/srv/herald")?.id)
        assertNull(projects.projectOf("unknown", cwd = "/nowhere"))

        // Where it can go: every project with a folder, but not the one it is in, and never Home.
        val targets = projects.moveTargetsFor("x", cwd = "/srv/real")
        assertEquals(listOf("/srv/scratch", "p1"), targets.map { it.id })
        assertTrue(targets.none { it.isNoProject })

        // Trailing slashes still match the chat's current project.
        assertEquals("p1", projects.projectOf("unknown", cwd = "/srv/herald/")?.id)
        assertTrue(projects.moveTargetsFor("unknown", cwd = "/srv/herald/").none { it.id == "p1" })

        // A compressed chat whose tip id is newer than the tree snapshot still matches via lineageIds.
        val compressed = dev.hermeskotlin.core.sessions.SessionSummary(
            id = "x-tip",
            cwd = "/srv/real/subdir",
            lineageIds = listOf("x", "x-tip"),
        )
        assertEquals("/srv/real", projects.projectOf(compressed)?.id)
        assertEquals(listOf("/srv/scratch", "p1"), projects.moveTargetsFor(compressed).map { it.id })
    }

    @Test
    fun movingAChatSendsItsNewFolderToTheGateway() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = { call ->
            when (call.method) {
                "session.workspace.move" -> """{"cwd":"/srv/site","branch":"main","git_repo_root":"/srv/site"}"""
                else -> """{}"""
            }
        }
        val api = ProjectsApi(fake.start(), fake.client)

        api.moveSession("work", "s1", "/srv/site")

        val move = fake.sent("session.workspace.move").single().params
        assertEquals("s1", move["session_key"]?.jsonPrimitive?.content)
        assertEquals("/srv/site", move["cwd"]?.jsonPrimitive?.content)
        assertEquals("work", move["profile"]?.jsonPrimitive?.content)
    }

    @Test
    fun movingAChatOnSessionAuthorityUsesFencedMutateAndDetaches() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
        fake.answer = { call ->
            when (call.method) {
                "session.resume" -> """{"session_id":"owner1","stored_session_id":"owner1","subscription_id":"sub-1","revision":4,"execution_generation":2}"""
                "session.mutate" -> """{"session_id":"owner1","operation":"workspace","revision":5,"cwd":"/srv/site"}"""
                "session.detach" -> """{"session_id":"owner1","subscription_id":"sub-1","detached":true}"""
                else -> call.error(-32601, "unknown method: ${call.method}", reason = "unknown_method")
            }
        }
        val api = ProjectsApi(fake.start(), fake.client)

        api.moveSession("work", "seg2", "/srv/site")

        assertTrue(fake.sent("session.workspace.move").isEmpty())
        val resume = fake.sent("session.resume").single().params
        assertEquals("seg2", resume["session_id"]?.jsonPrimitive?.content)
        assertEquals("true", resume["omit_messages"]?.jsonPrimitive?.content)
        assertEquals("true", resume["defer_history"]?.jsonPrimitive?.content)
        assertEquals("work", resume["profile"]?.jsonPrimitive?.content)

        val mutate = fake.sent("session.mutate").single().params
        assertEquals("owner1", mutate["session_id"]?.jsonPrimitive?.content)
        assertEquals("workspace", mutate["operation"]?.jsonPrimitive?.content)
        assertEquals("4", mutate["expected_revision"]?.jsonPrimitive?.content)
        assertEquals("2", mutate["expected_generation"]?.jsonPrimitive?.content)
        assertEquals("/srv/site", mutate["payload"]?.jsonObject?.get("cwd")?.jsonPrimitive?.content)
        assertEquals("work", mutate["profile"]?.jsonPrimitive?.content)
        assertTrue(!mutate["request_id"]?.jsonPrimitive?.content.isNullOrBlank())

        val detach = fake.sent("session.detach").single().params
        assertEquals("owner1", detach["session_id"]?.jsonPrimitive?.content)
        assertEquals("sub-1", detach["subscription_id"]?.jsonPrimitive?.content)
        assertEquals("work", detach["profile"]?.jsonPrimitive?.content)
    }

    @Test
    fun movingAChatOnSessionAuthorityRetriesOnceOnStaleFence() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
        var attempts = 0
        fake.answer = { call ->
            when (call.method) {
                "session.resume" -> """{"session_id":"s1","stored_session_id":"s1","subscription_id":"sub-1","revision":4,"execution_generation":2}"""
                "session.mutate" -> if (++attempts == 1) {
                    """{"jsonrpc":"2.0","id":${call.id},"error":{"code":4001,"message":"revision_conflict","data":{"reason":"revision_conflict","revision":5,"execution_generation":3}}}"""
                } else {
                    """{"session_id":"s1","operation":"workspace","revision":6,"cwd":"/srv/site"}"""
                }
                "session.detach" -> """{"session_id":"s1","subscription_id":"sub-1","detached":true}"""
                else -> """{}"""
            }
        }
        val api = ProjectsApi(fake.start(), fake.client)

        api.moveSession(null, "s1", "/srv/site")

        val calls = fake.sent("session.mutate").map { it.params }
        assertEquals(2, calls.size)
        assertEquals("4", calls[0]["expected_revision"]?.jsonPrimitive?.content)
        assertEquals("5", calls[1]["expected_revision"]?.jsonPrimitive?.content)
        assertEquals("3", calls[1]["expected_generation"]?.jsonPrimitive?.content)
        assertTrue(calls[0]["request_id"] != calls[1]["request_id"])
        assertEquals(1, fake.sent("session.detach").size)
    }

    @Test
    fun movingAnAlreadyAttachedChatOnSessionAuthorityDoesNotDetachIt() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
        fake.answer = { call ->
            when (call.method) {
                "session.resume" -> """{"session_id":"s1","stored_session_id":"s1","subscription_id":"sub-live","revision":4,"execution_generation":2}"""
                "session.mutate" -> """{"session_id":"s1","operation":"workspace","revision":5,"cwd":"/srv/site"}"""
                else -> """{}"""
            }
        }
        val connection = fake.start()
        val client = (connection.state.value as dev.hermeskotlin.core.connection.ConnectionState.Connected).client
        client.request(
            "session.resume",
            kotlinx.serialization.json.buildJsonObject {
                put("session_id", kotlinx.serialization.json.JsonPrimitive("s1"))
            },
        )
        val api = ProjectsApi(connection, fake.client)

        api.moveSession(null, "s1", "/srv/site")

        assertEquals(1, fake.sent("session.mutate").size)
        assertTrue(fake.sent("session.detach").isEmpty())
    }

    @Test
    fun movingARunningChatOnSessionAuthoritySurfacesSessionBusyAndDetaches() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
        fake.answer = { call ->
            when (call.method) {
                "session.resume" -> """{"session_id":"s1","stored_session_id":"s1","subscription_id":"sub-1","revision":4,"execution_generation":2}"""
                "session.mutate" -> call.error(4001, "session_busy", reason = "session_busy")
                "session.detach" -> """{"session_id":"s1","subscription_id":"sub-1","detached":true}"""
                else -> """{}"""
            }
        }
        val api = ProjectsApi(fake.start(), fake.client)

        val e = assertFailsWith<RpcException> { api.moveSession(null, "s1", "/srv/site") }

        assertEquals("session_busy", e.reason)
        assertEquals(1, fake.sent("session.detach").size)
    }

    @Test
    fun projectsWithChatsComeBusiestFirstAndHomeLast() {
        val projects = ProjectsApi.parseProjects(tree)
        // A discovered repo counts all history; only the chats it holds (sessionIds) make a chip and its count.
        assertEquals(listOf("/srv/scratch", "p1", "/srv/real", "__no_project__"), projects.map { it.id })
        assertEquals(2, projects.first { it.id == "/srv/real" }.sessionCount)
        val home = projects.last()
        assertTrue(home.isNoProject)
        assertEquals(null, home.path)
        assertEquals("/srv/herald", projects[1].path)
        assertTrue(projects.first().isAuto)
    }

    @Test
    fun aProjectsChatsAreEveryLanesRowsOnceNewestFirst() {
        val project = HermesJson.parseToJsonElement(
            """{"id":"p1","label":"herald","repos":[
                {"id":"r1","groups":[
                  {"id":"main","sessions":[{"id":"a","title":"Old","last_active":100,"cwd":"/srv/herald"},{"id":"b","title":"New","last_active":300}]},
                  {"id":"wt","sessions":[{"id":"c","started_at":200},{"id":"a","title":"Old","last_active":100}]}
                ]},
                {"id":"r2","groups":[{"id":"x","sessions":[{"title":"no id"}]}]}
            ]}""",
        )
        assertEquals(listOf("b", "c", "a"), ProjectsApi.parseProjectSessions(project).map { it.id })
        assertEquals(emptyList(), ProjectsApi.parseProjectSessions(null))
    }

    @Test
    fun aProjectTheUserMadeShowsBeforeItHasChats() {
        val projects = ProjectsApi.parseProjects(
            HermesJson.parseToJsonElement(
                """[
                  {"id":"p_new","label":"Fresh","path":"/srv/fresh","isAuto":false,"isNoProject":false,"sessionCount":0,"sessionIds":[]},
                  {"id":"/srv/auto","label":"auto","path":"/srv/auto","isAuto":true,"sessionCount":0,"sessionIds":[]},
                  {"id":"/srv/unsaid","label":"unsaid","path":"/srv/unsaid","sessionCount":0,"sessionIds":[]},
                  {"id":"/srv/busy","label":"busy","path":"/srv/busy","sessionIds":["a"]},
                  {"id":"__no_project__","label":"Home","isNoProject":true,"sessionCount":0}
                ]""",
            ),
        )
        // A node that doesn't say `isAuto` is taken as found: no empty chip, no Rename or Delete.
        assertEquals(listOf("busy", "Fresh"), projects.map { it.label })
        assertEquals(listOf(false, true), projects.map { it.isUserMade })
    }

    @Test
    fun createRenameAndDeleteSendDesktopsCalls() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = { call ->
            when (call.method) {
                "projects.delete" -> """{"projects":[],"active_id":null}"""
                "projects.create" -> """{"project":{"id":"p_herald","name":"Herald","folders":[]}}"""
                else -> """{"project":null}"""
            }
        }
        val api = ProjectsApi(fake.start(), fake.client)

        assertEquals("p_herald", api.create("work", "  Herald  ", " /srv/herald "))
        val create = fake.sent("projects.create").single().params
        assertEquals("Herald", create["name"]?.jsonPrimitive?.content)
        assertEquals("work", create["profile"]?.jsonPrimitive?.content)
        assertEquals(listOf("/srv/herald"), create["folders"]?.jsonArray?.map { it.jsonPrimitive.content })

        api.create(null, "No folder", "  ")
        val bare = fake.sent("projects.create").last().params
        assertFalse("folders" in bare)
        assertNull(bare["profile"])

        api.rename(null, "p1", "Renamed ")
        val update = fake.sent("projects.update").single().params
        assertEquals("p1", update["id"]?.jsonPrimitive?.content)
        assertEquals("Renamed", update["name"]?.jsonPrimitive?.content)

        api.delete(null, "p1")
        assertEquals("p1", fake.sent("projects.delete").single().params["id"]?.jsonPrimitive?.content)
    }

    @Test
    fun aRefusedFolderComesBackAsTheGatewaysMessage() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = { call -> call.error(5063, "folder already belongs to project 'herald'") }
        val api = ProjectsApi(fake.start(), fake.client)
        val e = assertFailsWith<RpcException> { api.create(null, "Dup", "/srv/herald") }
        assertTrue(e.message.orEmpty().contains("already belongs"))
    }

    @Test
    fun foldersListsDirectoriesOnSessionAuthorityViaFilesApi() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
        fake.answer = { call ->
            when (call.method) {
                "complete.path" -> """{"items":[]}"""
                else -> """{}"""
            }
        }
        val askedQueries = mutableListOf<String>()
        fake.http = { request ->
            assertEquals("/api/files", request.url.encodedPath)
            assertNull(request.url.parameters["profile"])
            askedQueries += request.url.encodedQuery
            json(
                """{"path":"/home/tester","parent":"/home","entries":[
                  {"name":"notes.txt","path":"/home/tester/notes.txt","is_directory":false,"size":12},
                  {"name":"Site","path":"/home/tester/Site","is_directory":true,"size":null},
                  {"name":"projects/","path":"/home/tester/projects","is_directory":true,"size":null},
                  {"name":".config","path":"/home/tester/.config","is_directory":true,"size":null},
                  {"name":"app","path":"/home/tester/app","is_directory":true,"size":null}
                ]}""",
            )
        }
        val api = ProjectsApi(fake.start(), fake.client)

        assertEquals(FolderListing(listOf(".config", "app", "projects", "Site"), more = false), api.folders("work", "~/"))
        assertEquals(listOf("path=~%2F"), askedQueries)
        assertTrue(fake.sent("complete.path").isEmpty())
    }

    @Test
    fun foldersListsDirectoriesOnLegacyGatewayViaFilesApi() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":false}}}""" }
        fake.http = { request ->
            assertEquals("/api/files", request.url.encodedPath)
            assertEquals("/", request.url.parameters["path"])
            json(
                """{"path":"/","parent":null,"entries":[
                  {"name":"init","is_directory":false},
                  {"name":"usr","is_directory":true},
                  {"name":"bin","path":"/usr/bin","is_directory":true}
                ]}""",
            )
        }
        val api = ProjectsApi(fake.start(), fake.client)

        assertEquals(FolderListing(listOf("bin", "usr"), more = false), api.folders(null, "/"))
        assertTrue(fake.sent("complete.path").isEmpty())
    }

    @Test
    fun foldersEncodesPathsAndSubpathsAndOmitsBlankPath() = runTest {
        val fake = FakeGateway(backgroundScope)
        val requests = mutableListOf<Pair<String, String?>>()
        fake.http = { request ->
            when (request.url.encodedPath) {
                "/hermes/api/auth/ws-ticket" -> json("""{"ticket":"T","ttl_seconds":30}""")
                "/hermes/api/files" -> {
                    requests += request.url.encodedPath to request.url.parameters["path"]
                    json("""{"path":"/srv","entries":[{"name":"sub","is_directory":true}]}""")
                }
                else -> error("unexpected ${request.url}")
            }
        }
        fake.connection.start(GatewayUrl.parse("https://hermes.example.ts.net/hermes/"))
        fake.connection.state.first { it is ConnectionState.Connected }
        val api = ProjectsApi(fake.connection, fake.client)

        assertEquals(FolderListing(listOf("sub")), api.folders(null, "/srv/my projects/a&b#1?x=%20/"))
        assertEquals(FolderListing(listOf("sub")), api.folders(null, "   "))
        assertEquals(
            listOf(
                "/hermes/api/files" to "/srv/my projects/a&b#1?x=%20/",
                "/hermes/api/files" to null,
            ),
            requests,
        )
    }

    @Test
    fun foldersFiltersByPrefixCaseInsensitivelyAndDeduplicates() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.http = {
            json(
                """{"path":"/home/tester","entries":[
                  {"name":".cache","is_directory":true},
                  {"name":".Config","is_directory":true},
                  {"name":"Projects","is_directory":true},
                  {"name":"projects","is_directory":true},
                  {"name":"projects/","is_directory":true},
                  {"name":"private","is_directory":true},
                  {"name":"src","is_directory":true}
                ]}""",
            )
        }
        val api = ProjectsApi(fake.start(), fake.client)

        assertEquals(FolderListing(listOf("private", "Projects", "projects")), api.folders("work", "~/", "pr"))
        assertEquals(FolderListing(listOf(".cache", ".Config")), api.folders(null, "~/", ".c"))
    }

    @Test
    fun foldersReturnsEmptyListingForEmptyDirectory() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.http = { json("""{"path":"/tmp/empty","entries":[]}""") }
        val api = ProjectsApi(fake.start(), fake.client)

        assertEquals(FolderListing(emptyList(), more = false), api.folders(null, "/tmp/empty/"))
    }

    @Test
    fun foldersSurfacesHttpErrorsAsRpcException() = runTest {
        val cases = listOf(
            HttpStatusCode.NotFound to """{"detail":"Path not found"}""",
            HttpStatusCode.BadRequest to """{"detail":"Path is not a directory"}""",
            HttpStatusCode.Forbidden to """{"detail":"Path outside managed files root"}""",
            HttpStatusCode.Unauthorized to """{"detail":"Unauthorized"}""",
            HttpStatusCode.InternalServerError to """{"detail":"Could not read directory"}""",
        )
        for ((status, body) in cases) {
            val fake = FakeGateway(backgroundScope)
            fake.http = { json(body, status) }
            val api = ProjectsApi(fake.start(), fake.client)

            val e = assertFailsWith<RpcException>("expected failure for $status") { api.folders(null, "/srv/") }
            assertTrue(!e.message.isNullOrBlank(), "expected non-blank message for $status")
            if (status.value in 400..499 && status != HttpStatusCode.Unauthorized) {
                assertEquals(status.value, e.code)
            }
        }
    }

    @Test
    fun foldersRejectsNonJsonAndMissingEntriesProxyResponses() = runTest {
        val badResponses: List<Pair<String, String>> = listOf(
            "text/html" to "<html><body>Sign in</body></html>",
            "application/json" to "{not-json",
            "application/json" to "{}",
            "application/json" to """{"entries":null}""",
            "application/json" to """{"status":"ok"}""",
        )
        for ((contentType, body) in badResponses) {
            val fake = FakeGateway(backgroundScope)
            fake.http = {
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, contentType))
            }
            val api = ProjectsApi(fake.start(), fake.client)

            val e = assertFailsWith<RpcException>("expected failure for $contentType $body") { api.folders(null, "~/") }
            assertTrue(e.message.orEmpty().contains("/api/files"), "expected /api/files hint, got: ${e.message}")
        }
    }

    @Test
    fun aPathBeingTypedGoesOnlyToItsChatsGateway() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = { """{"items":[{"text":"@file:notes.md","display":"notes.md"}]}""" }
        val api = ProjectsApi(fake.start(), fake.client)

        assertFailsWith<RpcException> { api.completePath(GatewayUrl.parse("https://other.example"), "work", "no") }
        assertTrue(fake.sent("complete.path").isEmpty())
        assertEquals(1, api.completePath(FakeGateway.URL, "work", "no").size)
    }

    private val JsonObject.params get() = getValue("params").jsonObject
}
