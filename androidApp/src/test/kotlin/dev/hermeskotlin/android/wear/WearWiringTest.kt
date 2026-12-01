package dev.hermeskotlin.android.wear

import android.app.Application
import dev.hermeskotlin.android.notify.BotNotifier
import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.android.notify.notifyModule
import dev.hermeskotlin.android.pebble.PebbleRinger
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.ui.di.sharedModules
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Verifies the flavor-split Koin graph (`wearModule + wearPlatformModule`) resolves every watch and notifier
 * dependency in both `full` and `foss` flavors without missing bindings or cycles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WearWiringTest {

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun koinGraphResolvesWatchAndNotifierBindings() = runBlocking {
        val koin = startKoin {
            androidContext(RuntimeEnvironment.getApplication())
            modules(sharedModules + notifyModule + wearModule + wearPlatformModule)
        }.koin

        val wear = koin.get<WearCompanion>()
        val outbox = koin.get<WatchOutbox>()
        val botNotifier = koin.get<BotNotifier>()
        val pebbleRinger = koin.get<PebbleRinger>()
        val notifications = koin.get<ChatNotifications>()

        assertNotNull(wear)
        assertNotNull(outbox)
        assertNotNull(botNotifier)
        assertNotNull(pebbleRinger)
        notifications.alsoRings = ChatNotifications.AllRings(listOfNotNull(wear.ringer, pebbleRinger))

        val isFoss = runCatching { Class.forName("com.google.android.gms.wearable.Wearable") }.isFailure
        if (isFoss) {
            assertNull("foss flavor must not wire a Wear OS ringer", wear.ringer)
            wear.start()
            wear.publishCallDisplay(gateway = null, target = null, picture = null, pictureKnown = true)
            assertFalse(outbox.send("wear-node", "/herald/status", ByteArray(0)))
            assertFalse(outbox.stream("wear-node", "/herald/recording", ByteArray(0)))
        } else {
            assertNotNull("full flavor must wire a Wear OS ringer", wear.ringer)
        }
    }
}
