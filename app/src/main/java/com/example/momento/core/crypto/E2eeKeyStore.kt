package com.example.momento.core.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import androidx.core.util.tryWrite
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyStore
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import okio.ByteString.Companion.encodeUtf8

/**
 * Holds each account's end-to-end encryption key pair on this device.
 *
 * The EC P-256 private key is stored encrypted with an AES-256-GCM key that lives in the Android
 * Keystore and cannot be exported, so a copied file is useless off the device. Key agreement in
 * the Keystore itself needs API 31, while this app supports API 26, hence the wrapping.
 * Keys survive sign-out so earlier conversations stay readable after signing back in.
 */
@Singleton
class E2eeKeyStore @Inject constructor(
    @param:ApplicationContext context: Context,
) {
    private val directory = File(context.noBackupFilesDir, "e2ee")
    private val cache = mutableMapOf<String, KeyPair>()

    @Synchronized
    fun keyPair(accountId: String): KeyPair =
        cache.getOrPut(accountId) { load(accountId) ?: create(accountId) }

    /** Standard-Base64 X.509 public key, as the key directory API expects. */
    fun publicKeyBase64(accountId: String): String =
        Base64.getEncoder().encodeToString(keyPair(accountId).public.encoded)

    private fun load(accountId: String): KeyPair? {
        val publicFile = publicFile(accountId)
        val privateFile = privateFile(accountId)
        if (!publicFile.isFile || !privateFile.isFile) return null
        return try {
            val factory = KeyFactory.getInstance("EC")
            val publicKey = factory.generatePublic(X509EncodedKeySpec(publicFile.readBytes()))
            val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(unwrap(privateFile.readBytes())))
            KeyPair(publicKey, privateKey)
        } catch (error: Exception) {
            // The Keystore key is gone (for example after a device restore): start a new identity.
            Log.w(TAG, "Unable to load the E2EE key pair; generating a new one", error)
            null
        }
    }

    private fun create(accountId: String): KeyPair {
        val keyPair = E2eeCipher.generateKeyPair()
        directory.mkdirs()
        write(privateFile(accountId), wrap(keyPair.private.encoded))
        write(publicFile(accountId), keyPair.public.encoded)
        return keyPair
    }

    private fun write(file: File, bytes: ByteArray) {
        AtomicFile(file).tryWrite { output -> output.write(bytes) }
    }

    private fun wrap(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, wrappingKey()) }
        return cipher.iv + cipher.doFinal(plaintext)
    }

    private fun unwrap(payload: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, payload, 0, IV_BYTES))
        }
        return cipher.doFinal(payload, IV_BYTES, payload.size - IV_BYTES)
    }

    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(WRAPPING_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    WRAPPING_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private fun fileKey(accountId: String) = accountId.encodeUtf8().sha256().hex()

    private fun publicFile(accountId: String) = File(directory, "${fileKey(accountId)}.pub")

    private fun privateFile(accountId: String) = File(directory, "${fileKey(accountId)}.key")

    private companion object {
        const val TAG = "MomentoE2ee"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val WRAPPING_KEY_ALIAS = "momento_e2ee_wrapping_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
