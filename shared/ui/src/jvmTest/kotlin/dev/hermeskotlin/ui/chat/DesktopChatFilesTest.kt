package dev.hermeskotlin.ui.chat

import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectory
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class DesktopChatFilesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun listsConventionalFoldersNewestFirstAndHandsOffTheSelectedFile() = runBlocking {
        val home = temporary.root.toPath().toRealPath()
        val pictures = Files.createDirectories(home.resolve("Pictures/Kyllene"))
        val downloads = Files.createDirectories(home.resolve("Downloads/Kyllene"))
        val document = downloads.resolve("notes.unknown").apply { writeText("notes") }
        val image = pictures.resolve("photo.png")
        ImageIO.write(BufferedImage(1200, 600, BufferedImage.TYPE_INT_RGB), "png", image.toFile())
        Files.setLastModifiedTime(image, FileTime.fromMillis(2_000))
        Files.setLastModifiedTime(document, FileTime.fromMillis(1_000))
        home.resolve("Downloads/elsewhere.pdf").writeText("outside Kyllene")
        pictures.resolve("nested").createDirectory().resolve("another.png").writeBytes(byteArrayOf(1))
        val opened = mutableListOf<File>()

        val files = listDesktopChatFiles(home) { opened.add(it) }

        assertEquals(listOf("photo.png", "notes.unknown"), files.map { it.name })
        assertEquals(listOf(2.0, 1.0), files.map { it.modifiedAt })
        assertTrue(files[0].isImage)
        assertFalse(files[1].isImage)
        assertTrue(requireNotNull(files[0].thumbnail()).width in 1..360)
        assertNull(files[1].thumbnail())
        assertTrue(files[1].open())
        assertEquals(listOf(document.toFile()), opened)
    }

    @Test
    fun skipsLinksAndDoesNotOpenOrReadAnEntryReplacedByALink() = runBlocking {
        val home = temporary.root.toPath().toRealPath()
        val pictures = Files.createDirectories(home.resolve("Pictures/Kyllene"))
        val documents = home.resolve("Documents").createDirectory()
        val outside = home.resolve("outside").createDirectory()
        val image = pictures.resolve("photo.png").apply { writeBytes(byteArrayOf(1)) }
        val secret = outside.resolve("photo.png").apply { writeBytes(byteArrayOf(2)) }
        symlink(documents.resolve("Kyllene"), outside)
        symlink(pictures.resolve("link.png"), secret)
        val entry = listDesktopChatFiles(home) { error("linked file must not reach the opener") }.single()
        assertEquals("photo.png", entry.name)

        Files.delete(image)
        symlink(image, secret)

        assertNull(entry.thumbnail())
        assertFalse(entry.open())

        Files.move(pictures, pictures.resolveSibling("previous"))
        symlink(pictures, outside)

        assertNull(entry.thumbnail())
        assertFalse(entry.open())
    }

    private fun symlink(link: Path, target: Path) {
        try {
            Files.createSymbolicLink(link, target)
        } catch (error: IOException) {
            assumeNoException(error)
        } catch (error: UnsupportedOperationException) {
            assumeNoException(error)
        }
    }
}
