package dev.hermeskotlin.core.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.test.runTest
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
@Config(manifest = Config.NONE, sdk = [35])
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
        call.routeAudio()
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

    @Test
    fun modelFallbackProductNamesAreOmittedWhileRealDeviceNamesStay() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val speaker = device(21, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, productName = Build.MODEL)
        val wired = device(22, AudioDeviceInfo.TYPE_WIRED_HEADSET, productName = Build.MODEL)
        val wiredWithHalName = device(23, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, productName = "Wired Port")
        val unnamedBt = device(24, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, productName = Build.MODEL)
        val namedBt = device(25, AudioDeviceInfo.TYPE_BLE_HEADSET, productName = "Studio Buds")
        val hearingAid = device(26, AudioDeviceInfo.TYPE_HEARING_AID, productName = "Aid")
        val audio = shadowOf(manager)
        val all = listOf(speaker, wired, wiredWithHalName, unnamedBt, namedBt, hearingAid)
        audio.setOutputDevices(all)
        audio.setAvailableCommunicationDevices(all)

        val call = AndroidLiveCall(context)
        call.routeAudio()
        // Calling routeAudio again must be safe and idempotent.
        call.routeAudio()
        val output = assertNotNull(call.audioOutput)
        val byId = output.state.value.routes.associateBy { it.id }
        assertNull(byId.getValue(wired.id).name)
        assertNull(byId.getValue(wiredWithHalName.id).name)
        assertNull(byId.getValue(unnamedBt.id).name)
        assertEquals("Studio Buds", byId.getValue(namedBt.id).name)
        assertEquals("Aid", byId.getValue(hearingAid.id).name)
        call.close()

        // Hearing aid is preferred over speaker when starting a call.
        audio.setOutputDevices(listOf(speaker, hearingAid))
        audio.setAvailableCommunicationDevices(listOf(speaker, hearingAid))
        val aidCall = AndroidLiveCall(context)
        aidCall.routeAudio()
        assertEquals(hearingAid, manager.communicationDevice)
        aidCall.close()
    }

    private fun device(id: Int, type: Int, productName: String? = null) =
        AudioDeviceInfoBuilder.newBuilder().setType(type).build().also { device ->
            val port = ReflectionHelpers.getField<Any>(device, "mPort")
            val handle = ReflectionHelpers.getField<Any>(port, "mHandle")
            ReflectionHelpers.setField(handle, "mId", id)
            if (productName != null) ReflectionHelpers.setField(port, "mName", productName)
        }
}
