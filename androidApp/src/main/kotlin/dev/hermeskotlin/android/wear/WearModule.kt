package dev.hermeskotlin.android.wear

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.content.ContextCompat
import androidx.core.graphics.scale
import dev.hermeskotlin.android.notify.VoiceCallKeeper
import dev.hermeskotlin.android.pebble.PebbleOutbox
import dev.hermeskotlin.android.pebble.PebbleRequests
import dev.hermeskotlin.android.pebble.PebbleRinger
import dev.hermeskotlin.android.pebble.RoutingOutbox
import dev.hermeskotlin.android.wake.PhoneWakeController
import dev.hermeskotlin.android.wake.PhoneWakeStandbyKeeper
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.calls.PhoneCallModel
import dev.hermeskotlin.ui.chat.decodeImageBitmap
import dev.hermeskotlin.ui.voice.BackgroundWakeVoiceKeepAlive
import dev.hermeskotlin.ui.voice.CatalogueWatchCallWords
import dev.hermeskotlin.ui.voice.PhoneBackgroundVoiceOwner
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
    single { PhoneWakeStandbyKeeper(androidContext()) }
    single {
        val standby = get<PhoneWakeStandbyKeeper>()
        val voiceKeeper = get<VoiceCallKeeper>().ScopedHold()
        BackgroundWakeVoiceKeepAlive(
            voiceKeepAlive = voiceKeeper,
            standbyArmed = standby.armed,
            voiceServiceAdmitted = { voiceKeeper.admitted },
            retainLive = standby::retainCall,
            releaseLive = standby::releaseCall,
        )
    }
    single {
        val ctx = androidContext()
        val standby = get<PhoneWakeStandbyKeeper>()
        PhoneBackgroundVoiceOwner(
            host = get(),
            gateways = get(),
            auth = get(),
            connection = get(),
            settings = get(),
            audio = get(),
            recorder = get(),
            player = get(),
            appScope = get(),
            keepAlive = get(),
            speechStreams = getOrNull(),
            deviceLock = getOrNull() ?: DeviceLock.None,
            liveCalls = getOrNull(),
            canRecord = {
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    ctx.getSystemService(AudioManager::class.java)?.isMicrophoneMute != true
            },
            standbyArmed = standby.armed,
        )
    }
    // The phone's wake phrase, foreground and optional on-device background standby.
    single {
        val owner = get<PhoneBackgroundVoiceOwner>()
        PhoneWakeController(
            context = androidContext(),
            settings = get(),
            visibility = get(),
            relay = get(),
            standby = get(),
            backgroundWake = owner::startWake,
            onStopBackgroundCapture = owner::onStandbyStopped,
        )
    }
    single { WatchCalls(get(), get(), get(), get(), get(), ::callThumbnail) }
    single { WearRequests(get(), get()) }
    // A call for an answer picked up on the phone holds its chat as a call from the watch does.
    viewModelOf(::PhoneCallModel)
}

internal fun callThumbnail(bytes: ByteArray): ByteArray? {
    val bitmap = decodeImageBitmap(bytes, CallPicture.MAX_EDGE)?.asAndroidBitmap() ?: return null
    encodeCallThumbnail(bitmap)?.let { return it }
    // A noisy 160px PNG can exceed the message cap. A 96px RGBA PNG fits even without compression.
    val longest = maxOf(bitmap.width, bitmap.height)
    val width = (bitmap.width * 96 / longest).coerceAtLeast(1)
    val height = (bitmap.height * 96 / longest).coerceAtLeast(1)
    return encodeCallThumbnail(bitmap.scale(width, height))
}

private fun encodeCallThumbnail(bitmap: Bitmap): ByteArray? {
    return ByteArrayOutputStream().use { output ->
        val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        if (bitmap.compress(format, 82, output) && output.size() <= CallPicture.MAX_IMAGE_BYTES) output.toByteArray() else null
    }
}
