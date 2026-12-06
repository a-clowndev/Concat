// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Optional stock credential, bound to the fixed Pixabay service, never persisted in a job. */
internal class PixabayCredentials(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("stock_secret", Context.MODE_PRIVATE)
    private val aad = "concat:stock:pixabay:v1".toByteArray()
    fun hasKey(): Boolean = prefs.contains("encrypted")
    fun get(): String = synchronized(lock) {
        val raw = prefs.getString("encrypted", null) ?: return@synchronized ""
        try {
            val parts = raw.split(':')
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            cipher.updateAAD(aad)
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) { error("Stock API key is unavailable. Enter it again.") }
    }
    fun save(value: String) = synchronized(lock) {
        val key = value.trim()
        require(key.length <= 200 && key.none { it.isISOControl() })
        if (key.isBlank()) check(prefs.edit().remove("encrypted").commit())
        else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secret())
            cipher.updateAAD(aad)
            val encrypted = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(cipher.doFinal(key.toByteArray()), Base64.NO_WRAP)
            check(prefs.edit().putString("encrypted", encrypted).commit())
        }
    }
    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    private companion object {
        const val ALIAS = "concat_stock_pixabay_v1"
        val lock = Any()
    }
}
