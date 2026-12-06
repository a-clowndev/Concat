// SPDX-License-Identifier: GPL-3.0-only
// Adapted from Klip Multi AI. Local face detection, not identification.
package app.concat.editor.ai

import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.SystemClock
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

private fun faceFrame(mmr: MediaMetadataRetriever, seconds: Double): Bitmap? {
    val micros = (seconds * 1e6).toLong()
    if (Build.VERSION.SDK_INT >= 27) return mmr.getScaledFrameAtTime(micros, MediaMetadataRetriever.OPTION_CLOSEST, 640, 640)
    val original = mmr.getFrameAtTime(micros, MediaMetadataRetriever.OPTION_CLOSEST) ?: return null
    val factor = minOf(1.0, 640.0 / maxOf(original.width, original.height))
    if (factor == 1.0) return original
    return Bitmap.createScaledBitmap(original, (original.width * factor).toInt().coerceAtLeast(1), (original.height * factor).toInt().coerceAtLeast(1), true).also {
        if (it !== original) original.recycle()
    }
}

data class FancamPickerFrame(val bitmap: Bitmap, val faces: List<FaceBox>)
data class FancamTrackResult(val path: FancamPath, val width: Int, val height: Int)

private fun pencariFancam(landmarks: Boolean = false) = FaceDetection.getClient(FaceDetectorOptions.Builder()
    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
    .setLandmarkMode(if (landmarks) FaceDetectorOptions.LANDMARK_MODE_ALL else FaceDetectorOptions.LANDMARK_MODE_NONE)
    .setMinFaceSize(0.04f).build())

private fun faceBox(face: Face, bmp: Bitmap): FaceBox? {
    val bb = face.boundingBox
    val left = (bb.left.toDouble() / bmp.width).coerceIn(0.0, 1.0)
    val top = (bb.top.toDouble() / bmp.height).coerceIn(0.0, 1.0)
    val right = (bb.right.toDouble() / bmp.width).coerceIn(0.0, 1.0)
    val bottom = (bb.bottom.toDouble() / bmp.height).coerceIn(0.0, 1.0)
    return if (right > left && bottom > top) FaceBox(left, top, right-left, bottom-top) else null
}

private fun kotakFancam(det: com.google.mlkit.vision.face.FaceDetector, bmp: Bitmap): List<FaceBox> =
    Tasks.await(det.process(InputImage.fromBitmap(bmp, 0)), 15, TimeUnit.SECONDS)
        .mapNotNull { faceBox(it, bmp) }.sortedBy { it.cx }

/** The relative position of the lower lip is a proxy for visible mouth motion, not identity. */
private fun mouthOpening(face: Face): Double? {
    val lower = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position ?: return null
    val left = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
    val right = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
    val reference = if (left != null && right != null) (left.y + right.y) / 2
        else face.getLandmark(FaceLandmark.NOSE_BASE)?.position?.y ?: return null
    return ((lower.y-reference).toDouble()/face.boundingBox.height().coerceAtLeast(1))
        .takeIf { it.isFinite() && it in -1.0..2.0 }
}

private fun speakerFaces(det: com.google.mlkit.vision.face.FaceDetector, bmp: Bitmap): List<SpeakerFace> =
    Tasks.await(det.process(InputImage.fromBitmap(bmp, 0)), 15, TimeUnit.SECONDS).mapNotNull { face ->
        faceBox(face,bmp)?.let { SpeakerFace(it,mouthOpening(face)) }
    }.sortedBy { it.box.cx }

private fun luminanceFingerprint(bmp: Bitmap): IntArray {
    val scaled = Bitmap.createScaledBitmap(bmp, 12, 12, true)
    var readable = scaled
    try {
        if (Build.VERSION.SDK_INT >= 26 && scaled.config == Bitmap.Config.HARDWARE)
            readable = scaled.copy(Bitmap.Config.ARGB_8888, false) ?: error("Frame pixels unavailable")
        val pixels = IntArray(144)
        readable.getPixels(pixels,0,12,0,0,12,12)
        return IntArray(144) { i ->
            val pixel = pixels[i]
            ((pixel ushr 16 and 255)*3 + (pixel ushr 8 and 255)*6 + (pixel and 255))/10
        }
    } finally {
        if (readable !== scaled) readable.recycle()
        if (scaled !== bmp) scaled.recycle()
    }
}

