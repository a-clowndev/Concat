// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Direct media links only; no scraping, authentication bypass or playlist extraction. */
internal object DirectMediaDownload {
    const val MAX_BYTES = 1024L * 1024 * 1024
    private val extensions = setOf("mp4", "mov", "mkv", "webm", "m4v", "avi", "mp3", "wav", "m4a", "aac", "ogg", "flac", "jpg", "jpeg", "png", "webp", "gif")
    private val types = mapOf("video/mp4" to "mp4", "video/quicktime" to "mov", "video/webm" to "webm",
        "video/x-matroska" to "mkv", "audio/mpeg" to "mp3", "audio/mp4" to "m4a", "audio/wav" to "wav",
        "audio/x-wav" to "wav", "audio/ogg" to "ogg", "audio/flac" to "flac", "audio/aac" to "aac",
        "image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp", "image/gif" to "gif")

    fun validate(value: String): URI {
        require(value.length <= 8192) { "Link is too long." }
        val uri = runCatching { URI(value.trim()) }.getOrElse { throw IllegalArgumentException("Enter a valid HTTPS media link.") }
        require(uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null && uri.fragment == null) {
            "Use a direct HTTPS URL without embedded credentials or fragments."
        }
        return uri
    }

    fun extension(uri: URI, type: String?): String {
        val mime = type.orEmpty().substringBefore(';').trim().lowercase()
        types[mime]?.let { return it }
        val ext = uri.path.orEmpty().substringAfterLast('.', "").lowercase()
        require((mime.isEmpty() || mime == "application/octet-stream" || mime.startsWith("video/") ||
            mime.startsWith("audio/") || mime.startsWith("image/")) && ext in extensions) {
            "This URL is not a supported direct media file. Web pages and playlists are not supported."
        }
        return ext
    }

    suspend fun copyBounded(input: InputStream, output: OutputStream, expected: Long, limit: Long,
        update: (Long, Long) -> Unit): Long {
        require(expected <= limit) { "Media exceeds the download size limit." }
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) continue
            copied += n
            require(copied <= limit) { "Media exceeds the download size limit." }
            output.write(buffer, 0, n)
            update(copied, expected)
        }
        require(copied > 0 && (expected < 0 || copied == expected)) { "Incomplete or empty download." }
        return copied
    }

    suspend fun download(value: String, directory: File, update: (Long, Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            var uri = validate(value)
            repeat(5) {
                currentCoroutineContext().ensureActive()
                val con = uri.toURL().openConnection() as HttpURLConnection
                con.instanceFollowRedirects = false
                con.connectTimeout = 15000
                con.readTimeout = 20000
                con.setRequestProperty("Accept", "video/*, audio/*, image/*, application/octet-stream")
                con.setRequestProperty("Accept-Encoding", "identity")
                try {
                    val status = con.responseCode
                    if (status in setOf(301, 302, 303, 307, 308)) {
                        val next = con.getHeaderField("Location") ?: error("Redirect without a destination.")
                        uri = validate(uri.resolve(next).toString())
                        return@repeat
                    }
                    check(status == 200) { "Download failed (HTTP $status)." }
                    val ext = extension(uri, con.contentType)
                    val expected = con.contentLengthLong
                    require(expected <= MAX_BYTES && expected != 0L) { "Media is empty or exceeds 1 GB." }
                    check(directory.isDirectory || directory.mkdirs()) { "Media folder unavailable." }
                    check(directory.usableSpace > maxOf(16L * 1024 * 1024, expected + 16L * 1024 * 1024)) { "Not enough storage for download." }
                    val file = File.createTempFile("link-", ".$ext", directory)
                    var complete = false
                    try {
                        con.inputStream.use { input -> file.outputStream().buffered().use { output ->
                            copyBounded(input, output, expected, MAX_BYTES, update)
                        } }
                        currentCoroutineContext().ensureActive()
                        complete = true
                        return@withContext file
                    } finally { if (!complete) file.delete() }
                } finally { con.disconnect() }
            }
            error("Too many redirects.")
        }
}
