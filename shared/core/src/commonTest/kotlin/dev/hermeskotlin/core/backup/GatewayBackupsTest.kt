package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.chat.AttachmentUploads
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GatewayBackupsTest {

    @Test
    fun theOfferIsRememberedPerGateway() = runTest {
        val install = TestInstall(this)
        fun backups(disk: InMemoryKeyValueStore): GatewayBackups {
            val client = HttpClient(MockEngine { respondOk() })
            return GatewayBackups(client, AttachmentUploads(client), disk, install.codec, install.installs, install.device)
        }
        val home = GatewayUrl.parse("https://gateway.test")
        val second = GatewayUrl.parse("https://second.gateway.test")
        val first = backups(install.disk)
        assertTrue(first.shouldOffer(home))

        first.rememberOffered(home)
        first.rememberOffered(home)
        assertFalse(first.shouldOffer(home))
        assertTrue(first.shouldOffer(second))
        assertEquals("""["https://gateway.test"]""", install.disk.get("backup.offered.v1"))

        // It's kept on the device, and a reinstall starts over.
        first.rememberOffered(second)
        assertFalse(backups(install.disk).shouldOffer(second))
        assertTrue(backups(InMemoryKeyValueStore()).shouldOffer(home))
    }
}
