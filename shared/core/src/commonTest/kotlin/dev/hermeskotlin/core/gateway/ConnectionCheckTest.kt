package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.rpc.FakeTransport
import dev.hermeskotlin.core.rpc.HandshakeRejectedException
import dev.hermeskotlin.core.rpc.RpcTransport
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionCheckTest {

    private val url = GatewayUrl.parse("100.64.0.1:9119")
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun check(
        signedIn: Boolean = true,
        statusUp: Boolean = true,
        version: String = "0.42.0",
        openSocket: suspend (GatewayUrl, String) -> RpcTransport = { _, _ -> FakeTransport().apply { push(FakeTransport.READY) } },
    ): ConnectionCheck {
        val http = createHttpClient(
            MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/status" ->
                        if (statusUp) respond("""{"version":"$version","auth_required":true,"auth_providers":["basic"]}""", HttpStatusCode.OK, json)
                        else throw RuntimeException("Connection refused")
                    "/api/auth/me" ->
                        if (signedIn) respond("""{"display_name":"Zed"}""", HttpStatusCode.OK, json)
                        else respondError(HttpStatusCode.Unauthorized)
                    "/api/auth/ws-ticket" -> respond("""{"ticket":"T","ttl_seconds":30}""", HttpStatusCode.OK, json)
                    else -> respondError(HttpStatusCode.Unauthorized)
                }
            },
        )
        return ConnectionCheck(GatewayProbe(http), AuthApi(http, PersistentCookiesStorage(InMemoryKeyValueStore())), openSocket, readyTimeoutMs = 1_000)
    }

    @Test
    fun aWorkingGatewayPassesEveryStage() = runTest {
        val report = check().run(url)

        CheckStage.entries.forEach { assertIs<StageResult.Passed>(report.results[it], "$it") }
        assertNull(report.failedStage)
        val signedIn = (report.results[CheckStage.SignIn] as StageResult.Passed).detail
        assertEquals(CheckNote.Kind.SignedInAs, signedIn.kind)
        assertTrue(signedIn.args.single().contains("Zed"))
    }

    @Test
    fun aHermesOlderThanSupportedPassesWithAnUpdateNote() = runTest {
        val report = check(version = "0.21.5").run(url)

        val server = assertIs<StageResult.Passed>(report.results[CheckStage.Server])
        assertEquals(CheckNote.Kind.FixUpdateHermes, server.warning?.kind)
        assertNull(report.failedStage)
    }

    @Test
    fun aSupportedOrUnreadableVersionHasNoNote() = runTest {
        for (version in listOf("0.22.0", "0.23.4", "0.23.4+abc", "0.23.5", "unknown", "garbage")) {
            val server = assertIs<StageResult.Passed>(check(version = version).run(url).results[CheckStage.Server], version)
            assertNull(server.warning, version)
        }
    }

    @Test
    fun aCommitBuildPassesWithoutAnUpdateNoteInEitherMode() = runTest {
        // A commit build reports hermes-agent's placeholder 0.0.0, with or without its stamp, on a legacy gateway
        // and on one whose socket runs chats on the session authority alike.
        val authorityReady = """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}"""
        for (ready in listOf(FakeTransport.READY, authorityReady)) {
            for (version in listOf("0.0.0", "0.0.0+commit.20261125T001913Z")) {
                val report = check(version = version, openSocket = { _, _ -> FakeTransport().apply { push(ready) } }).run(url)
                CheckStage.entries.forEach { assertIs<StageResult.Passed>(report.results[it], "$version $it") }
                assertNull((report.results[CheckStage.Server] as StageResult.Passed).warning, version)
            }
        }
    }

    @Test
    fun aMissingChatEndpointPointsAtTheProxy() = runTest {
        val report = check(openSocket = { _, _ -> throw HandshakeRejectedException(404, RuntimeException("404")) }).run(url)

        val live = assertIs<StageResult.Failed>(report.results[CheckStage.Live])
        assertEquals(CheckNote.Kind.NoChatEndpoint, live.problem.kind)
        assertEquals(CheckNote.Kind.FixProxyForwardsWs, live.fix.kind)
    }

    @Test
    fun anUnreachableServerStopsAtTheFirstStageWithATailscaleFix() = runTest {
        val report = check(statusUp = false).run(url)

        assertEquals(CheckStage.Server, report.failedStage)
        assertEquals(CheckNote.Kind.FixTailscale, (report.results[CheckStage.Server] as StageResult.Failed).fix.kind)
        assertIs<StageResult.Skipped>(report.results[CheckStage.SignIn])
        assertIs<StageResult.Skipped>(report.results[CheckStage.Live])
    }

    @Test
    fun aReachableServerDoesNotImplyASignIn() = runTest {
        val report = check(signedIn = false).run(url)

        assertIs<StageResult.Passed>(report.results[CheckStage.Server])
        assertEquals(CheckStage.SignIn, report.failedStage)
        assertEquals(CheckNote.Kind.FixSignInPasswordOrBrowser, (report.results[CheckStage.SignIn] as StageResult.Failed).fix.kind)
        assertIs<StageResult.Skipped>(report.results[CheckStage.Live])
    }

    @Test
    fun aRefusedChatUpgradeFailsOnlyTheLiveStage() = runTest {
        val report = check(openSocket = { _, _ -> throw HandshakeRejectedException(403, RuntimeException("403")) }).run(url)

        assertIs<StageResult.Passed>(report.results[CheckStage.Server])
        assertIs<StageResult.Passed>(report.results[CheckStage.SignIn])
        assertEquals(CheckStage.Live, report.failedStage)
        assertEquals(CheckNote.Kind.ChatGuarded, (report.results[CheckStage.Live] as StageResult.Failed).problem.kind)
    }

    @Test
    fun aChatUpgradeSentToALoginPagePointsAtCloudflareAccess() = runTest {
        val report = check(openSocket = { _, _ -> throw HandshakeRejectedException(302, RuntimeException("302")) }).run(url)

        val live = assertIs<StageResult.Failed>(report.results[CheckStage.Live])
        assertEquals(CheckNote(CheckNote.Kind.ChatLoginRedirect, listOf("302")), live.problem)
        assertEquals(CheckNote.Kind.FixAccessTokenOrProxy, live.fix.kind)
    }

    @Test
    fun aSocketThatNeverSaysReadyFailsTheLiveStage() = runTest {
        val report = check(openSocket = { _, _ -> FakeTransport() }).run(url)

        assertEquals(CheckStage.Live, report.failedStage)
        assertEquals(CheckNote.Kind.NeverReady, (report.results[CheckStage.Live] as StageResult.Failed).problem.kind)
    }

    @Test
    fun theReachFixFollowsTheKindOfAddress() {
        assertEquals(CheckNote.Kind.FixTailscale, reachFix(GatewayUrl.parse("hermes.tail1234.ts.net")).kind)
        assertEquals(CheckNote.Kind.FixLocalNetwork, reachFix(GatewayUrl.parse("192.168.1.20:9119")).kind)
        assertEquals(CheckNote.Kind.FixHttps, reachFix(GatewayUrl.parse("https://hermes.example.com")).kind)
    }

    @Test
    fun aLoopbackAddressIsCalledOutAsThisPhone() {
        listOf("localhost:9119", "127.0.0.1:9119", "http://[::1]:9119").forEach {
            assertEquals(CheckNote.Kind.FixLoopback, reachFix(GatewayUrl.parse(it)).kind, it)
        }
    }

    @Test
    fun httpsOnAPrivateNameGetsTheCertificateFix() {
        assertEquals(CheckNote.Kind.FixHttps, reachFix(GatewayUrl.parse("https://hermes.lan")).kind)
        assertEquals(CheckNote.Kind.FixTailscale, reachFix(GatewayUrl.parse("https://hermes.tail1234.ts.net")).kind)
    }

    @Test
    fun aFailedProbeSkipsTheLaterStages() {
        val results = ProbeResult.Unreachable(url, "Connection refused").serverOnlyResults()

        assertIs<StageResult.Failed>(results[CheckStage.Server])
        assertIs<StageResult.Skipped>(results[CheckStage.SignIn])
        assertIs<StageResult.Skipped>(results[CheckStage.Live])
    }

    @Test
    fun aCertDemandingServerFailsOnlyTheFirstStageWithACertFix() {
        val results = ProbeResult.ClientCertRequired(url, "Received fatal alert: certificate_required").serverOnlyResults()

        val server = assertIs<StageResult.Failed>(results[CheckStage.Server])
        assertEquals(CheckNote.Kind.ServerCertRequired, server.problem.kind)
        assertEquals(CheckNote.Kind.FixClientCert, server.fix.kind)
        assertIs<StageResult.Skipped>(results[CheckStage.SignIn])
        assertIs<StageResult.Skipped>(results[CheckStage.Live])
    }

    @Test
    fun aCertDemandingSocketFailsOnlyTheLiveStageWithACertFix() = runTest {
        val failure = javax.net.ssl.SSLHandshakeException("Received fatal alert: bad_certificate")
        val report = check(openSocket = { _, _ -> throw failure }).run(url)

        assertIs<StageResult.Passed>(report.results[CheckStage.Server])
        assertIs<StageResult.Passed>(report.results[CheckStage.SignIn])
        assertEquals(CheckStage.Live, report.failedStage)
        val live = assertIs<StageResult.Failed>(report.results[CheckStage.Live])
        assertEquals(CheckNote.Kind.ChatCertRequired, live.problem.kind)
        assertEquals(CheckNote.Kind.FixClientCert, live.fix.kind)
    }

    @Test
    fun aSocketErrorIsShownWithoutTheAddressItCarried() = runTest {
        val failure = IllegalStateException("Unexpected end of stream on wss://hermes.example.ts.net/api/ws?ticket=SECRET-TICKET")
        val report = check(openSocket = { _, _ -> throw failure }).run(url)

        val live = assertIs<StageResult.Failed>(report.results[CheckStage.Live])
        assertEquals(CheckNote.Kind.ChatFailed, live.problem.kind)
        assertEquals(listOf("Unexpected end of stream on hermes.example.ts.net"), live.problem.args)
    }

    @Test
    fun aReachableProbeLeavesTheLaterStagesToSignIn() = runTest {
        val probe = GatewayProbe(
            createHttpClient(MockEngine { respond("""{"version":"0.42.0","auth_required":true,"auth_providers":["basic"]}""", HttpStatusCode.OK, json) }),
        )
        val results = probe.probe(url).serverOnlyResults()

        assertEquals(setOf(CheckStage.Server), results.keys)
        assertIs<StageResult.Passed>(results[CheckStage.Server])
    }

    @Test
    fun signInAndLiveStagesNamePangolinTokenRefusal() = runTest {
        val httpsUrl = GatewayUrl.parse("https://hermes.example.com")
        val tokens = AccessTokens(InMemoryKeyValueStore())
        tokens.setPangolin(httpsUrl.host, PangolinAccessToken("p-id", "p-secret"))

        suspend fun runWithRefusalOn(path: String): ConnectionReport {
            val http = createHttpClient(
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        path -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://pangolin.example.com/auth"))
                        "/api/status" -> respond("""{"version":"0.23.4","auth_required":true,"auth_providers":["basic"]}""", HttpStatusCode.OK, json)
                        "/api/auth/me" -> respond("""{"display_name":"Zed"}""", HttpStatusCode.OK, json)
                        else -> respondError(HttpStatusCode.NotFound)
                    }
                },
                access = tokens,
            )
            val cc = ConnectionCheck(GatewayProbe(http), AuthApi(http, PersistentCookiesStorage(InMemoryKeyValueStore())), { _, _ -> FakeTransport() })
            return cc.run(httpsUrl)
        }

        val signInReport = runWithRefusalOn("/api/auth/me")
        val signIn = assertIs<StageResult.Failed>(signInReport.results[CheckStage.SignIn])
        assertEquals(CheckNote(CheckNote.Kind.PangolinTokenRefused, listOf("302")), signIn.problem)
        assertEquals(CheckNote.Kind.FixCheckPangolinToken, signIn.fix.kind)

        val liveReport = runWithRefusalOn("/api/auth/ws-ticket")
        val live = assertIs<StageResult.Failed>(liveReport.results[CheckStage.Live])
        assertEquals(CheckNote(CheckNote.Kind.PangolinTokenRefused, listOf("302")), live.problem)
        assertEquals(CheckNote.Kind.FixCheckPangolinToken, live.fix.kind)
    }
}
