package dev.hermeskotlin.ui.assistant

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.storage.KeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceRecorder
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Cookie
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame

class AssistantPanelModelTest {

    private val home = SavedGateway("http://100.64.0.1:9119")
    private val work = SavedGateway("https://hermes.work.example")

    private val store = InMemoryKeyValueStore()
    private val cookies = PersistentCookiesStorage(store)
    private val gateways = GatewayRepository(store)
    private val profiles = ProfileStore(store)

    // The connection waits on its ticket for good (a retry loop would keep the test clock busy, so a missed
    // chat would hang instead of time out); every other call fails.
    private val client = createHttpClient(
        MockEngine { request ->
            if (request.url.encodedPath.endsWith("ws-ticket")) awaitCancellation()
            respond("", HttpStatusCode.ServiceUnavailable)
        },
        cookies,
    )
    private val auth = AuthApi(client, cookies)

    private object Silent : VoiceRecorder, SpeechPlayer {
        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit) =
            Recording(byteArrayOf(), "audio/wav", false)

        override fun finish() = Unit

        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private fun TestScope.model(
        profiles: ProfileStore = this@AssistantPanelModelTest.profiles,
        gateways: GatewayRepository = this@AssistantPanelModelTest.gateways,
        auth: AuthApi = this@AssistantPanelModelTest.auth,
    ): AssistantPanelModel {
        val connection = GatewayConnection(auth, openSocket = { _, _ -> error("no socket in tests") }, scope = backgroundScope)
        return AssistantPanelModel(
            gateways, auth, profiles, connection, SessionsApi(client), AudioApi(client), Silent, Silent, backgroundScope,
        )
    }

    /** [store], with the picked profiles' reads held while [hold]'s answer is open, holding what they read. */
    private class HeldStore(private val store: KeyValueStore) : KeyValueStore {
        private var held: CompletableDeferred<Unit>? = null

        fun hold(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { held = it }

        override suspend fun get(key: String): String? {
            val value = store.get(key)
            if (key.startsWith("profile.")) held?.await()
            return value
        }

        override suspend fun put(key: String, value: String) = store.put(key, value)

        override suspend fun remove(key: String) = store.remove(key)
    }

    /**
     * [store], whose picked profiles can't be read while [failing] (on any gateway, or only the one [failingOn] names);
     * a read held by [hold] fails once let go if [failAfterHold].
     */
    private class FailingStore(private val store: KeyValueStore) : KeyValueStore {
        var failing = false
        var failingOn: String? = null
        var failAfterHold = false
        private var held: CompletableDeferred<Unit>? = null

        fun hold(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { held = it }

        override suspend fun get(key: String): String? {
            if (!key.startsWith("profile.")) return store.get(key)
            val value = store.get(key)
            held?.let { wait ->
                held = null
                wait.await()
                if (failAfterHold) throw IllegalStateException("store unreadable")
            }
            if (failing && failingOn.let { it == null || key.contains(it) }) throw IllegalStateException("store unreadable")
            return value
        }

        override suspend fun put(key: String, value: String) = store.put(key, value)

        override suspend fun remove(key: String) = store.remove(key)
    }

    private suspend fun signedIn(gateway: SavedGateway) =
        cookies.addCookie(Url(gateway.url + "/"), Cookie("hermes_session_at", "token", path = "/"))

    @Test
    fun aCallUpAfterHeraldSwitchedGatewaysStartsTheChatOnTheNewOne() = runTest {
        gateways.save(home)
        signedIn(home)
        gateways.save(work)
        signedIn(work)
        gateways.select(home.url)
        val model = model()
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }

        // Herald switches to the other gateway while the panel is hidden, then the user calls it up again.
        gateways.select(work.url)
        model.begin(expectText = false, expectScreenshot = false)

        val next = model.session.first { it != null && it !== first }
        assertNotNull(next)
        assertNotSame(first, next)
        model.close()
    }

    @Test
    fun aCallUpOnTheSameGatewayKeepsAnUnusedChat() = runTest {
        gateways.save(home)
        signedIn(home)
        val model = model()
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }

