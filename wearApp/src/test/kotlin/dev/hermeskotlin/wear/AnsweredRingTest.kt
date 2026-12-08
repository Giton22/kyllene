package dev.hermeskotlin.wear

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import dev.hermeskotlin.wearlink.ChatList
import dev.hermeskotlin.wearlink.WatchBot
import dev.hermeskotlin.wearlink.WatchChat
import dev.hermeskotlin.wearlink.WatchRing
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A ring answered on the watch for a call in its caller's profile, from Answer until [WatchLink] has the call:
 * [MainActivity] keeps the pickup while it waits to be in sight and for the microphone, and gives it back when the
 * call never starts. No phone answers here, so a call that starts stays at its first check of the phone; what the
 * watch still holds for the phone is read from [WatchLink] through reflection, as it tells no one else.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HeraldWatch::class)
class AnsweredRingTest {
    private val app = RuntimeEnvironment.getApplication() as HeraldWatch
    private val ring = WatchRing("ring-1", "chat-1", "Bot", agent = true, scope = WatchScope("https://fixture.test", "bot"))

    @Before
    fun allow() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun linkField(name: String): Any? =
        WatchLink::class.java.getDeclaredField(name).apply { isAccessible = true }.get(app.link)

    /** The ring whose pickup the watch holds for the phone, until its call's offer goes out or it's given back. */
    private fun heldPickup(): String? = linkField("pendingScopedRing") as String?

    /** The phone moved to another profile, and the watch starts over there. */
    private fun profileChanges() {
        @Suppress("UNCHECKED_CAST")
        val generation = linkField("_profileReset") as MutableStateFlow<Long>
        generation.value += 1
    }

    /** The chats of the ring's profile are on the watch's list, as the phone sent them. */
    private fun chatsListed() {
        @Suppress("UNCHECKED_CAST")
        val chats = linkField("_chats") as MutableStateFlow<ChatList?>
        chats.value = ChatList(listOf(WatchChat(ring.chatId, ring.title), WatchChat("chat-2", "Another")), scope = ring.scope)
    }

    /** Answer on the ring screen, which opens the talk screen for the call; it isn't in sight yet. */
    private fun answer(): ActivityController<MainActivity> {
        app.link.onMessage(WearPaths.SCOPED_RING, WearJson.encode(ring))
        assertNotNull(app.link.answerRing(ring.requestId), "the ring is there to answer")
        return Robolectric.buildActivity(MainActivity::class.java, MainActivity.answerCallIntent(app, ring)).create()
    }

    /** A configuration change as the platform makes it: the screen knows before it goes, saves, and is made again from that. */
    private fun ActivityController<MainActivity>.relaunch(): ActivityController<MainActivity> {
        val saved = Bundle()
        Activity::class.java.getDeclaredField("mChangingConfigurations").apply { isAccessible = true }.setBoolean(get(), true)
        saveInstanceState(saved).destroy()
        return Robolectric.buildActivity(MainActivity::class.java, get().intent).create(saved)
    }

    @Test
    fun anAnsweredRingStartsItsCallOnceItsScreenIsInSight() {
        val screen = answer()
        assertNull(app.link.call.value, "nothing starts out of sight")
        assertEquals(ring.requestId, heldPickup())

        screen.start()

        assertNotNull(app.link.call.value)
    }

    @Test
    fun aRingAnsweredJustBeforeAConfigurationChangeStillStartsItsCall() {
        val next = answer().relaunch()
        assertNull(app.link.call.value)
        assertEquals(ring.requestId, heldPickup(), "the screen that went leaves the pickup to the one made next")

        next.start()

        assertNotNull(app.link.call.value)
    }

    @Test
    fun aScreenLeftBeforeTheCallStartsGivesThePickupBack() {
        answer().destroy()

        assertNull(heldPickup())
        assertNull(app.link.call.value)
    }

    @Test
    fun theScreenMadeByAConfigurationChangeGivesThePickupBackWhenItIsLeft() {
        val next = answer().relaunch()
        assertEquals(ring.requestId, heldPickup())

        next.destroy()

        assertNull(heldPickup())
        assertNull(app.link.call.value)
    }

    @Test
    fun aSavedRingDoesNotTouchItsCallOnceThatHasStarted() {
        val first = answer()
        // What the screen saved while the call waited; the call then started from that same screen.
        val saved = Bundle().also { first.saveInstanceState(it) }
        first.start()
        val call = assertNotNull(app.link.call.value)
        assertEquals(ring.requestId, heldPickup(), "the call is still starting: its offer hasn't gone out")

        Robolectric.buildActivity(MainActivity::class.java, first.get().intent).create(saved).start()

        assertEquals(ring.requestId, heldPickup(), "a screen made from that state leaves the started call's pickup alone")
        assertEquals(call.id, app.link.call.value?.id)
    }

    @Test
    fun aProfileChangeWhileAnAnsweredRingWaitsLetsItGo() {
        val screen = answer()
        profileChanges()

        screen.start()

        assertNull(app.link.call.value, "the call was answered in the profile the phone has left")
        assertNull(heldPickup())
    }

    @Test
    fun anotherChatChosenWhileAnAnsweredRingWaitsLetsItGo() {
        val screen = answer()
        // As a call already started would be hung up by it.
        app.link.newChat()
        assertNull(heldPickup())

        screen.start()

        assertNull(app.link.call.value)
    }

    @Test
    fun anotherChatPickedWhileAnAnsweredRingWaitsLetsItGo() {
        val screen = answer()
        chatsListed()
        app.link.pickChat(WatchChat("chat-2", "Another"))
        assertNull(heldPickup())

        screen.start()

        assertNull(app.link.call.value)
    }

    @Test
    fun theRingsOwnChatPickedWhileItWaitsKeepsItsCall() {
        val screen = answer()
        chatsListed()
        // The watch's selection is still the chat it had before the ring: the call about to start is what counts.
        app.link.pickChat(WatchChat(ring.chatId, ring.title))
        assertEquals(ring.requestId, heldPickup())

        screen.start()

        assertNotNull(app.link.call.value)
    }

    @Test
    fun aBotPickedWhileAnAnsweredRingWaitsLetsItGo() {
        val screen = answer()
        chatsListed()
        app.link.pickBot(WatchBot("helper", "Helper"))
        assertNull(heldPickup())

        screen.start()

        assertNull(app.link.call.value)
    }

    @Suppress("DEPRECATION") // The platform's own delivery of a permission result, which the activity's launcher takes.
    @Test
    fun aNewerInputDropsARingStillCheckingThePhoneAfterItsMicrophoneGrant() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val screen = answer().start().resume()
        val asked = shadowOf(screen.get()).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), asked.requestedPermissions.toList())
        assertEquals(ring.requestId, heldPickup())
        // Allowed: the call checks the phone before it starts, and no phone answers here.
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        screen.get().onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertEquals(ring.requestId, heldPickup())

        // The call shortcut meanwhile: it is what goes on, and the ring is given back instead of ending it later.
        screen.newIntent(MainActivity.callIntent(app))

        assertNull(heldPickup())
        assertNull(app.link.call.value)
    }

    @Test
    fun aProfileChangeAfterAConfigurationChangeStillLetsTheRingGo() {
        val next = answer().relaunch()
        assertEquals(ring.requestId, heldPickup())
        profileChanges()

        next.start()

        assertNull(app.link.call.value)
        assertNull(heldPickup())
    }
}
