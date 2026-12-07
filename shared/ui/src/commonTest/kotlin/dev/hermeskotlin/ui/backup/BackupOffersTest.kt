package dev.hermeskotlin.ui.backup

import dev.hermeskotlin.core.gateway.GatewayUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class BackupOffersTest {

    private val scope = TestScope(UnconfinedTestDispatcher())
    private val remembered = mutableSetOf<GatewayUrl>()
    private val asked = mutableListOf<GatewayUrl>()
    private var gate: CompletableDeferred<Unit>? = null

    /** As the engine answers: the gateway's backup, unless the user answered for that gateway before. */
    private val offers = BackupOffers(
        scope,
        find = { gateway ->
            asked += gateway
            gate?.await()
            entry().takeIf { gateway !in remembered }
        },
        remember = { remembered += it },
    )

    @Test
    fun aBackupOnTheGatewayIsOfferedAfterASignIn() {
        offers.signedIn(HOME)
        assertEquals(BackupOffer(HOME, entry()), offers.offer.value)
        assertEquals(listOf(HOME), asked)
    }

    @Test
    fun eitherAnswerIsRememberedSoItIsOfferedOnce() {
        offers.signedIn(HOME)
        assertEquals(HOME, offers.answer()?.gateway)
        assertNull(offers.offer.value)
        assertEquals(setOf(HOME), remembered)
        assertNull(offers.answer(), "there's nothing left to answer")

        offers.signedIn(HOME)
        assertNull(offers.offer.value)
    }

    @Test
    fun anOfferGoesWhenTheUserSwitchesGateway() {
        offers.signedIn(HOME)
        offers.gatewayChanged(HOME)
        assertEquals(HOME, offers.offer.value?.gateway)
        offers.gatewayChanged(OTHER)
        assertNull(offers.offer.value)
        assertEquals(emptySet(), remembered, "leaving isn't an answer")
    }

    @Test
    fun anAnswerThatComesInAfterAGatewaySwitchIsDropped() {
        val waiting = CompletableDeferred<Unit>().also { gate = it }
        offers.signedIn(HOME)
        offers.gatewayChanged(OTHER)
        waiting.complete(Unit)
        assertNull(offers.offer.value)
    }

    @Test
    fun aGatewayThatCannotBeAskedOffersNothing() {
        val failing = BackupOffers(scope, find = { error("no route to gateway.test") }, remember = {})
        failing.signedIn(HOME)
        assertNull(failing.offer.value)
    }

    @Test
    fun aSecondSignInAsksAgainForItsOwnGateway() {
        offers.signedIn(HOME)
        offers.signedIn(OTHER)
        assertEquals(OTHER, offers.offer.value?.gateway)
        assertEquals(listOf(HOME, OTHER), asked)
    }
}
