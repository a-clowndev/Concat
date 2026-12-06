// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** CI exercises the actual platform muxer with the bundled Indonesian speech
 * fixture, extracting one small video/audio prefix and proving its samples
 * survive the production split-track path byte for byte. No URLs or credentials. */
internal suspend fun smokeMuxDownloadedTracks(speechFixture: File, cacheDir: File) =
    withContext(Dispatchers.IO) {
        val dir = java.nio.file.Files.createTempDirectory(cacheDir.toPath(), "mux-smoke-").toFile()
        try {
            suspend fun split(target: File, mime: String) {
                val reader = MediaExtractor()
                var writer: MediaMuxer? = null
                var started = false
                try {
                    reader.setDataSource(speechFixture.absolutePath)
                    val index = (0 until reader.trackCount).single {
                        reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == mime
                    }
                    reader.selectTrack(index)
                    val muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    writer = muxer
                    val track = muxer.addTrack(reader.getTrackFormat(index))
                    muxer.start()
                    started = true
                    // API 35 may expose AAC priming samples with negative PTS.
                    // sampleTrackIndex, not PTS sign, distinguishes media from EOF.
                    require(reader.sampleTrackIndex == index) { "Fixture has no $mime samples." }
                    val base = reader.sampleTime
                    val bytes = ByteBuffer.allocateDirect(1024 * 1024)
                    val info = MediaCodec.BufferInfo()
                    var count = 0
                    while (reader.sampleTrackIndex == index && reader.sampleTime - base < 1_100_000L) {
                        currentCoroutineContext().ensureActive()
                        bytes.clear()
                        val size = reader.readSampleData(bytes, 0)
                        require(size in 1..bytes.capacity())
                        bytes.position(0)
                        bytes.limit(size)
                        require(reader.sampleTime >= base) { "$mime fixture timestamps precede its initial sample." }
                        info.set(0, size, reader.sampleTime - base,
                            if (reader.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        muxer.writeSampleData(track, bytes, info)
                        count++
                        reader.advance()
                    }
                    require(count > 0)
                    muxer.stop()
                    started = false
                } finally {
                    if (started) runCatching { writer?.stop() }
                    writer?.release()
                    reader.release()
                }
            }

            data class SampleSignature(val count: Int, val bytes: Long, val digest: String)
            suspend fun signature(file: File, mime: String): SampleSignature {
                val reader = MediaExtractor()
                try {
                    reader.setDataSource(file.absolutePath)
                    val index = (0 until reader.trackCount).single {
                        reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == mime
                    }
                    reader.selectTrack(index)
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteBuffer.allocateDirect(1024 * 1024)
                    var count = 0
                    var bytes = 0L
                    while (reader.sampleTrackIndex == index) {
                        currentCoroutineContext().ensureActive()
                        buffer.clear()
                        val n = reader.readSampleData(buffer, 0)
                        require(n in 1..buffer.capacity())
                        buffer.position(0)
                        buffer.limit(n)
                        // Preserve boundaries in the hash, not merely the concatenation.
                        digest.update(ByteBuffer.allocate(4).putInt(n).array())
                        digest.update(buffer)
                        count++
                        bytes += n
                        reader.advance()
                    }
                    require(count > 0)
                    return SampleSignature(count, bytes, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
                } finally { reader.release() }
            }

            val video = File(dir, "video.mp4")
            val audio = File(dir, "audio.m4a")
            val combined = File(dir, "combined.mp4")
            split(video, "video/avc")
            split(audio, "audio/mp4a-latm")
            val v = signature(video, "video/avc")
            val a = signature(audio, "audio/mp4a-latm")
            muxDownloadedTracks(video, audio, combined)
            check(signature(combined, "video/avc") == v) { "H.264 samples changed during merge" }
            check(signature(combined, "audio/mp4a-latm") == a) { "AAC samples changed during merge" }
            // Failing with missing audio cannot result in a published video.
            val rejected = File(dir, "rejected.mp4")
            check(runCatching { muxDownloadedTracks(video, video, rejected) }.isFailure && !rejected.exists())
        } finally { dir.deleteRecursively() }
    }
