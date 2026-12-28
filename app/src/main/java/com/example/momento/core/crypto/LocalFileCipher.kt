package com.example.momento.core.crypto

import java.io.BufferedOutputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM for small cached files (Journal previews).
 *
 * Format: `MENC1` magic, 12-byte random IV, ciphertext with the 16-byte GCM tag. The magic lets
 * readers tell an encrypted file from one written by an older version of the app.
 */
class LocalFileCipher(private val key: () -> SecretKey) {

    fun encrypt(plaintext: ByteArray): ByteArray {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        }
        return MAGIC + iv + cipher.doFinal(plaintext)
    }

    /** The caller owns output. Finish authentication before AtomicFile commits the write. */
    fun encryptTo(output: OutputStream, encode: (OutputStream) -> Unit) {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        output.write(MAGIC)
        output.write(iv)
        val chunks = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length > 0) cipher.update(bytes, offset, length)?.let(output::write)
            }
        }
        val jpeg = BufferedOutputStream(chunks, 64 * 1024)
        encode(jpeg)
        jpeg.flush()
        output.write(cipher.doFinal())
    }

    /** Returns null for data that is not in this format (for example an old plaintext file). */
    fun decryptOrNull(payload: ByteArray): ByteArray? {
        if (!isEncrypted(payload) || payload.size < MAGIC.size + IV_BYTES + TAG_BITS / 8) return null
        return try {
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, payload, MAGIC.size, IV_BYTES))
                doFinal(payload, MAGIC.size + IV_BYTES, payload.size - MAGIC.size - IV_BYTES)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isEncrypted(payload: ByteArray): Boolean =
        payload.size >= MAGIC.size && MAGIC.indices.all { payload[it] == MAGIC[it] }

    private companion object {
        val MAGIC = "MENC1".toByteArray(Charsets.US_ASCII)
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        val random = SecureRandom()
    }
}
