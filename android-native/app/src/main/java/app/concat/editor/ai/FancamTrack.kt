// SPDX-License-Identifier: GPL-3.0-only
// Adapted from Klip Multi AI.
package app.concat.editor.ai

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Geometry only, normalized to the upright source frame. No face recognition or external service. */
data class FaceBox(val x: Double, val y: Double, val width: Double, val height: Double) {
    init {
        require(x.isFinite() && y.isFinite() && width.isFinite() && height.isFinite())
        require(x >= 0 && y >= 0 && width > 0 && height > 0 && x + width <= 1.000001 && y + height <= 1.000001)
    }
    val cx get() = x + width / 2
    val cy get() = y + height / 2
    val area get() = width * height
}

/** Deterministic primary subject suggestion: large, centered face. Not active-speaker detection. */
fun primaryFaceIndex(faces: List<FaceBox>): Int = faces.indices.maxByOrNull { index ->
    val face = faces[index]
    face.area / (1.0 + 2.0 * kotlin.math.hypot(face.cx - 0.5, face.cy - 0.5))
} ?: -1

data class FancamConfig(val time: Double, val face: FaceBox, val zoom: Double = 1.25) {
    init { require(time.isFinite() && time >= 0 && zoom.isFinite() && zoom in 1.0..2.0) }
    fun inside(start: Double, end: Double) = time >= start && time < end
}

data class FacePosition(val x: Double, val y: Double)
data class FaceFrame(val time: Double, val faces: List<FaceBox>)

class FancamPath(private val times: DoubleArray, private val positions: List<FacePosition>) {
    init {
        require(times.isNotEmpty() && times.size == positions.size)
        require(times.indices.drop(1).all { times[it] > times[it - 1] })
    }
    fun at(time: Double): FacePosition {
        if (time <= times.first()) return positions.first()
        if (time >= times.last()) return positions.last()
        val found = times.binarySearch(time)
        if (found >= 0) return positions[found]
        val hi = -found - 1; val lo = hi - 1
        val f = (time - times[lo]) / (times[hi] - times[lo])
        return FacePosition(positions[lo].x + (positions[hi].x - positions[lo].x) * f,
            positions[lo].y + (positions[hi].y - positions[lo].y) * f)
    }
}

private fun distance(a: FaceBox, b: FaceBox) = hypot(a.cx - b.cx, a.cy - b.cy)
private fun sizePenalty(a: FaceBox, b: FaceBox) =
    abs(a.width - b.width) + abs(a.height - b.height)

/**
 * Track the chosen subject in both directions from the selection frame. Geometry-based
 * association deliberately holds instead of switching to a distant or ambiguous face.
 * It cannot guarantee identity through occlusions/cuts; no biometric recognition.
 */
fun trackFancam(frames: List<FaceFrame>, config: FancamConfig): FancamPath {
    require(frames.isNotEmpty() && frames.zipWithNext().all { (a, b) -> a.time < b.time })
    val anchor = frames.indices.minBy { abs(frames[it].time - config.time) }
    require(abs(frames[anchor].time - config.time) < 0.001) { "Frame pilihan wajah tidak tersedia." }
    val chosen = frames[anchor].faces.minByOrNull { distance(it, config.face) + sizePenalty(it, config.face) * 0.35 }
        ?.takeIf { distance(it, config.face) <= 0.08 && it.area / config.face.area in 0.45..2.2 }
        ?: throw IllegalArgumentException("Wajah pilihan tidak ditemukan; pilih ulang di editor.")
    val output = MutableList(frames.size) { FacePosition(chosen.cx, chosen.cy) }
    fun walk(direction: Int) {
        var current = chosen
        var camera = FacePosition(chosen.cx, chosen.cy)
        var vx = 0.0; var vy = 0.0
        var misses = 0
        var lastTime = frames[anchor].time
        var index = anchor + direction
        while (index in frames.indices) {
            val frame = frames[index]
            val dt = abs(frame.time - lastTime).coerceAtLeast(0.001)
            val px = (current.cx + vx * min(dt, 0.5)).coerceIn(0.0, 1.0)
            val py = (current.cy + vy * min(dt, 0.5)).coerceIn(0.0, 1.0)
            val gate = (max(current.width, current.height) * 0.5 + 0.035).coerceIn(0.065, 0.16)
            val radius = if (misses >= 5) min(gate, 0.05) else gate
            val candidates = frame.faces.mapNotNull { face ->
                val ratio = face.area / current.area
                val d = hypot(face.cx - px, face.cy - py)
                if (ratio !in 0.45..2.2 || d > radius || distance(face, current) > gate * 1.6) null
                else face to (d + 0.30 * sizePenalty(face, current))
            }.sortedBy { it.second }
            val best = candidates.firstOrNull()
            val next = best?.takeIf { candidates.size == 1 || candidates[1].second - it.second >= 0.018 }?.first
            if (next == null) {
                misses++
                vx *= 0.4; vy *= 0.4
            } else {
                vx = ((next.cx - current.cx) / dt * 0.55 + vx * 0.45).coerceIn(-0.6, 0.6)
                vy = ((next.cy - current.cy) / dt * 0.55 + vy * 0.45).coerceIn(-0.6, 0.6)
                current = next; misses = 0
                // Limit camera velocity and suppress small frame-to-frame detector jitter.
                val alpha = (dt * 3.8).coerceIn(0.0, 0.65)
                val maxMove = dt * 0.43
                val dx = (current.cx - camera.x) * alpha
                val dy = (current.cy - camera.y) * alpha
                val norm = hypot(dx, dy)
                val scale = if (norm > maxMove && norm > 0) maxMove / norm else 1.0
                camera = FacePosition(camera.x + dx * scale, camera.y + dy * scale)
            }
            output[index] = camera
            lastTime = frame.time
            index += direction
        }
    }
    walk(1); walk(-1)
    return FancamPath(frames.map { it.time }.toDoubleArray(), output)
}

