package com.syzygy.services.persistence

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.StorageProvider
import com.syzygyhub.foundation.contracts.storage.SyzygyStorageError
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val PREFIX = "syzygy.secure."
private const val ANDROID_KEY_STORE = "AndroidKeyStore"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val TAG_BITS = 128
private val keyLock = Any()

/**
 * Store for secrets: each value is encrypted with AES-256-GCM using a key that
 * never leaves the Android Keystore, and the ciphertext is kept in a private
 * SharedPreferences file named [DEFAULT_NAME].
 *
 * Exclude that file from backups (see the README): the key is not backed up, so
 * a restored file cannot be decrypted.
 *
 * Failed reads, writes and deletes throw [SyzygyStorageError]. [clear] removes
 * only the entries written through this class.
 */
class SecureStorageProvider internal constructor(
    private val preferences: () -> SharedPreferences,
    private val secretKey: () -> SecretKey,
) : StorageProvider {
    /**
     * @param name Names both the preferences file and the Keystore key alias.
     */
    constructor(context: Context, name: String = DEFAULT_NAME) : this(
        lazyPreferences(context, name),
        { keystoreKey(name) },
    )

    override suspend fun <T : Any> get(key: StorageKey<T>): T? =
        withContext(Dispatchers.IO) {
            val stored = preferences().getString(PREFIX + key.identifier, null)
            if (stored == null) key.defaultValue else key.decode(decrypt(stored, key.identifier))
        }

    override suspend fun <T : Any> set(
        value: T,
        key: StorageKey<T>,
    ) = withContext(Dispatchers.IO) {
        val encrypted = encrypt(key.encode(value), key.identifier)
        preferences().commitOrThrow { putString(PREFIX + key.identifier, encrypted) }
    }

    override suspend fun <T : Any> remove(key: StorageKey<T>) =
        withContext(Dispatchers.IO) {
            preferences().commitOrThrow { remove(PREFIX + key.identifier) }
        }

    override suspend fun clear() =
        withContext(Dispatchers.IO) {
            val prefs = preferences()
            prefs.commitOrThrow {
                prefs.all.keys.filter { it.startsWith(PREFIX) }.forEach { remove(it) }
            }
        }

    // The storage key is authenticated too, so a ciphertext cannot be moved to another key.
    private fun encrypt(
        plaintext: String,
        identifier: String,
    ): String =
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            cipher.updateAAD(identifier.toByteArray(Charsets.UTF_8))
            val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val encoder = Base64.getEncoder()
            "${encoder.encodeToString(cipher.iv)}:${encoder.encodeToString(encrypted)}"
        } catch (e: Exception) {
            throw SyzygyStorageError(SyzygyErrorCode.encodingFailed, "Could not encrypt '$identifier'", e)
        }

    private fun decrypt(
        stored: String,
        identifier: String,
    ): String =
        try {
            val (iv, encrypted) = stored.split(":").also { require(it.size == 2) }
            val decoder = Base64.getDecoder()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, decoder.decode(iv)))
            cipher.updateAAD(identifier.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(decoder.decode(encrypted)), Charsets.UTF_8)
        } catch (e: Exception) {
            throw SyzygyStorageError(SyzygyErrorCode.decodingFailed, "Could not decrypt '$identifier'", e)
        }

    companion object {
        /** Default preferences file name and Keystore key alias. */
        const val DEFAULT_NAME = "com.syzygy.services.secure"

        private fun keystoreKey(alias: String): SecretKey =
            synchronized(keyLock) {
                val store = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
                (store.getKey(alias, null) as? SecretKey) ?: run {
                    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
                    generator.init(
                        KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build(),
                    )
                    generator.generateKey()
                }
            }
    }
}
