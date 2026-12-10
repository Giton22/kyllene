package dev.hermeskotlin.wear

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.hermeskotlin.wearlink.WatchRing
import dev.hermeskotlin.wearlink.WearJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * This app's own recording, on a watch without an input screen: [level] while it hears, [error] when it missed.
 * [waiting] while it checks with the phone first, before the microphone opens.
 */
data class Listening(
    val recording: Boolean = false,
    val level: Float = 0f,
    val error: WatchLine? = null,
    val waiting: Boolean = false,
)

/**
 * The talk screen. A tap on the mic opens the watch's own speech recognizer, so only words go to the phone;
 * a watch without one records and the gateway transcribes. Launched with
 * [EXTRA_CALL] (the tile, the complication) it resolves the phone’s default target and calls.
 * With [EXTRA_LISTEN], or as the watch's assistant (`ACTION_ASSIST`), it starts listening at once.
 */
class MainActivity : ComponentActivity() {

    private val app get() = HeraldWatch.of(this)
    private val recorder = WatchRecorder()
    /** Supplies captured audio when testing how a recording is sent. */
    internal var capturedAudio: (suspend () -> ByteArray?)? = null
    private val listening = MutableStateFlow(Listening())
    private var recordingJob: Job? = null
    private var defaultCallJob: Job? = null
    private var permissionDefault: String? = null
    private var permissionRing: WatchRing? = null
    private var callPermissionPending = false
    private var inputGeneration: Long? = null
    private var recognitionGeneration: Long? = null
    private var callGeneration: Long? = null

    /** An answered ring whose call waits to start, with the profile generation it was answered in. */
    private var startingRing: Pair<WatchRing, Long>? = null

    /** A call whose microphone was just allowed, while it checks the phone before it starts. */
    private var grantJob: Job? = null

