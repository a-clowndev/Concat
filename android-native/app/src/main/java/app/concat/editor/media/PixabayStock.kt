// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class StockVideo(val id: Long, val author: String, val tags: String, val page: String,
    val download: String, val duration: Int)

/** Explicit, human-initiated searches; cache query responses for 24h as required by Pixabay. */
internal object PixabayStock {
    fun parse(text: String): List<StockVideo> {
        val hits = JSONObject(text).optJSONArray("hits") ?: return emptyList()
        return (0 until minOf(hits.length(), 20)).mapNotNull { i ->
            val hit = hits.optJSONObject(i) ?: return@mapNotNull null
            val id = hit.optLong("id")
            val page = hit.optString("pageURL")
            val rawPage = runCatching { URI(page) }.getOrNull()
            if (id <= 0 || rawPage?.scheme != "https" || rawPage.host != "pixabay.com") return@mapNotNull null
            val duration = hit.optInt("duration")
            val variants = hit.optJSONObject("videos") ?: return@mapNotNull null
            val download = listOf("medium", "small", "tiny").firstNotNullOfOrNull { size ->
                variants.optJSONObject(size)?.optString("url")?.takeIf { url ->
                    val uri = runCatching { URI(url) }.getOrNull()
                    uri?.scheme == "https" && uri.host == "cdn.pixabay.com" && uri.userInfo == null
                }
            } ?: return@mapNotNull null
            if (duration < 2) return@mapNotNull null
            StockVideo(id, hit.optString("user").take(100), hit.optString("tags").take(200), page, download, duration)
        }
    }

    suspend fun search(key: String, query: String, cache: File): List<StockVideo> = withContext(Dispatchers.IO) {
        require(key.isNotBlank() && key.length <= 200 && query.isNotBlank() && query.length <= 100) {
            "Enter a Pixabay key and a short search term."
        }
        val digest = MessageDigest.getInstance("SHA-256").digest((key + "\u0000" + query.trim().lowercase()).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        cache.mkdirs()
        val file = File(cache, "$digest.json")
        val now = System.currentTimeMillis()
        if (file.isFile && now - file.lastModified() in 0..86_400_000L && file.length() <= 2_000_000) {
            return@withContext parse(file.readText())
        }
        fun encode(s: String) = URLEncoder.encode(s, "UTF-8")
        val con = URI("https://pixabay.com/api/videos/?key=${encode(key)}&q=${encode(query.trim())}&safesearch=true&video_type=film&per_page=12").toURL().openConnection() as HttpURLConnection
        con.instanceFollowRedirects = false
        con.connectTimeout = 15000
        con.readTimeout = 20000
        try {
            val status = con.responseCode
            check(status == 200) { if (status == 429) "Pixabay rate limit reached." else "Pixabay request failed (HTTP $status)." }
            val out = java.io.ByteArrayOutputStream()
            con.inputStream.use { DirectMediaDownload.copyBounded(it, out, -1, 2_000_000L) { _, _ -> } }
            val response = out.toString("UTF-8")
            val results = parse(response)
            val temp = File.createTempFile("stock-", ".tmp", cache)
            try {
                temp.writeText(response)
                java.nio.file.Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally { temp.delete() }
            results
        } finally { con.disconnect() }
    }
}
