// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Merge the two downloaded, normal HTTPS H.264 MP4 / AAC M4A tracks without
 * decoding or re-encoding. This uses Android's native muxer, not the third-party
 * FFmpeg runtime bundle (which contains 4-KiB-aligned native libraries).
 *
 * Each extractor preserves its own sample order and timestamps. Interleave by
 * next presentation time to avoid buffering one entire track. Never publish the
 * output until both tracks were written successfully.
 */
internal suspend fun muxDownloadedTracks(video: File, audio: File, output: File,
    update: (Float) -> Unit = {}) {
    require(output != video && output != audio && !output.exists()) { "Invalid temporary merge destination." }
    val limit = DirectMediaDownload.MAX_BYTES
    require(video.isFile && audio.isFile && video.length() > 0 && audio.length() > 0 &&
        video.length() <= limit - audio.length()) { "Media exceeds 1 GB or is incomplete." }
    check((output.parentFile?.usableSpace ?: 0L) > video.length() + audio.length() + 16L * 1024 * 1024) {
        "Not enough storage to combine audio and video."
    }
    val videoExtractor = MediaExtractor()
    val audioExtractor = MediaExtractor()
    var muxer: MediaMuxer? = null
    var started = false
    var complete = false
    try {
        videoExtractor.setDataSource(video.absolutePath)
        audioExtractor.setDataSource(audio.absolutePath)
        fun track(extractor: MediaExtractor, mime: String): Int =
            (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == mime
            } ?: error("Expected a supported H.264 video and AAC audio track.")
        val vi = track(videoExtractor, "video/avc")
        val ai = track(audioExtractor, "audio/mp4a-latm")
        val vf = videoExtractor.getTrackFormat(vi)
        val af = audioExtractor.getTrackFormat(ai)
        val vd = if (vf.containsKey(MediaFormat.KEY_DURATION)) vf.getLong(MediaFormat.KEY_DURATION) else 0L
        val ad = if (af.containsKey(MediaFormat.KEY_DURATION)) af.getLong(MediaFormat.KEY_DURATION) else 0L
        require(vd <= 0 || ad <= 0 || abs(vd - ad) <= maxOf(2_000_000L, vd / 100)) {
            "The downloaded audio and video do not match in duration."
        }
        videoExtractor.selectTrack(vi)
        audioExtractor.selectTrack(ai)
        require(videoExtractor.sampleTrackIndex == vi && audioExtractor.sampleTrackIndex == ai) { "Missing downloaded video or audio samples." }
        // Android 15 can expose negative AAC priming PTS. Preserve those bytes
        // and A/V timing by shifting both tracks together, not dropping samples.
        val shift = -minOf(0L, videoExtractor.sampleTime, audioExtractor.sampleTime)
        val writer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = writer
        val vo = writer.addTrack(vf)
        val ao = writer.addTrack(af)
        if (vf.containsKey(MediaFormat.KEY_ROTATION)) {
            val rotation = vf.getInteger(MediaFormat.KEY_ROTATION)
            if (rotation in listOf(0, 90, 180, 270)) writer.setOrientationHint(rotation)
        }
        val buffer = ByteBuffer.allocateDirect(16 * 1024 * 1024) // bounded even for malformed samples
        val info = MediaCodec.BufferInfo()
        writer.start()
        started = true
        var videoSamples = 0L
        var audioSamples = 0L
        var bytes = 0L
        var previousProgress = -1
        val total = video.length() + audio.length()
        while (videoExtractor.sampleTrackIndex == vi || audioExtractor.sampleTrackIndex == ai) {
            currentCoroutineContext().ensureActive()
            val vTime = videoExtractor.sampleTime
            val aTime = audioExtractor.sampleTime
            val nextVideo = videoExtractor.sampleTrackIndex == vi && (audioExtractor.sampleTrackIndex != ai || vTime <= aTime)
            val reader = if (nextVideo) videoExtractor else audioExtractor
            val ts = reader.sampleTime + shift
            require(ts >= 0) { "Unsupported media timestamps before the initial sample." }
            val flags = reader.sampleFlags
            require(flags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) == 0) {
                "Encrypted or partial media samples are not supported."
            }
            if (Build.VERSION.SDK_INT >= 28) require(reader.sampleSize in 1..buffer.capacity().toLong()) {
                "Media sample is too large or incomplete."
            }
            buffer.clear()
            val size = reader.readSampleData(buffer, 0)
            require(size in 1..buffer.capacity()) { "Media sample is too large or incomplete." }
            buffer.position(0)
            buffer.limit(size)
            val key = if (flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            info.set(0, size, ts, key)
            writer.writeSampleData(if (nextVideo) vo else ao, buffer, info)
            if (nextVideo) videoSamples++ else audioSamples++
            bytes += size
            require(bytes <= limit) { "Media exceeds 1 GB." }
            val pct = (bytes.toDouble() * 100 / total).toInt().coerceIn(0, 100)
            if (pct != previousProgress) {
                previousProgress = pct
                update(pct / 100f)
            }
            reader.advance()
        }
        require(videoSamples > 0 && audioSamples > 0) { "Missing downloaded video or audio samples." }
        writer.stop()
        started = false
        currentCoroutineContext().ensureActive()
        require(output.isFile && output.length() in 1..limit) { "Merged video is incomplete or exceeds 1 GB." }
        complete = true
    } finally {
        if (started) runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        videoExtractor.release()
        audioExtractor.release()
        if (!complete) output.delete()
    }
}
