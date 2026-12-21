package dev.hermeskotlin.core.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.sqrt

/** Minimal seam over [AudioRecord] and its effects so silent-source fallback can be tested without hardware. */
internal interface AudioInput {
    fun readNonBlocking(buffer: ShortArray, offset: Int, count: Int): Int
    fun close()
}

/**
 * Records 16 kHz mono PCM with [AudioRecord] and hands it over as WAV, which every speech-to-text
 * provider takes. The level is Desktop's: RMS of the waveform, scaled so 1.0 is loud speech.
 */
class AndroidVoiceRecorder internal constructor(
    /** How long a microphone may send nothing before the recording fails. */
    private val noAudioMs: Long,
    /** Whether a chained chat holds call routing, which changes the microphone [record] opens. */
    private val route: ChatAudioRoute?,
    /** How long an initial source may stay silent before switching to the next fallback source. */
    private val probeMs: Long,
    /** Opens a recording input for [audioSource]; overridden in tests. */
    private val openInput: (audioSource: Int, callAudio: Boolean) -> AudioInput?,
) : VoiceRecorder {

    constructor(
        noAudioMs: Long = NO_AUDIO_MS,
        route: ChatAudioRoute? = null,
    ) : this(noAudioMs, route, SOURCE_PROBE_MS, ::openAudioRecord)

    @Volatile private var finishRequested = false

    @SuppressLint("MissingPermission") // The UI asks for RECORD_AUDIO before starting.
    override suspend fun record(activity: VoiceActivity, onLevel: (Float) -> Unit, onSpeech: () -> Unit): Recording = withContext(Dispatchers.IO) {
        finishRequested = false
        // Under a chained chat's call routing, a speech-recognition stream can be given another microphone (the back
        // one on Samsung's speakerphone route) that hears next to nothing until the idle wait ends it (#408). The call
        // microphone the reply is listened over with hears them, so the turn between replies uses it too.
        val callAudio = route?.callAudio() == true
        // Outside call routing, some devices (such as MIUI 14 on Redmi Note 10 Pro, #735) open VOICE_RECOGNITION
        // cleanly but never deliver frames. Fall back through MIC and VOICE_COMMUNICATION after a short silent probe.
        val sources = if (callAudio) CALL_SOURCES else FALLBACK_SOURCES
        val pcm = ByteArrayOutputStream()
        val frame = ShortArray(FRAME_SAMPLES)
        val bytes = ByteBuffer.allocate(FRAME_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
        val endOfSpeech = EndOfSpeech(activity)
        var elapsed = 0L
        val recordStartedAt = System.nanoTime()
        var gotAudio = false
        try {
            var sourceIndex = 0
            while (sourceIndex < sources.size && !finishRequested) {
                ensureActive()
                val source = sources[sourceIndex]
                val input = openInput(source, callAudio)
                if (input == null) {
                    if (sourceIndex == 0) error("The microphone isn't available.")
                    log(warn = true, "Audio source ${sourceName(source)} unavailable during fallback; trying next")
                    sourceIndex++
                    continue
                }
                val hasFallback = sourceIndex < sources.lastIndex
                var switchSource = false
                try {
                    val sourceStartedAt = System.nanoTime()
                    while (!finishRequested) {
                        ensureActive()
                        val outcome = readFrame(
                            input::readNonBlocking,
                            frame,
                            { finishRequested },
                            if (gotAudio) null else recordStartedAt,
                            if (!gotAudio && hasFallback) sourceStartedAt else null,
                        )
                        if (outcome == ReadOutcome.Stopped) break
                        if (outcome == ReadOutcome.ProbeTimedOut) {
                            log(warn = true, "Audio source ${sourceName(source)} delivered no frames in ${probeMs}ms; trying next")
                            switchSource = true
                            break
                        }
                        if (!gotAudio) {
                            gotAudio = true
                            log(warn = false, "Recording audio from ${sourceName(source)}")
                        }
                        bytes.clear()
                        var sum = 0.0
                        for (sample in frame) {
                            bytes.putShort(sample)
                            sum += sample.toDouble() * sample
                        }
                        pcm.write(bytes.array())
                        elapsed += FRAME_MS
                        // Desktop measures 8-bit samples (±128) against 42; 16-bit samples are 256 times larger.
                        val level = min(1.0, sqrt(sum / frame.size) / 256.0 / 42.0).toFloat()
                        onLevel(level)
                        val heardBefore = endOfSpeech.heardSpeech
                        val done = endOfSpeech.onFrame(level, elapsed)
                        if (endOfSpeech.heardSpeech && !heardBefore) onSpeech()
                        if (done) break
                    }
                } finally {
                    input.close()
                }
                if (!switchSource) break
                sourceIndex++
            }
            if (!gotAudio && !finishRequested && sourceIndex >= sources.size) error("The microphone stopped sending audio.")
        } finally {
            onLevel(0f)
        }
        Recording(wav(pcm.toByteArray()), "audio/wav", endOfSpeech.heardSpeech || finishRequested && pcm.size() > SAMPLE_RATE / 2)
    }

    override fun finish() {
        finishRequested = true
    }

    /**
     * The call microphone, with the phone's echo cancelling (and noise suppression) on it, so the voice coming out
     * of the speaker is mostly gone from what it hears. The last [BargeIn.PRE_ROLL_MS] are always kept; once
     * someone cuts in, the recording goes on from there until they pause.
     */
    @SuppressLint("MissingPermission") // Only during a voice chat, which asked for RECORD_AUDIO.
    override suspend fun listenOver(
        bargeIn: BargeIn,
        playing: () -> Boolean,
        onTrip: () -> Unit,
        onLevel: (Float) -> Unit,
        onListening: () -> Unit,
    ): Recording? =
        withContext(Dispatchers.IO) {
            finishRequested = false
            // Call mode the system dropped is taken up again before the microphone opens, not under it by the reply.
            route?.callAudio()
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, FRAME_SAMPLES * 2 * 4),
                )
            } catch (_: Exception) {
                return@withContext null
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return@withContext null
            }
            val effects = ArrayList<AudioEffect>(2)
            val frame = ShortArray(FRAME_SAMPLES)
            val preRoll = ArrayDeque<ByteArray>()
            val preRollFrames = (BargeIn.PRE_ROLL_MS / FRAME_MS).toInt()
            val pcm = ByteArrayOutputStream()
            var elapsed = 0L
            var tripped = false
            try {
                // Inside the try, so the recorder is let go whatever they do; one that won't switch on is done without.
                if (AcousticEchoCanceler.isAvailable()) runCatching { AcousticEchoCanceler.create(record.audioSessionId) }.getOrNull()?.let(effects::add)
                if (NoiseSuppressor.isAvailable()) runCatching { NoiseSuppressor.create(record.audioSessionId) }.getOrNull()?.let(effects::add)
                effects.forEach { runCatching { it.enabled = true } }
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) return@withContext null
                onListening()
                while (true) {
                    ensureActive()
                    val outcome = readFrame(
                        read = { buffer, offset, count -> record.read(buffer, offset, count, AudioRecord.READ_NON_BLOCKING) },
                        frame = frame,
                        stop = { tripped && finishRequested },
                    )
                    if (outcome != ReadOutcome.Frame) break
                    val bytes = ByteBuffer.allocate(frame.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    var sum = 0.0
                    for (sample in frame) {
                        bytes.putShort(sample)
                        sum += sample.toDouble() * sample
                    }
                    elapsed += FRAME_MS
                    val level = min(1.0, sqrt(sum / frame.size) / 256.0 / 42.0).toFloat()
                    if (tripped) {
                        pcm.write(bytes.array())
                        onLevel(level)
                    } else {
                        preRoll.addLast(bytes.array())
                        if (preRoll.size > preRollFrames) preRoll.removeFirst()
                    }
                    when (bargeIn.onFrame(level, elapsed, playing())) {
                        BargeIn.Step.Tripped -> {
                            tripped = true
                            // Send now counts from here: one asked before anyone cut in isn't about what they say.
                            finishRequested = false
                            preRoll.forEach(pcm::write)
                            preRoll.clear()
                            onTrip()
                        }
                        BargeIn.Step.Done -> break
                        BargeIn.Step.Waiting, BargeIn.Step.Hearing -> Unit
                    }
                    // Send now, once it has heard them.
                    if (tripped && finishRequested) break
                }
            } finally {
                runCatching { record.stop() }
                // One that throws mustn't keep the microphone from being let go.
                effects.forEach { runCatching { it.release() } }
                record.release()
                onLevel(0f)
            }
            Recording(wav(pcm.toByteArray()), "audio/wav", heardSpeech = bargeIn.spoke || finishRequested)
        }

    private enum class ReadOutcome { Frame, Stopped, ProbeTimedOut }

    /**
     * Fills [frame] with the next 20 ms, or returns [ReadOutcome.Stopped] once [stop] says so, or
     * [ReadOutcome.ProbeTimedOut] when no samples arrive within [probeMs] while a fallback source is available.
     * Reads don't block, so cancelling (and Finish) reach the caller even when the microphone stops sending;
     * a whole frame each time keeps the level and the speech timers measuring 20 ms steps.
     */
    private suspend fun readFrame(
        read: (ShortArray, Int, Int) -> Int,
        frame: ShortArray,
        stop: () -> Boolean,
        initialNoAudioStart: Long? = null,
        probeStart: Long? = null,
    ): ReadOutcome {
        var filled = 0
        var lastAudioAt = initialNoAudioStart ?: System.nanoTime()
        var receivedAny = initialNoAudioStart == null
        while (filled < frame.size) {
            currentCoroutineContext().ensureActive()
            if (stop()) return ReadOutcome.Stopped
            val count = read(frame, filled, frame.size - filled)
            when {
                count == AudioRecord.ERROR_DEAD_OBJECT -> error("The microphone was disconnected.")
                count < 0 -> error("Couldn't read from the microphone (error $count).")
                count > 0 -> {
                    filled += count
                    receivedAny = true
                    lastAudioAt = System.nanoTime()
                }
                (System.nanoTime() - lastAudioAt) / NANOS_PER_MS >= noAudioMs -> error("The microphone stopped sending audio.")
                !receivedAny && probeStart != null && (System.nanoTime() - probeStart) / NANOS_PER_MS >= probeMs -> return ReadOutcome.ProbeTimedOut
                else -> delay(FRAME_MS / 2)
            }
        }
        return ReadOutcome.Frame
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + pcm.size)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(pcm.size)
        }
        return header.array() + pcm
    }

    private companion object {
        const val TAG = "AndroidVoiceRecorder"
        const val SAMPLE_RATE = 16_000
        const val NANOS_PER_MS = 1_000_000L
        const val NO_AUDIO_MS = 5_000L
        /** Wait this long for the first audio from a source before falling back to the next one. */
        const val SOURCE_PROBE_MS = 1_000L

        /** 20 ms frames: fine-grained enough for the silence timer. */
        const val FRAME_SAMPLES = SAMPLE_RATE / 50
        const val FRAME_MS = 20L

        val CALL_SOURCES = intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        val FALLBACK_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        )

        @SuppressLint("MissingPermission") // The UI asks for RECORD_AUDIO before starting.
        fun openAudioRecord(audioSource: Int, callAudio: Boolean): AudioInput? {
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val record = try {
                AudioRecord(audioSource, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, FRAME_SAMPLES * 2 * 4))
            } catch (_: Exception) {
                return null
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return null
            }
            // Noise suppression, and on the call microphone echo cancelling as over the reply. No automatic gain: it
            // lifts the room's hum in every pause until it reads as talking, and the end of speech is never found.
            val effects = ArrayList<AudioEffect>(2)
            try {
                if (callAudio && AcousticEchoCanceler.isAvailable()) try { AcousticEchoCanceler.create(record.audioSessionId)?.let(effects::add) } catch (_: Exception) {}
                if (NoiseSuppressor.isAvailable()) try { NoiseSuppressor.create(record.audioSessionId)?.let(effects::add) } catch (_: Exception) {}
                effects.forEach { effect -> try { effect.enabled = true } catch (_: Exception) {} }
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    closeAudioRecord(record, effects)
                    return null
                }
            } catch (e: Throwable) {
                closeAudioRecord(record, effects)
                if (e is CancellationException) throw e
                return null
            }
            return object : AudioInput {
                override fun readNonBlocking(buffer: ShortArray, offset: Int, count: Int): Int =
                    record.read(buffer, offset, count, AudioRecord.READ_NON_BLOCKING)
                override fun close() = closeAudioRecord(record, effects)
            }
        }

        fun closeAudioRecord(record: AudioRecord, effects: List<AudioEffect>) {
            try { record.stop() } catch (_: Exception) {}
            effects.forEach { effect -> try { effect.release() } catch (_: Exception) {} }
            record.release()
        }

        fun sourceName(source: Int): String = when (source) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
            else -> source.toString()
        }

        fun log(warn: Boolean, message: String) {
            try {
                if (warn) Log.w(TAG, message) else Log.i(TAG, message)
            } catch (_: RuntimeException) {
                // Unit tests without Android Log stubs ignore logging.
            }
        }
    }
}

