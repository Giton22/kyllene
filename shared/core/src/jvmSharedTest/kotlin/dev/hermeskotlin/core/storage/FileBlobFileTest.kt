package dev.hermeskotlin.core.storage

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse

class FileBlobFileTest {

    @Test
    fun writeOverwritesExistingFileCleanly() = runTest {
        val dir = Files.createTempDirectory("blob-test").toFile()
        try {
            val target = File(dir, "wallpaper-undo.jpg")
            val blob = FileBlobFile(target)
            blob.write(byteArrayOf(1, 2, 3))
            assertContentEquals(byteArrayOf(1, 2, 3), blob.read())

            // Overwriting an existing file must work on Windows as well as POSIX.
            blob.write(byteArrayOf(4, 5, 6, 7))
            assertContentEquals(byteArrayOf(4, 5, 6, 7), blob.read())
            assertFalse(File(dir, "wallpaper-undo.jpg.part").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
