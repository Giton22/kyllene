package dev.hermeskotlin.core.push

import dev.hermeskotlin.core.network.HermesJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.serialization.SerializationException

class ReplyRowTest {
    @Test fun onlyAnAbsentRowMeansLegacy() {
        val fields = """"type":"bot_message","id":"one","ts":100"""
        fun read(extra: String) = HermesJson.decodeFromString<PushMessage>("{$fields$extra}")
        assertNull(read("").replyRowId)
        assertEquals(Long.MAX_VALUE, read(""","reply_row_id":9223372036854775807""").replyRowId)
        for (bad in listOf("null", "0", "-1", "1.5", "1e1", "true", "\"12\"", "9223372036854775808")) {
            assertFailsWith<SerializationException> { read(""","reply_row_id":$bad""") }
        }
    }
}
