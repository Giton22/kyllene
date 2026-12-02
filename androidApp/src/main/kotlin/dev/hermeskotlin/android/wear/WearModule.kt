package dev.hermeskotlin.android.wear

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.hermeskotlin.android.pebble.PebbleOutbox
import dev.hermeskotlin.android.pebble.PebbleRequests
import dev.hermeskotlin.android.pebble.PebbleRinger
import dev.hermeskotlin.android.pebble.RoutingOutbox
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.calls.PhoneCallModel
import dev.hermeskotlin.ui.chat.decodeImageBitmap
import dev.hermeskotlin.ui.voice.CatalogueWatchCallWords
import dev.hermeskotlin.ui.voice.WatchCalls
import dev.hermeskotlin.wearlink.CallPicture
import java.io.ByteArrayOutputStream
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModelOf
import org.koin.core.qualifier.named
import org.koin.dsl.module

/** Qualifier for the flavor-provided Wear OS [WatchOutbox] (`PhoneOutbox` in `full`, no-op in `foss`). */
val wearOsOutbox = named("wearOsOutbox")

/**
 * The watch companion's phone side: the relay to Hermes, its live calls, the Data Layer (in `full`) and the Pebble
 * link under them, and its request notifications.
 */
val wearModule = module {
    single { PebbleOutbox(androidContext(), get(), get(), get()) }
    single<WatchOutbox> { RoutingOutbox(get(wearOsOutbox), get()) }
    single { PebbleRequests(get(), get(), get(), get(), get()) }
    single { PebbleRinger(androidContext(), get(), get(), get(), get()) }
    single { WatchRelay(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), CatalogueWatchCallWords) }
    single { WatchCalls(get(), get(), get(), get(), get(), ::callThumbnail) }
    single { WearRequests(get(), get()) }
    // A call for an answer picked up on the phone holds its chat as a call from the watch does.
    viewModelOf(::PhoneCallModel)
}

private fun callThumbnail(bytes: ByteArray): ByteArray? {
    val bitmap = decodeImageBitmap(bytes, CallPicture.MAX_EDGE)?.asAndroidBitmap() ?: return null
    return ByteArrayOutputStream().use { output ->
        if (bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)) output.toByteArray() else null
    }
}
