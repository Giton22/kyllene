package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.connection.GatewayConnection
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.network.createHttpClient
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.voice.Recording
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.core.voice.VoiceActivity
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import dev.hermeskotlin.core.voice.VoiceRecorder
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Tests the app/service-scoped [PhoneBackgroundVoiceOwner] and [BackgroundWakeVoiceKeepAlive] over real
 * [ChatHost], [GatewayRepository], [AuthApi], and [VoiceController] instances without any Activity or ViewModel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneBackgroundVoiceOwnerTest {

    private class FakeRecorder : VoiceRecorder {
        var calls = 0
        var lastActivity: VoiceActivity? = null
        var recorderDispatcher: ContinuationInterceptor? = null

        override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording {
            calls++
            lastActivity = activity
            recorderDispatcher = currentCoroutineContext()[ContinuationInterceptor]
            awaitCancellation()
        }

        override fun finish() = Unit
    }

    private class FakePlayer : SpeechPlayer {
        override suspend fun play(audio: SpokenAudio) = Unit
    }

    private class FakeVoiceKeepAlive(private val admit: Boolean) : VoiceKeepAlive {
        var holdCalls = 0
        var releaseCalls = 0
        var onEnd: (() -> Unit)? = null
        var onLost: (() -> Unit)? = null
        var admitted = admit

        fun denyPending() {
            admitted = false
            onLost?.invoke()
        }

        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
            holdCalls++
            if (!admit) return false
            this.onEnd = onEnd
            this.onLost = onLost
            return true
        }

        override fun release() {
            releaseCalls++
            onEnd = null
        }
    }

    private class Fixture(
        val host: ChatHost,
        val gateways: GatewayRepository,
        val tokens: NativeTokens,
        val settings: SettingsStore,
        val recorder: FakeRecorder,
        val userVoiceKeepAlive: FakeVoiceKeepAlive,
        val bridgeKeepAlive: BackgroundWakeVoiceKeepAlive,
        val owner: PhoneBackgroundVoiceOwner,
        val gateway: GatewayUrl,
    )

    private suspend fun TestScope.createFixture(
        dispatcher: CoroutineDispatcher,
        phoneLive: Boolean = false,
        admitUserVoiceService: Boolean = false,
        locked: Boolean = false,
        canRecord: () -> Boolean = { true },
        standbyArmed: MutableStateFlow<Boolean> = MutableStateFlow(true),
        admissionPending: Boolean = false,
    ): Fixture {
        val gateway = GatewayUrl.parse("https://hermes.example")
        val cookies = PersistentCookiesStorage(InMemoryKeyValueStore())
        val tokens = NativeTokens(InMemoryKeyValueStore())
        val http = createHttpClient(MockEngine { respond("", HttpStatusCode.ServiceUnavailable) }, cookies)
        val auth = AuthApi(http, cookies, tokens)
        val connection = GatewayConnection(auth, { _, _ -> awaitCancellation() }, backgroundScope)
        val sessions = SessionsApi(http)
        val audio = AudioApi(http)
        val host = ChatHost(connection, sessions, backgroundScope)
        val gateways = GatewayRepository(InMemoryKeyValueStore())
        val settings = SettingsStore(InMemoryKeyValueStore(), backgroundScope)
        settings.update { it.copy(phoneWake = true, phoneWakeBackground = true, phoneLive = phoneLive, wakePhrases = "nova") }

        gateways.save(SavedGateway(gateway.value))
        tokens.set(gateway, NativeSession(accessToken = "access-1", refreshToken = "refresh-1"))
        host.open(gateway, storedSessionId = "chat-verified-1", title = "Work")

        val recorder = FakeRecorder()
        val userVoiceKeepAlive = FakeVoiceKeepAlive(admit = admitUserVoiceService)
        if (admissionPending) userVoiceKeepAlive.admitted = false
        val bridgeKeepAlive = BackgroundWakeVoiceKeepAlive(userVoiceKeepAlive, standbyArmed, { userVoiceKeepAlive.admitted })
        val owner = PhoneBackgroundVoiceOwner(
            host = host,
            gateways = gateways,
            auth = auth,
            connection = connection,
            settings = settings,
            audio = audio,
            recorder = recorder,
            player = FakePlayer(),
            appScope = backgroundScope,
            keepAlive = bridgeKeepAlive,
            deviceLock = DeviceLock { locked },
            canRecord = canRecord,
            standbyArmed = standbyArmed,
            canPlaySpeech = { true },
            dispatcher = dispatcher,
        )
        runCurrent()
        return Fixture(host, gateways, tokens, settings, recorder, userVoiceKeepAlive, bridgeKeepAlive, owner, gateway)
    }

    @Test
    fun verifiedExistingSessionStartsTalkInBackgroundWithoutActivityOrViewModel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val f = createFixture(dispatcher, phoneLive = false, admitUserVoiceService = false)
        assertFalse(WakeTarget.canWake, "no ChatScreen or ViewModel is bound")

        val accepted = f.owner.startWake(endMs = 2_500)
        assertTrue(accepted)
        runCurrent()

        assertTrue(f.owner.chat.value.manual, "Phone Live off must start Talk mode")
        assertNotEquals(VoicePhase.Off, f.owner.chat.value.phase, "real VoiceController must leave Off")
        assertEquals(1, f.recorder.calls, "real VoiceController must open VoiceRecorder for the wake turn")
        assertSame(dispatcher, f.recorder.recorderDispatcher, "native capture must use the owner's dispatcher, not the app scope's")
        assertEquals(2_500L, f.recorder.lastActivity?.silenceMs)
        assertTrue(VoiceMedia.busyNow(), "active background voice turn must report busy on VoiceMedia")

        f.owner.voice.stopChat()
        runCurrent()
    }

    @Test
    fun phoneLiveSelectionUsesLiveModeWithoutChainedFallbackWhenUnavailable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val f = createFixture(dispatcher, phoneLive = true, admitUserVoiceService = true)

        assertTrue(f.owner.startWake(endMs = 2_500))
        runCurrent()

        assertEquals(0, f.recorder.calls, "Phone Live on must never fall back to chained Talk recording")
        assertNotNull(f.owner.chat.value.error, "unavailable Live mode must surface its error without fallback")
    }

    @Test
    fun stopOnStandbyCancelsUnpromotedCaptureButPreservesUserOwnedVoice() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)

        // Case A: unpromoted feature-owned capture (VoiceCallService refused; riding wake standby).
        val unpromoted = createFixture(dispatcher, phoneLive = false, admitUserVoiceService = false)
        assertTrue(unpromoted.owner.startWake(2_500))
        runCurrent()
        assertFalse(unpromoted.bridgeKeepAlive.isPromotedToUserVoice)
        assertNotEquals(VoicePhase.Off, unpromoted.owner.chat.value.phase)

        unpromoted.owner.onStandbyStopped()
        runCurrent()
        assertEquals(VoicePhase.Off, unpromoted.owner.chat.value.phase, "Stop must cancel unpromoted feature-owned capture")

        // Case B: promoted user-owned Talk session (VoiceCallService admitted).
        val promoted = createFixture(dispatcher, phoneLive = false, admitUserVoiceService = true)
        assertTrue(promoted.owner.startWake(2_500))
        runCurrent()
        assertTrue(promoted.bridgeKeepAlive.isPromotedToUserVoice)
        assertNotEquals(VoicePhase.Off, promoted.owner.chat.value.phase)

        promoted.owner.onStandbyStopped()
        runCurrent()
        assertNotEquals(VoicePhase.Off, promoted.owner.chat.value.phase, "Stop on wake standby must not stop user-owned Talk/Live")
        assertEquals(0, promoted.userVoiceKeepAlive.releaseCalls)

        promoted.owner.voice.stopChat()
        runCurrent()
    }

    @Test
    fun asynchronouslyDeniedPromotionLeavesCaptureBoundToActualStandby() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val f = createFixture(dispatcher, admitUserVoiceService = true, admissionPending = true)
        assertTrue(f.owner.startWake(2_500))
        runCurrent()
        assertEquals(1, f.recorder.calls)
        assertFalse(f.bridgeKeepAlive.isPromotedToUserVoice, "queued is not admitted")
        f.userVoiceKeepAlive.denyPending()
        runCurrent()
        assertNotEquals(VoicePhase.Off, f.owner.chat.value.phase, "admitted wake standby still backs capture")
        f.owner.onStandbyStopped()
        runCurrent()
        assertEquals(VoicePhase.Off, f.owner.chat.value.phase)
    }

    @Test
    fun micRevocationWithoutASettingsOrScreenTransitionCancelsOnlyThePendingRecording() = runTest {
        var micAllowed = true
        val f = createFixture(StandardTestDispatcher(testScheduler), canRecord = { micAllowed })
        assertTrue(f.owner.startWake(2_500))
        runCurrent()
        assertEquals(1, f.recorder.calls)
        micAllowed = false
        advanceTimeBy(251)
        runCurrent()
        assertEquals(VoicePhase.Off, f.owner.chat.value.phase)
        assertFalse(f.owner.startWake(2_500))
    }

    @Test
    fun refusesUnknownStaleUnauthenticatedOrLockedProvenanceWithoutInventingChat() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)

        // No open chat in ChatHost: refuses and never invents a chat.
        val noChat = createFixture(dispatcher)
        noChat.host.close()
        runCurrent()
        assertNull(noChat.host.session.value)
        assertFalse(noChat.owner.startWake(2_500))
        runCurrent()
        assertNull(noChat.host.session.value)
        assertEquals(0, noChat.recorder.calls)

        // Draft chat with null storedSessionId: refuses instead of creating a new session on gateway.
        val draft = createFixture(dispatcher)
        draft.host.open(draft.gateway, storedSessionId = null, title = null)
        runCurrent()
        assertFalse(draft.owner.startWake(2_500))
        runCurrent()
        assertEquals(0, draft.recorder.calls)

        // Stale account/profile ownerVersion: refuses.
        val staleOwner = createFixture(dispatcher)
        staleOwner.host.invalidateOwner()
        assertFalse(staleOwner.owner.startWake(2_500))
        runCurrent()
        assertEquals(0, staleOwner.recorder.calls)

        // Mismatched current gateway: refuses.
        val wrongGateway = createFixture(dispatcher)
        wrongGateway.gateways.save(SavedGateway("https://other.example"))
        assertTrue(wrongGateway.owner.startWake(2_500))
        runCurrent()
        assertEquals(VoicePhase.Off, wrongGateway.owner.chat.value.phase)
        assertEquals(0, wrongGateway.recorder.calls)

        // Signed out (no stored token/cookie): refuses.
        val signedOut = createFixture(dispatcher)
        signedOut.tokens.set(signedOut.gateway, null)
        assertTrue(signedOut.owner.startWake(2_500))
        runCurrent()
        assertEquals(VoicePhase.Off, signedOut.owner.chat.value.phase)
        assertEquals(0, signedOut.recorder.calls)

        // Locked device: refuses.
        val locked = createFixture(dispatcher, locked = true)
        assertFalse(locked.owner.startWake(2_500))
        runCurrent()
        assertEquals(0, locked.recorder.calls)
    }
}