/**
 * Plays each reply clip from a cache file with [MediaPlayer], and streamed speech straight into an
 * [AudioTrack] as it arrives, as assistant audio outside a chained voice chat.
 */
class AndroidSpeechPlayer(
    private val context: Context,
    /** Tells the recorder whether this player holds call routing for a chained chat. */
    route: ChatAudioRoute = ChatAudioRoute(),
) : SpeechPlayer {
    override suspend fun playRingback() {
        val bytes = withContext(Dispatchers.IO) { context.assets.open("call_ringback.wav").use { it.readBytes() } }
        play(SpokenAudio(bytes, "audio/wav"))
    }

    private val lock = Any()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    /** Each chained chat open. The chat, a phone call and the assistant panel share this player. */
    private val chatAudioOwners = mutableSetOf<Any>()
    /** Puts the usual route back; set while the chained chats have call routing. */
    private var restoreChatAudio: (() -> Unit)? = null
    /** Headphones or earbuds that come or go during a chained chat change its route. */
    private val outputsChanged = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = reroute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = reroute()
    }

    init {
        route.check = { callRoutingHeld() }
    }

    /**
     * Whether call routing is held, taken up again first if the system dropped it. Asked before every listen and
     * reply, so a route that didn't take isn't tried again here: that waits for the outputs to change.
     */
    private fun callRoutingHeld(): Boolean = synchronized(lock) {
        if (restoreChatAudio != null) reroute()
        restoreChatAudio != null
    }

    /** Held ([hold]): what plays now is paused, and what's ready meanwhile waits to start. */
    private var holding = false
    private var track: AudioTrack? = null
    /** A clip once it's ready to play. */
    private var clip: MediaPlayer? = null

    /**
     * A chained chat with talk-over on, on the phone's own speaker, uses call routing, so the phone's echo cancelling
     * keeps the voice out of the microphone. Headphones, earbuds or another speaker keep their usual route: call routing would move
     * earbuds without a call profile to the phone's speaker and drop the others to call quality. A route that won't
     * take leaves the chat on its usual one, never on the earpiece. Headphones that come or go mid-chat change the
     * route. The returned close action is safe to call again; the route goes back once every chat has closed.
     */
    override fun chainedChatAudio(): () -> Unit = synchronized(lock) {
        val owner = Any()
        if (chatAudioOwners.isEmpty()) runCatching { audioManager.registerAudioDeviceCallback(outputsChanged, null) }
        chatAudioOwners += owner
        reroute()
        return@synchronized {
            synchronized(lock) {
                // An old chat's finally must not restore under a newer one, here or in another controller.
                if (chatAudioOwners.remove(owner) && chatAudioOwners.isEmpty()) {
                    runCatching { audioManager.unregisterAudioDeviceCallback(outputsChanged) }
                    reroute()
                }
            }
        }
    }

    /** Call routing while a chained chat is open on the phone's own speaker, the usual route otherwise. */
    @Suppress("DEPRECATION")
    private fun reroute(): Unit = synchronized(lock) {
        val outputs = runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
        val wanted = chatAudioOwners.isNotEmpty() && outputs != null && outputs.none { it.type in OWN_OUTPUTS }
        val held = restoreChatAudio
        if (wanted && held != null) {
            // The system puts the mode back to normal once no call audio has played or listened for a few seconds,
            // as between a reply and the next turn (#408). Held routing is taken up again from there, or let go if it
            // won't take; a mode someone else holds, such as a phone call ringing or in progress, is left alone.
            if (audioManager.mode != AudioManager.MODE_NORMAL) return
            if (!runCatching { callRouting() }.getOrDefault(false)) {
                held()
                restoreChatAudio = null
            }
            return
        }
        if (wanted == (held != null)) return
        if (!wanted) {
            held?.invoke()
            restoreChatAudio = null
            return
        }
        val mode = audioManager.mode
        val speaker = audioManager.isSpeakerphoneOn
        val restore = {
            // Each step on its own: a chat's end must never throw.
            runCatching { if (Build.VERSION.SDK_INT >= 31) audioManager.clearCommunicationDevice() else audioManager.isSpeakerphoneOn = speaker }
            runCatching { audioManager.mode = mode }
            Unit
        }
        try {
            check(callRouting())
            restoreChatAudio = restore
        } catch (_: Exception) {
            restore()
        }
    }

    /** Call mode on the phone's speaker; false (or a throw) when the speaker can't be the call's. */
    @Suppress("DEPRECATION")
    private fun callRouting(): Boolean {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= 31) {
            val builtIn = audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            return builtIn != null && audioManager.setCommunicationDevice(builtIn)
        }
        audioManager.isSpeakerphoneOn = true
        return true
    }

    /** Call audio while a chained chat has call routing, assistant audio otherwise. */
    // A reply after a quiet spell finds call mode taken up again first.
    private fun speechUsage() = if (callRoutingHeld()) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT

    override fun hold(on: Boolean): Boolean {
        synchronized(lock) {
            holding = on
            track?.let { runCatching { if (on) it.pause() else it.play() } }
            clip?.let { runCatching { if (on) { if (it.isPlaying) it.pause() } else if (!it.isPlaying) it.start() } }
        }
        return true
    }

    override suspend fun playPcm(sampleRate: Int, channels: Int, chunks: ReceiveChannel<ByteArray>, onSound: (Boolean) -> Unit) = coroutineScope {
        val mask = when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> error("Can't play $channels-channel speech.")
        }
        // A frame is a 16-bit sample for each channel.
        val frameBytes = 2 * channels
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(speechUsage())
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(mask)
                    .build(),
            )
            // Half a second of room: enough to ride out the network's hiccups, little enough to stop at once.
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT), sampleRate * channels))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        // Frames handed to the track; the head position counts the ones already heard.
        val written = AtomicLong()
        fun played(): Long = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        val sound = launch(Dispatchers.Default) {
            var on = false
            var quietSince = 0L
            while (true) {
                val now = System.currentTimeMillis()
                val pending = played() < written.get()
                if (pending && !on) {
                    on = true
                    onSound(true)
                } else if (!pending && on) {
                    if (quietSince == 0L) quietSince = now
                    // The short gaps between sentences aren't the voice stopping.
                    if (now - quietSince >= QUIET_MS) {
                        on = false
                        onSound(false)
                    }
                }
                if (pending) quietSince = 0L
                delay(POLL_MS)
            }
        }
        try {
            withContext(Dispatchers.IO) {
                synchronized(lock) {
                    this@AndroidSpeechPlayer.track = track
                    // Held, it fills its buffer and waits to be let go.
                    if (!holding) track.play()
                }
                // Provider chunks needn't end on a whole frame; what's left over waits for the next chunk.
                var carry = ByteArray(0)
                for (chunk in chunks) {
                    val bytes = if (carry.isEmpty()) chunk else carry + chunk
                    val usable = bytes.size - bytes.size % frameBytes
                    carry = bytes.copyOfRange(usable, bytes.size)
                    var offset = 0
                    while (offset < usable) {
                        ensureActive()
                        val n = track.write(bytes, offset, usable - offset, AudioTrack.WRITE_NON_BLOCKING)
                        if (n < 0) error("Couldn't play the reply ($n).")
                        offset += n
                        written.addAndGet(n.toLong() / frameBytes)
                        if (n == 0) delay(WRITE_WAIT_MS)
                    }
                }
                // What the track still holds, counted before stopping: a stopped track's position can read 0, so
                // waiting for it to catch up would sit through the whole reply's length again in silence.
                val left = (written.get() - played()).coerceAtLeast(0)
                // Nor can it tell sound from silence any more: what's showing now stays until the end.
                sound.cancelAndJoin()
                // Stopping a streaming track plays out what it holds first. Held meanwhile, it pauses where it is and
                // goes on when let go, so the wait does too.
                track.stop()
                var draining = left * 1000 / sampleRate + DRAIN_SLACK_MS
                while (draining > 0) {
                    val step = min(draining, DRAIN_STEP_MS)
                    delay(step)
                    if (!synchronized(lock) { holding }) draining -= step
                }
            }
        } finally {
            withContext(NonCancellable) { sound.cancelAndJoin() }
            onSound(false)
            synchronized(lock) { if (this@AndroidSpeechPlayer.track === track) this@AndroidSpeechPlayer.track = null }
            runCatching {
                track.pause()
                track.flush()
            }
            track.release()
        }
    }

    override suspend fun play(audio: SpokenAudio) {
        val extension = when {
            "ogg" in audio.mimeType || "opus" in audio.mimeType -> "ogg"
            "wav" in audio.mimeType -> "wav"
            "flac" in audio.mimeType -> "flac"
            else -> "mp3"
        }
        val file = withContext(Dispatchers.IO) {
            File.createTempFile("hermes-speech-", ".$extension", context.cacheDir).apply { writeBytes(audio.bytes) }
        }
        val player = MediaPlayer()
        try {
            suspendCancellableCoroutine { continuation ->
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(speechUsage())
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                player.setOnCompletionListener {
                    // Done: letting go of a hold mustn't start it over.
                    synchronized(lock) { if (clip === player) clip = null }
                    if (continuation.isActive) continuation.resume(Unit)
                }
                player.setOnErrorListener { _, what, _ ->
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Couldn't play the reply ($what)."))
                    true
                }
                player.setDataSource(file.absolutePath)
                player.setOnPreparedListener {
                    synchronized(lock) {
                        clip = it
                        if (!holding) it.start()
                    }
                }
                player.prepareAsync()
                continuation.invokeOnCancellation { runCatching { player.stop() } }
            }
        } finally {
            synchronized(lock) { if (clip === player) clip = null }
            player.release()
            file.delete()
        }
    }

    private companion object {
        const val POLL_MS = 50L
        const val QUIET_MS = 600L
        const val WRITE_WAIT_MS = 10L
        const val DRAIN_SLACK_MS = 400L
        /** How often the drain looks whether it's held. */
        const val DRAIN_STEP_MS = 50L

        /** Outputs that aren't the phone itself: with one in, a chained chat leaves the route alone. */
        @SuppressLint("InlinedApi") // A device only reports the types its Android knows.
        val OWN_OUTPUTS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST,
        )
    }
}

/**
 * Whether a chained chat holds call routing right now, shared by the [AndroidSpeechPlayer] that holds it and the
 * [AndroidVoiceRecorder] whose microphone depends on it.
 */
class ChatAudioRoute {
    /** Set by the player: takes held routing up again if the system dropped it, and says whether it's held. */
    @Volatile internal var check: () -> Boolean = { false }

    /** True while a chained chat has call routing, taken up again first if the system let it go meanwhile. */
    fun callAudio(): Boolean = check()
}