    private val recognize = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val said = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        val generation = recognitionGeneration
        recognitionGeneration = null
        app.wake.externalRecognizerFinished()
        if (!said.isNullOrEmpty()) completeInput(generation) { app.link.ask(said) }
    }

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) completeInput(inputGeneration, action = ::record) else listening.value = Listening(error = NEEDS_MICROPHONE)
    }

    private val callMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = permissionDefault
        val ring = permissionRing
        val pending = callPermissionPending
        permissionDefault = null
        permissionRing = null
        callPermissionPending = false
        if (granted && pending) {
            grantJob = completeInput(inputGeneration, ring) { launchCall(target, ring) }
        } else {
            ring?.let { app.link.cancelScopedPickup(it.requestId) }
            if (!granted) listening.value = Listening(error = NEEDS_MICROPHONE)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getString(EXTRA_SCOPED_RING)
            ?.let { WearJson.decode<WatchRing>(it.encodeToByteArray()) }
            ?.let {
                permissionRing = it
                callPermissionPending = true
                inputGeneration = savedInstanceState.getLong(STATE_RING_GENERATION)
            }
        // A configuration change found a ring's call waiting to start: it goes on from here, where the watch still
        // has that pickup to take (launchCall).
        savedInstanceState?.getString(STATE_STARTING_RING)
            ?.let { WearJson.decode<WatchRing>(it.encodeToByteArray()) }
            ?.let { launchCall(ring = it, generation = savedInstanceState.getLong(STATE_STARTING_GENERATION)) }
        setContent {
            HeraldWatchApp(
                link = app.link,
                store = app.store,
                speech = app.speech,
                listening = listening,
                onMic = ::talk,
                onFinishRecording = recorder::finish,
                onDismissListeningError = { listening.value = Listening() },
            )
        }
        // How the phone stands, for the dot at the top edge: asked again now and then while the app is in sight.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (app.link.synchronizeProfile()) app.link.refreshChats()
                while (true) {
                    delay(PHONE_CHECK_MS)
                    app.link.refreshPhone()
                }
            }
        }
        lifecycleScope.launch {
            var previous = app.link.profileReset.value
            app.link.profileReset.collect { generation ->
                if (generation == previous) return@collect
                previous = generation
                recordingJob?.cancel()
                permissionDefault = null
                cancelPermissionRing()
                callPermissionPending = false
                inputGeneration = null
                // A shortcut waiting for its first check survives that check's initial reset.
                if (callGeneration != null && callGeneration != generation) defaultCallJob?.cancel()
                callGeneration = null
                listening.value = Listening()
            }
        }
        // The wake phrase starts here while the app shows, and doesn't listen over the app's own recording.
        app.wake.inApp = wakeStart
        lifecycleScope.launch { listening.collect { app.wake.appRecording.value = it.recording } }
        // A call keeps the screen on: with it off, the activity stops, and the call with it.
        lifecycleScope.launch {
            app.link.call.collect { call ->
                if (call?.active == true) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        if (savedInstanceState == null) {
            handle(intent)
            // Hermes rings the watch when it needs an answer, which takes notifications. Asked once; a no stays a no.
            if (Build.VERSION.SDK_INT >= 33 && !app.rings.canRing && !app.store.askedToRing) {
                app.store.askedToRing = true
                notificationsAllowed.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        startingRing?.let { (ring, generation) ->
            outState.putString(STATE_STARTING_RING, WearJson.encode(ring).decodeToString())
            outState.putLong(STATE_STARTING_GENERATION, generation)
        }
        val ring = permissionRing ?: return
        val generation = inputGeneration ?: return
        outState.putString(EXTRA_SCOPED_RING, WearJson.encode(ring).decodeToString())
        outState.putLong(STATE_RING_GENERATION, generation)
    }

    override fun onStart() {
        super.onStart()
        app.callDisplay.refresh()
        app.wake.appShown()
    }

    /**
     * The wake phrase was heard with the app showing, and its recognizer has let go of the microphone (allowed
     * already: it only listens then, so nothing is asked here). As the mic: a live call with Talk live on and the
     * gateway live, else one recorded request that ends on the wake setting's quiet spell ([endMs]). Either only in
     * the chat selected as the phrase was heard, while it still is. Its setup (true once it records or calls, false
     * when it can't), or null when it didn't start.
     */
    private val wakeStart: (Int, WatchChatChoice) -> Deferred<Boolean>? = { endMs, chat -> wake(endMs, chat) }

    private fun wake(endMs: Int, chat: WatchChatChoice): Deferred<Boolean>? {
        val wakeClaim = app.link.grantedClaim ?: return null
        if (recordingJob?.isActive == true || recognitionGeneration != null || app.link.call.value?.active == true) return null
        // Another chat chosen since the phrase was heard: it isn't the one to start in.
        if (!chat.sameChat(app.store.chat.value)) return null
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
        dropWaitingCall()
        permissionDefault = null
        callPermissionPending = false
        callGeneration = null
        val setup = lifecycleScope.async {
            if (!ready()) return@async false
            inputGeneration = app.link.profileReset.value
            if (app.link.liveVoice.value && app.store.live.value) {
                app.link.dismissCall()
                listening.value = Listening()
                // Started only if the link took it (not turned down, as for a bot that can't call).
                startOwnedCall(wakeChat = chat, wakeClaim = wakeClaim) && app.link.call.value?.active == true
            } else {
                // Nothing of the last reply may play while it records.
                app.link.quiet()
                val opened = CompletableDeferred<Boolean>()
                record(endMs.toLong(), chat, opened, wakeClaim)
                // Started once it has the microphone.
                opened.await()
            }
        }
        defaultCallJob = setup
        return setup
    }

    private val notificationsAllowed = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        // Debug builds take a typed question from adb (`--es ask "…"`), for trying a turn on an emulator without a mic.
        val typed = if (BuildConfig.DEBUG) intent.getStringExtra(EXTRA_DEBUG_ASK) else null
        when {
            !typed.isNullOrBlank() -> app.link.ask(typed)
            intent.getBooleanExtra(EXTRA_CALL, false) -> defaultCall()
            intent.getStringExtra(EXTRA_ANSWER_CALL) == app.callToken -> {
                val ring = intent.getStringExtra(EXTRA_SCOPED_RING)?.let {
                    WearJson.decode<WatchRing>(it.encodeToByteArray())?.takeIf { ring -> ring.scope != null } ?: return
                }
                call(ring)
            }
            AssistEntry.asksToListen(intent.action, intent.getBooleanExtra(EXTRA_LISTEN, false)) -> talk()
        }
    }

    /** A ring answered: a live call in its chat, whatever the talk setting, since that's how the question is asked. */
    private fun call(ring: WatchRing?) {
        dropWaitingCall()
        permissionDefault = null
        cancelPermissionRing()
        callPermissionPending = true
        inputGeneration = app.link.profileReset.value
        app.link.dismissCall()
        listening.value = Listening()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            launchCall(ring = ring)
        } else {
            permissionRing = ring
            callMicrophone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onStop() {
        super.onStop()
        app.wake.appHidden()
        // Out of sight, a recording or a call would go on hearing the room.
        recordingJob?.cancel()
        if (!isChangingConfigurations) {
            defaultCallJob?.cancel()
            permissionDefault = null
            // Wear's full-screen permission prompt can stop this activity before it returns a result.
            if (permissionRing == null) callPermissionPending = false
            app.link.endForegroundCall()
        }
    }

    /**
     * [generation]: the phone's profile generation [ring] was answered in. A ring's call starts only from the pickup
     * this takes from [WatchLink]: one given back, started, or answered before the app was last started is left alone,
     * before anything is asked of the microphone and before what the screen is doing now is stopped for it.
     */
    private fun launchCall(target: String? = null, ring: WatchRing? = null, generation: Long = app.link.profileReset.value) {
        val pickup = ring?.let { it to generation }
        if (pickup != null && !app.link.holdPickup(pickup.first, pickup)) return
        defaultCallJob?.cancel()
        startingRing = pickup
        defaultCallJob = lifecycleScope.launch {
            var started = false
            try {
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
                started = startOwnedCall(target, pickup)
            } finally {
                val held = pickup != null && startingRing === pickup
                if (held) startingRing = null
                // A configuration change leaves the pickup this activity still held to the one made next, which
                // has it saved and takes it over.
                if (!started && pickup != null && !(held && isChangingConfigurations)) {
                    app.link.releasePickup(pickup.first.requestId, pickup)
                }
            }
        }
    }

    /**
     * True once the call was handed to [WatchLink.startCall], which then owns the ring's pickup. For an answered ring
     * ([pickup], with the profile generation it was answered in) only while this still holds that pickup, checked
     * before the microphone is asked for and again at the handover, and never after the phone's profile moved on. For a
     * wake ([wakeChat], the chat selected as its phrase was heard) only while that chat is still selected, checked alike.
     */
    private suspend fun startOwnedCall(target: String? = null, pickup: Pair<WatchRing, Long>? = null,
        wakeChat: WatchChatChoice? = null, wakeClaim: String? = null): Boolean {
        fun mayStart() = (pickup == null ||
            (pickup.second == app.link.profileReset.value && app.link.holdsPickup(pickup.first.requestId, pickup))) &&
            (wakeChat == null || wakeChat.sameChat(app.store.chat.value))
        if (!mayStart()) return false
        val lease = app.wake.acquireForegroundMic() ?: return false
        try {
            if (app.link.call.value?.active == true || !app.wake.allowed()) return false
            if (!mayStart()) return false
            app.link.startCall(target, pickup?.first, wakeClaim = wakeClaim)
            return true
        } finally {
            lease.close()
        }
    }

    override fun onDestroy() {
        if (app.wake.inApp === wakeStart) app.wake.inApp = null
        app.wake.appRecording.value = false
        if (!isChangingConfigurations) cancelPermissionRing()
        // Gone for good, it can't get the system recognizer's result: the microphone it held for that goes too.
        if (isFinishing && recognitionGeneration != null) {
            recognitionGeneration = null
            app.wake.externalRecognizerFinished()
        }
        super.onDestroy()
    }

    /** The mic: a live call when the gateway talks live and it's on, else listening for one ask. */
    private fun defaultCall() {
        dropWaitingCall()
        permissionDefault = null
        cancelPermissionRing()
        callPermissionPending = false
        callGeneration = null
        defaultCallJob = lifecycleScope.launch {
            if (!ready()) return@launch
            callGeneration = app.link.profileReset.value
            // Resolving the shortcut changes selection and can hang up a call; don't use it over an active wake call.
            if (app.link.hasWakeCall) return@launch
            val target = try { app.link.resolveDefaultCall() } catch (e: CancellationException) {
                if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                listening.value = Listening(error = WatchLine.Res(R.string.wear_phone_no_answer))
                return@launch
            }
            target.error?.let { listening.value = Listening(error = WatchLine.Raw(it)); return@launch }
            listening.value = Listening()
            inputGeneration = app.link.profileReset.value
            // No live voice there: the tile still talks to the target, one spoken ask at a time.
            if (!target.live) return@launch listen()
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startOwnedCall(target.requestId)
            } else {
                permissionDefault = target.requestId
                callPermissionPending = true
                callMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun talk() {
        // A second call-up while Herald already hears (the assistant button pressed twice) changes nothing: its own
        // recording, the watch's recognizer, or a live call.
        if (recordingJob?.isActive == true || recognitionGeneration != null || app.link.call.value?.active == true) return
        dropWaitingCall()
        permissionDefault = null
        cancelPermissionRing()
        callPermissionPending = false
        callGeneration = null
        defaultCallJob = lifecycleScope.launch {
            if (!ready()) return@launch
            inputGeneration = app.link.profileReset.value
            if (!(app.link.liveVoice.value && app.store.live.value)) return@launch listen()
            app.link.dismissCall()
            listening.value = Listening()
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startOwnedCall()
            } else {
                callPermissionPending = true
                callMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private suspend fun ready(): Boolean {
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
        if (app.link.synchronizeProfile()) return true
        listening.value = Listening(error = WatchLink.NO_HERALD)
        return false
    }

    /** A newer input takes over: the call waiting to start goes, and one still checking the phone after its grant. */
    private fun dropWaitingCall() {
        defaultCallJob?.cancel()
        grantJob?.cancel()
    }

    private fun cancelPermissionRing() {
        permissionRing?.let { app.link.cancelScopedPickup(it.requestId) }
        permissionRing = null
    }

    private fun completeInput(generation: Long?, ring: WatchRing? = null, action: () -> Unit): Job =
        lifecycleScope.launch {
            var started = false
            try {
                if (!ready()) return@launch
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
                if (generation == null || generation != app.link.profileReset.value) {
                    listening.value = Listening(error = PROFILE_CHANGED)
                } else {
                    action()
                    started = true
                }
            } finally {
                if (!started) ring?.let { app.link.cancelScopedPickup(it.requestId) }
            }
        }

    private suspend fun listen() {
        val lease = app.wake.acquireForegroundMic() ?: return
        var handedToRecognizer = false
        try {
            if (app.link.call.value?.active == true) return
            // Nothing of the last reply may play while the recognizer listens.
            app.link.quiet()
            // The watch's speech recognizer, straight to listening: talking is what the mic is for.
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.wear_ask_hermes))
            if (intent.resolveActivity(packageManager) != null) {
                try {
                    recognitionGeneration = app.link.profileReset.value
                    recognize.launch(intent)
                    app.wake.externalRecognizerStarted(lease)
                    handedToRecognizer = true
                    return
                } catch (_: ActivityNotFoundException) {
                    // Listed but gone: record instead.
                    recognitionGeneration = null
                }
            }
        } finally {
            if (!handedToRecognizer) lease.close()
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            record()
        } else {
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /**
     * [silenceMs]: a wake-started request's quiet spell; null keeps the ask's own. [wakeChat]: the chat selected as
     * the wake phrase was heard; another chosen by the time the microphone would open, it doesn't record, and by the
     * time it would be sent, it isn't sent. [opened]: told whether it got the microphone and records.
     */
    @Suppress("MissingPermission") // listen() and wake() check it first.
    private fun record(silenceMs: Long? = null, wakeChat: WatchChatChoice? = null,
        opened: CompletableDeferred<Boolean>? = null, wakeClaim: String? = null) {
        if (recordingJob?.isActive == true) {
            opened?.complete(false)
            return
        }
        val generation = app.link.profileReset.value
        listening.value = Listening(recording = true)
        recordingJob = lifecycleScope.launch {
            val lease = app.wake.acquireForegroundMic()
            if (lease == null) {
                listening.value = Listening()
                return@launch
            }
            try {
                if (!app.wake.allowed() || app.link.call.value?.active == true ||
                    wakeChat != null && !wakeChat.sameChat(app.store.chat.value)) {
                    listening.value = Listening()
                    return@launch
                }
                opened?.complete(true)
                val take: suspend ((Float) -> Unit) -> ByteArray? = { onLevel ->
                    val captured = capturedAudio
                    when {
                        captured != null -> captured()
                        silenceMs == null -> recorder.record(onLevel)
                        else -> recorder.record(onLevel, silenceMs)
                    }
                }
                recordAsk(listening, generation, { app.link.profileReset.value }, take) { audio ->
                    if (wakeChat != null && !wakeChat.sameChat(app.store.chat.value)) {
                        listening.value = Listening(error = WatchLine.Res(R.string.wear_history_selection_changed))
                    } else if (wakeClaim != null) {
                        app.link.ask(audio, WatchRecorder.MIME_TYPE, wakeClaim)
                    } else {
                        app.link.ask(null, audio, WatchRecorder.MIME_TYPE)
                    }
                }
            } finally {
                lease.close()
            }
        }
        // Over without the microphone (refused, cancelled): it never recorded.
        if (opened != null) recordingJob?.invokeOnCompletion { opened.complete(false) }
    }

    companion object {
        const val EXTRA_CALL = "call_default"
        const val EXTRA_LISTEN = "listen"
        private const val EXTRA_ANSWER_CALL = "call"
        private const val EXTRA_SCOPED_RING = "scoped_ring"
        private const val STATE_STARTING_RING = "starting_ring"
        private const val STATE_STARTING_GENERATION = "starting_generation"
        private const val STATE_RING_GENERATION = "ring_generation"
        private const val EXTRA_DEBUG_ASK = "ask"
        private const val PHONE_CHECK_MS = 30_000L
        private val NEEDS_MICROPHONE = WatchLine.Res(R.string.wear_needs_microphone)

        /** For a PendingIntent, which starts it in its own task (it's singleTask) and to its onNewIntent when open. */
        fun callIntent(context: Context): Intent = Intent(context, MainActivity::class.java).putExtra(EXTRA_CALL, true)

        fun listenIntent(context: Context): Intent = Intent(context, MainActivity::class.java).putExtra(EXTRA_LISTEN, true)

        /** A ring answered: starts the call in its scoped target or the watch's legacy chat selection. */
        fun answerCallIntent(context: Context, ring: WatchRing): Intent = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_ANSWER_CALL, HeraldWatch.of(context).callToken)
            .apply { if (ring.scope != null) putExtra(EXTRA_SCOPED_RING, WearJson.encode(ring).decodeToString()) }
    }
}
