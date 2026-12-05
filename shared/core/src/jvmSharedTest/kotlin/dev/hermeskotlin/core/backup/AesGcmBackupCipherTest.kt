package dev.hermeskotlin.core.backup

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.Normalizer
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** A low iteration count keeps these quick; the real default is only checked for what it writes. */
class AesGcmBackupCipherTest {

    private val cipher = AesGcmBackupCipher(iterations = 1_000)
    private val header = BackupHeader(
        appVersion = "1.42.0",
        platform = "android",
        device = "test-phone-8",
        installId = "dGhpcy1pbnN0YWxs",
        createdAt = "2026-12-04T10:15:00Z",
    )
    private val plain = """{"sections":{"settings":{"startInstruction":"Keep it short"}}}""".encodeToByteArray()

    private fun sealed(with: BackupCipher = cipher): Pair<BackupHeader, ByteArray> {
        val sealed = with.seal(plain, "correct horse battery", header)
        return header.copy(encryption = sealed.encryption) to sealed.ciphertext
    }

    private fun assertDoesNotOpen(ciphertext: ByteArray, passphrase: String, header: BackupHeader) {
        val failure = assertFailsWith<BackupException> { cipher.open(ciphertext, passphrase, header) }
        assertEquals(BackupError.WrongPassphraseOrDamaged, failure.error)
    }

    @Test
    fun roundTripsWithAFreshSaltAndNonceEachTime() {
        val (bound, ciphertext) = sealed()
        val encryption = bound.encryption!!
        assertEquals("AES-256-GCM", encryption.cipher)
        assertEquals("PBKDF2-HMAC-SHA256", encryption.kdf)
        assertEquals(1_000, encryption.iterations)
        assertEquals(16, Base64.decode(encryption.salt).size)
        assertEquals(12, Base64.decode(encryption.nonce).size)
        assertFalse("Keep it short" in ciphertext.decodeToString())
        assertContentEquals(plain, cipher.open(ciphertext, "correct horse battery", bound))

        val (again, other) = sealed()
        assertNotEquals(encryption.salt, again.encryption!!.salt)
        assertNotEquals(encryption.nonce, again.encryption!!.nonce)
        assertFalse(ciphertext.contentEquals(other))
    }

    @Test
    fun newBackupsUse600kIterationsUnlessToldOtherwise() {
        assertEquals(600_000, AesGcmBackupCipher.DEFAULT_ITERATIONS)
    }

    @Test
    fun aWrongPassphraseDoesNotOpenIt() {
        val (bound, ciphertext) = sealed()
        assertDoesNotOpen(ciphertext, "correct horse batterY", bound)
        assertDoesNotOpen(ciphertext, "", bound)
    }

    @Test
    fun changedBytesDoNotOpen() {
        val (bound, ciphertext) = sealed()
        assertDoesNotOpen(ciphertext.copyOf().also { it[3] = (it[3] + 1).toByte() }, "correct horse battery", bound)
        assertDoesNotOpen(ciphertext.copyOf(ciphertext.size - 1), "correct horse battery", bound)
        assertDoesNotOpen(ByteArray(0), "correct horse battery", bound)
    }

    @Test
    fun anyEditedHeaderFieldDoesNotOpen() {
        val (bound, ciphertext) = sealed()
        val encryption = bound.encryption!!
        val edits = listOf(
            bound.copy(formatVersion = 2),
            bound.copy(appVersion = "1.42.1"),
            bound.copy(platform = "linux"),
            bound.copy(device = "test-phone-9"),
            bound.copy(installId = "b3RoZXItaW5zdGFsbA"),
            bound.copy(createdAt = "2026-12-05T10:15:00Z"),
            // Fewer rounds would make guessing cheaper, were it let through.
            bound.copy(encryption = encryption.copy(iterations = 999)),
            bound.copy(encryption = encryption.copy(salt = Base64.encode(ByteArray(16)))),
            bound.copy(encryption = encryption.copy(nonce = Base64.encode(ByteArray(12)))),
            bound.copy(encryption = encryption.copy(cipher = "AES-128-GCM")),
            bound.copy(encryption = encryption.copy(kdf = "none")),
            bound.copy(encryption = encryption.copy(iterations = 0)),
            bound.copy(encryption = encryption.copy(iterations = Int.MAX_VALUE)),
            bound.copy(encryption = encryption.copy(salt = "not base64!")),
            // Two fields that only read the same run together: the lengths keep them apart.
            bound.copy(platform = "androidtest-phone-8", device = ""),
        )
        for (edited in edits) assertDoesNotOpen(ciphertext, "correct horse battery", edited)
    }

    @Test
    fun aFileSealedWithAnotherIterationCountStillOpens() {
        // What the file says decides, not what this version writes: older and newer backups both open.
        for (other in listOf(AesGcmBackupCipher(iterations = 250), AesGcmBackupCipher(iterations = 4_000))) {
            val (bound, ciphertext) = sealed(other)
            assertContentEquals(plain, cipher.open(ciphertext, "correct horse battery", bound))
        }
    }

    @Test
    fun thePassphraseOpensHoweverItsAccentsWereTyped() {
        val composed = Normalizer.normalize("café au lait", Normalizer.Form.NFC)
        val decomposed = Normalizer.normalize(composed, Normalizer.Form.NFD)
        assertNotEquals(composed, decomposed)
        val sealed = cipher.seal(plain, composed, header)
        assertContentEquals(plain, cipher.open(sealed.ciphertext, decomposed, header.copy(encryption = sealed.encryption)))
    }

    @Test
    fun aWholeFileRoundTripsThroughTheCodec() {
        val codec = BackupCodec(cipher)
        val sections = buildJsonObject { put("wallpaper", "AQID") }
        val file = codec.encode(header, sections, "correct horse battery")
        assertEquals(sections, codec.decode(file, "correct horse battery").sections)
        assertEquals(BackupError.WrongPassphraseOrDamaged, assertFailsWith<BackupException> { codec.decode(file, "another passphrase") }.error)

        // Lowering the count in the file itself, as someone after the passphrase would.
        val weakened = file.decodeToString().replace("\"iterations\":1000", "\"iterations\":1").encodeToByteArray()
        assertEquals(1, codec.readHeader(weakened).encryption?.iterations)
        assertEquals(BackupError.WrongPassphraseOrDamaged, assertFailsWith<BackupException> { codec.decode(weakened, "correct horse battery") }.error)
    }

    @Test
    fun theFileStampIsTheLocalMinute() {
        assertEquals(true, Regex("""\d{4}-\d{2}-\d{2}-\d{4}""").matches(backupFileStamp(1_796_379_300_000)))
    }
}
