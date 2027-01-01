package dev.hermeskotlin.core.sessions

import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfilesApi
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionProfileResolverTest {
    private val gateway = GatewayUrl.parse("https://fixture.example.test")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun apis(
        rosterStatus: HttpStatusCode = HttpStatusCode.OK,
        activeProfile: String? = "default",
        profiles: List<String> = listOf("default", "work", "helper"),
        owners: Map<String, String?> = emptyMap(),
        failProfile: String? = null,
        failStatus: HttpStatusCode = HttpStatusCode.ServiceUnavailable,
    ): Pair<SessionsApi, ProfilesApi> {
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val client = createHttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    addHandler { request ->
                        val path = request.url.encodedPath
                        val profile = request.url.parameters["profile"]
                        when {
                            path == "/api/profiles/active" ->
                                if (activeProfile != null) respond("""{"current":"$activeProfile"}""", HttpStatusCode.OK, jsonHeaders)
                                else respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, jsonHeaders)
                            path == "/api/profiles" ->
                                if (rosterStatus == HttpStatusCode.OK) {
                                    val list = profiles.joinToString(",") { name ->
                                        """{"name":"$name","is_default":${name == "default"}}"""
                                    }
                                    respond("""{"profiles":[$list]}""", HttpStatusCode.OK, jsonHeaders)
                                } else {
                                    respond("""{"detail":"Not Found"}""", rosterStatus, jsonHeaders)
                                }
                            path.startsWith("/api/sessions/") -> {
                                val id = path.removePrefix("/api/sessions/")
                                if (failProfile != null && profile == failProfile) {
                                    respond("""{"detail":"Unavailable"}""", failStatus, jsonHeaders)
                                } else if (id in owners && owners[id] == profile) {
                                    respond("""{"id":"$id","title":"Session $id"}""", HttpStatusCode.OK, jsonHeaders)
                                } else {
                                    respond("""{"detail":"Session not found"}""", HttpStatusCode.NotFound, jsonHeaders)
                                }
                            }
                            else -> respond("""{"detail":"Not Found"}""", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }
                },
            ),
            cookies,
        )
        return SessionsApi(client) to ProfilesApi(client)
    }

    @Test
    fun returnsPreferredProfileWithoutFetchingRosterWhenOwnedThere() = runTest {
        val (sessions, profiles) = apis(rosterStatus = HttpStatusCode.InternalServerError, owners = mapOf("s1" to null))
        assertEquals(
            SessionProfileLookup.Found(null),
            resolveSessionProfile(sessions, profiles, gateway, "s1", preferred = null),
        )
    }

    @Test
    fun probesNamedProfilesWhenPreferredProfileReturns404() = runTest {
        val (sessions, profiles) = apis(owners = mapOf("w1" to "work"))
        assertEquals(
            SessionProfileLookup.Found("work"),
            resolveSessionProfile(sessions, profiles, gateway, "w1", preferred = null),
        )
    }

    @Test
    fun probesLaunchProfileWhenPreferredNamedProfileReturns404EvenIfRosterFails() = runTest {
        val (sessions, profiles) = apis(rosterStatus = HttpStatusCode.NotFound, owners = mapOf("l1" to null))
        assertEquals(
            SessionProfileLookup.Found(null),
            resolveSessionProfile(sessions, profiles, gateway, "l1", preferred = "work"),
        )
    }

    @Test
    fun returnsNotFoundWhenEveryCheckedProfileAnswers404() = runTest {
        val (sessions, profiles) = apis(owners = emptyMap())
        assertEquals(
            SessionProfileLookup.NotFound,
            resolveSessionProfile(sessions, profiles, gateway, "missing", preferred = null),
        )
    }

    @Test
    fun returnsUnresolvedOnNon404FailureWithoutProbingOtherProfiles() = runTest {
        val (sessions, profiles) = apis(owners = mapOf("w1" to "work"), failProfile = "default", failStatus = HttpStatusCode.ServiceUnavailable)
        assertEquals(
            SessionProfileLookup.Unresolved,
            resolveSessionProfile(sessions, profiles, gateway, "w1", preferred = "default"),
        )
    }

    @Test
    fun legacyActiveListPreservesOptionalRowProfile() = runTest {
        val fake = FakeGateway(backgroundScope, reconnects = false).apply {
            ready = { FakeGateway.QUIET_READY }
            answer = { call ->
                if (call.method == "session.active_list") {
                    """{"sessions":[{"id":"rt-1","session_key":"s-work","status":"working","title":"Work","profile":"work"},{"id":"rt-2","session_key":"s-launch","status":"waiting","title":"Launch"}]}"""
                } else "{}"
            }
        }
        val connection = fake.start()
        val active = ActiveSessions(connection, backgroundScope, clock = { testScheduler.currentTime + 1 })
        backgroundScope.launch { active.live.collect {} }

        val live = active.live.first { "s-work" in it.rows && "s-launch" in it.rows }
        assertEquals("work", live.rows["s-work"]?.profile)
        assertEquals(null, live.rows["s-launch"]?.profile)
    }
}
