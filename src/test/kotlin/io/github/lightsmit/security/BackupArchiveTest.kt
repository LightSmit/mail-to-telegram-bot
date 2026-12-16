package io.github.lightsmit.security

import java.nio.file.Files
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class BackupArchiveTest {
    private val key = ByteArray(32) { it.toByte() }
    private val encoded = Base64.getEncoder().encodeToString(key)

    private fun decrypt(bytes: ByteArray, rawKey: ByteArray = key): ByteArray {
        assertContentEquals("MTGBK001".toByteArray(Charsets.US_ASCII), bytes.copyOfRange(0, 8))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(rawKey, "AES"), GCMParameterSpec(128, bytes.copyOfRange(8, 20)))
        cipher.updateAAD(bytes.copyOfRange(0, 20))
        val gzip = cipher.doFinal(bytes.copyOfRange(20, bytes.size))
        return GZIPInputStream(gzip.inputStream()).use { it.readBytes() }
    }

    @Test
    fun `encrypted compressed archive round trips with unique nonce`() {
        val dir = createTempDirectory("backup-archive-test-")
        try {
            val source = dir.resolve("snapshot.db")
            val data = ByteArray(131072) { (it % 251).toByte() }
            Files.write(source, data)
            val archive = BackupArchive(encoded)
            val first = dir.resolve("first.enc")
            val second = dir.resolve("second.enc")
            archive.write(source, first)
            archive.write(source, second)
            val a = Files.readAllBytes(first)
            val b = Files.readAllBytes(second)
            assertContentEquals(data, decrypt(a))
            assertContentEquals(data, decrypt(b))
            assertFalse(a.copyOfRange(8, 20).contentEquals(b.copyOfRange(8, 20)))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `tampered ciphertext and wrong key fail authentication`() {
        val dir = createTempDirectory("backup-archive-test-")
        try {
            val source = dir.resolve("snapshot.db")
            Files.write(source, byteArrayOf(1, 2, 3))
            val target = dir.resolve("archive.enc")
            BackupArchive(encoded).write(source, target)
            val bytes = Files.readAllBytes(target)
            assertFailsWith<AEADBadTagException> { decrypt(bytes, ByteArray(32) { 42 }) }
            bytes[20] = (bytes[20].toInt() xor 1).toByte()
            assertFailsWith<AEADBadTagException> { decrypt(bytes) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `missing malformed and short keys are rejected`() {
        for (invalid in listOf(null, "", "bad-key", Base64.getEncoder().encodeToString(ByteArray(16)), encoded.trimEnd('='))) {
            assertFailsWith<IllegalArgumentException> { BackupArchive(invalid) }
        }
    }
}
