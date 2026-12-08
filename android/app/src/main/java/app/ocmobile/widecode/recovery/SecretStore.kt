package app.ocmobile.widecode.recovery

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets kept in an encrypted preferences file, sealed with a key that never leaves the Android Keystore.
 *
 * The engine password (`OPENCODE_PASSWORD`) is generated on first launch, stored here, and handed to the engine only
 * for the lifetime of a server process; the app reads it back to authenticate its own HTTP calls as the `opencode`
 * user. Nothing is written in plaintext, and a key that the Keystore refused to unlock is treated as "no secret"
 * rather than crashing the launch.
 */
class SecretStore(context: Context) {
    companion object {
        private const val PREFS = "widecode.secrets"
        private const val KEY_ALIAS = "widecode.secrets.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_LENGTH_BITS = 128
        private const val TAG = "WideCode.SecretStore"

        const val ENGINE_PASSWORD = "engine.password"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Stores [value] under [name]; returns false when the Keystore could not seal it. */
    fun put(name: String, value: String): Boolean = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val sealed = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val blob = Base64.getEncoder().encodeToString(cipher.iv + sealed)
        prefs.edit().putString(name, blob).apply()
    }.onFailure { Log.w(TAG, "could not store $name", it) }.isSuccess

    /** Returns the decrypted value, or null when it is absent or cannot be opened any more. */
    fun get(name: String): String? = runCatching {
        val blob = prefs.getString(name, null) ?: return null
        val raw = Base64.getDecoder().decode(blob)
        if (raw.size <= 12) return null
        val iv = raw.copyOfRange(0, 12)
        val body = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
        String(cipher.doFinal(body), Charsets.UTF_8)
    }.onFailure { Log.w(TAG, "could not read $name", it) }.getOrNull()

    /** Stores [value] only when nothing is stored yet; returns the value that is in effect. */
    fun getOrPut(name: String, value: () -> String): String {
        get(name)?.let { return it }
        val fresh = value()
        put(name, fresh)
        return fresh
    }

    fun delete(name: String) {
        prefs.edit().remove(name).apply()
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    /** A fresh 32-byte password, base64url without padding: safe in an env var and in a header. */
    fun generatePassword(): String {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
