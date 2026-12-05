package dev.hermeskotlin.core.backup

import dev.hermeskotlin.core.network.HermesJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64

/** A backup file as it's written: the header's fields, then `sections`, or `encryption` and `ciphertext` in its place. */
@Serializable
private data class BackupEnvelope(
    val format: String = "",
    val formatVersion: Int = 0,
    val appVersion: String = "",
    val platform: String = "",
    val device: String = "",
    val installId: String = "",
    val createdAt: String = "",
    val encryption: BackupEncryption? = null,
    val ciphertext: String? = null,
    val sections: JsonObject? = null,
)

/**
 * Writes and reads backup files: one JSON object, plain or with its sections encrypted by [cipher]. Reading throws
 * [BackupException]; deriving an encrypted file's key is slow on purpose, so [encode] and [decode] belong off the
 * main thread.
 */
class BackupCodec(private val cipher: BackupCipher) {

    /** [sections] under [header] as a file; encrypted when there's a [passphrase]. [header] has no encryption yet. */
    fun encode(header: BackupHeader, sections: JsonObject, passphrase: String? = null): ByteArray {
        val envelope = BackupEnvelope(
            format = BACKUP_FORMAT,
            formatVersion = header.formatVersion,
            appVersion = header.appVersion,
            platform = header.platform,
            device = header.device,
            installId = header.installId,
            createdAt = header.createdAt,
        )
        val filled = if (passphrase == null) {
            envelope.copy(sections = sections)
        } else {
            val inner = buildJsonObject { put(SECTIONS, sections) }.toString().encodeToByteArray()
            val sealed = cipher.seal(inner, passphrase, header.copy(encryption = null))
            envelope.copy(encryption = sealed.encryption, ciphertext = Base64.encode(sealed.ciphertext))
        }
        return HermesJson.encodeToString(BackupEnvelope.serializer(), filled).encodeToByteArray()
    }

    /** Where and when [bytes] is from and whether it needs a passphrase, without opening it. */
    fun readHeader(bytes: ByteArray): BackupHeader = read(bytes).header()

    /** [bytes] read whole. An encrypted file needs its [passphrase]; a plain one ignores it. */
    fun decode(bytes: ByteArray, passphrase: String? = null): BackupContents {
        val envelope = read(bytes)
        val header = envelope.header()
        envelope.sections?.let { return BackupContents(header, it) }
        if (passphrase == null) throw BackupException(BackupError.PassphraseNeeded)
        val sealed = try {
            Base64.decode(envelope.ciphertext.orEmpty())
        } catch (_: IllegalArgumentException) {
            throw BackupException(BackupError.WrongPassphraseOrDamaged)
        }
        val inner = cipher.open(sealed, passphrase, header)
        val sections = try {
            HermesJson.parseToJsonElement(inner.decodeToString()).jsonObject.getValue(SECTIONS).jsonObject
        } catch (_: Exception) {
            throw BackupException(BackupError.WrongPassphraseOrDamaged)
        }
        return BackupContents(header, sections)
    }

    private fun read(bytes: ByteArray): BackupEnvelope {
        if (bytes.size > BACKUP_MAX_BYTES) throw BackupException(BackupError.TooLarge)
        val root = try {
            HermesJson.parseToJsonElement(bytes.decodeToString()).jsonObject
        } catch (_: Exception) {
            throw BackupException(BackupError.NotABackup)
        }
        val format = (root["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val version = (root["formatVersion"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: 0
        if (format != BACKUP_FORMAT || version < 1) throw BackupException(BackupError.NotABackup)
        // A newer layout may have moved or reshaped anything below, so say so before decoding the envelope.
        if (version > BACKUP_FORMAT_VERSION) throw BackupException(BackupError.NewerVersion(version))
        val envelope = try {
            HermesJson.decodeFromJsonElement(BackupEnvelope.serializer(), root)
        } catch (_: Exception) {
            throw BackupException(BackupError.NotABackup)
        }
        val sealed = envelope.encryption != null && envelope.ciphertext != null
        if (envelope.sections == null && !sealed) throw BackupException(BackupError.NotABackup)
        return envelope
    }

    private fun BackupEnvelope.header() = BackupHeader(
        formatVersion = formatVersion,
        appVersion = appVersion,
        platform = platform,
        device = device,
        installId = installId,
        createdAt = createdAt,
        // A file with both is read as plain: nothing in it was bound to the encryption fields.
        encryption = encryption.takeIf { sections == null },
    )

    private companion object {
        const val SECTIONS = "sections"
    }
}
