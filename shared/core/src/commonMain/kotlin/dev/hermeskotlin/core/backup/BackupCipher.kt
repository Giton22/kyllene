package dev.hermeskotlin.core.backup

/** An encrypted backup's bytes and how they were sealed, which goes in the file's header. */
class SealedBackup(val encryption: BackupEncryption, val ciphertext: ByteArray)

/**
 * Encrypts a backup with a passphrase. The platform has the real one (AES-256-GCM with a PBKDF2 key, in
 * `jvmShared`); tests of the codec use a fake.
 */
interface BackupCipher {

    /**
     * Seals [plain] under [passphrase] with a fresh salt and nonce, bound to [header] (which has no
     * [BackupHeader.encryption] yet) and to the returned [SealedBackup.encryption].
     */
    fun seal(plain: ByteArray, passphrase: String, header: BackupHeader): SealedBackup

    /**
     * Opens what [seal] made, with the salt, nonce and iteration count in [header]'s [BackupHeader.encryption].
     * Throws [BackupException] with [BackupError.WrongPassphraseOrDamaged] for a wrong passphrase, an edited
     * header and changed bytes alike.
     */
    fun open(ciphertext: ByteArray, passphrase: String, header: BackupHeader): ByteArray
}
