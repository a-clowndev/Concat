// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import kotlin.math.abs

internal data class SpeechLine(val start: Double, val end: Double, val text: String)
internal data class MomentCandidate(val start: Double, val end: Double, val text: String, val score: Int, val title: String = "", val reason: String = "")

/** Local ranking adapted from Klip Multi AI. Boundaries are actual ASR segment times, never fabricated word times. */
internal fun findMoments(lines: List<SpeechLine>, duration: Double, target: Double = 45.0, limit: Int = 5): List<MomentCandidate> {
    require(duration.isFinite() && duration > 0 && target in 10.0..90.0 && limit in 1..6)
    val valid = lines.filter { it.text.isNotBlank() }
    require(valid.all { it.start.isFinite() && it.end.isFinite() && it.start >= 0 && it.end > it.start && it.end <= duration + 0.001 })
    require(valid.zipWithNext().all { (a, b) -> b.start >= a.start && b.end >= a.end })
    val hook = Regex("\\b(rahasia|ternyata|kenapa|mengapa|gimana|bagaimana|jangan|penting|gratis|pertama|tips|salah|wajib|harus|bayangkan|fakta|bahaya|why|how|secret|never|imagine|mistake)\\b", RegexOption.IGNORE_CASE)
    val ranked = mutableListOf<MomentCandidate>()
    for (i in valid.indices) {
        var words = 0
        var hooks = 0
        var questions = 0
        val opening = hook.containsMatchIn(valid[i].text.take(120))
        for (j in i until valid.size) {
            val end = minOf(valid[j].end, duration)
            val span = end - valid[i].start
            if (span > minOf(90.0, target * 1.2)) break
            words += valid[j].text.trim().split(Regex("\\s+")).size
            hooks += hook.findAll(valid[j].text).count()
            if (valid[j].text.trimEnd().endsWith('?')) questions++
            if (span < target * 0.6) continue
            val score = (words / span * 14 + hooks * 7 + questions * 5 + (if (opening) 14 else 0) - abs(span - target) / target * 10).toInt()
            ranked += MomentCandidate(valid[i].start, end, valid.subList(i, j + 1).joinToString(" ") { it.text }, score)
        }
    }
    val chosen = mutableListOf<MomentCandidate>()
    for (candidate in ranked.sortedWith(compareByDescending<MomentCandidate> { it.score }.thenBy { it.start })) {
        if (chosen.all { candidate.end <= it.start || candidate.start >= it.end }) chosen += candidate
        if (chosen.size == limit) break
    }
    if (chosen.isEmpty()) return emptyList()
    val low = chosen.last().score
    val high = chosen.first().score
    return chosen.map { it.copy(score = if (high == low) 60 else (60 + 39.0 * (it.score - low) / (high - low)).toInt().coerceIn(60, 99)) }
}
