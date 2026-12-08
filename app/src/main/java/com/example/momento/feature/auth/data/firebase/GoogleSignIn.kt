package com.example.momento.feature.auth.data.firebase

import android.app.Activity
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.example.momento.R
import com.example.momento.core.common.suspendRunCatching
import com.example.momento.core.user.domain.model.CurrentUser
import com.example.momento.feature.auth.domain.repository.AuthProvider
import com.example.momento.feature.auth.domain.repository.AuthRepository
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import dagger.Lazy
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class GoogleSignIn @Inject constructor(
    private val firebase: Lazy<FirebaseAuth>,
    private val repository: AuthRepository,
) {
    suspend fun signIn(activity: Activity): Result<CurrentUser> = suspendRunCatching {
        val clientId = activity.getString(R.string.default_web_client_id)
        val expectedNonce = generateHashedNonce()
        val option = GetSignInWithGoogleOption.Builder(clientId)
            .setNonce(expectedNonce)
            .build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val credential = CredentialManager.create(activity).getCredential(activity, request).credential
        check(credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            "Unsupported Google credential"
        }
        val googleToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
        check(verifyGoogleIdTokenNonce(googleToken, expectedNonce)) {
            "Google ID token nonce mismatch"
        }
        firebase.get().signInWithCredential(GoogleAuthProvider.getCredential(googleToken, null)).await()
        try {
            repository.syncUser(AuthProvider.GOOGLE).getOrThrow()
        } catch (error: Throwable) {
            if (error !is CancellationException) {
                firebase.get().signOut()
            }
            throw error
        }
    }

    private fun generateHashedNonce(): String {
        val rawBytes = ByteArray(32)
        SecureRandom().nextBytes(rawBytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(rawBytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

internal fun verifyGoogleIdTokenNonce(idToken: String, expectedNonce: String): Boolean {
    if (expectedNonce.isBlank()) return false
    val parts = idToken.split('.')
    if (parts.size != 3) return false
    return runCatching {
        val payloadBytes = Base64.getUrlDecoder().decode(parts[1])
        val payloadJson = String(payloadBytes, StandardCharsets.UTF_8)
        val nonce = Json.parseToJsonElement(payloadJson).jsonObject["nonce"]?.jsonPrimitive?.contentOrNull
        nonce != null && MessageDigest.isEqual(
            nonce.toByteArray(StandardCharsets.UTF_8),
            expectedNonce.toByteArray(StandardCharsets.UTF_8),
        )
    }.getOrDefault(false)
}
