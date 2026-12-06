package dev.hermeskotlin.core.backup

import java.security.SecureRandom
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/**
 * The backup's encryption: AES-256-GCM under a key PBKDF2-HMAC-SHA256 makes from the passphrase, with a random
 * 16-byte salt and 12-byte nonce for every file, and the header as associated data. New files use [iterations];
 * opening uses the count in the file, so older and newer backups both open.
 */
class AesGcmBackupCipher(private val iterations: Int = DEFAULT_ITERATIONS) : BackupCipher {

    private val random = SecureRandom()

    override fun seal(plain: ByteArray, passphrase: String, header: BackupHeader): SealedBackup {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val encryption = BackupEncryption(iterations = iterations, salt = Base64.encode(salt), nonce = Base64.encode(nonce))
        val bound = header.copy(encryption = encryption)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key(passphrase, salt, iterations), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(bound.associatedData())
        }
        return SealedBackup(encryption, cipher.doFinal(plain))
    }

    override fun open(ciphertext: ByteArray, passphrase: String, header: BackupHeader): ByteArray = try {
        val encryption = requireNotNull(header.encryption)
        require(encryption.cipher == BackupEncryption.CIPHER && encryption.kdf == BackupEncryption.KDF)
        // The count comes from the file: one that would take hours is a broken or hostile file, not a backup.
        require(encryption.iterations in 1..MAX_ITERATIONS)
        val salt = Base64.decode(encryption.salt)
        val nonce = Base64.decode(encryption.nonce)
        require(salt.isNotEmpty() && nonce.size == NONCE_BYTES)
        Cipher.getInstance(TRANSFORMATION).run {
            init(Cipher.DECRYPT_MODE, key(passphrase, salt, encryption.iterations), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(header.associatedData())
            doFinal(ciphertext)
        }
    } catch (_: Exception) {
        // A wrong passphrase, an edited header and changed bytes all fail the same tag check.
        throw BackupException(BackupError.WrongPassphraseOrDamaged)
    }

    /** The same passphrase typed on another keyboard may compose its accents differently, so it's normalized first. */
    private fun key(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val chars = Normalizer.normalize(passphrase, Normalizer.Form.NFC).toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, KEY_BITS)
        var encoded: ByteArray? = null
        return try {
            encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(encoded, "AES")
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
            encoded?.fill(0)
        }
    }

    companion object {
        const val DEFAULT_ITERATIONS = 600_000

        private const val MAX_ITERATIONS = 5_000_000
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val SALT_BYTES = 16
        private const val NONCE_BYTES = 12
        private const val KEY_BITS = 256
        private const val TAG_BITS = 128
    }
}

/** [epochMillis] as `yyyy-MM-dd-HHmm` on this device's clock, for a backup's file name. */
fun backupFileStamp(epochMillis: Long): String = FILE_STAMP.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

private val FILE_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm")
