// SPDX-License-Identifier: GPL-3.0-only
// Adapted from Klip Multi AI. Local face detection, not identification.
package app.concat.editor.ai

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.TimeUnit
import kotlin.math.abs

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

private fun pencariFancam() = FaceDetection.getClient(FaceDetectorOptions.Builder()
    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST).setMinFaceSize(0.04f).build())

private fun kotakFancam(det: com.google.mlkit.vision.face.FaceDetector, bmp: Bitmap): List<FaceBox> =
    Tasks.await(det.process(InputImage.fromBitmap(bmp, 0)), 15, TimeUnit.SECONDS).mapNotNull { face ->
        val bb = face.boundingBox
        val left = (bb.left.toDouble() / bmp.width).coerceIn(0.0, 1.0)
        val top = (bb.top.toDouble() / bmp.height).coerceIn(0.0, 1.0)
        val right = (bb.right.toDouble() / bmp.width).coerceIn(0.0, 1.0)
        val bottom = (bb.bottom.toDouble() / bmp.height).coerceIn(0.0, 1.0)
        if (right > left && bottom > top) FaceBox(left, top, right-left, bottom-top) else null
    }.sortedBy { it.cx }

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

/** Automatic dominant-face mode shares real detector and upright coordinate geometry. */
fun lacakWajahDominan(path: String, a: Double, b: Double, onProgress: (Int) -> Unit): FancamTrackResult {
    require(b > a && b-a <= 600.0)
    val times = (0..((b-a)*6).toInt()).map { a + it/6.0 }.filter { it < b }
    val mmr = MediaMetadataRetriever(); val det = pencariFancam()
    try {
        mmr.setDataSource(path)
        val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: error("No width")
        val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: error("No height")
        val rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
        val (width,height) = if(rotation==90 || rotation==270) h to w else w to h
        val frames = times.mapIndexed { i,t ->
            onProgress(i * 100 / times.size)
            val bmp = faceFrame(mmr, t)
            val faces = if (bmp == null) emptyList() else try { kotakFancam(det,bmp) } finally { bmp.recycle() }
            FaceFrame(t,faces)
        }
        onProgress(100)
        return FancamTrackResult(trackDominantFaces(frames),width,height)
    } finally { runCatching { det.close() }; runCatching { mmr.release() } }
}
