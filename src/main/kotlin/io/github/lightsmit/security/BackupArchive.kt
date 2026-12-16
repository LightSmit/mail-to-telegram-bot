package io.github.lightsmit.security

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Format v1: ASCII magic (8 bytes), nonce (12), AES-GCM ciphertext of gzip, tag (16).
 * The complete header is authenticated as AAD. The key is a separate random 32-byte secret.
 */
internal class BackupArchive(encodedKey: String?) {
    private val key: SecretKeySpec

    init {
        val raw = try {
            Base64.getDecoder().decode(encodedKey ?: "")
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("BACKUP_ENCRYPTION_KEY must be a Base64-encoded 32-byte key")
        }
        try {
            require(raw.size == 32 && Base64.getEncoder().encodeToString(raw) == encodedKey) {
                "BACKUP_ENCRYPTION_KEY must be a Base64-encoded 32-byte key"
            }
            key = SecretKeySpec(raw, "AES")
        } finally {
            raw.fill(0)
        }
    }

    /** Compress directly into encryption: never create an unencrypted gzip archive. */
    fun write(snapshot: Path, target: Path) {
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val header = MAGIC.toByteArray(Charsets.US_ASCII) + nonce
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(header)
        Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
            output.write(header)
            CipherOutputStream(output, cipher).use { encrypted ->
                GZIPOutputStream(encrypted).use { gzip -> Files.copy(snapshot, gzip) }
            }
        }
    }

    companion object {
        const val MAGIC = "MTGBK001"
    }
}
