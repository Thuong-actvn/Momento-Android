package com.example.momento.feature.chat.data.e2ee

import android.content.Context
import android.os.SystemClock
import com.example.momento.R
import com.example.momento.core.crypto.E2eeCipher
import com.example.momento.core.crypto.E2eeKeyStore
import com.example.momento.core.network.ApiException
import com.example.momento.core.network.toApiException
import com.example.momento.feature.chat.data.mapper.backendUuid
import com.example.momento.feature.chat.data.remote.ChatError
import com.example.momento.feature.chat.data.remote.ChatException
import com.example.momento.feature.chat.data.remote.E2eeApi
import com.example.momento.feature.chat.data.remote.E2eeKeyRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException

/**
 * End-to-end encryption for chat messages and photo comments.
 *
 * Outgoing text is encrypted on this device to the recipient's public key before it reaches the
 * API; incoming envelopes are decrypted on this device. The server only stores ciphertext.
 * Plain messages from before E2EE are shown unchanged.
 */
@Singleton
class ChatE2ee @Inject constructor(
    private val api: E2eeApi,
    private val keys: E2eeKeyStore,
    @param:ApplicationContext private val context: Context,
) {
    private val registerLock = Mutex()
    private val registeredKeys = ConcurrentHashMap.newKeySet<String>()
    private val peerKeys = ConcurrentHashMap<String, CachedKey>()

    private class CachedKey(val key: PublicKey, val fetchedAt: Long)

    /** Publishes this device's public key for [accountId]; repeated calls are no-ops. */
    suspend fun registerDeviceKey(accountId: String) {
        registerLock.withLock {
            val publicKey = withContext(Dispatchers.IO) { keys.publicKeyBase64(accountId) }
            val marker = "$accountId|$publicKey"
            if (marker in registeredKeys) return
            api.registerKey(E2eeKeyRequest(publicKey))
            registeredKeys.add(marker)
        }
    }

    suspend fun encryptFor(accountId: String, peerId: String, plaintext: String): String {
        registerDeviceKey(accountId)
        val peerKey = peerPublicKey(peerId)
        return withContext(Dispatchers.Default) {
            E2eeCipher.encrypt(plaintext, keys.keyPair(accountId), peerKey)
        }
    }

    /** Returns the readable text, or a placeholder when this device cannot decrypt the envelope. */
    fun decryptForDisplay(accountId: String, content: String): String {
        if (!E2eeCipher.isEnvelope(content)) return content
        return try {
            E2eeCipher.decrypt(content, keys.keyPair(accountId))
        } catch (_: Exception) {
            context.getString(R.string.chat_message_undecryptable)
        }
    }

    /** Forgets server-side state cached for the signed-in account. Device keys are kept. */
    fun clearSessionCache() {
        peerKeys.clear()
        registeredKeys.clear()
    }

    private suspend fun peerPublicKey(peerId: String): PublicKey {
        val now = SystemClock.elapsedRealtime()
        peerKeys[peerId]?.takeIf { now - it.fetchedAt < PEER_KEY_TTL_MS }?.let { return it.key }

        val response = try {
            api.getKey(peerId)
        } catch (error: HttpException) {
            throw keyLookupFailure(error.toApiException())
        } catch (error: ApiException) {
            throw keyLookupFailure(error)
        }
        val dto = response.requireData()
        val keyOwner = backendUuid(checkNotNull(dto.userId) { "Backend response is missing userId" })
        check(keyOwner == peerId) { "The backend returned another user's key" }
        val key = E2eeCipher.publicKeyFromBase64(checkNotNull(dto.publicKey) { "Backend response is missing publicKey" })
        peerKeys[peerId] = CachedKey(key, now)
        return key
    }

    private fun keyLookupFailure(error: ApiException): Exception = when (error.code) {
        "E2EE_KEY_NOT_FOUND" ->
            ChatException(ChatError.E2EE_UNAVAILABLE, error.code, error.statusCode, cause = error)
        // The key directory answers USER_NOT_FOUND for anyone who is not a current friend, so it
        // cannot be used to probe accounts. For a known chat peer that means the friendship ended
        // or a block exists: report it as "not allowed", not as a missing user.
        "USER_NOT_FOUND" ->
            ChatException(ChatError.FORBIDDEN, error.code, error.statusCode, cause = error)
        else -> error
    }

    private companion object {
        // A peer who reinstalls registers a new key; refetch it after a short while.
        const val PEER_KEY_TTL_MS = 5 * 60 * 1000L
    }
}
