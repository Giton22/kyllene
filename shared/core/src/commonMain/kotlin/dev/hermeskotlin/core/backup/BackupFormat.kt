package dev.hermeskotlin.core.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** What every backup file's `format` says. */
const val BACKUP_FORMAT = "kyllene-backup"

/** The newest file layout this version reads and the one it writes. */
const val BACKUP_FORMAT_VERSION = 1

/** A backup file larger than this is refused before it's parsed. */
const val BACKUP_MAX_BYTES = 64L * 1024 * 1024

/** The shortest passphrase an export takes. */
const val BACKUP_MIN_PASSPHRASE = 8

/**
 * How an encrypted backup was sealed, as its file says: [salt] and [nonce] are base64, fresh for every export, and
 * [iterations] is read back from the file, so a later version can raise it and still open older backups.
 */
@Serializable
data class BackupEncryption(
    val cipher: String = CIPHER,
    val kdf: String = KDF,
    val iterations: Int = 0,
    val salt: String = "",
    val nonce: String = "",
) {
    companion object {
        const val CIPHER = "AES-256-GCM"
        const val KDF = "PBKDF2-HMAC-SHA256"
    }
}

/**
 * What a backup file says about itself outside its sections, readable without the passphrase: the install it came
 * from ([device] is only a label, [installId] is what tells installs apart), when, and how it's encrypted (null:
 * it isn't).
 */
data class BackupHeader(
    val formatVersion: Int = BACKUP_FORMAT_VERSION,
    val appVersion: String,
    val platform: String,
    val device: String,
    val installId: String,
    /** ISO 8601, UTC. */
    val createdAt: String,
    val encryption: BackupEncryption? = null,
) {
    /** Opening it takes a passphrase. */
    val encrypted: Boolean get() = encryption != null

    /**
     * What an encrypted backup's ciphertext is bound to, so an edited header (say, fewer [BackupEncryption.iterations])
     * no longer decrypts: each field in this fixed order as its UTF-8 length (4 bytes, big-endian) then its bytes.
     * Built from the values, not from the file's JSON, which another writer may order or space differently.
     */
    fun associatedData(): ByteArray {
        val sealing = requireNotNull(encryption) { "a plain backup has no associated data" }
        val fields = listOf(
            BACKUP_FORMAT, formatVersion.toString(), appVersion, platform, device, installId, createdAt,
            sealing.cipher, sealing.kdf, sealing.iterations.toString(), sealing.salt, sealing.nonce,
        ).map { it.encodeToByteArray() }
        val out = ByteArray(fields.sumOf { 4 + it.size })
        var at = 0
        for (field in fields) {
            for (shift in 24 downTo 0 step 8) out[at++] = (field.size ushr shift).toByte()
            field.copyInto(out, at)
            at += field.size
        }
        return out
    }
}

/** A backup file read and, when it was encrypted, opened: its [header] and each section's JSON by id. */
class BackupContents(val header: BackupHeader, val sections: JsonObject)

/** Why a backup couldn't be made, read or reached. The app words each one. */
sealed interface BackupError {
    /** Not a Kyllene backup, or not JSON at all. */
    data object NotABackup : BackupError

    /** Over [BACKUP_MAX_BYTES]; it wasn't parsed. */
    data object TooLarge : BackupError

    /** Written in a newer layout than [BACKUP_FORMAT_VERSION]: updating the app will read it. */
    data class NewerVersion(val formatVersion: Int) : BackupError

    /** The file is encrypted and no passphrase was given. */
    data object PassphraseNeeded : BackupError

    /** An export's passphrase is shorter than [BACKUP_MIN_PASSPHRASE]. */
    data object PassphraseTooShort : BackupError

    /** The passphrase is wrong, or the file was changed or cut short. AES-GCM can't tell which. */
    data object WrongPassphraseOrDamaged : BackupError

    /** Gateway target: a reply that isn't JSON, so something in front of the gateway doesn't forward `/api/files`. */
    data object FilesNotForwarded : BackupError

    /** Gateway target: the gateway turned the backup down as too large (413). */
    data object TooLargeForGateway : BackupError

    /** Gateway target: the call failed; [message] says why, in the gateway's or the network's words. */
    data class Gateway(val message: String) : BackupError
}

/** A backup that can't be read, thrown inside the codec and the cipher; the facade hands its [error] on as a result. */
class BackupException(val error: BackupError) : Exception(error.toString())

/** What a backup call came to: its [Success.value], or the [Failure.error] that stopped it. */
sealed interface BackupResult<out T> {
    data class Success<T>(val value: T) : BackupResult<T>
    data class Failure(val error: BackupError) : BackupResult<Nothing>
}
