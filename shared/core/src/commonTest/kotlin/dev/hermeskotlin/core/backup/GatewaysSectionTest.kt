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

    /** The gateways the device is signed in to, by address. */
    private val signedIn = mutableSetOf<String>()

    private fun section(repository: GatewayRepository) = GatewaysSection(repository) { it.value in signedIn }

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
            section(repository).export(),
        )
    }

    @Test
    fun mergesByAddressKeepingTheNameHereAndAddingNewOnesSignedOut() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        repository.save(SavedGateway("https://gateway.test", name = "Mine", clientCertAlias = "made-up-alias"))
        val section = section(repository)

        val preview = section.preview(backup, headerFrom())
        assertEquals(1, preview.changes)
        assertEquals(listOf("second.gateway.test:9119"), preview.added)
        // Looking changed nothing.
        assertEquals(1, repository.all().gateways.size)

        assertEquals(1, section.restore(backup, headerFrom()).applied)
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
        assertEquals(0, section.restore(backup, headerFrom()).applied)
        assertEquals(2, repository.all().gateways.size)
    }

    @Test
    fun withNoGatewaySavedTheBackupsPrimaryBecomesPrimaryAndNoneIsInUse() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        assertEquals(2, section(repository).restore(backup, headerFrom()).applied)
        val list = repository.all()
        assertEquals("https://second.gateway.test:9119", list.primaryUrl)
        assertNull(list.currentUrl)
        assertEquals(listOf("Second", "Theirs"), list.ordered.map { it.name })
    }

    @Test
    fun whatIsNotAnAddressIsLeftOutAndSaidSo() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        val odd = Json.parseToJsonElement("""[{"url":"ftp://files.test"},{"url":""},"text",{"url":"gateway.test:9119","name":"  "}]""")
        val result = section(repository).restore(odd, headerFrom())
        assertEquals(1, result.applied)
        assertEquals(listOf(SavedGateway("http://gateway.test:9119")), repository.all().gateways)
        assertEquals(listOf("ftp://files.test", "", ""), result.skipped.map { it.key })
    }

    @Test
    fun credentialsInAnAddressAreNeitherWrittenNorShownNorRestored() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        val saved = "https://made-up-user:made-up-password@gateway.test:9119/hermes"
        repository.save(SavedGateway(saved, name = "Home"))
        val section = section(repository)

        val written = section.export()
        assertEquals(Json.parseToJsonElement("""[{"url":"https://gateway.test:9119/hermes","provider":"basic","name":"Home","primary":true}]"""), written)

        // The same gateway, with or without them: nothing to add here, and the saved address stays as it was typed.
        assertEquals(SectionPreview(changes = 0), section.preview(written, headerFrom()))
        assertEquals(0, section.restore(written, headerFrom()).applied)
        assertEquals(listOf(saved), repository.all().gateways.map { it.url })

        // A backup written by hand with credentials in it: the preview doesn't show them and the restore drops them.
        val handmade = Json.parseToJsonElement("""[{"url":"https://someone:secret-word@new.gateway.test"},{"url":"ftp://someone:secret-word@files.test"}]""")
        assertEquals(listOf("new.gateway.test"), section.preview(handmade, headerFrom()).added)
        val result = section.restore(handmade, headerFrom())
        assertEquals(listOf(saved, "https://new.gateway.test"), repository.all().gateways.map { it.url })
        assertEquals(listOf("ftp://files.test"), result.skipped.map { it.key })
    }

    @Test
    fun undoForgetsOnlyTheRestoredGatewaysThatStillWaitToBeSignedInTo() = runTest {
        val repository = GatewayRepository(InMemoryKeyValueStore())
        repository.save(SavedGateway("https://mine.gateway.test"))
        val section = section(repository)
        val three = Json.parseToJsonElement(
            """[{"url":"https://gateway.test"},{"url":"https://second.gateway.test:9119"},{"url":"https://third.gateway.test"},{"url":"https://mine.gateway.test"}]""",
        )
        val snapshot = section.snapshot(three)
        assertEquals(3, section.restore(three, headerFrom()).applied)

        // Signed in to one and moved on to another, so the signed-in one isn't the gateway in use.
        signedIn += "https://second.gateway.test:9119"
        repository.select("https://third.gateway.test")

        section.revert(snapshot)
        // The one never signed in to goes; the signed-in one, the one in use and the one that was here before stay.
        assertEquals(
            listOf("https://mine.gateway.test", "https://second.gateway.test:9119", "https://third.gateway.test"),
            repository.all().gateways.map { it.url },
        )
    }
}
