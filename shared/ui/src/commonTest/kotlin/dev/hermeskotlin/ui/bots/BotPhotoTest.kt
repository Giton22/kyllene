package dev.hermeskotlin.ui.bots

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The square a bot's picture is cut from a photo of any shape. */
class BotPhotoTest {

    @Test
    fun aWidePhotoKeepsItsMiddle() {
        assertEquals(Triple(100, 0, 300), centreSquare(500, 300))
    }

    @Test
    fun aTallPhotoKeepsItsMiddle() {
        assertEquals(Triple(0, 150, 400), centreSquare(400, 700))
    }

    @Test
    fun aSquarePhotoIsKeptWhole() {
        assertEquals(Triple(0, 0, 256), centreSquare(256, 256))
    }

    /** The side of the square a photo decoded at [botPhotoDecodeEdge] leaves to cut from. */
    private fun squareSide(width: Int, height: Int): Int {
        val edge = botPhotoDecodeEdge(width, height)
        val scale = minOf(1.0, edge.toDouble() / maxOf(width, height))
        return (minOf(width, height) * scale).toInt()
    }

    /** Within a pixel of rounding, the square keeps twice the kept size, or all the photo has. */
    private fun assertKeepsSharpSquare(width: Int, height: Int) {
        val side = squareSide(width, height)
        assertTrue(side >= minOf(width, height, BOT_PHOTO_EDGE * 2) - 1, "a $width x $height photo leaves a $side px square")
    }

    @Test
    fun aPanoramaIsDecodedLargeEnoughForASharpSquare() {
        // A 6000 x 1800 strip read at 512 px on its long side leaves a 153 px square, stretched to 256.
        assertKeepsSharpSquare(6000, 1800)
        assertKeepsSharpSquare(1800, 6000)
        // One shorter than the square is read whole.
        assertKeepsSharpSquare(2000, 400)
    }

    @Test
    fun anOrdinaryPhotoIsStillDecodedSmall() {
        assertKeepsSharpSquare(4000, 3000)
        assertTrue(botPhotoDecodeEdge(4000, 3000) <= BOT_PHOTO_EDGE * 3)
    }

    @Test
    fun aVeryLongStripIsCapped() {
        assertTrue(botPhotoDecodeEdge(100_000, 10) <= MAX_BOT_PHOTO_DECODE_EDGE)
    }
}
