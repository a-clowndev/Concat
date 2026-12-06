// SPDX-License-Identifier: GPL-3.0-only
package app.concat.editor.ai.providers

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

data class Momen(val a: Double, val b: Double, val skor: Int, val teks: String, val judul: String, val hook: List<String>, val alasan: String = "", val postCaption: String = "", val hashtags: String = "", val editAdvice: String = "", val opening: String = "", val closing: String = "", val cutMiddle: Pair<Double, Double>? = null, val hookReorder: Pair<Double, Double>? = null)

private val HOOK = Regex("^(rahasia|ternyata|kenapa|mengapa|gimana|bagaimana|cara|jangan|penting|gratis|pertama|intinya|tips|salah|wajib|harus|bayangkan|sebenarnya|fakta|stop|bahaya|jarang|semua orang|kebanyakan|kunci|terbukti|nggak nyangka|gak nyangka|serius|asli|parah|gila)", RegexOption.IGNORE_CASE)

private fun bersih(w: String) = w.trim().trim('"', '\'', '(', ')', ',', '.', '?', '!', ':', ';', '…').lowercase()
fun isHook(w: String) = HOOK.containsMatchIn(bersih(w))


data class Kata(val w: String, val a: Double, val b: Double)

fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
fun encodeWords(words: List<Kata>) = JSONArray().apply { words.forEach { put(JSONObject().put("w",it.w).put("a",it.a).put("b",it.b)) } }
fun decodeWords(a: JSONArray) = a.objects().map { Kata(it.getString("w"),it.getDouble("a"),it.getDouble("b")) }
internal fun atomicText(f: File, value: String) {
    f.parentFile?.mkdirs()
    val tmp = File.createTempFile(".writing-", ".tmp", f.parentFile)
    try {
        FileOutputStream(tmp).use { it.write(value.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally { tmp.delete() }
}

