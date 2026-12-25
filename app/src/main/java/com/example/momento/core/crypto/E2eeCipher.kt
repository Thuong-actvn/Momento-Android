package com.example.momento.core.crypto

import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class E2eeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * End-to-end encryption of chat messages between two users' EC P-256 key pairs.
 *
 * Key agreement: ECDH(own private key, peer public key) gives a shared secret that only the two
 * key owners can compute. HKDF-SHA256 turns it into a 256-bit AES key; the salt is the hash of
 * both public keys in a fixed order, so both sides derive the same key.
 *
 * Envelope: `e2ee:v1:<sender key>.<recipient key>.<nonce>.<ciphertext>`, each part Base64url.
 * Both public keys travel with the message, so either party can decrypt it later from its own
 * private key, and they are bound to the ciphertext as AES-GCM additional data.
 */
object E2eeCipher {
    const val PREFIX = "e2ee:v1:"

    private const val HKDF_INFO = "momento-e2ee-v1"
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BYTES = 32

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
    private val random = SecureRandom()

    fun isEnvelope(content: String): Boolean = content.startsWith(PREFIX)

    fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"), random)
        generateKeyPair()
    }

    /** Parses the standard-Base64 X.509 public key format used by the key directory API. */
    fun publicKeyFromBase64(base64: String): PublicKey = try {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(base64)))
    } catch (error: Exception) {
        throw E2eeException("Invalid peer public key", error)
    }

    fun encrypt(plaintext: String, own: KeyPair, peerPublic: PublicKey): String {
        val senderKey = own.public.encoded
        val recipientKey = peerPublic.encoded
        val sender = encoder.encodeToString(senderKey)
        val recipient = encoder.encodeToString(recipientKey)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, deriveKey(own.private, peerPublic, senderKey, recipientKey),
                GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(additionalData(sender, recipient))
        }
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        return PREFIX + listOf(sender, recipient, encoder.encodeToString(nonce), encoder.encodeToString(ciphertext))
            .joinToString(".")
    }

    /** Decrypts an envelope that was sent by or to [own]'s public key. */
    fun decrypt(envelope: String, own: KeyPair): String {
        if (!isEnvelope(envelope)) throw E2eeException("Not an end-to-end encrypted message")
        val parts = envelope.removePrefix(PREFIX).split('.')
        if (parts.size != 4) throw E2eeException("Malformed envelope")
        val (sender, recipient, nonce, ciphertext) = parts
        val ownKey = encoder.encodeToString(own.public.encoded)
        val peer = when (ownKey) {
            sender -> recipient
            recipient -> sender
            else -> throw E2eeException("The message was encrypted for another key")
        }
        return try {
            val peerPublic = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decoder.decode(peer)))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE,
                    deriveKey(own.private, peerPublic, decoder.decode(sender), decoder.decode(recipient)),
                    GCMParameterSpec(TAG_BITS, decoder.decode(nonce)))
                updateAAD(additionalData(sender, recipient))
            }
            String(cipher.doFinal(decoder.decode(ciphertext)), StandardCharsets.UTF_8)
        } catch (error: Exception) {
            throw E2eeException("Unable to decrypt the message", error)
        }
    }

    private fun deriveKey(own: PrivateKey, peer: PublicKey, keyA: ByteArray, keyB: ByteArray): SecretKeySpec {
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(own)
            doPhase(peer, true)
            generateSecret()
        }
        try {
            val (first, second) = if (compareUnsigned(keyA, keyB) <= 0) keyA to keyB else keyB to keyA
            val salt = MessageDigest.getInstance("SHA-256").digest(first + second)
            return SecretKeySpec(hkdfSha256(salt, shared, HKDF_INFO.toByteArray(StandardCharsets.UTF_8)), "AES")
        } finally {
            shared.fill(0)
        }
    }

    /** RFC 5869 HKDF with SHA-256, producing one 32-byte block. */
    private fun hkdfSha256(salt: ByteArray, inputKey: ByteArray, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val pseudoRandomKey = mac.doFinal(inputKey)
        mac.init(SecretKeySpec(pseudoRandomKey, "HmacSHA256"))
        mac.update(info)
        mac.update(1)
        return mac.doFinal().copyOf(KEY_BYTES)
    }

    private fun additionalData(sender: String, recipient: String): ByteArray =
        "$PREFIX$sender.$recipient".toByteArray(StandardCharsets.UTF_8)

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val difference = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (difference != 0) return difference
        }
        return a.size - b.size
    }
}
