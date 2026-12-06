// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import kotlin.math.abs

internal data class TimedSpeechWord(val start: Double, val end: Double, val text: String, val keyword: Boolean = false)
internal data class SpeechLine(val start: Double, val end: Double, val text: String, val words: List<TimedSpeechWord> = emptyList(), val speaker: Int? = null)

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
                words.joinToString(" ") { it.text.trim() }, words, line.speaker)
        } else {
            line.takeIf { it.text.isNotBlank() && it.start >= from && it.end <= to && it.end > it.start }
                ?.copy(start = line.start - from, end = line.end - from)
        }
    }
}
internal data class MomentCandidate(val start: Double, val end: Double, val text: String, val score: Int, val title: String = "", val reason: String = "", val postCaption: String = "", val hashtags: String = "", val editAdvice: String = "", val opening: String = "", val closing: String = "", val cutMiddle: Pair<Double, Double>? = null, val hookReorder: Pair<Double, Double>? = null)

/** Local ranking adapted from Klip Multi AI. Boundaries are actual ASR segment times, never fabricated word times. */
internal fun findMoments(lines: List<SpeechLine>, duration: Double, target: Double = 45.0, limit: Int = 5, minSeconds: Int = 0, maxSeconds: Int = 0, minScore: Int = 0, weights: List<Int>? = null, preset: ContentPreset = ContentPreset.AUTO): List<MomentCandidate> {
    require(duration.isFinite() && duration > 0 && target in 10.0..90.0 && limit in 1..6)
    val minimum = if (minSeconds > 0) minSeconds.toDouble() else target * .6
    val maximum = if (maxSeconds > 0) maxSeconds.toDouble() else minOf(90.0, target * 1.2)
    require(minimum <= target && target <= maximum && minScore in 0..99)
    require(weights == null || weights.size == 7 && weights.all { it in 0..100 } && weights.take(6).sum() > 0)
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
    val presetCue = when (preset) {
        ContentPreset.GAMING -> Regex("\\b(wow|menang|kalah|kill|clutch|nice|gila|hebat|parah)\\b", RegexOption.IGNORE_CASE)
        ContentPreset.TUTORIAL -> Regex("\\b(cara|langkah|pertama|selanjutnya|kemudian|step|next|install)\\b", RegexOption.IGNORE_CASE)
        ContentPreset.EDUCATIONAL -> Regex("\\b(fakta|karena|sebab|contoh|bukti|data|research|because|example|fact)\\b", RegexOption.IGNORE_CASE)
        ContentPreset.TALKING_HEAD -> Regex("\\b(pengalaman|cerita|menurut|belajar|experience|story|opinion)\\b", RegexOption.IGNORE_CASE)
        else -> null
    }
    val ranked = mutableListOf<MomentCandidate>()
    for (i in valid.indices) {
        var words = 0
        var hooks = 0
        var questions = 0
        var specific = 0
        val speakers = mutableSetOf<Int>()
        val opening = hook.containsMatchIn(valid[i].text.take(120))
        for (j in i until valid.size) {
            val end = minOf(valid[j].end, duration)
            val span = end - valid[i].start
            if (span > maximum) break
            words += valid[j].text.trim().split(Regex("\\s+")).size
            hooks += hook.findAll(valid[j].text).count()
            if (valid[j].text.trimEnd().endsWith('?')) questions++
            valid[j].speaker?.let { speakers += it }
            specific += presetCue?.findAll(valid[j].text)?.count() ?: 0
            if (span < minimum) continue
            val rawScore = if (weights == null) (words / span * 14 + hooks * 7 + questions * 5 + (if (opening) 14 else 0) - abs(span - target) / target * 10).toInt()
            else {
                // Text-derived proxies only; no claim to measure viewer retention or AV quality.
                val components = listOf(if (opening) 95.0 else minOf(70.0, hooks * 20.0),
                    (100 - abs(span - target) / target * 100).coerceIn(0.0,100.0),
                    (words / span * 18).coerceIn(0.0,100.0), minOf(100.0, hooks * 16.0 + 20),
                    minOf(100.0, questions * 35.0 + 20), if (j > i) 75.0 else 40.0)
                (components.zip(weights.take(6)).sumOf { (v,w) -> v*w } / weights.take(6).sum()).toInt().coerceIn(1,99)
            }
            val dialogue = preset.dialogue && speakers.size >= 2
            val bonus = (if (dialogue) 8 + (if (questions > 0) 4 else 0) else 0) + minOf(8, specific * 2)
            val score = if (weights == null) rawScore + bonus else (rawScore + bonus).coerceAtMost(99)
            val text = valid.subList(i, j + 1).joinToString(" ") { it.text }
            val title = text.trim().split(Regex("\\s+"), limit = 9).take(8).joinToString(" ")
            val reason = "$hooks hook cues · $questions questions · " +
                "${(words / span * 60).toInt()} words/min · ${span.toInt()}s" +
                if (dialogue) " · ${speakers.size} speakers" else ""
            ranked += MomentCandidate(valid[i].start, end, text, score, title, reason,
                opening = valid[i].text.take(240), closing = valid[j].text.take(240))
        }
    }
    val chosen = mutableListOf<MomentCandidate>()
    for (candidate in ranked.sortedWith(compareByDescending<MomentCandidate> { it.score }.thenBy { it.start })) {
        if ((weights == null || candidate.score >= minScore) && chosen.all { candidate.end <= it.start || candidate.start >= it.end }) chosen += candidate
        if (chosen.size == limit) break
    }
    if (chosen.isEmpty()) return emptyList()
    if (weights != null) return chosen
    val low = chosen.last().score
    val high = chosen.first().score
    return chosen.map { it.copy(score = if (high == low) 60 else (60 + 39.0 * (it.score - low) / (high - low)).toInt().coerceIn(60, 99)) }.filter { it.score >= minScore }
}

/** Explain an empty result without silently relaxing explicit duration/score bounds. */
internal fun noMomentsMessage(lines: List<SpeechLine>, duration: Double, target: Double,
    minSeconds: Int, maxSeconds: Int, minScore: Int, local: Boolean): String {
    val minimum = if (minSeconds > 0) minSeconds.toDouble() else target * .6
    val maximum = if (maxSeconds > 0) maxSeconds.toDouble() else minOf(90.0, target * 1.2)
    val valid = lines.filter { it.text.isNotBlank() }
    fun seconds(value: Double) = String.format(java.util.Locale.ROOT, "%.1f", value)
    if (valid.isEmpty()) return "No usable speech was found. Check the audio and speech language."
    val speechSpan = valid.maxOf { it.end } - valid.minOf { it.start }
    val actual = minOf(duration, speechSpan)
    if (actual < minimum) return "Only ${seconds(actual)}s of transcript span is available for the ${seconds(minimum)}s minimum. Retry with a shorter target or lower minimum duration."
    val score = if (minScore > 0) " and score ≥ $minScore" else ""
    val origin = if (local) "No local transcript window" else "The ranking provider returned no moment"
    return "$origin matched ${seconds(minimum)}–${seconds(maximum)}s$score. Retry with a shorter target, wider duration bounds, or a lower score threshold."
}
