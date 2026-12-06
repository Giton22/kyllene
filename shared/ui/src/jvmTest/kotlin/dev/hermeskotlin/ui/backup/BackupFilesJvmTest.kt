package dev.hermeskotlin.ui.backup

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class BackupFilesJvmTest {

    @Test
    fun readBackupAtMostReadsUpToLimitAndRefusesLargerFiles() {
        val dir = Files.createTempDirectory("backup-read-test").toFile()
        try {
            val exact = File(dir, "exact.json").apply { writeBytes(ByteArray(16) { it.toByte() }) }
            assertContentEquals(ByteArray(16) { it.toByte() }, exact.readBackupAtMost(limit = 16))

            val tooBig = File(dir, "too-big.json").apply { writeBytes(ByteArray(17) { it.toByte() }) }
            assertNull(tooBig.readBackupAtMost(limit = 16))
        } finally {
            dir.deleteRecursively()
        }
    }
}
