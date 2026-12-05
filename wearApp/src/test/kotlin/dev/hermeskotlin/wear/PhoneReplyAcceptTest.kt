package dev.hermeskotlin.wear

import dev.hermeskotlin.wearlink.PhoneReplyAck
import dev.hermeskotlin.wearlink.PhoneReplyStart
import dev.hermeskotlin.wearlink.PhoneReplyStop
import dev.hermeskotlin.wearlink.WatchOutput
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When the watch takes a reply to a request made on the phone ([acceptsPhoneReply], which
 * `WatchLink` asks of each [PhoneReplyStart] with the watch's state then): one playback owner, the gateway it's paired
 * through, and its earphones when it was picked for them. And the messages, as either side may be older.
 */
class PhoneReplyAcceptTest {
    private val home = "https://hermes.example.ts.net"
    private fun start(earphonesOnly: Boolean = false, gateway: String = home) = PhoneReplyStart("phone-1", 2, gateway, earphonesOnly)

    @Test
    fun aFreeWatchPairedThroughThatGatewayTakesIt() {
        assertTrue(acceptsPhoneReply(start(), home, speakOn = true, busy = false, earphones = false))
    }

    @Test
    fun anythingElseOfTheWatchsPlayingOrRecordingKeepsItOff() {
        // Its own turn, its own reply, a call, a recording: one owner at a time.
        assertFalse(acceptsPhoneReply(start(), home, speakOn = true, busy = true, earphones = false))
        // Replies aren't read aloud here.
        assertFalse(acceptsPhoneReply(start(), home, speakOn = false, busy = false, earphones = false))
    }

    @Test
    fun anotherGatewayOrNoneKnownIsntTaken() {
        assertFalse(acceptsPhoneReply(start(gateway = "https://other.example.ts.net"), home, speakOn = true, busy = false, earphones = false))
        assertFalse(acceptsPhoneReply(start(), null, speakOn = true, busy = false, earphones = false))
    }

    @Test
    fun pickedForItsEarphonesItNeedsThemStillConnected() {
        assertTrue(acceptsPhoneReply(start(earphonesOnly = true), home, speakOn = true, busy = false, earphones = true))
        assertFalse(acceptsPhoneReply(start(earphonesOnly = true), home, speakOn = true, busy = false, earphones = false))
    }

    @Test
    fun theMessagesReadAsEitherSideSendsThem() {
        val start = PhoneReplyStart("phone-1", 3, home)
        assertFalse("earphonesOnly" in WearJson.encode(start).decodeToString(), "left out when false")
        assertEquals(start, WearJson.decode<PhoneReplyStart>(WearJson.encode(start)))
        assertEquals(PhoneReplyStop("phone-1"), WearJson.decode<PhoneReplyStop>(WearJson.encode(PhoneReplyStop("phone-1"))))
        val output = WatchOutput(earphones = true, canPlay = false)
        assertEquals(output, WearJson.decode<WatchOutput>(WearJson.encode(output)))
        // A newer field from a newer phone is ignored by this watch, and the other way round.
        assertEquals(start, WearJson.decode<PhoneReplyStart>("""{"replyId":"phone-1","count":3,"gateway":"$home","later":1}""".encodeToByteArray()))
    }

    @Test
    fun theTakeAndTheEndOfAPhoneReplyReadAsEitherSideSendsThem() {
        // The watch takes it before any clip comes; it says when it played to its end, apart from a stop.
        assertEquals(PhoneReplyAck("phone-1"), WearJson.decode<PhoneReplyAck>(WearJson.encode(PhoneReplyAck("phone-1"))))
        val finished = PhoneReplyStop("phone-1", finished = true)
        assertEquals(finished, WearJson.decode<PhoneReplyStop>(WearJson.encode(finished)))
        assertFalse("finished" in WearJson.encode(PhoneReplyStop("phone-1")).decodeToString(), "left out when false")
        // A stop from an older side, without it, is a stop.
        assertEquals(PhoneReplyStop("phone-1"), WearJson.decode<PhoneReplyStop>("""{"replyId":"phone-1"}""".encodeToByteArray()))
        // Phone replies' clips are told apart from an ask's.
        assertTrue(WearPaths.isPhoneReply("phone-1f"))
        assertFalse(WearPaths.isPhoneReply("8c1e2b7a-0f6d-4a8e-9f0b-1c2d3e4f5a6b"))
    }
}
