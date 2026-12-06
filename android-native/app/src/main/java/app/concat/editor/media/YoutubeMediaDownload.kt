// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Opt-in resolver for authorized single video links. No credentials, login, cookies,
 * playlists, downloader self-updates, or remote runtime components. Prefer a complete MP4;
 * an authorized HTTPS MP4 video + M4A audio pair can be merged by the pinned local FFmpeg.
 */
internal object YoutubeMediaDownload {
    private val lock = Mutex()
    private const val LIMIT = DirectMediaDownload.MAX_BYTES

    suspend fun download(context: Context, value: String, directory: File, update: (Float) -> Unit): File =
        lock.withLock {
            val url = YoutubeMediaLink.canonical(value)
            val id = UUID.randomUUID().toString()
            val downloader = YoutubeDL.getInstance()
            val complete = AtomicBoolean(false)
            val overflow = AtomicBoolean(false)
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
                        val staging = File(context.cacheDir, "youtube-$id")
                        check(staging.mkdirs()) { "Download folder unavailable." }
                        check(staging.usableSpace > 32L * 1024 * 1024) { "Not enough storage for download." }
                        var result: File? = null
                        var keep = false
                        try {
                            downloader.init(context.applicationContext)
                            FFmpeg.getInstance().init(context.applicationContext)
                            ensureActive()
                            val request = YoutubeDLRequest(url).apply {
                                addOption("--no-config")
                                addOption("--no-plugin-dirs")
                                addOption("--no-remote-components")
                                addOption("--age-limit", 0)
                                addOption("--no-playlist")
                                addOption("--no-mtime")
                                addOption("--no-cache-dir")
                                addOption("--no-part")
                                addOption("--max-filesize", "1G")
                                addOption("--socket-timeout", 20)
                                addOption("--retries", 2)
                                addOption("--fragment-retries", 2)
                                // No live/fragmented HLS or protected streams. Merge only normal HTTPS tracks.
                                addOption("--match-filter", "!is_live & !was_live")
                                addOption("-f", "b[ext=mp4][protocol=https][vcodec!=none][acodec!=none][height<=1080]/bv[ext=mp4][protocol=https][height<=1080]+ba[ext=m4a][protocol=https]")
                                addOption("--merge-output-format", "mp4")
                                addOption("-o", File(staging, "source.%(ext)s").absolutePath)
                            }
                            try {
                                downloader.execute(request, id) { progress, _, _ ->
                                    if ((staging.listFiles()?.sumOf { it.length() } ?: 0L) > 2 * LIMIT) {
                                        overflow.set(true)
                                        downloader.destroyProcessById(id)
                                    } else if (!owner.isActive) {
                                        downloader.destroyProcessById(id)
                                    } else if (progress >= 0) update((progress / 100f).coerceIn(0f, 1f))
                                }
                            } catch (e: Exception) {
                                ensureActive()
                                if (overflow.get()) error("Media exceeds 1 GB.")
                                error("YouTube could not provide an authorized, downloadable MP4. Try your original file or a direct media link.")
                            }
                            ensureActive()
                            val source = File(staging, "source.mp4")
                            require(source.isFile && source.length() in 1..LIMIT) {
                                "No complete MP4 was available, or it exceeds 1 GB."
                            }
                            validateTracks(source)
                            result = File.createTempFile("youtube-", ".mp4", directory)
                            check(source.renameTo(result)) { "Could not save the downloaded video." }
                            ensureActive()
                            keep = true
                            result
                        } finally {
                            staging.deleteRecursively()
                            if (!keep) result?.delete()
                            complete.set(true)
                        }
                    }
                } finally {
                    complete.set(true)
                    stop.cancel()
                }
            }
        }

    private fun validateTracks(file: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val mimes = (0 until extractor.trackCount).map {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty()
            }
            require(mimes.any { it.startsWith("video/") } && mimes.any { it.startsWith("audio/") }) {
                "This download does not contain both audio and video."
            }
        } finally { extractor.release() }
    }
}
