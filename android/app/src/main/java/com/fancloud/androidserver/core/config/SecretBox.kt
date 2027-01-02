package com.fancloud.androidserver.core.config

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class DecryptedSecret(
    val value: String,
    val needsMigration: Boolean = false,
    val decryptionFailed: Boolean = false,
)

interface SecretCipher {
    fun encrypt(plain: String): String
    fun decrypt(stored: String): DecryptedSecret
}

/**
 * Encrypts sensitive credentials at rest using an Android Keystore AES-256-GCM key.
 * Seamlessly migrates legacy plaintext preferences from earlier versions.
 */
class AndroidKeystoreSecretCipher(
    private val keyAlias: String = "android_server_cfg_aes_v1",
) : SecretCipher {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFIX = "v1:"
        private const val IV_LEN_BYTES = 12
        private const val TAG_LEN_BITS = 128
    }

    private fun getOrCreateSecretKey(forceRegenerate: Boolean = false): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (!forceRegenerate && ks.containsAlias(keyAlias)) {
            val existing = ks.getKey(keyAlias, null) as? SecretKey
            if (existing != null) return existing
        }

        if (ks.containsAlias(keyAlias)) {
            ks.deleteEntry(keyAlias)
        }

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    override fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            encryptWithKey(plain, getOrCreateSecretKey(forceRegenerate = false))
        } catch (_: GeneralSecurityException) {
            // Key invalidated (e.g., OEM keystore reset); regenerate once
            encryptWithKey(plain, getOrCreateSecretKey(forceRegenerate = true))
        }
    }

    private fun encryptWithKey(plain: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(stored: String): DecryptedSecret {
        if (stored.isEmpty()) return DecryptedSecret("")
        if (!stored.startsWith(PREFIX)) {
            // Legacy plaintext entry from earlier builds: return and flag for immediate re-encryption
            return DecryptedSecret(value = stored, needsMigration = true)
        }

        return try {
            val payload = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            if (payload.size <= IV_LEN_BYTES) {
                return DecryptedSecret(value = "", needsMigration = false, decryptionFailed = true)
            }
            val iv = payload.copyOfRange(0, IV_LEN_BYTES)
            val cipherBytes = payload.copyOfRange(IV_LEN_BYTES, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val key = getOrCreateSecretKey(forceRegenerate = false)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LEN_BITS, iv))
            val plain = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            DecryptedSecret(value = plain, needsMigration = false, decryptionFailed = false)
        } catch (_: Exception) {
            DecryptedSecret(value = "", needsMigration = false, decryptionFailed = true)
        }
    }
}
