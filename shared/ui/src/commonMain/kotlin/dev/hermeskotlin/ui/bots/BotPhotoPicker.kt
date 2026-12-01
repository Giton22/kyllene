package dev.hermeskotlin.ui.bots

import androidx.compose.runtime.Composable

/**
 * Opens the platform's photo picker for a bot's picture. The chosen photo arrives in [onPicked] upright, cut to
 * the square at its middle and scaled to [BOT_PHOTO_EDGE] px, as a PNG ready for `profiles.set_asset`; [onError]
 * gets a sentence when it can't be read.
 */
@Composable
expect fun rememberBotPhotoPicker(onPicked: (ByteArray) -> Unit, onError: (String) -> Unit): () -> Unit

/** The side of the square a bot's picture is kept at: the size Desktop's uploads are, well under the gateway's 2 MB. */
const val BOT_PHOTO_EDGE = 256

/** The original photo read to be cut down: any phone camera's photo fits. */
internal const val MAX_BOT_PHOTO_BYTES = 50L * 1024 * 1024

/** The square at the middle of a [width] by [height] picture, as its left, top and side. */
internal fun centreSquare(width: Int, height: Int): Triple<Int, Int, Int> {
    val side = minOf(width, height)
    return Triple((width - side) / 2, (height - side) / 2, side)
}

/**
 * The long edge to decode a [width] by [height] photo at, so the square at its middle is still twice
 * [BOT_PHOTO_EDGE] across: read at a fixed long edge, a panorama's square would be a sliver stretched to size.
 */
internal fun botPhotoDecodeEdge(width: Int, height: Int): Int {
    val long = maxOf(width, height).toLong()
    val short = minOf(width, height).toLong()
    if (short <= 0) return BOT_PHOTO_EDGE * 2
    return (BOT_PHOTO_EDGE * 2L * long / short).coerceIn(BOT_PHOTO_EDGE * 2L, MAX_BOT_PHOTO_DECODE_EDGE.toLong()).toInt()
}

/**
 * The longest edge a bot's photo is decoded at, so a very long strip can't take a whole photo's memory (Android
 * samples by halves, so it may hold up to twice this before scaling down).
 */
internal const val MAX_BOT_PHOTO_DECODE_EDGE = 2048
