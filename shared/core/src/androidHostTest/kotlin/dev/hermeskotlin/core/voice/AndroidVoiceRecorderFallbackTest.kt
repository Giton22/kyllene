package dev.hermeskotlin.core.voice

import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, shadows = [AndroidVoiceRecorderFallbackTest.ShadowMic::class, AndroidVoiceRecorderFallbackTest.ShadowSuppression::class, AndroidVoiceRecorderFallbackTest.ShadowEchoCancelling::class])
class AndroidVoiceRecorderFallbackTest {

    @Before fun reset() {
        silentSources = emptySet()
        shadowSources.clear()
        shadowReleased.set(0)
        shadowFrames.set(0)
    }

    @Test fun audioRecordFallsBackToMicWhenVoiceRecognitionDeliversNoFrames() = runBlocking {
        silentSources = setOf(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        var heardCallback = false
        val recording = withTimeout(5_000) {
            AndroidVoiceRecorder(noAudioMs = 2_500).record(activity(), onSpeech = { heardCallback = true })
        }
        assertEquals(listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC), shadowSources.toList())
        assertTrue(recording.heardSpeech && heardCallback && recording.bytes.size > 44)
        assertEquals(2, shadowReleased.get())
    }

    @Test fun fallsBackThroughMicToVoiceCommunicationAndReleasesEachBeforeOpeningNext() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val recorder = AndroidVoiceRecorder(noAudioMs = 500, route = null, probeMs = 80) { source, _ ->
            events += "open:$source"
            if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) speechInput(source, events) else silentInput(source, events)
        }
        val recording = withTimeout(2_000) { recorder.record(activity()) }
        assertTrue(recording.heardSpeech && recording.bytes.size > 44)
        assertEquals(
            listOf("open:6", "close:6", "open:1", "close:1", "open:7", "close:7"),
            events.toList(),
        )
    }

    @Test fun skipsUnavailableFallbackSourceToVoiceCommunication() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val recorder = AndroidVoiceRecorder(noAudioMs = 500, route = null, probeMs = 80) { source, _ ->
            events += "open:$source"
            when (source) {
                MediaRecorder.AudioSource.VOICE_RECOGNITION -> silentInput(source, events)
                MediaRecorder.AudioSource.MIC -> null
                else -> speechInput(source, events)
            }
        }
        val recording = withTimeout(2_000) { recorder.record(activity()) }
        assertTrue(recording.heardSpeech)
        assertEquals(listOf("open:6", "close:6", "open:1", "open:7", "close:7"), events.toList())
    }

    @Test fun failsCleanlyAndReleasesEverySourceWhenAllStaySilent() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val recorder = AndroidVoiceRecorder(noAudioMs = 350, route = null, probeMs = 80) { source, _ ->
            events += "open:$source"
            silentInput(source, events)
        }
        val failure = withTimeout(2_000) { runCatching { recorder.record(VoiceActivity()) }.exceptionOrNull() }
        assertEquals("The microphone stopped sending audio.", failure?.message)
        assertEquals(listOf("open:6", "close:6", "open:1", "close:1", "open:7", "close:7"), events.toList())
    }

    @Test fun callAudioRouteStaysOnVoiceCommunicationWithoutFallback() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val route = ChatAudioRoute().apply { check = { true } }
        val recorder = AndroidVoiceRecorder(noAudioMs = 250, route = route, probeMs = 80) { source, callAudio ->
            assertTrue(callAudio)
            events += "open:$source"
            silentInput(source, events)
        }
        val failure = withTimeout(2_000) { runCatching { recorder.record(VoiceActivity()) }.exceptionOrNull() }
        assertEquals("The microphone stopped sending audio.", failure?.message)
        assertEquals(listOf("open:7", "close:7"), events.toList())
    }

    @Test fun finishDuringProbeStopsWithoutOpeningNextSource() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        lateinit var recorder: AndroidVoiceRecorder
        recorder = AndroidVoiceRecorder(noAudioMs = 500, route = null, probeMs = 80) { source, _ ->
            events += "open:$source"
            object : AudioInput {
                private val closed = AtomicBoolean()
                override fun readNonBlocking(buffer: ShortArray, offset: Int, count: Int): Int { recorder.finish(); return 0 }
                override fun close() { if (closed.compareAndSet(false, true)) events += "close:$source" }
            }
        }
        assertFalse(withTimeout(2_000) { recorder.record(VoiceActivity()) }.heardSpeech)
        assertEquals(listOf("open:6", "close:6"), events.toList())
    }

    @Test fun midStreamSilenceDoesNotSwitchSources() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val frames = AtomicInteger()
        val recorder = AndroidVoiceRecorder(noAudioMs = 200, route = null, probeMs = 60) { source, _ ->
            events += "open:$source"
            object : AudioInput {
                private val closed = AtomicBoolean()
                override fun readNonBlocking(buffer: ShortArray, offset: Int, count: Int): Int {
                    if (frames.getAndIncrement() >= 2) return 0
                    buffer.fill(0, offset, offset + count)
                    return count
                }
                override fun close() { if (closed.compareAndSet(false, true)) events += "close:$source" }
            }
        }
        val failure = withTimeout(2_000) { runCatching { recorder.record(VoiceActivity()) }.exceptionOrNull() }
        assertEquals("The microphone stopped sending audio.", failure?.message)
        assertEquals(listOf("open:6", "close:6"), events.toList())
    }

    @Test fun firstSourceUnavailableFailsImmediately() = runBlocking {
        val opened = CopyOnWriteArrayList<Int>()
        val recorder = AndroidVoiceRecorder(noAudioMs = 500, route = null, probeMs = 80) { source, _ -> opened += source; null }
        val failure = withTimeout(2_000) { runCatching { recorder.record(VoiceActivity()) }.exceptionOrNull() }
        assertEquals("The microphone isn't available.", failure?.message)
        assertEquals(listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION), opened.toList())
    }

    private fun activity() = VoiceActivity(silenceMs = 100, idleMs = 2_000, maxMs = 2_000)

    private fun silentInput(source: Int, events: CopyOnWriteArrayList<String>) = object : AudioInput {
        private val closed = AtomicBoolean()
        override fun readNonBlocking(buffer: ShortArray, offset: Int, count: Int) = 0
        override fun close() { if (closed.compareAndSet(false, true)) events += "close:$source" }
    }

    private fun speechInput(source: Int, events: CopyOnWriteArrayList<String>) = object : AudioInput {
        private val closed = AtomicBoolean()
        private val frames = AtomicInteger()
        override fun readNonBlocking(buffer: ShortArray, offset: Int, count: Int): Int {
            val sample: Short = if (frames.getAndIncrement() in 16..25) 12_000 else 0
            buffer.fill(sample, offset, offset + count)
            return count
        }
        override fun close() { if (closed.compareAndSet(false, true)) events += "close:$source" }
    }

    @Implements(AudioRecord::class)
    class ShadowMic {
        private var source = 0
        private val disposed = AtomicBoolean()
        @Implementation fun __constructor__(source: Int, rate: Int, channels: Int, format: Int, buffer: Int) { this.source = source; shadowSources += source }
        @Implementation fun getState() = AudioRecord.STATE_INITIALIZED
        @Implementation fun getAudioSessionId() = 1
        @Implementation fun startRecording() = Unit
        @Implementation fun getRecordingState() = AudioRecord.RECORDSTATE_RECORDING
        @Implementation fun read(data: ShortArray, offset: Int, count: Int, readMode: Int): Int {
            if (source in silentSources) return 0
            val sample: Short = if (shadowFrames.getAndIncrement() in 16..25) 12_000 else 0
            data.fill(sample, offset, offset + count)
            return count
        }
        @Implementation fun stop() = Unit
        @Implementation fun release() { if (disposed.compareAndSet(false, true)) shadowReleased.incrementAndGet() }
        companion object { @JvmStatic @Implementation fun getMinBufferSize(rate: Int, channels: Int, format: Int) = 2_560 }
    }

    @Implements(NoiseSuppressor::class) class ShadowSuppression { companion object { @JvmStatic @Implementation fun isAvailable() = false } }
    @Implements(AcousticEchoCanceler::class) class ShadowEchoCancelling { companion object { @JvmStatic @Implementation fun isAvailable() = false } }

    companion object {
        @Volatile private var silentSources: Set<Int> = emptySet()
        private val shadowSources = CopyOnWriteArrayList<Int>()
        private val shadowReleased = AtomicInteger()
        private val shadowFrames = AtomicInteger()
    }
}
