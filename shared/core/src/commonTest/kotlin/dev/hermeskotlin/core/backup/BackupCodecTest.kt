package dev.hermeskotlin.core.backup

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupCodecTest {

    private val codec = BackupCodec(FakeBackupCipher())
    private val header = BackupHeader(
        appVersion = "1.42.0",
        platform = "android",
        device = "test-phone-8",
        installId = "dGhpcy1pbnN0YWxs",
        createdAt = "2026-12-04T10:15:00Z",
    )
    private val sections = buildJsonObject {
        put("settings", buildJsonObject { put("theme", "Dark") })
        put("wallpaper", "AQID")
    }

    private fun failure(read: () -> Unit): BackupError = assertFailsWith<BackupException> { read() }.error

    @Test
    fun aPlainBackupRoundTripsAndSaysWhereItIsFrom() {
        val file = codec.encode(header, sections)
        val json = file.json()
        assertEquals(JsonPrimitive("kyllene-backup"), json["format"])
        assertEquals(JsonPrimitive(1), json["formatVersion"])
        // No encryption field is what says it's plain.
        assertFalse("encryption" in json)
        assertFalse("ciphertext" in json)

        assertEquals(header, codec.readHeader(file))
        assertFalse(codec.readHeader(file).encrypted)
        assertEquals(sections, codec.decode(file).sections)
        // A passphrase given for a plain file is simply not needed.
        assertEquals(sections, codec.decode(file, "correct horse").sections)
    }

    @Test
    fun anEncryptedBackupRoundTripsWithItsPassphraseOnly() {
        val file = codec.encode(header, sections, "correct horse")
        val json = file.json()
        assertFalse("sections" in json)
        assertFalse("Dark" in file.decodeToString())
        assertTrue("ciphertext" in json)

        val read = codec.readHeader(file)
        assertTrue(read.encrypted)
        assertEquals(header, read.copy(encryption = null))
        assertEquals(7, read.encryption?.iterations)

        assertEquals(sections, codec.decode(file, "correct horse").sections)
        assertEquals(BackupError.PassphraseNeeded, failure { codec.decode(file) })
        assertEquals(BackupError.WrongPassphraseOrDamaged, failure { codec.decode(file, "wrong horse") })
    }

    @Test
    fun anEditedHeaderNoLongerOpens() {
        val file = codec.encode(header, sections, "correct horse").decodeToString()
        for (edited in listOf(file.replace("test-phone-8", "test-phone-9"), file.replace("\"iterations\":7", "\"iterations\":1"))) {
            assertEquals(BackupError.WrongPassphraseOrDamaged, failure { codec.decode(edited.encodeToByteArray(), "correct horse") })
        }
    }

    @Test
    fun aNewerFormatSaysToUpdate() {
        val newer = backupFile("""{"settings":{}}""", formatVersion = 2)
        assertEquals(BackupError.NewerVersion(2), failure { codec.readHeader(newer) })
        assertEquals(BackupError.NewerVersion(2), failure { codec.decode(newer) })

        // Even when a newer layout changes the shape of encryption, ciphertext or sections.
        for (reshaped in listOf(
            """{"format":"kyllene-backup","formatVersion":2,"sections":[]}""",
            """{"format":"kyllene-backup","formatVersion":2,"encryption":"argon2id","ciphertext":123}""",
        )) {
            val bytes = reshaped.encodeToByteArray()
            assertEquals(BackupError.NewerVersion(2), failure { codec.readHeader(bytes) }, reshaped)
            assertEquals(BackupError.NewerVersion(2), failure { codec.decode(bytes) }, reshaped)
        }
    }

    @Test
    fun aFileOverTheLimitIsRefusedUnread() {
        // Valid JSON would follow, were it read: the size alone turns it down.
        val huge = ByteArray(BACKUP_MAX_BYTES.toInt() + 1) { ' '.code.toByte() }
        assertEquals(BackupError.TooLarge, failure { codec.readHeader(huge) })
        assertEquals(BackupError.TooLarge, failure { codec.decode(huge) })
    }

    @Test
    fun whatIsNotABackupIsTurnedDown() {
        for (text in listOf("", "not json", "[]", """{"format":"something-else","formatVersion":1,"sections":{}}""",
            """{"format":"kyllene-backup","formatVersion":"2","sections":{}}""",
            """{"format":"kyllene-backup","formatVersion":1}""", """{"format":"kyllene-backup","formatVersion":1,"encryption":{"iterations":7}}""")) {
            assertEquals(BackupError.NotABackup, failure { codec.readHeader(text.encodeToByteArray()) }, text)
        }
    }

    @Test
    fun aFileWithoutEncryptionReadsAsPlain() {
        val read = codec.decode(backupFile("""{"settings":{"theme":"Light"},"later":[1,2]}"""))
        assertNull(read.header.encryption)
        assertEquals("test-laptop", read.header.device)
        assertEquals("b3RoZXItaW5zdGFsbA", read.header.installId)
        assertEquals(setOf("settings", "later"), read.sections.keys)
    }

    @Test
    fun theAssociatedDataIsEachHeaderFieldInOrderWithItsLength() {
        val sealed = header.copy(appVersion = "é", encryption = BackupEncryption(iterations = 600000, salt = "c2FsdA==", nonce = "bm9uY2U="))
        val expected = listOf(
            "kyllene-backup", "1", "é", "android", "test-phone-8", "dGhpcy1pbnN0YWxs", "2026-12-04T10:15:00Z",
            "AES-256-GCM", "PBKDF2-HMAC-SHA256", "600000", "c2FsdA==", "bm9uY2U=",
        ).flatMap { field ->
            val bytes = field.encodeToByteArray()
            listOf(0, 0, 0, bytes.size.toByte()) + bytes.toList()
        }.toByteArray()
        assertContentEquals(expected, sealed.associatedData())
    }

    @Test
    fun fileNamesCarryTheDeviceLabelAndTheTime() {
        assertEquals("pixel-8-pro", backupDeviceLabel("Pixel 8 Pro"))
        assertEquals("b-ro-pc", backupDeviceLabel("  Büro_PC!  "))
        assertEquals("device", backupDeviceLabel("手机"))

        val name = backupFileName("pixel-8-pro", "2026-12-04-1015")
        assertEquals("kyllene-backup-pixel-8-pro-2026-12-04-1015.json", name)
        assertTrue(isBackupFileName(name))
        assertEquals("pixel-8-pro", backupFileDevice(name))
        // A second one made the same minute.
        assertEquals("pixel-8-pro", backupFileDevice("kyllene-backup-pixel-8-pro-2026-12-04-1015-2.json"))
        for (other in listOf("notes.json", "kyllene-backup-.json", "kyllene-backup-pixel-8-2026-12-04.json", "kyllene-backup-pixel-8-2026-12-04-1015.json.part")) {
            assertFalse(isBackupFileName(other), other)
            assertNull(backupFileDevice(other))
        }
    }
}
