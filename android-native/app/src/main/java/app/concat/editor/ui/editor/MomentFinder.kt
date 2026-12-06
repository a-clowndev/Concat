// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import kotlin.math.abs

internal data class TimedSpeechWord(val start: Double, val end: Double, val text: String, val keyword: Boolean = false)
internal data class SpeechLine(val start: Double, val end: Double, val text: String, val words: List<TimedSpeechWord> = emptyList())

/** Keep only complete audible words/untimed segments; never invent time or text for a cut. */
internal fun captionWindow(lines: List<SpeechLine>, from: Double, duration: Double): List<SpeechLine> {
    require(from.isFinite() && duration.isFinite() && from >= 0 && duration > 0)
    val to = from + duration
    return lines.mapNotNull { line ->
        if (line.words.isNotEmpty()) {
            val words = line.words.filter { word ->
                word.text.isNotBlank() && word.start.isFinite() && word.end.isFinite() &&
                    word.start >= from && word.end <= to && word.end > word.start
            }.map { it.copy(start = it.start - from, end = it.end - from) }
            if (words.isEmpty()) null else SpeechLine(words.first().start, words.last().end,
                words.joinToString(" ") { it.text.trim() }, words)
        } else {
            line.takeIf { it.text.isNotBlank() && it.start >= from && it.end <= to && it.end > it.start }
                ?.copy(start = line.start - from, end = line.end - from)
        }
    }
}
internal data class MomentCandidate(val start: Double, val end: Double, val text: String, val score: Int, val title: String = "", val reason: String = "")

/** Local ranking adapted from Klip Multi AI. Boundaries are actual ASR segment times, never fabricated word times. */
internal fun findMoments(lines: List<SpeechLine>, duration: Double, target: Double = 45.0, limit: Int = 5): List<MomentCandidate> {
    require(duration.isFinite() && duration > 0 && target in 10.0..90.0 && limit in 1..6)
    val valid = lines.filter { it.text.isNotBlank() }
    // Native VAD can collapse a segment to a single source instant. Its
    // words still contribute to surrounding candidates with a real span.
    valid.forEachIndexed { index, line ->
        require(line.start.isFinite() && line.end.isFinite() && line.start >= 0 &&
            line.end >= line.start && line.end <= duration + 0.001) {
            "Speech segment ${index + 1} has invalid timing (${line.start}–${line.end} s for a ${duration} s clip)."
        }
    }
    valid.zipWithNext().forEachIndexed { index, (previous, next) ->
        require(next.start >= previous.start && next.end >= previous.end) {
            "Speech segments ${index + 1} and ${index + 2} are out of order."
        }
    }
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
            val text = valid.subList(i, j + 1).joinToString(" ") { it.text }
            val title = text.trim().split(Regex("\\s+"), limit = 9).take(8).joinToString(" ")
            val reason = "$hooks hook cues · $questions questions · " +
                "${(words / span * 60).toInt()} words/min · ${span.toInt()}s"
            ranked += MomentCandidate(valid[i].start, end, text, score, title, reason)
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
