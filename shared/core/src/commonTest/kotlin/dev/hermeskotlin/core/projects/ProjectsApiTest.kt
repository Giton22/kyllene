package dev.hermeskotlin.core.projects

import dev.hermeskotlin.core.network.HermesJson
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.RpcException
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
        val api = ProjectsApi(fake.start())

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
        val api = ProjectsApi(fake.start())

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
        val api = ProjectsApi(fake.start())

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
        val api = ProjectsApi(connection)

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
        val api = ProjectsApi(fake.start())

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
        val api = ProjectsApi(fake.start())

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
        val api = ProjectsApi(fake.start())
        val e = assertFailsWith<RpcException> { api.create(null, "Dup", "/srv/herald") }
        assertTrue(e.message.orEmpty().contains("already belongs"))
    }

    @Test
    fun foldersAreTheDirectoriesCompletePathLists() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = {
            """{"items":[
              {"text":"~/notes.txt","display":"notes.txt","meta":""},
              {"text":"~/projects/","display":"projects/","meta":"dir"},
              {"text":"~/src/","display":"src/","meta":"dir"}
            ]}""".replace("\n", "")
        }
        val api = ProjectsApi(fake.start())

        assertEquals(FolderListing(listOf("projects", "src")), api.folders("work", "~/", "pr"))
        val sent = fake.sent("complete.path").single().params
        assertEquals("~/pr", sent["word"]?.jsonPrimitive?.content)
        assertEquals("work", sent["profile"]?.jsonPrimitive?.content)
    }

    @Test
    fun aFullPageIsAskedAgainByFirstLetter() = runTest {
        val fake = FakeGateway(backgroundScope)
        // The first page is all dot-files; the folders after them only come back when asked for by letter.
        val dotFiles = (1..ProjectsApi.FOLDER_PAGE).joinToString(",") { """{"display":".f$it","meta":""}""" }
        fake.answer = { call ->
            when (call.params["word"]?.jsonPrimitive?.content) {
                "/srv/" -> """{"items":[$dotFiles]}"""
                "/srv/s" -> """{"items":[{"display":"src/","meta":"dir"},{"display":"Site/","meta":"dir"}]}"""
                "/srv/a" -> """{"items":[{"display":"app/","meta":"dir"}]}"""
                "/srv/b" -> call.error(5021, "listing failed")
                "/srv/x" -> """{"items":[$dotFiles]}"""
                else -> """{"items":[]}"""
            }
        }
        val api = ProjectsApi(fake.start())

        // A letter whose page fails ("b") leaves the others; names starting elsewhere may still be missing.
        assertEquals(FolderListing(listOf("app", "Site", "src"), more = true), api.folders(null, "/srv/"))
        // With a filter, a full page isn't asked again letter by letter: a longer filter narrows it.
        val asked = fake.sent("complete.path").size
        assertEquals(FolderListing(emptyList(), more = true), api.folders(null, "/srv/", "x"))
        assertEquals(asked + 1, fake.sent("complete.path").size)
    }

    @Test
    fun aFullPageOfEntriesSaysThereMayBeMore() {
        val full = HermesJson.parseToJsonElement(
            (1..ProjectsApi.FOLDER_PAGE).joinToString(",", "[", "]") { """{"display":".dot$it/","meta":"dir"}""" },
        )
        assertTrue(ProjectsApi.parseFolders(full).more)
        assertEquals(FolderListing(emptyList()), ProjectsApi.parseFolders(null))
    }

    @Test
    fun browseListsFilesAndFoldersWithTheFoldersFirst() = runTest {
        val fake = FakeGateway(backgroundScope)
        fake.answer = {
            """{"items":[
              {"display":"README.md","meta":""},
              {"display":"sources/","meta":"dir"},
              {"display":"index.json","meta":""},
              {"display":"notes/","meta":"dir"}
            ]}""".replace("\n", "")
        }
        val api = ProjectsApi(fake.start())

        val contents = api.browse("work", "/srv/herald")
        assertEquals(
            listOf(PathEntry("notes", true), PathEntry("sources", true), PathEntry("index.json", false), PathEntry("README.md", false)),
            contents.entries,
        )
        assertFalse(contents.more)
        // The folder itself is asked for, so every entry in it comes back, not only those matching a typed word.
        val sent = fake.sent("complete.path").single().params
        assertEquals("/srv/herald/", sent["word"]?.jsonPrimitive?.content)
        assertEquals("work", sent["profile"]?.jsonPrimitive?.content)
    }

    @Test
    fun aFullBrowsePageIsAskedAgainByFirstLetterDotFilesIncluded() = runTest {
        val fake = FakeGateway(backgroundScope)
        val dotFiles = (1..ProjectsApi.FOLDER_PAGE).joinToString(",") { """{"display":".f$it","meta":""}""" }
        fake.answer = { call ->
            when (call.params["word"]?.jsonPrimitive?.content) {
                "/srv/" -> """{"items":[$dotFiles]}"""
                "/srv/s" -> """{"items":[{"display":"src/","meta":"dir"},{"display":"setup.sh","meta":""}]}"""
                "/srv/b" -> call.error(5021, "listing failed")
                else -> """{"items":[]}"""
            }
        }
        val api = ProjectsApi(fake.start())

        // A letter whose page fails ("b") leaves the others to show; the dot-files came with the first page.
        val contents = api.browse(null, "/srv/")
        assertTrue(contents.more)
        assertEquals("src", contents.entries.first().name)
        assertTrue(contents.entries.first().dir)
        assertTrue(contents.entries.any { it.name == ".f1" })
        assertTrue(contents.entries.any { it.name == "setup.sh" })
        assertEquals(contents.entries.size, contents.entries.distinctBy { it.name }.size)
    }

    private val JsonObject.params get() = getValue("params").jsonObject
}
