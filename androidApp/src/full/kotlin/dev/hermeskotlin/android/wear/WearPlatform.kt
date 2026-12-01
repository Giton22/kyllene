package dev.hermeskotlin.android.wear

import android.content.Context
import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.wear.WatchOutbox
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

/** Wear OS Data Layer bindings for the `full` flavor (uses Google Play Services Wearable). */
val wearPlatformModule = module {
    single<WatchOutbox>(wearOsOutbox) { PhoneOutbox(androidContext()) }
    single { WatchProfileNotifier(androidContext(), get(), get(), get()) }
    single { WatchRinger(androidContext(), get(), get(), get(), get(), get()) }
    single { WatchAccentSync(androidContext(), get(), get()) }
    single<WearCompanion> {
        WearOsCompanion(
            context = androidContext(),
            profileNotifier = get(),
            watchRinger = get(),
            accentSync = get(),
        )
    }
}

private class WearOsCompanion(
    context: Context,
    private val profileNotifier: WatchProfileNotifier,
    private val watchRinger: WatchRinger,
    private val accentSync: WatchAccentSync,
) : WearCompanion {
    private val callDisplay = CallDisplayPublisher(context)

    override val ringer: ChatNotifications.AlsoRings get() = watchRinger

    override fun start() {
        profileNotifier.start()
        watchRinger.start()
        accentSync.start()
    }

    override suspend fun publishCallDisplay(
        gateway: String?,
        target: CallTarget?,
        picture: ByteArray?,
        pictureKnown: Boolean,
    ) {
        callDisplay.publish(gateway, target, picture, pictureKnown)
    }
}
