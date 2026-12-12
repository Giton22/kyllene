package dev.hermeskotlin.android.notify

import dev.hermeskotlin.core.bots.Bot
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BotPicturesTest {
    @Test
    fun removingAndReplacingAnAvatarUpdatesTheSameShortcut() = runTest {
        val bot = Bot("sample", hasAvatar = true)
        val pictures = mutableMapOf("sample" to byteArrayOf(1))
        pictures.loadPictures(listOf(bot.copy(hasAvatar = false)), reconnect = false) { byteArrayOf(0) }
        assertTrue(pictures.isEmpty())
        pictures.loadPictures(listOf(bot), reconnect = false) { byteArrayOf(2) }
        pictures.loadPictures(listOf(bot), reconnect = false) { byteArrayOf(9) }
        assertContentEquals(byteArrayOf(2), pictures[bot.name])
        pictures.loadPictures(listOf(bot), reconnect = true) { byteArrayOf(3) }
        assertContentEquals(byteArrayOf(3), pictures[bot.name])
    }

    @Test
    fun reconnectKeepsKnownPicturesOnFailureAndOnlySignalsChangedBytes() = runTest {
        val bots = listOf(Bot("sample", hasAvatar = true), Bot("other", hasAvatar = true))
        val pictures = mutableMapOf("sample" to byteArrayOf(1), "other" to byteArrayOf(2))
        val changed = pictures.loadPictures(bots, reconnect = true) { name ->
            if (name == "sample") error("offline")
            byteArrayOf(2)
        }
        assertContentEquals(byteArrayOf(1), pictures["sample"])
        assertFalse(changed)
        assertTrue(pictures.loadPictures(bots, reconnect = true) { if (it == "sample") null else byteArrayOf(3) })
        assertContentEquals(byteArrayOf(3), pictures["other"])
    }
}
