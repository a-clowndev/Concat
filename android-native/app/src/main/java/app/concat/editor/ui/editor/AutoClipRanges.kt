// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import kotlin.math.ceil
import kotlin.math.floor

internal fun momentSourceRanges(offset: Double, duration: Double, total: Double, fps: Double,
    moments: List<MomentCandidate>): List<Pair<Double, Double>> {
    require(offset.isFinite() && duration.isFinite() && total.isFinite() && fps.isFinite())
    require(offset >= 0 && duration > 0 && fps > 0 && offset + duration <= total + 0.001)
    require(moments.size in 1..6)
    val ordered = moments.sortedBy { it.start }
    require(ordered.zipWithNext().all { (a,b) -> a.end <= b.start }) { "Selected moment ranges overlap. Adjust trim or create each clip separately." }
    return ordered.map { m ->
        require(m.start.isFinite() && m.end.isFinite() && m.start >= 0 && m.end > m.start && m.end <= duration + 0.001)
        val from = ceil((offset + m.start) * fps - 1e-7) / fps
        val to = floor(minOf(offset + duration, offset + m.end, total) * fps + 1e-7) / fps
        require(to > from) { "Moment shorter than one frame." }
        from to (to - from)
    }
}
