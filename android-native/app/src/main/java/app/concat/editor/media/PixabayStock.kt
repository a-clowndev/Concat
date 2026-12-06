// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class StockVideo(val id: Long, val author: String, val tags: String, val page: String,
    val download: String, val duration: Int)

/** User-selected or explicitly enabled bounded searches; cache query responses for 24h. */
internal object PixabayStock {
    private val downloadLock = Mutex()
    /** Prefer an unused result with a matching tag, adequate duration and stable ID. */
    fun choose(results: List<StockVideo>, query: String, minimum: Double, used: Set<Long>): StockVideo? {
        val tokens = query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }.toSet()
        return results.filter { it.id !in used && it.duration >= minimum }.map { result ->
            val tags = result.tags.lowercase().split(Regex("[^a-z0-9]+")).toSet()
            result to tokens.intersect(tags).size
        }.filter { it.second > 0 }.maxByOrNull { it.second }?.first
    }

    /** Cache lookup for a user-owned media asset. Never delete imported files because
     * a native project can still reference them; cache entries expire independently. */
    suspend fun downloadAsset(stock: StockVideo, mediaDir: File, cache: File): File = downloadLock.withLock {
        withContext(Dispatchers.IO) {
            cache.mkdirs()
            val pointer = File(cache, "asset-${stock.id}.json")
            val cached = runCatching {
                if (System.currentTimeMillis() - pointer.lastModified() !in 0..86_400_000L || pointer.length() > 4096) null
                else {
                    val name = JSONObject(pointer.readText()).getString("name")
                    File(mediaDir, name).takeIf { it.canonicalFile.parentFile == mediaDir.canonicalFile &&
                        it.isFile && it.length() > 0 && File(it.parentFile, it.name + ".source.json").isFile }
                }
            }.getOrNull()
            if (cached != null) return@withContext cached
            val file = DirectMediaDownload.download(stock.download, mediaDir) { _, _ -> }
            currentCoroutineContext().ensureActive()
            File(file.parentFile, file.name + ".source.json").writeText(JSONObject()
                .put("source", "Pixabay").put("id", stock.id).put("author", stock.author)
                .put("page", stock.page).put("tags", stock.tags)
                .put("license", "https://pixabay.com/service/license-summary/").toString())
            val temp = File.createTempFile("asset-", ".tmp", cache)
            try {
                temp.writeText(JSONObject().put("name", file.name).toString())
                java.nio.file.Files.move(temp.toPath(), pointer.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally { temp.delete() }
            file
        }
    }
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
        val expiry = System.currentTimeMillis() - 86_400_000L
        cache.listFiles().orEmpty().filter { it.isFile && it.extension == "json" && it.lastModified() < expiry }.forEach { it.delete() }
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
