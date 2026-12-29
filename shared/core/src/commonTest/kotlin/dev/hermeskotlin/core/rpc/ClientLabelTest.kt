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

    @Test
    fun invalidLabelsFallBackToTheBuiltInClient() {
        val expected = ClientLabel().toJson()
        for (label in listOf(
            ClientLabel(name = "Bad Name"), ClientLabel(name = "a".repeat(65)),
            ClientLabel(version = "dev build"), ClientLabel(version = "a".repeat(65)),
            ClientLabel(kind = ""), ClientLabel(kind = "a".repeat(33)),
        )) {
            assertEquals(expected, label.toJson())
        }
    }
}
