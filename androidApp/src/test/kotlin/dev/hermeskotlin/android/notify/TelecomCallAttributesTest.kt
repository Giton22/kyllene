package dev.hermeskotlin.android.notify

import android.os.ParcelUuid
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallEndpointCompat
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], manifest = Config.NONE)
class TelecomCallAttributesTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun claimingARemoteAnswerReplacesTheLaunchDeadlineWithABoundedSetup() = runTest {
        var expirations = 0
        val pickup = TelecomPickup(this) { expirations++ }
        assertTrue(pickup.acceptFromSystem())
        advanceTimeBy(18_000)
        assertFalse(pickup.claimFromPhone())
        assertFalse(pickup.claimFromPhone())
        advanceTimeBy(20_000)
        assertEquals(0, expirations)
        advanceTimeBy(40_000)
        runCurrent()
        assertEquals(1, expirations)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun onlyTheFirstPhoneClaimRequestsAPlatformAnswerAndAttachmentCancelsTheDeadline() = runTest {
        val pickup = TelecomPickup(this) { error("An attached call must not expire") }
        assertTrue(pickup.claimFromPhone())
        assertFalse(pickup.claimFromPhone())
        assertFalse(pickup.acceptFromSystem())
        pickup.finish()
        advanceTimeBy(61_000)
    }

    @Test
    fun speakerIsTheInitialFallbackOnlyWithoutAnAccessory() {
        fun endpoint(name: String, type: Int) = CallEndpointCompat(name, type, ParcelUuid(UUID.randomUUID()))
        val earpiece = endpoint("Earpiece", CallEndpointCompat.TYPE_EARPIECE)
        val speaker = endpoint("Speaker", CallEndpointCompat.TYPE_SPEAKER)

        assertEquals(speaker, initialTelecomSpeaker(earpiece, listOf(earpiece, speaker)))
        assertNull(initialTelecomSpeaker(speaker, listOf(earpiece, speaker)))
        assertNull(initialTelecomSpeaker(earpiece, listOf(earpiece)))
        for (type in listOf(CallEndpointCompat.TYPE_BLUETOOTH, CallEndpointCompat.TYPE_WIRED_HEADSET, CallEndpointCompat.TYPE_STREAMING)) {
            val accessory = endpoint("Accessory", type)
            assertNull(initialTelecomSpeaker(earpiece, listOf(earpiece, speaker, accessory)))
        }
    }

    @Test
    fun outgoingCallUsesBotNameInBothTelecomFields() {
        val call = kylleneCallAttributes("Rook", incoming = false)

        assertEquals("Rook", call.displayName)
        assertEquals("sip:Rook@kyllene.invalid", call.address.toString())
        assertEquals(CallAttributesCompat.DIRECTION_OUTGOING, call.direction)
    }

    @Test
    fun incomingCallEncodesTheBotNameWithoutChangingItsDisplayName() {
        val call = kylleneCallAttributes("Róok @ home/office?", incoming = true)

        assertEquals("Róok @ home/office?", call.displayName)
        assertEquals("sip:R%C3%B3ok%20%40%20home%2Foffice%3F@kyllene.invalid", call.address.toString())
        assertEquals(CallAttributesCompat.DIRECTION_INCOMING, call.direction)
    }

    @Test
    fun blankNameUsesAppNameAndRepeatedNamesHaveTheSamePublicAddress() {
        val fallback = kylleneCallAttributes(" ", incoming = true)

        assertEquals("Kyllene", fallback.displayName)
        assertEquals("sip:Kyllene@kyllene.invalid", fallback.address.toString())
        assertEquals(
            kylleneCallAttributes("Rook", incoming = false).address,
            kylleneCallAttributes("Rook", incoming = true).address,
        )
    }
}