        model.begin(expectText = false, expectScreenshot = false)
        model.phase.first { it == AssistantPhase.Ready }

        assertEquals(first, model.session.value)
        model.close()
    }

    /** Dictation is over, the turn hasn't started: the question waits on the screenshot and is still on its way. */
    @Test
    fun aQuestionWaitingOnTheScreenshotIsOnItsWay() = runTest {
        gateways.save(home)
        signedIn(home)
        val model = model()
        model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }
        model.begin(expectText = false, expectScreenshot = true)
        model.setIncludeScreen(true)
        model.composer.setTextAndPlaceCursorAtEnd("What's this?")

        model.send {}
        runCurrent()
        assertEquals(1, model.sending.value)
        advanceTimeBy(1_000)
        assertEquals(1, model.sending.value, "still waiting on the screenshot")
        // The screenshot never comes: the question goes without it (here it can't: no socket) and is on its way no longer.
        advanceTimeBy(2_000)
        model.sending.first { it == 0 }
        model.close()
    }

    /** A slow send from an earlier call-up must not keep the next idle call-up holding the screen. */
    @Test
    fun aNewCallUpDoesNotCountAnEarlierCallUpsInFlightSend() = runTest {
        gateways.save(home)
        signedIn(home)
        val model = model()
        model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }
        model.begin(expectText = false, expectScreenshot = true)
        model.setIncludeScreen(true)
        model.composer.setTextAndPlaceCursorAtEnd("What's this?")

        model.send {}
        runCurrent()
        assertEquals(1, model.sending.value)

        // The user dismisses the panel and calls it up fresh while the earlier send still waits on the screenshot.
        model.begin(expectText = false, expectScreenshot = false)
        assertEquals(0, model.sending.value, "new call-up must not inherit an earlier call-up's in-flight send")

        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(0, model.sending.value)
        model.close()
    }

    @Test
    fun aCallUpWaitsInLoadingWhileThePickIsReadThenKeepsTheChat() = runTest {
        // The pick read from storage takes a while (a keystore read on Android): held here until let go.
        val slow = HeldStore(store)
        gateways.save(home)
        signedIn(home)
        ProfileStore(slow).set(home.gatewayUrl, "coder")
        val model = model(ProfileStore(slow))
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()

        val read = slow.hold()
        model.begin(expectText = false, expectScreenshot = false)
        runCurrent()
        // Nothing on this call-up reaches the chat before the pick is known.
        assertEquals(AssistantPhase.Loading, model.phase.value)

        read.complete(Unit)
        model.phase.first { it == AssistantPhase.Ready }
        assertEquals(first, model.session.value)
        model.close()
    }

    @Test
    fun aCallUpAfterKylleneSwitchedProfilesStartsTheChatInTheNewOne() = runTest {
        gateways.save(home)
        signedIn(home)
        profiles.set(home.gatewayUrl, "coder")
        val model = model()
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()
        assertEquals("coder", first?.profile)

        // Kyllene switches to another profile while the panel is hidden, then the user calls it up again.
        profiles.set(home.gatewayUrl, "writer")
        runCurrent()
        model.begin(expectText = false, expectScreenshot = false)
        // Not Ready on the old chat meanwhile: the call-up's listening waits for the new one.
        assertEquals(AssistantPhase.Loading, model.phase.value)

        val next = model.session.first { it != null && it !== first }
        assertEquals("writer", next?.profile)
        assertEquals(AssistantPhase.Ready, model.phase.first { it == AssistantPhase.Ready })

        // Once taken up, the next call-up keeps the unused chat: the switch isn't taken up again.
        runCurrent()
        model.begin(expectText = false, expectScreenshot = false)
        runCurrent()
        assertEquals(next, model.session.value)
        model.close()
    }

    @Test
    fun aCallUpRightAfterAProfileSwitchStartsTheChatInTheNewOne() = runTest {
        gateways.save(home)
        signedIn(home)
        profiles.set(home.gatewayUrl, "coder")
        val model = model()
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()

        // The call-up comes straight after the pick is saved, before the store's change reaches the panel.
        profiles.set(home.gatewayUrl, "writer")
        model.begin(expectText = false, expectScreenshot = false)
        // Not Ready on the old chat meanwhile: the call-up's listening and sends wait for the pick to be read.
        assertEquals(AssistantPhase.Loading, model.phase.value)
        model.phase.first { it == AssistantPhase.Ready }

        assertNotSame(first, model.session.value)
        assertEquals("writer", model.session.value?.profile)
        model.close()
    }

    @Test
    fun aCallUpDuringTheReadOfAnOldPickTakesUpTheNewOne() = runTest {
        val slow = HeldStore(store)
        gateways.save(home)
        signedIn(home)
        ProfileStore(slow).set(home.gatewayUrl, "coder")
        val model = model(ProfileStore(slow))
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()

        // A call-up's read has "coder" in hand when "writer" is saved (its change not seen by the panel yet), and
        // the user calls the assistant up again before that read returns.
        val read = slow.hold()
        model.begin(expectText = false, expectScreenshot = false)
        runCurrent()
        ProfileStore(store).set(home.gatewayUrl, "writer")
        model.begin(expectText = false, expectScreenshot = false)
        read.complete(Unit)

        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()
        assertEquals("writer", model.session.value?.profile)
        model.close()
    }

    @Test
    fun aGatewaySwitchWhileThePanelTakesUpTheLastOneEndsOnTheNewOne() = runTest {
        val slow = HeldStore(store)
        gateways.save(work)
        gateways.save(home)
        signedIn(home)
        signedIn(work)
        // The panel's first bind reads the pick on home; Kyllene moves to work meanwhile.
        val read = slow.hold()
        val model = model(ProfileStore(slow))
        runCurrent()
        gateways.select(work.url)
        read.complete(Unit)

        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()
        assertEquals(work.gatewayUrl, model.session.value?.gateway)
        model.close()
    }

    @Test
    fun aProfilePickedOnAnotherGatewayKeepsTheChat() = runTest {
        gateways.save(home)
        signedIn(home)
        val model = model()
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()

        profiles.set(work.gatewayUrl, "writer")
        runCurrent()
        model.begin(expectText = false, expectScreenshot = false)
        model.phase.first { it == AssistantPhase.Ready }

        assertEquals(first, model.session.value)
        model.close()
    }

    /** The store throws on a call-up's read of the pick: the chat goes on as the profile it holds, not a spinner for good. */
    @Test
    fun aPickThatCantBeReadOnACallUpKeepsTheChat() = runTest {
        val failing = FailingStore(store)
        gateways.save(home)
        signedIn(home)
        ProfileStore(failing).set(home.gatewayUrl, "coder")
        val model = model(ProfileStore(failing))
        val first = model.session.first { it != null }
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()

        failing.failing = true
        model.begin(expectText = false, expectScreenshot = false)
        model.phase.first { it == AssistantPhase.Ready }
        assertEquals(first, model.session.value)
        assertEquals("coder", model.session.value?.profile)
        model.close()
    }

    /** The store throws while the panel takes a gateway up: it still comes up, as the gateway's launch profile. */
    @Test
    fun aPickThatCantBeReadOnABindStillTakesTheGatewayUp() = runTest {
        val failing = FailingStore(store)
        failing.failing = true
        gateways.save(home)
        signedIn(home)
        val model = model(ProfileStore(failing))

        model.phase.first { it == AssistantPhase.Ready }
        assertEquals(home.gatewayUrl, model.session.value?.gateway)
        assertEquals(null, model.session.value?.profile)
        model.close()
    }

    /** A read of the pick that fails after a call-up overtook it (with a new pick saved) is read again, not given up on. */
    @Test
    fun aFailedReadThatACallUpOvertookIsReadAgain() = runTest {
        val failing = FailingStore(store)
        gateways.save(home)
        signedIn(home)
        ProfileStore(failing).set(home.gatewayUrl, "coder")
        val model = model(ProfileStore(failing))
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()

        val read = failing.hold()
        failing.failAfterHold = true
        model.begin(expectText = false, expectScreenshot = false)
        runCurrent()
        ProfileStore(store).set(home.gatewayUrl, "writer")
        model.begin(expectText = false, expectScreenshot = false)
        read.complete(Unit)

        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()
        assertEquals("writer", model.session.value?.profile)
        model.close()
    }

    /**
     * A bind to another gateway reads its pick, Kyllene goes back to the first one meanwhile, and the first one's pick
     * can't be read: the fallback is the profile of the chat held there, not the other gateway's pick.
     */
    @Test
    fun aFailedReadAfterGoingBackToTheFirstGatewayKeepsItsOwnProfile() = runTest {
        val failing = FailingStore(store)
        gateways.save(work)
        gateways.save(home)
        signedIn(home)
        signedIn(work)
        ProfileStore(failing).set(home.gatewayUrl, "coder")
        ProfileStore(failing).set(work.gatewayUrl, "writer")
        gateways.select(home.url)
        val model = model(ProfileStore(failing))
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()
        assertEquals("coder", model.session.value?.profile)

        // Kyllene moves to work; the call-up's bind reads work's pick ("writer"), held.
        gateways.select(work.url)
        val read = failing.hold()
        model.begin(expectText = false, expectScreenshot = false)
        runCurrent()
        // Back to home before that read returns, where the pick can't be read now.
        gateways.select(home.url)
        failing.failing = true
        failing.failingOn = home.gatewayUrl.toString()
        read.complete(Unit)

        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()
        assertEquals(home.gatewayUrl, model.session.value?.gateway)
        assertEquals("coder", model.session.value?.profile)
        model.close()
    }

    /**
     * A gateway switch and call-up arriving while a bind is reading auth on a signed-out gateway must not settle
     * SignedOut: the bind retries and takes up the signed-in gateway.
     */
    @Test
    fun aCallUpAfterSwitchingToASignedInGatewayDuringASignedOutBindEndsReady() = runTest {
        gateways.save(work)
        signedIn(work)
        gateways.save(home)
        gateways.select(home.url)
        val authHold = CompletableDeferred<Unit>()
        val tokenStore = object : KeyValueStore {
            private var held = true
            override suspend fun get(key: String): String? {
                if (held) {
                    held = false
                    authHold.await()
                }
                return null
            }
            override suspend fun put(key: String, value: String) = Unit
            override suspend fun remove(key: String) = Unit
        }
        val heldAuth = AuthApi(client, cookies, NativeTokens(tokenStore))
        val model = model(auth = heldAuth)
        runCurrent()

        // Kyllene switches to the signed-in gateway and the user calls the assistant up while home's auth read is held.
        gateways.select(work.url)
        model.begin(expectText = false, expectScreenshot = false)
        authHold.complete(Unit)

        val phase = model.phase.first { it != AssistantPhase.Loading }
        assertEquals(AssistantPhase.Ready, phase)
        assertEquals(work.gatewayUrl, model.session.value?.gateway)
        model.close()
    }

    /** A store that throws while reading gateways or auth during bind settles SignedOut instead of staying in Loading. */
    @Test
    fun aStoreThatThrowsReadingGatewaysOrAuthDoesNotStayInLoading() = runTest {
        val broken = object : KeyValueStore {
            override suspend fun get(key: String): String? = throw IllegalStateException("store unreadable")
            override suspend fun put(key: String, value: String) = Unit
            override suspend fun remove(key: String) = Unit
        }
        val brokenGateways = GatewayRepository(broken)
        val brokenAuth = AuthApi(client, PersistentCookiesStorage(broken), NativeTokens(broken))
        val model = model(profiles = ProfileStore(broken), gateways = brokenGateways, auth = brokenAuth)

        val phase = model.phase.first { it != AssistantPhase.Loading }
        assertEquals(AssistantPhase.SignedOut, phase)
        model.close()
    }

    /**
     * A profile change recorded on a signed-out gateway before it is removed is cleared when the panel settles
     * SignedOut, so later call-ups with no gateway do not bounce through Loading again.
     */
    @Test
    fun aProfileChangeBeforeRemovingTheLastGatewayDoesNotLeaveSignedOutReloading() = runTest {
        gateways.save(home)
        val model = model()
        assertEquals(AssistantPhase.SignedOut, model.phase.first { it != AssistantPhase.Loading })
        runCurrent()

        profiles.set(home.gatewayUrl, "writer")
        runCurrent()
        gateways.remove(home.url)

        model.begin(expectText = false, expectScreenshot = false)
        assertEquals(AssistantPhase.SignedOut, model.phase.first { it != AssistantPhase.Loading })
        runCurrent()

        model.begin(expectText = false, expectScreenshot = false)
        assertEquals(AssistantPhase.SignedOut, model.phase.value)
        model.close()
    }

    /**
     * Rapid profile switches and call-ups from another thread while the model runs on Dispatchers.Default always
     * settle on the latest profile, with no stale Ready or lost call-up.
     */
    @Test
    fun rapidProfileSwitchesAndCallUpsAcrossThreadsAlwaysSettleOnTheLatestPick() = runBlocking {
        val localStore = InMemoryKeyValueStore()
        val localCookies = PersistentCookiesStorage(localStore)
        val localGateways = GatewayRepository(localStore)
        val localProfiles = ProfileStore(localStore)
        val localAuth = AuthApi(client, localCookies)
        localGateways.save(home)
        localCookies.addCookie(Url(home.url + "/"), Cookie("hermes_session_at", "token", path = "/"))
        localProfiles.set(home.gatewayUrl, "p0")

        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val connection = GatewayConnection(localAuth, openSocket = { _, _ -> error("no socket in tests") }, scope = appScope)
        val model = AssistantPanelModel(
            localGateways, localAuth, localProfiles, connection, SessionsApi(client), AudioApi(client), Silent, Silent, appScope,
        )
        try {
            withTimeout(5_000) { model.phase.first { it == AssistantPhase.Ready } }
            for (i in 1..40) {
                val target = "p$i"
                localProfiles.set(home.gatewayUrl, target)
                model.begin(expectText = false, expectScreenshot = false)
                if (i % 3 == 0) {
                    val next = "p${i}b"
                    localProfiles.set(home.gatewayUrl, next)
                    model.begin(expectText = false, expectScreenshot = false)
                    withTimeout(5_000) { model.phase.first { it == AssistantPhase.Ready } }
                    assertEquals(next, model.session.value?.profile)
                } else {
                    withTimeout(5_000) { model.phase.first { it == AssistantPhase.Ready } }
                    assertEquals(target, model.session.value?.profile)
                }
            }
        } finally {
            model.close()
            appScope.cancel()
        }
    }

    /**
     * A call-up arriving during a bind to a new gateway whose profile matches the old gateway's profile still moves
     * the session onto the new gateway rather than keeping the old gateway's chat.
     */
    @Test
    fun aCallUpDuringBindToAnotherGatewayWithTheSameProfileStillMovesToThatGateway() = runTest {
        val slow = HeldStore(store)
        gateways.save(work)
        gateways.save(home)
        signedIn(home)
        signedIn(work)
        ProfileStore(slow).set(home.gatewayUrl, "coder")
        ProfileStore(slow).set(work.gatewayUrl, "coder")
        gateways.select(home.url)
        val model = model(ProfileStore(slow))
        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()
        assertEquals(home.gatewayUrl, model.session.value?.gateway)

        gateways.select(work.url)
        val read = slow.hold()
        model.begin(expectText = false, expectScreenshot = false)
        runCurrent()
        model.begin(expectText = false, expectScreenshot = false)
        read.complete(Unit)

        model.phase.first { it == AssistantPhase.Ready }
        runCurrent()
        assertEquals(work.gatewayUrl, model.session.value?.gateway)
        assertEquals("coder", model.session.value?.profile)
        model.close()
    }

    @Test
    fun aSendThatCantGoLeavesTheComposerAsTyped() = runTest {
        val model = model()
        // No gateway, so no chat to send to: the empty item Enter left stays until the send goes ahead.
        model.composer.setTextAndPlaceCursorAtEnd("- milk\n- ")
        model.send { error("A missing chat must leave the keyboard alone") }
        assertEquals("- milk\n- ", model.composer.text.toString())
        model.close()
    }
}
