package com.example.momento.core.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import androidx.core.util.tryWrite
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keys that protect data the app stores on the device (OWASP MASVS-STORAGE-1).
 *
 * One random 64-byte secret is generated per install: the first 32 bytes are the SQLCipher key
 * of the Room database, the last 32 bytes are the AES-256-GCM key for cached files. The secret is
 * stored only wrapped by a non-exportable AES-256-GCM key in the Android Keystore, so the files
 * copied off the device (backup, root, forensic image) cannot be decrypted.
 */
@Singleton
class LocalDataKeys @Inject constructor(
    @param:ApplicationContext context: Context,
) {
    private val file = File(context.noBackupFilesDir, "local_data.key")

    /** True when this process had to create a new secret, so data encrypted before is unreadable. */
    @Volatile
    var createdNewSecret = false
        private set

    private val secret: ByteArray by lazy { load() ?: create() }

    /**
     * SQLCipher raw-key form `x'<64 hex>'`. The key is already 256 random bits, so SQLCipher's
     * PBKDF2 passphrase derivation (256 000 iterations) would only slow down opening the database.
     */
    fun databaseKey(): ByteArray {
        val hex = secret.copyOfRange(0, KEY_BYTES).joinToString("") { "%02x".format(it) }
        return "x'$hex'".toByteArray(Charsets.US_ASCII)
    }

    fun fileKey(): SecretKey = SecretKeySpec(secret, KEY_BYTES, KEY_BYTES, "AES")

    private fun load(): ByteArray? {
        if (!file.isFile) return null
        return try {
            val payload = file.readBytes()
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, payload, 0, IV_BYTES))
                doFinal(payload, IV_BYTES, payload.size - IV_BYTES)
            }.takeIf { it.size == 2 * KEY_BYTES }
        } catch (error: Exception) {
            // The Keystore key is gone (device restore, cleared credentials): start over.
            Log.w(TAG, "Unable to unwrap the local data key; creating a new one", error)
            null
        }
    }

    private fun create(): ByteArray {
        val fresh = ByteArray(2 * KEY_BYTES).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, wrappingKey()) }
        val wrapped = cipher.iv + cipher.doFinal(fresh)
        file.parentFile?.mkdirs()
        AtomicFile(file).tryWrite { it.write(wrapped) }
        createdNewSecret = true
        return fresh
    }

    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val TAG = "MomentoStorage"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "momento_local_data_wrapping_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val KEY_BYTES = 32
    }
}
