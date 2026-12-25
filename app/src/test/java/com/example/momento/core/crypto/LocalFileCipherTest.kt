package com.example.momento.core.crypto

import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFileCipherTest {

    private fun randomKey() = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES")

    private val key = randomKey()
    private val cipher = LocalFileCipher { key }
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(2048) { it.toByte() }

    @Test
    fun encryptThenDecrypt_returnsTheOriginalBytes() {
        val encrypted = cipher.encrypt(jpeg)

        assertTrue(cipher.isEncrypted(encrypted))
        assertFalse(encrypted.copyOfRange(0, 3).contentEquals(jpeg.copyOfRange(0, 3)))
        assertArrayEquals(jpeg, cipher.decryptOrNull(encrypted))
    }

    @Test
    fun oldPlaintextFile_isNotTreatedAsEncrypted() {
        assertFalse(cipher.isEncrypted(jpeg))
        assertNull(cipher.decryptOrNull(jpeg))
    }

    @Test
    fun tamperedFile_isRejected() {
        val encrypted = cipher.encrypt(jpeg)
        encrypted[encrypted.size - 1] = (encrypted[encrypted.size - 1].toInt() xor 1).toByte()

        assertNull(cipher.decryptOrNull(encrypted))
    }

    @Test
    fun anotherInstallsKey_cannotDecrypt() {
        val encrypted = cipher.encrypt(jpeg)
        val otherKey = randomKey()

        assertNull(LocalFileCipher { otherKey }.decryptOrNull(encrypted))
    }
}
