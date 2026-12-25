package com.example.momento.core.crypto

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class E2eeCipherTest {

    private val alice = E2eeCipher.generateKeyPair()
    private val bob = E2eeCipher.generateKeyPair()
    private val eve = E2eeCipher.generateKeyPair()

    @Test
    fun recipient_decryptsWhatTheSenderEncrypted() {
        val envelope = E2eeCipher.encrypt("Xin chào Bob 👋", alice, bob.public)

        assertTrue(E2eeCipher.isEnvelope(envelope))
        assertFalse(envelope.contains("Xin chào"))
        assertEquals("Xin chào Bob 👋", E2eeCipher.decrypt(envelope, bob))
    }

    @Test
    fun sender_canReadItsOwnSentMessage() {
        val envelope = E2eeCipher.encrypt("hello", alice, bob.public)

        assertEquals("hello", E2eeCipher.decrypt(envelope, alice))
    }

    @Test
    fun thirdParty_cannotDecrypt() {
        val envelope = E2eeCipher.encrypt("secret", alice, bob.public)

        assertThrows(E2eeException::class.java) { E2eeCipher.decrypt(envelope, eve) }
    }

    @Test
    fun sameText_encryptsDifferentlyEachTime() {
        assertNotEquals(E2eeCipher.encrypt("hi", alice, bob.public), E2eeCipher.encrypt("hi", alice, bob.public))
    }

    @Test
    fun tamperedCiphertext_isRejected() {
        val envelope = E2eeCipher.encrypt("pay 10", alice, bob.public)
        val tampered = envelope.dropLast(2) + if (envelope.endsWith("AA")) "BB" else "AA"

        assertThrows(E2eeException::class.java) { E2eeCipher.decrypt(tampered, bob) }
    }

    @Test
    fun swappingTheEmbeddedKeys_isRejected() {
        val parts = E2eeCipher.encrypt("hello", alice, bob.public).removePrefix(E2eeCipher.PREFIX).split('.')
        val swapped = E2eeCipher.PREFIX + listOf(parts[1], parts[0], parts[2], parts[3]).joinToString(".")

        assertThrows(E2eeException::class.java) { E2eeCipher.decrypt(swapped, bob) }
    }

    @Test
    fun publicKey_roundTripsThroughTheDirectoryFormat() {
        val base64 = Base64.getEncoder().encodeToString(bob.public.encoded)
        val envelope = E2eeCipher.encrypt("via directory", alice, E2eeCipher.publicKeyFromBase64(base64))

        assertEquals("via directory", E2eeCipher.decrypt(envelope, bob))
    }

    @Test
    fun plainText_isNotTreatedAsAnEnvelope() {
        assertFalse(E2eeCipher.isEnvelope("a legacy plain message"))
        assertThrows(E2eeException::class.java) { E2eeCipher.decrypt("a legacy plain message", bob) }
    }
}
