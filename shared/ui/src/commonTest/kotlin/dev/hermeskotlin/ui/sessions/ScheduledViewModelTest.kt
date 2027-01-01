package dev.hermeskotlin.ui.sessions

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.cron.CronApi
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.models.ModelCatalog
import dev.hermeskotlin.core.models.ModelOption
import dev.hermeskotlin.core.models.ModelProvider
import dev.hermeskotlin.core.models.ModelsApi
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.chat.ChatState
import dev.hermeskotlin.ui.chat.ModelPickerState
import dev.hermeskotlin.ui.chat.ModelSelection
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertTrue
import dev.hermeskotlin.ui.resources.*

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val gateway = SavedGateway("https://hermes.example.ts.net")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)
    @AfterTest fun tearDown() = Dispatchers.resetMain()

    private var jobsBody = """[{"id":"a1","name":"Briefing","prompt":"Brief me","schedule":{"kind":"cron","expr":"0 9 * * *"}}]"""
    private val created = mutableListOf<String>()
    /** Holds a create until completed, so a test can act while the save is in flight. */
    private var createGate: CompletableDeferred<Unit>? = null
    private val deleteGate = CompletableDeferred<Unit>()
    private var createStatus = HttpStatusCode.OK
    private var createdQuery: String? = null
    private var createdBody: String? = null
    private var updatedBody: String? = null
    private var updatedQuery: String? = null
    private var deletedQuery: String? = null
    /** Holds the answer to a save until completed. */
    private var updateGate: CompletableDeferred<Unit>? = null

    private var page: ScheduledViewModel? = null

    /** Closes the [page] at the end, pass or fail: open, it polls forever. */
    private fun runTest(context: CoroutineContext, body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest(context) {
        try {
            body()
        } finally {
            page?.setVisible(false)
        }
    }

    private var runsBody = """{"runs":[]}"""

    /** The job `a1` read by itself, when it isn't as [jobsBody] has it, and how often it was. */
    private var jobBody: String? = null
    private var jobReads = 0
    /** Holds the answer to that read until completed. */
    private var jobGate: CompletableDeferred<Unit>? = null

    /** The gateway's events over the socket now open, for a test that connects ([viewModel]). */
    private var frames = Channel<String>(Channel.UNLIMITED)
    private lateinit var connection: GatewayConnection

    private fun event(type: String) {
        frames.trySend("""{"jsonrpc":"2.0","method":"event","params":{"type":"$type","payload":{}}}""")
    }

    /** A new socket, the first or after a lost link. */
    private suspend fun connect() {
        connection.stop()
        frames = Channel(Channel.UNLIMITED)
        event("gateway.ready")
        connection.start(gateway.gatewayUrl)
        connection.state.first { it is ConnectionState.Connected }
    }

    /** The view model of a page on screen. */
    private suspend fun viewModel(connected: Boolean = false, jobs: suspend (String) -> String = { jobsBody }): ScheduledViewModel {
        // On the test dispatcher, so no request is still finishing on another thread when a test ends.
        val config = MockEngineConfig()
        config.dispatcher = dispatcher
        config.addHandler { request ->
            when {
                request.method == HttpMethod.Post && request.url.encodedPath == "/api/cron/jobs" -> {
                    createGate?.await()
                    created += request.url.encodedPath
                    createdQuery = request.url.encodedQuery
                    createdBody = request.body.toByteArray().decodeToString()
                    if (createStatus == HttpStatusCode.OK) {
                        respond("""{"id":"n1","name":"New","prompt":"Do it","schedule":{"kind":"cron","expr":"0 9 * * *"}}""", createStatus, json)
                    } else {
                        respond("""{"detail":"Gateway is busy"}""", createStatus, json)
                    }
                }
                request.method == HttpMethod.Delete -> {
                    deletedQuery = request.url.encodedQuery
                    deleteGate.await()
                    respond("{}", HttpStatusCode.OK, json)
                }
                request.url.encodedPath == "/api/cron/jobs/r2/runs" ->
                    respond("""{"runs":[{"id":"run2","source":"cron","started_at":1700000000}]}""", HttpStatusCode.OK, json)
                request.method == HttpMethod.Put -> {
                    updatedQuery = request.url.encodedQuery
                    updateGate?.await()
                    updatedBody = request.body.toByteArray().decodeToString()
                    respond("""{"id":"a1","name":"Briefing","prompt":"Brief me","schedule":{"kind":"cron","expr":"0 9 * * *"}}""", HttpStatusCode.OK, json)
                }
                request.url.encodedPath == "/api/cron/jobs" -> respond(jobs(request.url.host), HttpStatusCode.OK, json)
                request.url.encodedPath == "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                request.url.encodedPath.endsWith("/runs") -> respond(runsBody, HttpStatusCode.OK, json)
                request.url.encodedPath == "/api/cron/jobs/a1" -> {
                    jobReads++
                    val body = jobBody ?: Json.parseToJsonElement(jobsBody).jsonArray.first { it.jsonObject["id"]?.jsonPrimitive?.content == "a1" }.toString()
                    jobGate?.await()
                    respond(body, HttpStatusCode.OK, json)
                }
                request.url.encodedPath == "/api/cron/jobs/a1/pause" ->
                    respond("""{"id":"a1","name":"Briefing","state":"paused"}""", HttpStatusCode.OK, json)
                else -> respond("""{"targets":[]}""", HttpStatusCode.OK, json)
            }
        }
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(MockEngine(config), cookies)
        val openSocket: () -> RpcTransport = {
            val events = frames
            object : RpcTransport {
                override val incoming: Flow<String> = events.receiveAsFlow()
                override suspend fun send(text: String) = Unit
                override suspend fun close(code: Short, reason: String) { events.close() }
            }
        }
        connection = GatewayConnection(AuthApi(client, cookies), { _, _ -> openSocket() }, CoroutineScope(dispatcher))
        if (connected) connect()
        return ScheduledViewModel(CronApi(client), connection, ModelsApi(connection)).apply { setVisible(true) }.also { page = it }
    }

    private suspend fun ScheduledViewModel.awaitLoaded() = state.first { !it.loading }

    private fun ScheduledViewModel.fillNewJob() {
        newJob()
        prompt.setTextAndPlaceCursorAtEnd("Do it")
        schedule.setTextAndPlaceCursorAtEnd("0 9 * * *")
    }

    private val routinesBody = """[
        {"id":"r1","name":"[bot:scribe] Morning brief","prompt":"Brief me","profile":"scribe","schedule":{"kind":"cron","expr":"0 9 * * *"}},
        {"id":"r2","name":"[bot:scribe] Old style","prompt":"x","profile":"default","schedule":{"kind":"cron","expr":"0 9 * * *"}},
        {"id":"r3","name":"Somebody else's","prompt":"y","profile":"researcher","schedule":{"kind":"cron","expr":"0 9 * * *"}},
        {"id":"a1","name":"Briefing","prompt":"Brief me","profile":"default","schedule":{"kind":"cron","expr":"0 9 * * *"}}
    ]"""

    @Test
    fun deletingOneJobKeepsTheNextJobAndItsRunsOpen() = runTest(dispatcher) {
        jobsBody = routinesBody
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        vm.deleteJob()
        vm.openJob("r2")
        vm.state.first { !it.runsLoading }
        assertEquals("run2", vm.state.value.runs.single().id)
        deleteGate.complete(Unit)
        val state = vm.state.first { !it.busy }
        assertFalse(state.jobs.any { it.id == "a1" })
        assertEquals("r2", state.openJobId)
        assertEquals("run2", state.runs.single().id)
    }

    @Test
    fun deletingAJobOnThePreviousGatewayKeepsTheCurrentJobWithTheSameId() = runTest(dispatcher) {
        jobsBody = routinesBody
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        vm.deleteJob()
        testScheduler.runCurrent()
        vm.bind(SavedGateway("https://other.example.ts.net"))
        vm.awaitLoaded()
        vm.openJob("a1")
        deleteGate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals("a1", vm.state.value.openJob?.id)
    }

    @Test
    fun previousGatewayCannotReplaceCurrentJobs() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel { host ->
            if (host == "hermes.example.ts.net") gate.await()
            jobsBody.replace("Briefing", host)
        }
        vm.bind(gateway)
        vm.bind(SavedGateway("https://other.example.ts.net"))
        assertEquals("other.example.ts.net", vm.awaitLoaded().jobs.single().name)
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals("other.example.ts.net", vm.state.value.jobs.single().name)
    }

    @Test
    fun theJobsAreOnlyReadAgainWhileThePageShows() = runTest(dispatcher) {
        var reads = 0
        val vm = viewModel(connected = true) { reads++; delay(100); jobsBody }
        vm.bind(gateway)
        vm.awaitLoaded()
        assertEquals(1, reads)

        // Another client removes the job while the page shows.
        delay(10_000)
        jobsBody = "[]"
        event("cron.changed")
        delay(51_000)
        assertEquals(2, reads)
        assertTrue(vm.state.value.jobs.isEmpty())

        // The user goes back to a chat; agents work on for a while.
        vm.setVisible(false)
        repeat(20) {
            event("sessions.changed")
            event("cron.changed")
            delay(5_000)
        }
        assertEquals(2, reads)

        // Back on the page, it shows the jobs as they are now.
        jobsBody = routinesBody
        vm.setVisible(true)
        delay(1_000)
        assertEquals(3, reads)
        assertEquals(4, vm.state.value.jobs.size)
    }

    @Test
    fun anAgentAtWorkDoesNotReadAllJobsAtEachOfItsEvents() = runTest(dispatcher) {
        var reads = 0
        val vm = viewModel(connected = true) { reads++; delay(100); jobsBody }
        vm.bind(gateway)
        vm.awaitLoaded()

        // Two minutes of one event every 2 s.
        repeat(60) {
            event("sessions.changed")
            delay(2_000)
        }
        assertEquals(2, reads)

        // What the last of them changed still comes, though nothing follows it.
        jobsBody = "[]"
        delay(60_000)
        assertTrue(vm.state.value.jobs.isEmpty())
        assertEquals(3, reads)
        vm.setVisible(false)
        delay(600_000)
        assertEquals(3, reads)
    }

    @Test
    fun aBusySchedulerDoesNotReadAllJobsAtEachOfItsTicks() = aBusySchedulerReadsThemOnTheMinute(owner = null)

    @Test
    fun aBusySchedulerDoesNotReadAllOfABotsRoutinesAtEachOfItsTicks() =
        aBusySchedulerReadsThemOnTheMinute(RoutineOwner("scribe", "Scribe"))

    private fun aBusySchedulerReadsThemOnTheMinute(owner: RoutineOwner?) = runTest(dispatcher) {
        var reads = 0
        val vm = viewModel(connected = true) { reads++; delay(100); jobsBody }
        vm.bind(gateway, owner)
        vm.awaitLoaded()

        // Two minutes of a tick and an agent's step every 2 s.
        repeat(60) {
            event("sessions.changed")
            event("cron.changed")
            delay(2_000)
        }
        assertEquals(2, reads)

        // The user asks: read at once. So is the page opened again.
        vm.refresh()
        delay(500)
        assertEquals(3, reads)
        vm.setVisible(false)
        vm.setVisible(true)
        delay(500)
        assertEquals(4, reads)
    }

    @Test
    fun aJobRemovedInAnotherProfileLeavesThePageWithinAMinute() = runTest(dispatcher) {
        var reads = 0
        val vm = viewModel(connected = true) { reads++; jobsBody }
        vm.bind(gateway)
        vm.awaitLoaded()
        assertEquals(1, reads)

        // No event tells of it.
        jobsBody = "[]"
        delay(61_000)
        assertTrue(vm.state.value.jobs.isEmpty())
        assertEquals(2, reads)
    }

    @Test
    fun aRunThatEndsBringsItsJobUpToDate() = runTest(dispatcher) {
        fun run(active: Boolean) = """{"runs":[{"id":"run1","source":"cron","started_at":1700000000,"is_active":$active}]}"""
        runsBody = run(active = true)
        var reads = 0
        val vm = viewModel(connected = true) { reads++; jobsBody }
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        delay(10_000)

        // The run's session ends first, and the scheduler notes how it went after it.
        runsBody = run(active = false)
        event("sessions.changed")
        delay(6_000)
        assertFalse(vm.state.value.runs.single().isActive)
        jobBody = """{"id":"a1","name":"Briefing","last_status":"error"}"""
        event("cron.changed")
        delay(6_000)
        assertEquals("error", vm.state.value.openJob?.lastStatus)
        // Only that job was read for it, not all of them.
        assertEquals(1, reads)

        // Closed, it isn't read any more.
        val before = jobReads
        vm.closeJob()
        event("cron.changed")
        delay(10_000)
        assertEquals(before, jobReads)
    }

    @Test
    fun aListAskedForBeforeTheOpenJobWasReadDoesNotUndoIt() = runTest(dispatcher) {
        var slow = false
        val vm = viewModel(connected = true) { jobsBody.also { if (slow) delay(20_000) } }
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        delay(1_000)
        slow = true
        vm.refresh()
        delay(6_000)

        jobBody = """{"id":"a1","name":"Briefing","last_status":"error"}"""
        event("cron.changed")
        delay(6_000)
        assertEquals("error", vm.state.value.openJob?.lastStatus)
        delay(20_000)
        assertEquals("error", vm.state.value.openJob?.lastStatus)
    }

    @Test
    fun anOpenJobAskedForBeforeItWasPausedIsNotUnpausedOnScreen() = runTest(dispatcher) {
        val vm = viewModel(connected = true)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        delay(10_000)

        val asked = CompletableDeferred<Unit>()
        jobGate = asked
        event("cron.changed")
        delay(1_000)
        vm.togglePaused()
        delay(1_000)
        assertTrue(vm.state.value.openJob!!.paused)
        // The answer from before it comes in, and the next one takes a while.
        jobGate = CompletableDeferred()
        asked.complete(Unit)
        delay(1_000)
        assertTrue(vm.state.value.openJob!!.paused)
    }

    @Test
    fun anOpenJobAskedForBeforeTheListDoesNotUndoIt() = runTest(dispatcher) {
        val vm = viewModel(connected = true)
        vm.bind(gateway)
        vm.awaitLoaded()
        val asked = CompletableDeferred<Unit>()
        jobGate = asked
        vm.openJob("a1")
        delay(1_000)
        assertEquals(1, jobReads)

        jobsBody = """[{"id":"a1","name":"Briefing","state":"paused"}]"""
        vm.refresh()
        delay(1_000)
        assertTrue(vm.state.value.openJob!!.paused)
        jobGate = CompletableDeferred()
        asked.complete(Unit)
        delay(1_000)
        assertTrue(vm.state.value.openJob!!.paused)
    }

    private val scribesBrief = """{"id":"a1","profile":"default","name":"[bot:scribe] Brief","prompt":"Brief me","schedule":{"kind":"cron","expr":"0 9 * * *"}}"""

    /** Scribe's routine is open in the form with a new prompt when its id becomes [now]; saves, and says what the page then has. */
    private suspend fun TestScope.saveScribesBriefOnce(now: String, owner: RoutineOwner? = RoutineOwner("scribe", "Scribe")): ScheduledViewModel {
        jobsBody = "[$scribesBrief]"
        val vm = viewModel(connected = true)
        vm.bind(gateway, owner)
        vm.awaitLoaded()
        vm.openJob("a1")
        delay(1_000)
        vm.editJob()
        vm.prompt.setTextAndPlaceCursorAtEnd("Only for scribe")
        jobsBody = "[$now]"
        event("cron.changed")
        delay(8_000)
        vm.saveJob()
        delay(1_000)
        return vm
    }

    @Test
    fun aRoutineOpenInTheFormIsSavedInItsStore() = runTest(dispatcher) {
        saveScribesBriefOnce(scribesBrief)
        assertEquals("profile=default", updatedQuery)
        assertTrue("Only for scribe" in updatedBody!!)
    }

    @Test
    fun aRoutineThatWentToAnotherBotIsNotSavedOver() = runTest(dispatcher) {
        val vm = saveScribesBriefOnce(scribesBrief.replace("[bot:scribe]", "[bot:reader]"))
        assertNull(updatedBody)
        assertNotNull(vm.state.value.editor?.error)
        assertEquals("Only for scribe", vm.prompt.text.toString())
    }

    @Test
    fun aRoutineThatWentToAnotherBotIsNotSavedOverFromThePageOfEveryJob() = runTest(dispatcher) {
        val vm = saveScribesBriefOnce(scribesBrief.replace("[bot:scribe]", "[bot:reader]"), owner = null)
        assertNull(updatedBody)
        assertNotNull(vm.state.value.editor?.error)
    }

    @Test
    fun aListAskedForBeforeTheRoutineWentToAnotherBotDoesNotBringItBack() = runTest(dispatcher) {
        val held = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        var reads = 0
        jobsBody = "[$scribesBrief]"
        val vm = viewModel(connected = true) { jobsBody.also { when (++reads) { 2 -> held.await(); 3 -> next.await() } } }
        vm.bind(gateway, RoutineOwner("scribe", "Scribe"))
        vm.awaitLoaded()
        vm.openJob("a1")
        delay(1_000)
        vm.editJob()
        vm.prompt.setTextAndPlaceCursorAtEnd("Only for scribe")
        vm.refresh()
        delay(1_000)
        assertEquals(2, reads)

        jobsBody = jobsBody.replace("[bot:scribe]", "[bot:reader]")
        event("cron.changed")
        delay(8_000)
        assertNull(vm.state.value.openJob)
        held.complete(Unit)
        delay(1_000)
        assertNull(vm.state.value.openJob)
        vm.saveJob()
        delay(1_000)
        assertNull(updatedBody)
        next.complete(Unit)
    }

    @Test
    fun anAnswerToASaveDoesNotBringBackARoutineThatWentToAnotherBotMeanwhile() = runTest(dispatcher) {
        jobsBody = "[$scribesBrief]"
        val vm = viewModel(connected = true)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        delay(1_000)
        vm.editJob()
        vm.prompt.setTextAndPlaceCursorAtEnd("Only for scribe")
        val answer = CompletableDeferred<Unit>()
        updateGate = answer
        vm.saveJob()
        delay(1_000)
        assertEquals("profile=default", updatedQuery)

        jobsBody = jobsBody.replace("[bot:scribe]", "[bot:reader]")
        vm.refresh()
        delay(1_000)
        answer.complete(Unit)
        delay(1_000)
        assertEquals("[bot:reader] Brief", vm.state.value.jobs.single().name)
        assertNull(vm.state.value.openJob)
    }

    @Test
    fun aRenameDoesNotUndoAPromptChangedElsewhereSinceTheFormOpened() = runTest(dispatcher) {
        jobsBody = "[$scribesBrief]"
        val vm = viewModel(connected = true)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        delay(1_000)
        vm.editJob()
        vm.name.setTextAndPlaceCursorAtEnd("Morning brief")
        jobsBody = jobsBody.replace("Brief me", "Brief me, with the weather")
        event("cron.changed")
        delay(8_000)
        vm.saveJob()
        delay(1_000)
        assertEquals("""{"updates":{"name":"[bot:scribe] Morning brief"}}""", updatedBody)
    }

    @Test
    fun aJobJustCreatedIsNotTakenForACopyInAnotherStore() = runTest(dispatcher) {
        fun inStore(profile: String) = """[{"id":"n1","name":"New","profile":"$profile","prompt":"Do it","schedule":{"kind":"cron","expr":"0 9 * * *"}}]"""
        jobsBody = "[]"
        deleteGate.complete(Unit)
        val vm = viewModel(connected = true)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.fillNewJob()
        vm.saveJob()
        delay(1_000)
        jobsBody = inStore("default")
        vm.refresh()
        delay(1_000)
        assertEquals("default", vm.state.value.openJob?.profile)

        jobsBody = inStore("archive")
        vm.refresh()
        delay(1_000)
        assertNull(vm.state.value.openJob)
        vm.deleteJob()
        delay(1_000)
        assertNull(deletedQuery)
    }

    /** Asks to delete the open job, which turns into [now] before that is confirmed. */
    private suspend fun TestScope.deleteOnceItIs(now: String): ScheduledViewModel {
        jobsBody = "[$scribesBrief]"
        deleteGate.complete(Unit)
        val vm = viewModel(connected = true)
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        delay(1_000)
        vm.askDelete()
        jobsBody = "[$now]"
        event("cron.changed")
        delay(8_000)
        vm.deleteJob()
        delay(1_000)
        return vm
    }

    @Test
    fun aDeleteThatWaitedToBeConfirmedIsOfTheJobItAskedAbout() = runTest(dispatcher) {
        val vm = deleteOnceItIs(scribesBrief)
        assertEquals("profile=default", deletedQuery)
        assertTrue(vm.state.value.jobs.isEmpty())
    }

    @Test
    fun aCopyThatTookTheJobsPlaceIsNotDeletedForIt() = runTest(dispatcher) {
        val vm = deleteOnceItIs(scribesBrief.replace("\"default\"", "\"archive\""))
        assertNull(deletedQuery)
        assertFalse(vm.state.value.confirmingDelete)
        assertFalse(vm.state.value.busy)
        vm.togglePaused()
        vm.runNow()
        assertFalse(vm.state.value.busy)
        assertEquals("archive", vm.state.value.jobs.single().profile)
    }

    @Test
    fun aCopyInAnotherStoreIsNotSavedOver() = runTest(dispatcher) {
        val copy = """{"id":"a1","profile":"archive","name":"Backup","prompt":"Old","schedule":{"kind":"cron","expr":"0 9 * * *"}}"""
        val vm = saveScribesBriefOnce(copy)
        assertNull(updatedBody)
        assertNotNull(vm.state.value.editor?.error)
    }

    @Test
    fun aCopyInAnotherStoreIsNotSavedOverFromThePageOfEveryJob() = runTest(dispatcher) {
        val copy = """{"id":"a1","profile":"archive","name":"Backup","prompt":"Old","schedule":{"kind":"cron","expr":"0 9 * * *"}}"""
        val vm = saveScribesBriefOnce(copy, owner = null)
        assertNull(updatedBody)
        assertNotNull(vm.state.value.editor?.error)
    }

    @Test
    fun aJobRemovedOutOfSightDuringTheFirstReadIsGoneOnReturn() = runTest(dispatcher) {
        val vm = viewModel(connected = true) { jobsBody.also { delay(5_000) } }
        vm.bind(gateway)
        delay(100)
        vm.setVisible(false)
        jobsBody = "[]"
        event("cron.changed")
        delay(2_000)

        vm.setVisible(true)
        delay(15_000)
        assertTrue(vm.state.value.jobs.isEmpty())
    }

    @Test
    fun aSlowEarlierAnswerDoesNotReplaceANewerOne() = runTest(dispatcher) {
        var reads = 0
        val vm = viewModel(connected = true) { jobsBody.also { delay(if (++reads == 2) 5_000 else 100) } }
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.refresh()
        delay(1_000)
        jobsBody = "[]"
        vm.refresh()
        delay(4_000)
        vm.state.first { it.jobs.isEmpty() }
        delay(20_000)
        assertTrue(vm.state.value.jobs.isEmpty())
    }

    @Test
    fun jobsThatCouldNotBeReadOnReturnAreReadAgain() = runTest(dispatcher) {
        var reads = 0
        var cutOff = false
        val vm = viewModel(connected = true) { reads++; if (cutOff) "cut off" else jobsBody }
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.setVisible(false)
        jobsBody = "[]"
        cutOff = true

        vm.setVisible(true)
        delay(120_000)
        // A link that stays bad is asked less and less: after 2, 4, 8, 16 and 32 s, then once a minute.
        assertEquals(7, reads)
        cutOff = false
        delay(60_000)
        assertTrue(vm.state.value.jobs.isEmpty())
        assertEquals(8, reads)
        vm.setVisible(false)
        delay(600_000)
        assertEquals(8, reads)
    }

    @Test
    fun aNewConnectionReadsTheJobsAndTheOpenJobsRunsAgain() = runTest(dispatcher) {
        val vm = viewModel(connected = true)
        vm.bind(gateway, RoutineOwner("scribe", "Scribe"))
        vm.awaitLoaded()
        jobsBody = routinesBody
        vm.refresh()
        vm.state.first { it.jobs.size == 2 }
        vm.openJob("r1")
        vm.state.first { !it.runsLoading }

        // The routine runs, and is removed from the page's other job, while the link is down.
        connection.stop()
        delay(1_000)
        jobsBody = """[{"id":"r1","name":"[bot:scribe] Morning brief","profile":"scribe","last_status":"ok"}]"""
        runsBody = """{"runs":[{"id":"run1","source":"cron","started_at":1700000000}]}"""
        connect()
        delay(1_000)
        assertEquals("ok", vm.state.value.jobs.single().lastStatus)
        assertEquals("run1", vm.state.value.runs.single().id)
    }

    @Test
    fun aNewConnectionDoesNotWaitForAReadStuckOnTheLostOne() = runTest(dispatcher) {
        var stuck = false
        val vm = viewModel(connected = true) { jobsBody.also { if (stuck) delay(29_000) } }
        vm.bind(gateway)
        vm.awaitLoaded()
        stuck = true
        vm.refresh()
        delay(1_000)

        stuck = false
        jobsBody = "[]"
        connect()
        delay(1_000)
        assertTrue(vm.state.value.jobs.isEmpty())
        // The stuck one doesn't bring its old list later.
        delay(60_000)
        assertTrue(vm.state.value.jobs.isEmpty())
    }

    @Test
    fun aListAskedForBeforeADeleteDoesNotBringTheJobBack() = runTest(dispatcher) {
        var slow = false
        val vm = viewModel { jobsBody.also { if (slow) delay(5_000) } }
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        slow = true
        vm.refresh()
        delay(1_000)

        vm.deleteJob()
        jobsBody = "[]"
        deleteGate.complete(Unit)
        vm.state.first { !it.busy }
        delay(4_500)
        assertTrue(vm.state.value.jobs.isEmpty())
        delay(10_000)
        assertTrue(vm.state.value.jobs.isEmpty())
    }

    @Test
    fun aBotsPageListsOnlyItsRoutines() = runTest(dispatcher) {
        jobsBody = routinesBody
        val vm = viewModel()
        vm.bind(gateway, RoutineOwner("scribe", "Scribe"))

        // Its own store's, and one an older Desktop kept in the launch profile's store, tagged for it.
        assertEquals(listOf("r1", "r2"), vm.awaitLoaded().jobs.map { it.id })
        assertEquals("Morning brief", vm.state.value.jobs.first().displayName)
    }

    @Test
    fun aNewRoutineGoesInTheBotsStoreTaggedAndReportingToItsChat() = runTest(dispatcher) {
        jobsBody = routinesBody
        val vm = viewModel()
        vm.bind(gateway, RoutineOwner("scribe", "Scribe"))
        vm.awaitLoaded()
        vm.fillNewJob()
        assertEquals("bot-chat", vm.state.value.editor?.deliver)
        vm.name.setTextAndPlaceCursorAtEnd("Evening wrap")

        vm.saveJob()
        val saved = vm.state.first { it.editor == null }

        assertEquals("profile=scribe", createdQuery)
        assertTrue(createdBody!!.contains(""""name":"[bot:scribe] Evening wrap""""), createdBody)
        assertTrue(createdBody!!.contains(""""deliver":"bot-chat""""), createdBody)
        // The gateway's answer carries no profile; the page keeps it, so the routine stays listed.
        assertEquals("scribe", saved.jobs.first { it.id == "n1" }.profile)
    }

    @Test
    fun aRoutineNeedsAName() = runTest(dispatcher) {
        val vm = viewModel()
        vm.bind(gateway, RoutineOwner("scribe", "Scribe"))
        vm.awaitLoaded()
        vm.fillNewJob()

        vm.saveJob()

        assertEquals(said(Res.string.sessions_job_needs_name), vm.state.value.editor?.error)
        assertTrue(created.isEmpty())
    }

    @Test
    fun editingARoutineShowsItsTitleAndKeepsTheTag() = runTest(dispatcher) {
        jobsBody = routinesBody
        val vm = viewModel()
        vm.bind(gateway, RoutineOwner("scribe", "Scribe"))
        vm.awaitLoaded()
        vm.openJob("r1")

        vm.editJob()

        assertEquals("Morning brief", vm.name.text.toString())
    }

    @Test
    fun savingAJobDeletedElsewhereDoesNotCreateItAgain() = runTest(dispatcher) {
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        vm.editJob()

        // Another client removes it, and the cron.changed refetch drops it from the list.
        jobsBody = "[]"
        vm.refresh()
        vm.state.first { it.jobs.isEmpty() }

        vm.saveJob()

        assertTrue(created.isEmpty())
        assertEquals(said(Res.string.sessions_job_gone), vm.state.value.editor?.error)
    }

    @Test
    fun aSaveThatFinishesAfterTheFormClosedLeavesThePageAlone() = runTest(dispatcher) {
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        val gate = CompletableDeferred<Unit>().also { createGate = it }
        vm.fillNewJob()
        vm.saveJob()

        // Back out of the form and open another job while the create is still in flight.
        vm.closeEditor()
        vm.openJob("a1")
        gate.complete(Unit)

        val state = vm.state.first { it.message != null }
        assertEquals("a1", state.openJobId)
        assertNull(state.editor)
        assertEquals(said(Res.string.sessions_job_scheduled), state.message)
        assertTrue(state.jobs.any { it.id == "n1" })
    }

    @Test
    fun aSaveThatFailsAfterTheFormClosedSaysSo() = runTest(dispatcher) {
        createStatus = HttpStatusCode.ServiceUnavailable
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        val gate = CompletableDeferred<Unit>().also { createGate = it }
        vm.fillNewJob()
        vm.saveJob()

        vm.closeEditor()
        gate.complete(Unit)

        val message = assertIs<Said.Line>(vm.state.first { it.message != null }.message)
        assertEquals(Res.string.sessions_job_save_failed, message.res)
        assertTrue("Gateway is busy" in message.detail.orEmpty(), message.toString())
    }

    private val pinnedBody = """[
        {"id":"a1","name":"Briefing","prompt":"Brief me","model":"claude-sonnet-4.5","provider":"anthropic","schedule":{"kind":"cron","expr":"0 9 * * *"}},
        {"id":"a2","name":"Digest","prompt":"Digest","model":"","provider":null,"schedule":{"kind":"cron","expr":"0 9 * * *"}}
    ]"""

    @Test
    fun aNewJobLeftOnTheDefaultSendsNoModel() = runTest(dispatcher) {
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.fillNewJob()
        assertNull(vm.state.value.editor?.model)

        vm.saveJob()
        vm.state.first { it.editor == null }

        assertFalse("model" in createdBody!!, createdBody)
        assertFalse("provider" in createdBody!!, createdBody)
    }

    @Test
    fun aNewJobSendsThePickedModelAndItsProvider() = runTest(dispatcher) {
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.fillNewJob()

        vm.setModel(ModelOption(id = "gpt-5.1", provider = "openrouter"))
        assertEquals("gpt-5.1", vm.state.value.editor?.model)
        assertEquals("openrouter", vm.state.value.editor?.provider)
        assertTrue(vm.editorChanged())
        vm.saveJob()
        vm.state.first { it.editor == null }

        assertTrue(createdBody!!.contains(""""model":"gpt-5.1","provider":"openrouter""""), createdBody)
    }

    @Test
    fun editingAJobShowsItsSavedModelAndLeavesItAloneWhenUntouched() = runTest(dispatcher) {
        jobsBody = pinnedBody
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")

        vm.editJob()
        assertEquals("claude-sonnet-4.5", vm.state.value.editor?.model)
        assertEquals("anthropic", vm.state.value.editor?.provider)
        assertFalse(vm.editorChanged())
        vm.name.setTextAndPlaceCursorAtEnd("Morning")
        vm.saveJob()
        vm.state.first { it.editor == null }

        assertEquals("""{"updates":{"name":"Morning"}}""", updatedBody)
    }

    @Test
    fun clearingAJobsModelSendsBothFieldsEmpty() = runTest(dispatcher) {
        jobsBody = pinnedBody
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        vm.editJob()

        vm.clearModel()
        assertNull(vm.state.value.editor?.model)
        assertNull(vm.state.value.editor?.provider)
        vm.saveJob()
        vm.state.first { it.editor == null }

        // The gateway stores an empty model or provider as none, so the job runs on its profile's default.
        assertEquals("""{"updates":{"model":"","provider":""}}""", updatedBody)
    }

    @Test
    fun aNewModelForAJobSendsItWithItsProvider() = runTest(dispatcher) {
        jobsBody = pinnedBody
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a1")
        vm.editJob()

        // The same model id from another provider is a change too.
        vm.setModel(ModelOption(id = "claude-sonnet-4.5", provider = "openrouter"))
        vm.saveJob()
        vm.state.first { it.editor == null }

        assertEquals("""{"updates":{"model":"claude-sonnet-4.5","provider":"openrouter"}}""", updatedBody)
    }

    @Test
    fun aJobWithABlankModelShowsTheDefault() = runTest(dispatcher) {
        jobsBody = pinnedBody
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.openJob("a2")

        vm.editJob()

        assertNull(vm.state.value.editor?.model)
        vm.saveJob()
        vm.state.first { it.editor == null }
        // Nothing changed, so nothing is sent.
        assertNull(updatedBody)
    }

    @Test
    fun theModelsThatCannotLoadSayWhy() = runTest(dispatcher) {
        val vm = viewModel()
        vm.bind(gateway)
        vm.awaitLoaded()
        vm.fillNewJob()

        vm.loadModels()

        val picker = vm.modelPicker.first { !it.loading }
        assertNotNull(picker.error)
        assertNull(picker.catalog)
    }

    private val cliPinnedBody = """[
        {"id":"c1","name":"Local","prompt":"Brief me","model":"m1","provider":"custom:lab","base_url":"http://lab:8000/v1","schedule":{"kind":"cron","expr":"0 9 * * *"}},
        {"id":"c2","name":"Provider only","prompt":"Brief me","model":null,"provider":"anthropic","schedule":{"kind":"cron","expr":"0 9 * * *"}}
    ]"""

    private suspend fun ScheduledViewModel.editCliJob(id: String) {
        jobsBody = cliPinnedBody
        bind(gateway)
        awaitLoaded()
        openJob(id)
        editJob()
    }

    @Test
    fun pickingAModelForAJobWithAnEndpointClearsTheEndpoint() = runTest(dispatcher) {
        val vm = viewModel()
        vm.editCliJob("c1")

        vm.setModel(ModelOption(id = "gpt-5.1", provider = "openrouter"))
        vm.saveJob()
        vm.state.first { it.editor == null }

        // The scheduler calls a job's base_url whatever its provider, so the old endpoint mustn't stay behind.
        assertEquals("""{"updates":{"model":"gpt-5.1","provider":"openrouter","base_url":""}}""", updatedBody)
    }

    @Test
    fun clearingAJobWithAnEndpointClearsTheEndpointToo() = runTest(dispatcher) {
        val vm = viewModel()
        vm.editCliJob("c1")
        assertEquals("http://lab:8000/v1", vm.state.value.editor?.baseUrl)

        vm.clearModel()
        assertTrue(vm.editorChanged())
        vm.saveJob()
        vm.state.first { it.editor == null }

        assertEquals("""{"updates":{"model":"","provider":"","base_url":""}}""", updatedBody)
    }

    @Test
    fun aJobPinnedToAProviderAloneShowsItAndCanBeCleared() = runTest(dispatcher) {
        val vm = viewModel()
        vm.editCliJob("c2")

        // Its runs go to that provider, so the form mustn't say it's on the profile default.
        assertNull(vm.state.value.editor?.model)
        assertEquals("anthropic", vm.state.value.editor?.provider)
        assertFalse(vm.editorChanged())

        vm.clearModel()
        vm.saveJob()
        vm.state.first { it.editor == null }

        assertEquals("""{"updates":{"model":"","provider":""}}""", updatedBody)
    }

    @Test
    fun anUntouchedProviderOnlyJobSendsNothingForIt() = runTest(dispatcher) {
        val vm = viewModel()
        vm.editCliJob("c2")

        vm.name.setTextAndPlaceCursorAtEnd("Renamed")
        vm.saveJob()
        vm.state.first { it.editor == null }

        assertEquals("""{"updates":{"name":"Renamed"}}""", updatedBody)
    }

    @Test
    fun thePickerMarksNothingForAJobOnTheDefault() {
        // The catalog's current model is the chat default; cron runs can use cron.model instead.
        val catalog = ModelCatalog(
            providers = listOf(ModelProvider(slug = "anthropic", name = "Anthropic", models = listOf(ModelOption(id = "claude-x", provider = "anthropic")))),
            currentModel = "claude-x",
            currentProvider = "anthropic",
        )
        val picker = ModelPickerState(catalog = catalog).forJob()

        assertNull(ModelSelection.of(ChatState(model = null, provider = null), picker.catalog).option)
        // A job's own model is still marked.
        assertEquals("claude-x", ModelSelection.of(ChatState(model = "claude-x", provider = "anthropic"), picker.catalog).option?.id)
    }
}
