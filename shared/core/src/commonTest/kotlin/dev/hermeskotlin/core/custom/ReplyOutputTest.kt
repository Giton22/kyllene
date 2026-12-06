package dev.hermeskotlin.core.custom

import dev.hermeskotlin.core.custom.VoiceDevice.Phone
import dev.hermeskotlin.core.custom.VoiceDevice.Watch
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which device reads an automatic reply. */
class ReplyOutputTest {
    @Test
    fun earphonesOnOneDeviceTakeItOtherwiseWhereItWasAsked() {
        // Earphones on one device: that one, wherever it was asked.
        assertEquals(Phone, ReplyOutput.choose(Watch, phoneEarphones = true, watchEarphones = false))
        assertEquals(Watch, ReplyOutput.choose(Phone, phoneEarphones = false, watchEarphones = true))
        assertEquals(Phone, ReplyOutput.choose(Phone, phoneEarphones = true, watchEarphones = false))
        assertEquals(Watch, ReplyOutput.choose(Watch, phoneEarphones = false, watchEarphones = true))
        // None, or both: where it was asked, as before.
        assertEquals(Watch, ReplyOutput.choose(Watch, phoneEarphones = false, watchEarphones = false))
        assertEquals(Phone, ReplyOutput.choose(Phone, phoneEarphones = false, watchEarphones = false))
        assertEquals(Watch, ReplyOutput.choose(Watch, phoneEarphones = true, watchEarphones = true))
        assertEquals(Phone, ReplyOutput.choose(Phone, phoneEarphones = true, watchEarphones = true))
    }
}
