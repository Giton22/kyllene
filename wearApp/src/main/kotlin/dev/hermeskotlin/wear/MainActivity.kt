package dev.hermeskotlin.wear

import android.app.KeyguardManager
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
import dev.hermeskotlin.wearlink.LaterCall
import dev.hermeskotlin.wearlink.WatchRing
import dev.hermeskotlin.wearlink.WearJson
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
    private val listening = MutableStateFlow(Listening())
    private var recordingJob: Job? = null
    private var defaultCallJob: Job? = null
    private var permissionDefault: String? = null
    private var permissionRing: WatchRing? = null
    private var callPermissionPending = false
    private var inputGeneration: Long? = null
    private var recognitionGeneration: Long? = null
    private var callGeneration: Long? = null

    private val recognize = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val said = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
        val generation = recognitionGeneration
        recognitionGeneration = null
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
            completeInput(inputGeneration, ring) { app.link.startCall(target, ring) }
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
        val ring = permissionRing ?: return
        val generation = inputGeneration ?: return
        outState.putString(EXTRA_SCOPED_RING, WearJson.encode(ring).decodeToString())
        outState.putLong(STATE_RING_GENERATION, generation)
    }

    override fun onStart() {
        super.onStart()
        app.callDisplay.refresh()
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
            !typed.isNullOrBlank() -> app.link.ask(typed, typed = true)
            intent.getBooleanExtra(EXTRA_CALL, false) -> defaultCall()
            intent.getStringExtra(EXTRA_LATER_CALL_TOKEN) == app.callToken -> {
                WearJson.decode<LaterCall>(intent.getStringExtra(EXTRA_LATER_CALL)?.encodeToByteArray() ?: return)?.let(::laterCall)
            }
            intent.getStringExtra(EXTRA_ANSWER_CALL) == app.callToken -> {
                val ring = intent.getStringExtra(EXTRA_SCOPED_RING)?.let {
                    WearJson.decode<WatchRing>(it.encodeToByteArray())?.takeIf { ring -> ring.scope != null } ?: return
                }
                call(ring)
            }
            AssistEntry.asksToListen(intent.action, intent.getBooleanExtra(EXTRA_LISTEN, false)) -> talk()
        }
    }

    /**
     * The phone asked for a live call to tell a reply that came later in [call]'s chat: the screen comes on and the call
     * starts there, then hangs up once all is quiet. Only on an unlocked watch (nothing is said, or taken by voice, over
     * the lock), while the ask is fresh, on the gateway the phone is on, and not over a call already on; without the
     * microphone permission nothing is asked unbidden.
     */
    private fun laterCall(call: LaterCall) {
        if (!app.rings.laterCallOpened(call.id) || app.link.call.value?.active == true) return
        if (getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) return
        val gateway = call.scope?.gateway
        if (gateway != null && gateway != app.store.phoneScope?.gateway) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        setTurnScreenOn(true)
        app.store.setChat(call.chatId, call.title, scope = call.scope)
        app.link.startCall()
        app.link.endWhenQuiet(LATER_CALL_QUIET_MS)
        lifecycleScope.launch {
            withTimeoutOrNull(LATER_CALL_UP_MS) { app.link.call.first { it?.active == true } }
            app.link.call.first { it?.active != true }
            setTurnScreenOn(false)
        }
    }

    /** A ring answered: a live call in its chat, whatever the talk setting, since that's how the question is asked. */
    private fun call(ring: WatchRing?) {
        defaultCallJob?.cancel()
        permissionDefault = null
        cancelPermissionRing()
        callPermissionPending = true
        inputGeneration = app.link.profileReset.value
        app.link.dismissCall()
        listening.value = Listening()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            app.link.startCall(ring = ring)
        } else {
            permissionRing = ring
            callMicrophone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onStop() {
        super.onStop()
        // Out of sight, a recording or a call would go on hearing the room.
        recordingJob?.cancel()
        if (!isChangingConfigurations) {
            defaultCallJob?.cancel()
            permissionDefault = null
            // Wear's full-screen permission prompt can stop this activity before it returns a result.
            if (permissionRing == null) callPermissionPending = false
            app.link.endCall()
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) cancelPermissionRing()
        super.onDestroy()
    }

    /** The mic: a live call when the gateway talks live and it's on, else listening for one ask. */
    private fun defaultCall() {
        defaultCallJob?.cancel()
        permissionDefault = null
        cancelPermissionRing()
        callPermissionPending = false
        callGeneration = null
        defaultCallJob = lifecycleScope.launch {
            if (!ready()) return@launch
            callGeneration = app.link.profileReset.value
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
                app.link.startCall(target.requestId)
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
        defaultCallJob?.cancel()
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
                app.link.startCall()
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

    private fun cancelPermissionRing() {
        permissionRing?.let { app.link.cancelScopedPickup(it.requestId) }
        permissionRing = null
    }

    private fun completeInput(generation: Long?, ring: WatchRing? = null, action: () -> Unit) {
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
    }

    private fun listen() {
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
                return
            } catch (_: ActivityNotFoundException) {
                // Listed but gone: record instead.
                recognitionGeneration = null
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            record()
        } else {
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    @Suppress("MissingPermission") // listen() checks it first.
    private fun record() {
        if (recordingJob?.isActive == true) return
        val generation = app.link.profileReset.value
        listening.value = Listening(recording = true)
        recordingJob = lifecycleScope.launch {
            recordAsk(listening, generation, { app.link.profileReset.value }, recorder::record) { audio ->
                app.link.ask(null, audio, WatchRecorder.MIME_TYPE)
            }
        }
    }

    companion object {
        const val EXTRA_CALL = "call_default"
        const val EXTRA_LISTEN = "listen"
        private const val EXTRA_ANSWER_CALL = "call"
        private const val EXTRA_SCOPED_RING = "scoped_ring"
        private const val STATE_RING_GENERATION = "ring_generation"
        private const val EXTRA_DEBUG_ASK = "ask"
        private const val EXTRA_LATER_CALL = "later_call"
        private const val EXTRA_LATER_CALL_TOKEN = "later_call_token"
        /** A call opened for a reply hangs up after this long with nobody speaking (the product spec's default). */
        private const val LATER_CALL_QUIET_MS = 10_000L
        private const val PHONE_CHECK_MS = 30_000L
        private val NEEDS_MICROPHONE = WatchLine.Res(R.string.wear_needs_microphone)

        /** For a PendingIntent, which starts it in its own task (it's singleTask) and to its onNewIntent when open. */
        fun callIntent(context: Context): Intent = Intent(context, MainActivity::class.java).putExtra(EXTRA_CALL, true)

        fun listenIntent(context: Context): Intent = Intent(context, MainActivity::class.java).putExtra(EXTRA_LISTEN, true)

        /**
         * A call the phone asked for, to tell a reply that came later: opens the call screen and calls in its chat, on an
         * unlocked watch only.
         */
        fun laterCallIntent(context: Context, call: LaterCall): Intent = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_LATER_CALL_TOKEN, HeraldWatch.of(context).callToken)
            .putExtra(EXTRA_LATER_CALL, WearJson.encode(call).decodeToString())

        /** A ring answered: starts the call in its scoped target or the watch's legacy chat selection. */
        fun answerCallIntent(context: Context, ring: WatchRing): Intent = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_ANSWER_CALL, HeraldWatch.of(context).callToken)
            .apply { if (ring.scope != null) putExtra(EXTRA_SCOPED_RING, WearJson.encode(ring).decodeToString()) }
    }
}
