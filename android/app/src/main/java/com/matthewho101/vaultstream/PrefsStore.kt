package com.matthewho101.vaultstream

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class PrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getServerUrl(): String {
        return prefs.getString(KEY_SERVER_URL, "").orEmpty()
    }

    fun setServerUrl(url: String) {
        prefs.edit().putString(KEY_SERVER_URL, ApiClient.normalizeBaseUrl(url)).apply()
    }

    fun hasSavedPassphrase(): Boolean {
        return prefs.contains(KEY_PW_CIPHER) && prefs.contains(KEY_PW_IV)
    }

    fun savePassphrase(passphrase: String) {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val encrypted = cipher.doFinal(passphrase.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(KEY_PW_CIPHER, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .putString(KEY_PW_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .apply()
    }

    fun loadPassphrase(): String? {
        val cipherB64 = prefs.getString(KEY_PW_CIPHER, null) ?: return null
        val ivB64 = prefs.getString(KEY_PW_IV, null) ?: return null
        return try {
            val key = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            val plain = cipher.doFinal(Base64.decode(cipherB64, Base64.NO_WRAP))
            plain.toString(Charsets.UTF_8)
        } catch (_: Exception) {
            clearSavedPassphrase()
            null
        }
    }

    fun clearSavedPassphrase() {
        prefs.edit()
            .remove(KEY_PW_CIPHER)
            .remove(KEY_PW_IV)
            .apply()
    }

    fun getViewMode(): String {
        val raw = prefs.getString(KEY_VIEW_MODE, "grid2").orEmpty()
        val mapped = if (raw == "grid") "grid2" else raw
        return if (mapped in VALID_VIEW_MODES) mapped else "grid2"
    }

    fun setViewMode(mode: String) {
        val mapped = if (mode == "grid") "grid2" else mode
        val normalized = if (mapped in VALID_VIEW_MODES) mapped else "grid2"
        prefs.edit().putString(KEY_VIEW_MODE, normalized).apply()
    }

    fun getSkipSeconds(): Int {
        return prefs.getInt(KEY_SKIP_SECONDS, 10).coerceIn(1, 300)
    }

    fun setSkipSeconds(seconds: Int) {
        prefs.edit().putInt(KEY_SKIP_SECONDS, seconds.coerceIn(1, 300)).apply()
    }

    fun getPlaybackQuality(): String {
        val raw = prefs.getString(KEY_PLAYBACK_QUALITY, "original").orEmpty()
        return if (raw in VALID_QUALITIES) raw else "original"
    }

    fun setPlaybackQuality(quality: String) {
        val normalized = if (quality in VALID_QUALITIES) quality else "original"
        prefs.edit().putString(KEY_PLAYBACK_QUALITY, normalized).apply()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "vaultstream_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_PW_CIPHER = "pw_cipher"
        private const val KEY_PW_IV = "pw_iv"
        private const val KEY_VIEW_MODE = "view_mode"
        private const val KEY_SKIP_SECONDS = "skip_seconds"
        private const val KEY_PLAYBACK_QUALITY = "playback_quality"
        private val VALID_VIEW_MODES = setOf("list", "icons", "grid2", "grid3", "grid4", "large")
        private val VALID_QUALITIES = setOf("original", "720p", "480p", "360p")
        private const val KEY_ALIAS = "vaultstream_passphrase_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
