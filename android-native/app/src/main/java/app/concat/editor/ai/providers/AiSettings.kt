// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the user's Android AI provider implementation.
package app.concat.editor.ai.providers

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Provider metadata and encrypted credentials are stored separately. No tokens in logs, cache keys, or backup. */
class AiSettings(context: Context) {
    init { AiRequests.initialize(java.io.File(context.filesDir,"ai-request-budget.json")) }
    private val prefs = context.getSharedPreferences("ai_routes", Context.MODE_PRIVATE)
    private val alias = "concat_addons_ai_v1"
    @Synchronized fun plan(task: AiTask) = AiPlan.fromJson(prefs.getString(task.name, null))
    @Synchronized fun save(task: AiTask, plan: AiPlan) {
        require(plan.customPrompt.length <= 2000)
        plan.routes.forEach { it.validate(task) }
        require(plan.routes.map { it.id }.distinct().size == plan.routes.size)
        check(prefs.edit().putString(task.name, plan.json().toString()).commit()) { "Pengaturan AI gagal disimpan." }
    }
    @Synchronized private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun hasKey(route: AiRoute) = prefs.contains("secret_${route.id}")
    fun key(route: AiRoute): String {
        val raw = prefs.getString("secret_${route.id}", null) ?: return ""
        return try {
            val parts = raw.split(':')
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            cipher.updateAAD(aad(route))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) { throw IllegalStateException("Kunci AI tidak dapat dibaca. Masukkan ulang API key di Pengaturan.") }
    }
    private fun aad(route: AiRoute) = "${route.id}|${route.protocol.name}|${route.baseUrl}".toByteArray(Charsets.UTF_8)
    /** Provider and credential are written atomically; endpoint changes never inherit old keys. */
    @Synchronized fun upsert(task: AiTask, route: AiRoute, keyUpdate: String?) {
        require(route == route.validate(task))
        require(keyUpdate == null || keyUpdate.length <= 4096)
        val current = plan(task)
        val old = current.routes.firstOrNull { it.id == route.id }
        require(old == null || old.protocol == route.protocol && old.baseUrl == route.baseUrl || keyUpdate != null) {
            "Endpoint berubah. Masukkan API key baru atau hapus key lama."
        }
        val next = if (old == null) current.routes + route else current.routes.map { if (it.id == route.id) route else it }
        val editor = prefs.edit().putString(task.name, current.copy(routes = next).json().toString())
        if (keyUpdate != null && keyUpdate.isBlank()) editor.remove("secret_${route.id}")
        else if (keyUpdate != null) {
            val key = keyUpdate
            require(key.none { it.isISOControl() }) { "API key tidak valid." }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secret())
            cipher.updateAAD(aad(route))
            val data = Base64.encodeToString(cipher.doFinal(key.trim().toByteArray()), Base64.NO_WRAP)
            editor.putString("secret_${route.id}", Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + data)
        }
        check(editor.commit()) { "API key gagal disimpan." }
    }
    @Synchronized fun remove(task: AiTask, route: AiRoute) {
        val current = plan(task)
        check(prefs.edit().putString(task.name, current.copy(routes = current.routes.filterNot { it.id == route.id }).json().toString())
            .remove("secret_${route.id}").commit()) { "Gagal menghapus AI." }
    }
}

