package dev.hermeskotlin.core.gateway

import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class GatewayRepositoryTest {

    private val home = SavedGateway("http://100.64.0.1:9119")
    private val work = SavedGateway("https://hermes.work.example")
    private val lab = SavedGateway("http://lab.local:9119")
    private val lan = SavedGateway("http://192.168.1.20:9119")

    @Test
    fun theOneGatewayEarlierBuildsKeptBecomesTheFirstSavedOne() = runTest {
        val store = InMemoryKeyValueStore()
        store.put("gateway.current.v1", """{"url":"http://100.64.0.1:9119","provider":"basic"}""")

        val list = GatewayRepository(store).all()

        assertEquals(listOf(home), list.gateways)
        assertEquals(home, list.current)
        assertEquals(home, list.primary)
        assertNull(store.get("gateway.current.v1"))
        // A second read (a new process) finds the migrated list.
        assertEquals(home, GatewayRepository(store).current())
    }

    @Test
    fun theFirstGatewaySavedIsPrimaryAndTheLastSavedIsCurrent() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.save(work)

        val list = repo.all()
        assertEquals(work, list.current)
        assertEquals(home, list.primary)
        assertEquals(listOf(home, work), list.ordered)
    }

    @Test
    fun thePrimaryIsListedFirst() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.save(work)
        repo.save(lab)
        repo.setPrimary(lab.url)

        assertEquals(listOf(lab, home, work), repo.all().ordered)
    }

    @Test
    fun signingInAgainKeepsTheNameGiven() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.rename(home.url, "  Home  ")
        repo.save(work)
        repo.save(home)

        val saved = repo.all()
        assertEquals("Home", saved.current?.name)
        assertEquals("Home", saved.current?.label)
        assertEquals(2, saved.gateways.size)
    }

    @Test
    fun signingInWithAnOlderCopyDoesntUndoARename() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        val signInCopy = repo.save(home.copy(name = "Work"))
        repo.rename(home.url, "Lab")
        repo.save(signInCopy)

        assertEquals("Lab", repo.current()?.name)
    }

    @Test
    fun theAddressForItsOwnNetworkIsKeptThroughASignInAndClearedByBlank() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.setLocalUrl(home.url, "http://hermes.lan")

        assertEquals("http://hermes.lan", repo.all().find(home.url)?.localUrl)
        assertEquals(GatewayUrl.parse("http://hermes.lan"), repo.all().find(home.url)?.localGatewayUrl)
        // A sign-in hands over a copy taken before the setting existed; it must not undo it.
        repo.save(home)
        assertEquals("http://hermes.lan", repo.all().find(home.url)?.localUrl)
        // Blank, or the public address itself, goes back to none.
        repo.setLocalUrl(home.url, "  ")
        assertNull(repo.all().find(home.url)?.localUrl)
        repo.setLocalUrl(home.url, home.url)
        assertNull(repo.all().find(home.url)?.localUrl)
    }

    @Test
    fun aBlankNameShowsTheAddress() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(work.copy(name = "Work"))
        repo.rename(work.url, " ")

        assertEquals("hermes.work.example", repo.current()?.label)
    }

    @Test
    fun removingThePrimaryHandsItToTheNextOne() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.save(work)
        repo.remove(home.url)

        val list = repo.all()
        assertEquals(listOf(work), list.gateways)
        assertEquals(work, list.primary)
        assertEquals(work, list.current)
    }

    @Test
    fun removingTheCurrentOneLeavesNoneCurrent() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.save(work)
        repo.remove(work.url)

        val list = repo.all()
        assertNull(list.current)
        assertEquals(home, list.primary)
    }

    @Test
    fun anUnsavedAddressCantBeSelected() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.select(work.url)

        assertEquals(home, repo.current())
    }

    @Test
    fun changesSurviveARestart() = runTest {
        val store = InMemoryKeyValueStore()
        GatewayRepository(store).apply {
            save(home)
            save(work)
            setPrimary(work.url)
            select(home.url)
        }

        val list = GatewayRepository(store).all()
        assertEquals(home, list.current)
        assertEquals(work, list.primary)
    }

    @Test
    fun anOlderStoredGatewayHasNoClientCertificate() = runTest {
        val store = InMemoryKeyValueStore()
        store.put("gateways.v1", """{"gateways":[{"url":"http://100.64.0.1:9119","provider":"basic"}],"currentUrl":"http://100.64.0.1:9119"}""")

        assertNull(GatewayRepository(store).current()?.clientCertAlias)
    }

    @Test
    fun aClientCertificateRoundTripsThroughStorage() = runTest {
        val store = InMemoryKeyValueStore()
        val repo = GatewayRepository(store)
        repo.save(home.copy(clientCertAlias = "homelab-cert"))

        val reloaded = GatewayRepository(store).current()
        assertEquals("homelab-cert", reloaded?.clientCertAlias)
    }

    @Test
    fun signingInAgainKeepsTheClientCertificate() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home.copy(clientCertAlias = "homelab-cert"))
        repo.save(home)

        assertEquals("homelab-cert", repo.current()?.clientCertAlias)
    }

    @Test
    fun anExplicitlyPickedCertificateWinsOverTheSavedOne() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home.copy(clientCertAlias = "old-cert"))
        repo.save(home.copy(clientCertAlias = "new-cert"))

        assertEquals("new-cert", repo.current()?.clientCertAlias)
    }

    @Test
    fun theClientCertificateCanBeChangedAndCleared() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.setClientCert(home.url, "homelab-cert")
        assertEquals("homelab-cert", repo.current()?.clientCertAlias)

        repo.setClientCert(home.url, null)
        assertNull(repo.current()?.clientCertAlias)
    }

    @Test
    fun twoAddressesBecomeOneMachineAndAThirdJoinsThem() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.save(lan)
        repo.save(work)

        repo.setGroup(lan.url, home.url)
        val group = assertNotNull(repo.all().find(home.url)?.group)
        assertEquals(group, repo.all().find(lan.url)?.group)
        assertEquals(listOf(lan.url), repo.all().sameMachine(home.url).map { it.url })

        // Either way round: picking an ungrouped gateway from a grouped one brings it in.
        repo.setGroup(home.url, work.url)
        assertEquals(listOf(group, group, group), repo.all().gateways.map { it.group })
        assertEquals(listOf(home.url, lan.url), repo.all().sameMachine(work.url).map { it.url })
        assertEquals(emptyList(), GatewayList(listOf(lab)).sameMachine(lab.url))
    }

    @Test
    fun noneTakesAGatewayOutAndALoneOneIsNoGroup() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.save(lan)
        repo.save(work)
        repo.setGroup(lan.url, home.url)
        repo.setGroup(work.url, home.url)

        repo.setGroup(work.url, null)
        assertNull(repo.all().find(work.url)?.group)
        assertNotNull(repo.all().find(home.url)?.group)

        // With its only partner out, the other has no machine to move to either.
        repo.setGroup(lan.url, null)
        assertEquals(listOf(null, null, null), repo.all().gateways.map { it.group })
    }

    @Test
    fun movingToAnotherMachineLeavesTheOldGroupBehind() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        listOf(home, lan, work, lab).forEach { repo.save(it) }
        repo.setGroup(lan.url, home.url)
        repo.setGroup(lab.url, work.url)

        repo.setGroup(lan.url, work.url)

        val list = repo.all()
        assertNull(list.find(home.url)?.group)
        assertEquals(list.find(work.url)?.group, list.find(lan.url)?.group)
        assertEquals(list.find(work.url)?.group, list.find(lab.url)?.group)
        assertNotEquals(null, list.find(lab.url)?.group)
    }

    @Test
    fun removingTheLastPartnerClearsTheGroup() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.save(lan)
        repo.setGroup(lan.url, home.url)

        repo.remove(lan.url)

        assertNull(repo.all().find(home.url)?.group)
    }

    @Test
    fun signingInAgainKeepsTheMachine() = runTest {
        val repo = GatewayRepository(InMemoryKeyValueStore())
        repo.save(home)
        repo.save(lan)
        repo.setGroup(lan.url, home.url)
        val group = repo.all().find(home.url)?.group

        // The sign-in page's copy was taken before the gateway was grouped.
        repo.save(home)

        assertEquals(group, repo.all().find(home.url)?.group)
        assertNotNull(group)
    }

    @Test
    fun gatewaysStoredBeforeGroupsStillRead() = runTest {
        val store = InMemoryKeyValueStore()
        store.put(
            "gateways.v1",
            """{"gateways":[{"url":"http://100.64.0.1:9119","provider":"basic","name":"Home"}],"currentUrl":"http://100.64.0.1:9119"}""",
        )

        val list = GatewayRepository(store).all()

        assertEquals(home.copy(name = "Home"), list.current)
        assertNull(list.current?.group)
    }
}
