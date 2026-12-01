package dev.hermeskotlin.android.wear

import dev.hermeskotlin.android.notify.ChatNotifications
import dev.hermeskotlin.core.settings.CallTarget

/**
 * Phone-side Wear OS companion bridge. Implemented with the Google Play Services Wearable Data Layer
 * in the `full` flavor and as a no-op in the `foss` flavor (where Pebble remains supported).
 */
interface WearCompanion {
    val ringer: ChatNotifications.AlsoRings?
    fun start()
    suspend fun publishCallDisplay(
        gateway: String?,
        target: CallTarget?,
        picture: ByteArray?,
        pictureKnown: Boolean = picture != null || target?.profile == null,
    )
}