fun pilihFrameFancam(path: String, seconds: Double): FancamPickerFrame {
    val mmr = MediaMetadataRetriever(); val det = pencariFancam()
    try {
        mmr.setDataSource(path)
        val bmp = faceFrame(mmr, seconds)
            ?: error("Frame video tidak tersedia.")
        return try { FancamPickerFrame(bmp, kotakFancam(det, bmp)) }
        catch (e: Throwable) { bmp.recycle(); throw e }
    } finally { runCatching { det.close() }; runCatching { mmr.release() } }
}

/** Sample the same frame/time geometry as the picker; the chosen frame is included exactly. */
fun lacakFancam(path: String, a: Double, b: Double, config: FancamConfig,
               onProgress: (Int) -> Unit): FancamTrackResult {
    require(config.inside(a,b)) { "Frame pilihan berada di luar potongan; pilih ulang wajah." }
    require(b > a && b-a <= 600.0) { "Potongan Fancam tidak valid." }
    val times = ((0..((b-a)*6).toInt()).map { a + it/6.0 }
        .filter { it < b && abs(it-config.time) >= 0.001 } + config.time).sorted()
    val mmr = MediaMetadataRetriever(); val det = pencariFancam()
    try {
        mmr.setDataSource(path)
        val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: error("Ukuran video tidak diketahui.")
        val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: error("Ukuran video tidak diketahui.")
        val rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
        val (width,height) = if(rotation==90 || rotation==270) h to w else w to h
        val frames = times.mapIndexed { i,t ->
            onProgress(i * 100 / times.size) // also the caller's cancellation boundary
            val bmp = faceFrame(mmr, t)
            val faces = if(bmp==null) emptyList() else try { kotakFancam(det,bmp) } finally { bmp.recycle() }
            FaceFrame(t,faces)
        }
        onProgress(100)
        return FancamTrackResult(trackFancam(frames,config),width,height)
    } finally { runCatching { det.close() }; runCatching { mmr.release() } }
}

/**
 * Decode just the requested audio range into one RMS value per sampled video frame.
 * Streaming PCM keeps memory bounded. Each bin ends on the corresponding mouth-motion
 * observation; missing audio bins remain unknown rather than fabricated silence.
 */
