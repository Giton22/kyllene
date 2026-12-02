package dev.hermeskotlin.ui.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import kotlinx.coroutines.test.runTest
import dev.hermeskotlin.core.voice.AndroidLiveCall
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidLiveAudioOutputTest {
    @Test
    fun liveRoutesFollowAndroidAndExpireWhenTheCallCloses() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val speaker = device(11, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val earpiece = device(12, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        val audio = shadowOf(manager)
        audio.setOutputDevices(listOf(speaker, earpiece))
        audio.setAvailableCommunicationDevices(listOf(speaker, earpiece))
        val call = AndroidLiveCall(context)
        // Start the same call routing as connect(), without opening a native WebRTC peer.
        AndroidLiveCall::class.java.getDeclaredMethod("routeAudio").apply { isAccessible = true }.invoke(call)
        val output = assertNotNull(call.audioOutput)
        assertEquals(speaker.id, output.state.value.selectedId)

        assertTrue(output.select(earpiece.id))
        assertEquals(earpiece, manager.communicationDevice)
        assertEquals(earpiece.id, output.state.value.selectedId)

        audio.lockCommunicationDevice(true)
        try {
            assertFalse(output.select(speaker.id))
            assertEquals(earpiece.id, output.state.value.selectedId)
        } finally {
            audio.lockCommunicationDevice(false)
        }

        audio.setAvailableCommunicationDevices(listOf(earpiece))
        audio.removeOutputDevice(speaker, true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(earpiece.id), output.state.value.routes.map { it.id })
        assertFalse(output.select(speaker.id))

        call.close()
        assertTrue(output.state.value.routes.isEmpty())
        assertFalse(output.select(earpiece.id))
        assertNull(manager.communicationDevice)
    }

    private fun device(id: Int, type: Int) =
        AudioDeviceInfoBuilder.newBuilder().setType(type).build().also { device ->
            val port = ReflectionHelpers.getField<Any>(device, "mPort")
            val handle = ReflectionHelpers.getField<Any>(port, "mHandle")
            ReflectionHelpers.setField(handle, "mId", id)
        }
}
