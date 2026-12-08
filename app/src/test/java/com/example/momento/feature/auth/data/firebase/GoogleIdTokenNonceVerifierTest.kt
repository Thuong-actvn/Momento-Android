package com.example.momento.feature.auth.data.firebase

import java.nio.charset.StandardCharsets
import java.util.Base64
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleIdTokenNonceVerifierTest {

    private fun buildUnsignedJwt(payloadJson: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val payload = encoder.encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
        return "$header.$payload.signature"
    }

    @Test
    fun verifyGoogleIdTokenNonce_matchingNonce_returnsTrue() {
        val expected = "9f86d081884c7d659a2feaa0c55ad015"
        val jwt = buildUnsignedJwt("""{"sub":"123","nonce":"$expected"}""")

        assertTrue(verifyGoogleIdTokenNonce(jwt, expected))
    }

    @Test
    fun verifyGoogleIdTokenNonce_mismatchedNonce_returnsFalse() {
        val jwt = buildUnsignedJwt("""{"sub":"123","nonce":"different-nonce"}""")

        assertFalse(verifyGoogleIdTokenNonce(jwt, "expected-nonce"))
    }

    @Test
    fun verifyGoogleIdTokenNonce_missingNonceClaim_returnsFalse() {
        val jwt = buildUnsignedJwt("""{"sub":"123"}""")

        assertFalse(verifyGoogleIdTokenNonce(jwt, "expected-nonce"))
    }

    @Test
    fun verifyGoogleIdTokenNonce_malformedTokenOrBlankExpected_returnsFalse() {
        assertFalse(verifyGoogleIdTokenNonce("not-a-jwt", "expected-nonce"))
        assertFalse(verifyGoogleIdTokenNonce(buildUnsignedJwt("""{"nonce":""}"""), ""))
    }
}