private fun speakerAudioEnvelope(path: String, a: Double, b: Double, fps: Double, n: Int,
                                 onProgress: (Int) -> Unit): DoubleArray? {
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    var started = false
    try {
        extractor.setDataSource(path)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return null
        val inputFormat = extractor.getTrackFormat(track)
        extractor.selectTrack(track)
        extractor.seekTo((a*1e6).toLong(),MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val codec = MediaCodec.createDecoderByType(requireNotNull(inputFormat.getString(MediaFormat.KEY_MIME)))
        decoder = codec
        codec.configure(inputFormat,null,null,0)
        codec.start(); started = true
        val energy = DoubleArray(n); val counts = LongArray(n)
        val info = MediaCodec.BufferInfo()
        var rate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        require(rate > 0 && channels > 0)
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        var inputEnded = false
        var ended = false
        var lastActivity = SystemClock.elapsedRealtime()
        var progress = 0
        while (!ended) {
            onProgress(progress) // Cancellation is checked while decoding, even without output.
            if (SystemClock.elapsedRealtime()-lastActivity > 15_000L) error("Audio decoder stalled")
            if (!inputEnded) {
                val input = codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    val sampleTime = extractor.sampleTime
                    if (sampleTime < 0 || sampleTime > (b+.5)*1e6) {
                        codec.queueInputBuffer(input,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        val size = extractor.readSampleData(requireNotNull(codec.getInputBuffer(input)),0)
                        if (size < 0) {
                            codec.queueInputBuffer(input,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(input,0,size,sampleTime,0)
                            extractor.advance()
                        }
                    }
                    lastActivity = SystemClock.elapsedRealtime()
                }
            }
            when (val index = codec.dequeueOutputBuffer(info,10_000)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    require(rate > 0 && channels > 0 && encoding in
                        listOf(AudioFormat.ENCODING_PCM_16BIT,AudioFormat.ENCODING_PCM_FLOAT))
                    lastActivity = SystemClock.elapsedRealtime()
                }
                else -> if (index >= 0) {
                    lastActivity = SystemClock.elapsedRealtime()
                    try {
                        if (info.size > 0) {
                            val buffer = requireNotNull(codec.getOutputBuffer(index)).order(ByteOrder.nativeOrder())
                            buffer.position(info.offset); buffer.limit(info.offset+info.size)
                            val floats = encoding == AudioFormat.ENCODING_PCM_FLOAT
                            val bytesPerSample = if (floats) 4 else 2
                            val totalFrames = buffer.remaining()/(channels*bytesPerSample)
                            var time = info.presentationTimeUs/1e6
                            val step = 1.0/rate
                            for (frame in 0 until totalFrames) {
                                var square = 0.0
                                repeat(channels) {
                                    val value = if (floats) buffer.float.toDouble() else buffer.short/32768.0
                                    if (value.isFinite()) square += value*value
                                }
                                if (time >= a && time < b) {
                                    val bin = ceil((time-a)*fps).toInt()
                                    if (bin in energy.indices) {
                                        energy[bin] += square
                                        counts[bin] += channels.toLong()
                                    }
                                }
                                time += step
                            }
                            progress = (100*(time-a)/(b-a)).toInt().coerceIn(0,100).coerceAtLeast(progress)
                        }
                        ended = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    } finally { codec.releaseOutputBuffer(index,false) }
                }
            }
        }
        return DoubleArray(n) { if (counts[it] > 0L) sqrt(energy[it]/counts[it]) else Double.NaN }
    } finally {
        decoder?.let {
            if (started) runCatching { it.stop() }
            runCatching { it.release() }
        }
        runCatching { extractor.release() }
    }
}

/** Automatic reframing uses shot-aware, audio-correlated mouth motion where available. */
fun lacakWajahDominan(path: String, a: Double, b: Double, speakerAt: (Double)->Int? = { null },
    onProgress: (Int) -> Unit): FancamTrackResult {
    require(a.isFinite() && b.isFinite() && a >= 0 && b > a && b-a <= 600.0)
    val fps = 6.0
    val times = (0..((b-a)*fps).toInt()).map { a + it/fps }.filter { it < b }
    val audio = try {
        speakerAudioEnvelope(path,a,b,fps,times.size) { onProgress(it / 5) }
    } catch (e: CancellationException) { throw e }
      catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw e }
      catch (_: Exception) { null } // unsupported/missing audio: keep visual reframing usable
    val mmr = MediaMetadataRetriever(); val det = pencariFancam(landmarks = true)
    try {
        mmr.setDataSource(path)
        val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: error("No width")
        val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: error("No height")
        val rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
        val (width,height) = if(rotation==90 || rotation==270) h to w else w to h
        var previous: IntArray? = null
        val frames = times.mapIndexed { i,t ->
            onProgress(20 + i*75/times.size)
            val bmp = faceFrame(mmr,t)
            if (bmp == null) SpeakerFrame(t,emptyList(),speakerHint=speakerAt(t)) else try {
                val fingerprint = luminanceFingerprint(bmp)
                val cut = previous?.let { isSceneCut(it,fingerprint) } ?: false
                previous = fingerprint
                SpeakerFrame(t,speakerFaces(det,bmp),cut,speakerAt(t))
            } finally { bmp.recycle() }
        }
        val camera = trackActiveSpeakers(frames,audio) { onProgress(95+it*5/100) }
        onProgress(100)
        return FancamTrackResult(camera,width,height)
    } finally { runCatching { det.close() }; runCatching { mmr.release() } }
}
