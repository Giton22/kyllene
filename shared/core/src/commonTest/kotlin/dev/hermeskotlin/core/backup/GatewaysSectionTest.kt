package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GatewaysSectionTest {

    private val backup = Json.parseToJsonElement(
        """[{"url":"https://gateway.test","provider":"basic","name":"Theirs"},
            {"url":"https://second.gateway.test:9119","provider":"oidc","name":"Second","primary":true}]""",
    )

    @Test
    fun exportsAddressProviderNameAndPrimaryOnly() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        repository.save(SavedGateway("https://gateway.test", name = "Home", clientCertAlias = "made-up-alias"))
        repository.save(SavedGateway("https://second.gateway.test", provider = "oidc"))
        repository.setPrimary("https://second.gateway.test")

        assertEquals(
            Json.parseToJsonElement(
                """[{"url":"https://second.gateway.test","provider":"oidc","primary":true},
                    {"url":"https://gateway.test","provider":"basic","name":"Home","primary":false}]""",
            ),
            GatewaysSection(repository).export(),
        )
    }

    @Test
    fun mergesByAddressKeepingTheNameHereAndAddingNewOnesSignedOut() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        repository.save(SavedGateway("https://gateway.test", name = "Mine", clientCertAlias = "made-up-alias"))
        val section = GatewaysSection(repository)

        val preview = section.preview(backup)
        assertEquals(1, preview.changes)
        assertEquals(listOf("second.gateway.test:9119"), preview.added)
        // Looking changed nothing.
        assertEquals(1, repository.all().gateways.size)

        assertEquals(1, section.restore(backup).applied)
        val list = repository.all()
        assertEquals(
            listOf(
                SavedGateway("https://gateway.test", name = "Mine", clientCertAlias = "made-up-alias"),
                SavedGateway("https://second.gateway.test:9119", provider = "oidc", name = "Second"),
            ),
            list.gateways,
        )
        // The one in use and the primary stay: there was a primary here already.
        assertEquals("https://gateway.test", list.currentUrl)
        assertEquals("https://gateway.test", list.primaryUrl)

        // Restoring the same backup again adds nothing.
        assertEquals(0, section.restore(backup).applied)
        assertEquals(2, repository.all().gateways.size)
    }

    @Test
    fun withNoGatewaySavedTheBackupsPrimaryBecomesPrimaryAndNoneIsInUse() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        assertEquals(2, GatewaysSection(repository).restore(backup).applied)
        val list = repository.all()
        assertEquals("https://second.gateway.test:9119", list.primaryUrl)
        assertNull(list.currentUrl)
        assertEquals(listOf("Second", "Theirs"), list.ordered.map { it.name })
    }

    @Test
    fun whatIsNotAnAddressIsLeftOutAndSaidSo() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        val odd = Json.parseToJsonElement("""[{"url":"ftp://files.test"},{"url":""},"text",{"url":"gateway.test:9119","name":"  "}]""")
        val result = GatewaysSection(repository).restore(odd)
        assertEquals(1, result.applied)
        assertEquals(listOf(SavedGateway("http://gateway.test:9119")), repository.all().gateways)
        assertEquals(listOf("ftp://files.test", "", ""), result.skipped.map { it.key })
    }
}
