package dev.hermeskotlin.android.wear

import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.core.settings.CallTarget
import dev.hermeskotlin.core.wear.WatchOutbox
import org.koin.dsl.module

/** No-op Wear OS bindings for the `foss` flavor (no Google Play Services). Pebble remains enabled. */
val wearPlatformModule = module {
    single<WatchOutbox>(wearOsOutbox) { NoOpWatchOutbox }
    single<WearCompanion> { NoWearOsCompanion }
}

private object NoOpWatchOutbox : WatchOutbox {
    override suspend fun send(node: String, path: String, data: ByteArray): Boolean = false
    override suspend fun stream(node: String, path: String, data: ByteArray): Boolean = false
}

private object NoWearOsCompanion : WearCompanion {
    override val ringer: ChatNotifications.AlsoRings? = null
    override fun start() = Unit
    override suspend fun publishCallDisplay(
        gateway: String?,
        target: CallTarget?,
        picture: ByteArray?,
        pictureKnown: Boolean,
    ) = Unit
}
