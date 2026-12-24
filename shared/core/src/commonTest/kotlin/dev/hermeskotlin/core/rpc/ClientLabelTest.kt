package dev.hermeskotlin.core.rpc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.jsonPrimitive

class ClientLabelTest {
    @Test
    fun namesItselfWithThePlatformKind() {
        val label = ClientLabel().toJson()
        assertEquals("kyllene", label["name"]!!.jsonPrimitive.content)
        assertEquals(platformClientKind, label["kind"]!!.jsonPrimitive.content)
        // No version is invented on a platform that does not hand one over.
        assertNull(label["version"])
    }

    @Test
    fun versionIsSentWhenThePlatformSuppliesOne() {
        val label = ClientLabel(version = "0.22.0").toJson()
        assertEquals("0.22.0", label["version"]!!.jsonPrimitive.content)
    }
}
