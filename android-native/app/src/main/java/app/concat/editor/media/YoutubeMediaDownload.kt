// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Opt-in resolver for authorized single video links. No credentials, login, cookies,
 * playlists, downloader self-updates, or remote runtime components. Prefer a complete MP4;
 * an authorized HTTPS H.264 MP4 + AAC M4A pair is merged by Android's native muxer.
 * Each canonical video and format ID gets its own resumable yt-dlp .part checkpoint.
 */
internal object YoutubeMediaDownload {
    private val lock = Mutex()
    private const val LIMIT = DirectMediaDownload.MAX_BYTES
    private const val HEADROOM = 16L * 1024 * 1024
    private const val OUTPUT_PREFIX = "CONCAT_SOURCE:"

    suspend fun download(context: Context, value: String, directory: File, persistComplete: Boolean = false,
        update: (Float) -> Unit): File = lock.withLock {
        val url = YoutubeMediaLink.canonical(value)
        val provider = YoutubeMediaLink.providerName(url) ?: error("Unsupported video provider.")
        val id = UUID.randomUUID().toString()
        val downloader = YoutubeDL.getInstance()
        val complete = AtomicBoolean(false)
        val overflow = AtomicBoolean(false)
        val noSpace = AtomicBoolean(false)
        val owner = currentCoroutineContext().job
        coroutineScope {
            val stop = launch(Dispatchers.IO) {
                try { awaitCancellation() } finally {
                    // Cancellation can arrive before the wrapper registers the process.
                    withContext(NonCancellable) {
                        while (!complete.get()) {
                            runCatching { downloader.destroyProcessById(id) }
                            delay(100)
                        }
                    }
                }
            }
            try {
                withContext(Dispatchers.IO) {
                    check(directory.isDirectory || directory.mkdirs()) { "Media folder unavailable." }
                    val key = DirectMediaDownload.urlKey(URI(url))
                    val saved = File(directory, "web-$key.mp4")
                    if (persistComplete && saved.isFile) {
                        require(saved.length() in 1..LIMIT) { "Saved source is empty or exceeds 1 GB." }
                        validateTracks(saved)
                        update(1f)
                        return@withContext saved
                    }
                    // Queue checkpoints are durable in the private job directory. An editor
                    // import may be retried separately, with an evictable app-cache checkpoint.
                    val staging = if (persistComplete) File(directory, ".concat-downloads/web-$key")
                        else File(context.cacheDir, "youtube-$key")
                    if (!persistComplete) {
                        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
                        context.cacheDir.listFiles().orEmpty().filter {
                            it.isDirectory && it.name.matches(Regex("youtube-[a-f0-9]{64}")) && it != staging &&
                                it.lastModified() < cutoff
                        }.forEach { it.deleteRecursively() }
                    }
                    check(staging.isDirectory || staging.mkdirs()) { "Download folder unavailable." }
                    check(staging.usableSpace > HEADROOM) { "Not enough storage for download." }
                    var discard = false
                    var result: File? = null
                    var keepResult = false
                    val monitor = launch(Dispatchers.IO) {
                        // Also bound disk use while the native merge is quiet, and continue
                        // attempting to terminate if the wrapper hasn't registered the process.
                        while (isActive && !complete.get()) {
                            if ((staging.listFiles()?.sumOf { it.length() } ?: 0L) > 2 * LIMIT) overflow.set(true)
                            if (staging.usableSpace < HEADROOM) noSpace.set(true)
                            if (overflow.get() || noSpace.get()) runCatching { downloader.destroyProcessById(id) }
                            delay(100)
                        }
                    }
                    try {
                        downloader.init(context.applicationContext)
                        ensureActive()
                        suspend fun downloadFormat(format: String, extension: String, startProgress: Float,
                            endProgress: Float): File {
                            val request = YoutubeDLRequest(url).apply {
                                addOption("--no-config")
                                addOption("--no-plugin-dirs")
                                addOption("--no-remote-components")
                                addOption("--use-extractors", "youtube,vimeo,dailymotion,end")
                                addOption("--age-limit", 0)
                                addOption("--no-playlist")
                                addOption("--playlist-items", "1")
                                addOption("--no-mtime")
                                addOption("--no-cache-dir")
                                addOption("--continue")
                                addOption("--part")
                                addOption("--max-filesize", "1G")
                                addOption("--socket-timeout", 20)
                                addOption("--retries", 2)
                                addOption("--fragment-retries", 2)
                                // No live/fragmented HLS or protected streams. Download one
                                // normal HTTPS track/file per invocation; no FFmpeg process.
                                addOption("--match-filter", "!is_live & !was_live & live_status!=?is_upcoming & !has_drm")
                                addOption("-f", format)
                                addOption("--fixup", "never")
                                addOption("--restrict-filenames")
                                // Do not resume bytes from one requested format into a different format.
                                addOption("-o", File(staging, "source-%(id)s-%(format_id)s.%(ext)s").absolutePath)
                                // Identify only the final postprocessed file, never an intermediate track.
                                addOption("--print", "after_move:$OUTPUT_PREFIX%(filepath)s")
                                addOption("--no-simulate")
                                addOption("--progress")
                                addOption("--newline")
                            }
                            val response = try {
                                downloader.execute(request, id) { progress, _, _ ->
                                    if (!owner.isActive || overflow.get() || noSpace.get()) {
                                        runCatching { downloader.destroyProcessById(id) }
                                    } else if (progress >= 0) update(startProgress +
                                        (endProgress - startProgress) * (progress / 100f).coerceIn(0f, 1f))
                                }
                            } catch (e: Exception) {
                                ensureActive()
                                if (overflow.get()) { discard = true; error("Media exceeds 1 GB.") }
                                if (noSpace.get()) error("Not enough storage for download.")
                                error("$provider could not provide an authorized, downloadable MP4. Retry to resume or use your original video and a direct media link.")
                            }
                            ensureActive()
                            if (overflow.get()) { discard = true; error("Media exceeds 1 GB.") }
                            if (noSpace.get()) error("Not enough storage for download.")
                            val source = response.out.lineSequence()
                                .filter { it.startsWith(OUTPUT_PREFIX) }
                                .map { File(it.removePrefix(OUTPUT_PREFIX).trim()).canonicalFile }
                                .distinct().singleOrNull()
                            if (source == null) error("No complete media file was reported by the video provider.")
                            try {
                                require(source.parentFile == staging.canonicalFile && source.name.startsWith("source-") &&
                                    source.extension.equals(extension, true) && source.isFile && source.length() in 1..LIMIT) {
                                    "No complete media file was available, or it exceeds 1 GB."
                                }
                            } catch (e: Exception) {
                                discard = true
                                throw e
                            }
                            return source
                        }
                        val video = downloadFormat(
                            "b[ext=mp4][protocol=https][vcodec!=none][acodec!=none][height<=1080]/" +
                                "bv[ext=mp4][protocol=https][vcodec^=avc1][height<=1080]",
                            "mp4", 0f, .72f)
                        val videoMimes = try {
                            trackMimes(video).also { mimes ->
                                require(mimes.any { it.startsWith("video/") }) { "The downloaded MP4 has no video track." }
                                require(mimes.any { it.startsWith("audio/") } || "video/avc" in mimes) {
                                    "Separate video must have an H.264 track."
                                }
                            }
                        } catch (e: Exception) { discard = true; throw e }
                        val source = if (videoMimes.any { it.startsWith("audio/") }) video else {
                            // A normal video-only stream and matching AAC audio stream
                            // are downloaded separately and muxed locally on Android.
                            val audio = downloadFormat(
                                "ba[ext=m4a][protocol=https][vcodec=none][acodec^=mp4a]/" +
                                    "ba[ext=m4a][protocol=https][vcodec=none][acodec=aac]",
                                "m4a", .72f, .94f)
                            try { require("audio/mp4a-latm" in trackMimes(audio)) { "The downloaded M4A has no AAC audio track." } }
                            catch (e: Exception) { audio.delete(); throw e }
                            val merged = File(staging, "merge.tmp.mp4")
                            if (merged.exists()) check(merged.delete()) { "Could not reset incomplete merge." }
                            try { muxDownloadedTracks(video, audio, merged) { p ->
                                check(!overflow.get() && !noSpace.get()) { "Not enough storage to combine audio and video." }
                                update(.94f + .05f * p)
                            } } catch (e: CancellationException) {
                                throw e
                            } catch (e: IllegalArgumentException) {
                                // Invalid/suspicious tracks cannot poison every later retry.
                                discard = true; throw e
                            }
                            merged
                        }
                        try { validateTracks(source) } catch (e: Exception) { discard = true; throw e }
                        result = if (persistComplete) saved else File.createTempFile("youtube-", ".mp4", directory)
                        Files.move(source.toPath(), result.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                        // A persistent result remains usable if cancellation arrives between this atomic
                        // move and the queue's database checkpoint. Nonpersistent imports keep old semantics.
                        keepResult = persistComplete
                        ensureActive()
                        keepResult = true
                        discard = true
                        update(1f)
                        result
                    } finally {
                        complete.set(true)
                        withContext(NonCancellable) {
                            monitor.cancelAndJoin()
                            if (discard) staging.deleteRecursively()
                            else staging.setLastModified(System.currentTimeMillis())
                            if (!keepResult && !persistComplete) result?.delete()
                        }
                    }
                }
            } finally {
                complete.set(true)
                stop.cancel()
            }
        }
    }

    private fun validateTracks(file: File) {
        val mimes = trackMimes(file)
        require(mimes.any { it.startsWith("video/") } && mimes.any { it.startsWith("audio/") }) {
            "This download does not contain both audio and video."
        }
    }

    private fun trackMimes(file: File): List<String> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            return (0 until extractor.trackCount).map {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty()
            }
        } finally { extractor.release() }
    }
}