/** Visible normalized source rectangle for 9:16 output (fixed zoom and no blank borders). */
data class FancamCrop(val centerX: Double, val centerY: Double, val width: Double, val height: Double, val zoom: Double) {
    val translateX get() = (0.5 - centerX) * 2 * zoom
    val translateY get() = (centerY - 0.5) * 2 * zoom // normalized GL coordinates are up-positive
}

fun fancamCrop(position: FacePosition, srcW: Int, srcH: Int, zoom: Double): FancamCrop {
    require(srcW > 0 && srcH > 0 && zoom.isFinite() && zoom in 1.0..2.0)
    val sourceAspect = srcW.toDouble() / srcH
    val outputAspect = 9.0 / 16.0
    val width = min(1.0, outputAspect / sourceAspect) / zoom
    val height = min(1.0, sourceAspect / outputAspect) / zoom
    return FancamCrop(position.x.coerceIn(width / 2, 1 - width / 2),
        position.y.coerceIn(height / 2, 1 - height / 2), width, height, zoom)
}

/** Concat's transform is a scalar over the contain-fit and offset fractions of the actual canvas. */
internal data class FancamTransformKey(val at: Double, val scale: Double, val offsetX: Double, val offsetY: Double)
internal fun planFancamTransformKeys(
    start: Double, end: Double, sourceW: Int, sourceH: Int, canvasW: Int, canvasH: Int,
    zoom: Double, position: (Double) -> FacePosition,
): List<FancamTransformKey> {
    require(start.isFinite() && end.isFinite() && end > start && end-start <= 600.0)
    require(sourceW > 0 && sourceH > 0 && canvasW > 0 && canvasH > 0 && zoom in 1.0..2.0)
    val fit = minOf(canvasW.toDouble()/sourceW,canvasH.toDouble()/sourceH)
    val cover = maxOf(canvasW.toDouble()/sourceW,canvasH.toDouble()/sourceH)
    val scale = cover/fit*zoom
    require(scale <= 8.0) { "Rasio sumber/canvas memerlukan zoom melebihi batas engine." }
    val width = sourceW*cover*zoom/canvasW
    val height = sourceH*cover*zoom/canvasH
    // Sample at 3 keys/sec, cap for a bounded single native transaction.
    val count = kotlin.math.ceil((end-start)*3).toInt().coerceIn(1,600)
    return (0..count).map { index ->
        val at=index.toDouble()/count
        val p=position(start+(end-start)*at)
        val cx=p.x.coerceIn(0.5/width,1.0-0.5/width)
        val cy=p.y.coerceIn(0.5/height,1.0-0.5/height)
        FancamTransformKey(at,scale,((0.5-cx)*width).coerceIn(-3.0,3.0),((0.5-cy)*height).coerceIn(-3.0,3.0))
    }
}

/** Scene/dominance-aware automatic reframing. Hold the subject through brief detection loss,
 * and switch only after a new dominant face persists (no speaker/identity inference). */
fun trackDominantFaces(frames: List<FaceFrame>): FancamPath {
    require(frames.isNotEmpty() && frames.zipWithNext().all { (a, b) -> a.time < b.time })
    val first = frames.firstOrNull { it.faces.isNotEmpty() } ?: error("No face detected")
    var chosen = first.faces[primaryFaceIndex(first.faces)]
    var pending: FaceBox? = null
    var pendingCount = 0
    var camera = FacePosition(chosen.cx, chosen.cy)
    val positions = frames.map { frame ->
        val nearby = frame.faces.minByOrNull { distance(it, chosen) + sizePenalty(it, chosen) * .35 }
            ?.takeIf { distance(it, chosen) <= .20 && it.area / chosen.area in .3..3.0 }
        val best = primaryFaceIndex(frame.faces).takeIf { it >= 0 }?.let { frame.faces[it] }
        if (nearby != null) chosen = nearby
        if (best != null && (nearby == null || (distance(best, nearby) > .18 && best.area > nearby.area * 1.6))) {
            pendingCount = if (pending?.let { distance(it, best) < .15 } == true) pendingCount + 1 else 1
            pending = best
            if (pendingCount >= 3) { chosen = best; pending = null; pendingCount = 0 }
        } else { pending = null; pendingCount = 0 }
        val blend = .32
        camera = FacePosition(camera.x + (chosen.cx - camera.x) * blend, camera.y + (chosen.cy - camera.y) * blend)
        camera
    }
    return FancamPath(frames.map { it.time }.toDoubleArray(), positions)
}
