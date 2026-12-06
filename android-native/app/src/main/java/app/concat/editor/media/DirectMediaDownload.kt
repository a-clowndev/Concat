// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

    // A fixed number of gates prevents simultaneous transfers of the same private
    // checkpoint, without retaining URL keys in memory for the application's lifetime.
    private val transfers = Array(32) { Mutex() }
    private fun gate(directory: File, key: String) = transfers[(directory.canonicalPath + key).hashCode() and (transfers.size - 1)]
    internal fun urlKey(uri: URI): String = MessageDigest.getInstance("SHA-256")
        .digest(uri.toASCIIString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private data class Checkpoint(val uriKey: String, val etag: String, val ext: String, val total: Long)

    private fun strongETag(value: String?): String? = value?.takeIf {
        it.length in 2..512 && it.startsWith('"') && it.endsWith('"') &&
            it.substring(1, it.length - 1).none { c -> c <= ' ' || c == '"' || c == '\u007F' }
    }

    private fun readCheckpoint(meta: File): Checkpoint? = runCatching {
        // The file contains only transfer metadata and a URL digest, never a signed URL.
        check(meta.length() in 1..4096)
        val p = Properties().apply { meta.inputStream().use { load(it) } }
        val key = p.getProperty("entity")
        val tag = requireNotNull(strongETag(p.getProperty("etag")))
        val ext = p.getProperty("ext")
        val total = p.getProperty("total").toLong()
        require(key?.matches(Regex("[a-f0-9]{64}")) == true && ext in extensions && total in 1..MAX_BYTES)
        Checkpoint(key, tag, ext, total)
    }.getOrNull()

    private fun writeCheckpoint(meta: File, cp: Checkpoint) {
        val tmp = File(meta.parentFile, "checkpoint.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                Properties().apply {
                    setProperty("entity", cp.uriKey); setProperty("etag", cp.etag)
                    setProperty("ext", cp.ext); setProperty("total", cp.total.toString())
                }.store(out, null)
                out.fd.sync()
            }
            Files.move(tmp.toPath(), meta.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { tmp.delete() }
    }

    private fun rangeMatches(con: HttpURLConnection, cp: Checkpoint, offset: Long): Boolean {
        val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
            .matchEntire(con.getHeaderField("Content-Range").orEmpty()) ?: return false
        val start = range.groupValues[1].toLongOrNull()
        val end = range.groupValues[2].toLongOrNull()
        val total = range.groupValues[3].toLongOrNull()
        return start == offset && end == cp.total - 1 && total == cp.total &&
            strongETag(con.getHeaderField("ETag")) == cp.etag &&
            (con.contentLengthLong == -1L || con.contentLengthLong == cp.total - offset)
    }

    private suspend fun receive(con: HttpURLConnection, part: File, offset: Long, total: Long,
        update: (Long, Long) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var count = offset
        con.inputStream.use { input ->
            FileOutputStream(part, offset > 0).use { output ->
                update(count, total)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    require(count + n <= MAX_BYTES && (total < 0 || count + n <= total)) {
                        "Media exceeds the download size limit or declared content length."
                    }
                    output.write(buffer, 0, n)
                    count += n
                    update(count, total)
                }
                // Network interruption retains a valid partial; point out an incomplete
                // response without treating it as a completed download or bad media.
                if (count <= offset || (total >= 0 && count != total)) throw IOException("Incomplete or empty download.")
                output.fd.sync()
            }
        }
    }

    /** Resume only when the server confirms the exact same entity via a strong
     * ETag and an exact Content-Range. A changed entity, unsupported Range, or
     * missing validator restarts instead of combining bytes from different files.
     * persistComplete is only for private per-job directories: a crash between
     * publishing the file and saving the job reuses the validated result. */
    suspend fun download(value: String, directory: File, persistComplete: Boolean = false,
        update: (Long, Long) -> Unit): File =
        downloadWithConnection(value, directory, persistComplete, { it.toURL().openConnection() as HttpURLConnection }, update)

    /** Connection creation is injectable for deterministic transport regression tests. */
    internal suspend fun downloadWithConnection(value: String, directory: File, persistComplete: Boolean,
        open: (URI) -> HttpURLConnection, update: (Long, Long) -> Unit): File {
        val initial = validate(value)
        val key = urlKey(initial)
        return gate(directory, key).withLock {
            withContext(Dispatchers.IO) {
                check(directory.isDirectory || directory.mkdirs()) { "Media folder unavailable." }
                val checkpointRoot = File(directory, ".concat-downloads")
                val work = File(checkpointRoot, key)
                if (!persistComplete) {
                    // Editor media imports and stock fetches should not accumulate
                    // orphaned partials forever. Queue partials are removed only by
                    // explicit job/cache cleanup. Never delete an active transfer.
                    val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
                    checkpointRoot.listFiles().orEmpty().filter { candidate ->
                        candidate.isDirectory && candidate != work && candidate.name.matches(Regex("[a-f0-9]{64}")) &&
                            candidate.listFiles().orEmpty().all { it.lastModified() < cutoff }
                    }.forEach { candidate ->
                        val otherGate = gate(directory, candidate.name)
                        if (otherGate.tryLock()) {
                            try { candidate.deleteRecursively() } finally { otherGate.unlock() }
                        }
                    }
                }
                val part = File(work, "body.part")
                val meta = File(work, "checkpoint.properties")
                val prefix = "link-${key.take(32)}"
                if (persistComplete) {
                    val existing = directory.listFiles().orEmpty().singleOrNull {
                        it.isFile && it.nameWithoutExtension == prefix && it.extension in extensions &&
                            it.length() in 1..MAX_BYTES
                    }
                    if (existing != null) { update(existing.length(), existing.length()); return@withContext existing }
                }
                check(work.isDirectory || work.mkdirs()) { "Download folder unavailable." }
                fun reset() {
                    Files.deleteIfExists(part.toPath())
                    Files.deleteIfExists(meta.toPath())
                }
                var restart = false
                try {
                    while (true) {
                        var uri = initial
                        var tryAgain = false
                        for (redirect in 0 until 5) {
                            currentCoroutineContext().ensureActive()
                            val cp = if (restart) null else readCheckpoint(meta)
                            val offset = part.length().takeIf {
                                cp != null && cp.uriKey == urlKey(uri) && it in 1 until cp.total
                            } ?: 0L
                            val con = open(uri)
                            con.instanceFollowRedirects = false
                            con.connectTimeout = 15000
                            con.readTimeout = 20000
                            con.setRequestProperty("Accept", "video/*, audio/*, image/*, application/octet-stream")
                            con.setRequestProperty("Accept-Encoding", "identity")
                            if (offset > 0 && cp != null) {
                                con.setRequestProperty("Range", "bytes=$offset-")
                                con.setRequestProperty("If-Range", cp.etag)
                            }
                            try {
                                val status = con.responseCode
                                if (status in setOf(301, 302, 303, 307, 308)) {
                                    val next = con.getHeaderField("Location") ?: error("Redirect without a destination.")
                                    uri = validate(uri.resolve(next).toString())
                                    continue
                                }
                                if (offset > 0 && (status == 416 || status == 206 && (cp == null || !rangeMatches(con, cp, offset)))) {
                                    reset(); restart = true; tryAgain = true
                                    // Skip remaining redirect attempts and open a fresh full response.
                                    break
                                }
                                check(status == 200 || status == 206 && offset > 0 && cp != null) { "Download failed (HTTP $status)." }
                                require(con.getHeaderField("Content-Encoding").orEmpty().let { it.isBlank() || it.equals("identity", true) }) {
                                    "Compressed media responses are not supported."
                                }
                                val append = status == 206
                                val ext = extension(uri, con.contentType)
                                require(!append || ext == cp?.ext) { "Media type changed during download." }
                                val total = if (append) requireNotNull(cp).total else con.contentLengthLong
                                require(total <= MAX_BYTES && total != 0L) { "Media is empty or exceeds 1 GB." }
                                val start = if (append) offset else 0L
                                check(directory.usableSpace > maxOf(16L * 1024 * 1024, total - start + 16L * 1024 * 1024)) {
                                    "Not enough storage for download."
                                }
                                if (!append) {
                                    reset()
                                    val tag = strongETag(con.getHeaderField("ETag"))
                                    if (tag != null && total > 0) writeCheckpoint(meta, Checkpoint(urlKey(uri), tag, ext, total))
                                }
                                receive(con, part, start, total, update)
                                currentCoroutineContext().ensureActive()
                                val file = if (persistComplete) File(directory, "$prefix.$ext")
                                    else File.createTempFile("link-", ".$ext", directory)
                                var complete = false
                                try {
                                    Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                                    complete = true
                                    meta.delete()
                                    return@withContext file
                                } finally { if (!complete && !persistComplete) file.delete() }
                            } finally { con.disconnect() }
                        }
                        if (!tryAgain) error("Too many redirects.")
                        // Exactly one safe restart for an incompatible range response.
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("Download failed.")
                } catch (e: IllegalArgumentException) {
                    reset()
                    throw e
                } finally {
                    val saved = readCheckpoint(meta)
                    if (saved == null || part.length() !in 1 until saved.total) {
                        // Don't retain bytes that cannot be validated or a full file that
                        // failed before atomic publication.
                        work.deleteRecursively()
                    }
                    if (work.list()?.isEmpty() == true) work.delete()
                }
            }
        }
    }
}
