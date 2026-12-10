// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import kotlin.math.abs

internal data class TimedSpeechWord(val start: Double, val end: Double, val text: String, val keyword: Boolean = false)
internal data class SpeechLine(val start: Double, val end: Double, val text: String, val words: List<TimedSpeechWord> = emptyList(), val speaker: Int? = null)

/** Use complete measured words. Estimated segment cues can be clipped to the visible window. */
internal fun captionWindow(lines: List<SpeechLine>, from: Double, duration: Double,
    allowSegmentClipping: Boolean = false): List<SpeechLine> {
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
            val start = if (allowSegmentClipping) maxOf(line.start, from) else line.start
            val end = if (allowSegmentClipping) minOf(line.end, to) else line.end
            line.takeIf { it.text.isNotBlank() && start >= from && end <= to && end > start }
                ?.copy(start = start - from, end = end - from)
        }
    }
}
internal data class MomentCandidate(val start: Double, val end: Double, val text: String, val score: Int, val title: String = "", val reason: String = "", val postCaption: String = "", val hashtags: String = "", val editAdvice: String = "", val opening: String = "", val closing: String = "", val cutMiddle: Pair<Double, Double>? = null, val hookReorder: Pair<Double, Double>? = null)

/** Local ranking adapted from Klip Multi AI. Boundaries are actual ASR segment times, never fabricated word times. */
internal fun findMoments(lines: List<SpeechLine>, duration: Double, target: Double = 45.0, limit: Int = 5, minSeconds: Int = 0, maxSeconds: Int = 0, minScore: Int = 0, weights: List<Int>? = null, preset: ContentPreset = ContentPreset.AUTO,
    checkCancelled: () -> Unit = {}): List<MomentCandidate> {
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
    val whitespace = Regex("\\s+")
    val wordCounts = valid.map { it.text.trim().split(whitespace).size }
    val hookCounts = valid.map { hook.findAll(it.text).count() }
    val questionEnds = valid.map { it.text.trimEnd().endsWith('?') }
    val presetCounts = valid.map { presetCue?.findAll(it.text)?.count() ?: 0 }
    val openings = valid.map { hook.containsMatchIn(it.text.take(120)) }
    val weightTotal = weights?.take(6)?.sum()?.toDouble() ?: 1.0

    // Re-scan for each of the at most six winners. Keep only the best remaining
    // window in memory while preserving score, chronological tie order and overlap rules.
    data class Window(val first: Int, val last: Int, val end: Double, val score: Int,
        val words: Int, val hooks: Int, val questions: Int, val speakers: Int)

    val chosen = mutableListOf<MomentCandidate>()
    while (chosen.size < limit) {
        var best: Window? = null
        for (i in valid.indices) {
            checkCancelled()
            val start = valid[i].start
            if (chosen.any { start >= it.start && start < it.end }) continue
            val nextStart = chosen.filter { it.start >= start }.minOfOrNull { it.start }
            var words = 0
            var hooks = 0
            var questions = 0
            var specific = 0
            val speakers = if (preset.dialogue) mutableSetOf<Int>() else null
            val opening = openings[i]
            for (j in i until valid.size) {
                val end = minOf(valid[j].end, duration)
                val span = end - start
                if (span > maximum || (nextStart != null && end > nextStart)) break
                words += wordCounts[j]
                hooks += hookCounts[j]
                if (questionEnds[j]) questions++
                valid[j].speaker?.let { speakers?.add(it) }
                specific += presetCounts[j]
                if (span < minimum) continue
                val rawScore = if (weights == null) {
                    (words / span * 14 + hooks * 7 + questions * 5 + (if (opening) 14 else 0) -
                        abs(span - target) / target * 10).toInt()
                } else {
                    val weighted = (if (opening) 95.0 else minOf(70.0, hooks * 20.0)) * weights[0] +
                        (100 - abs(span - target) / target * 100).coerceIn(0.0, 100.0) * weights[1] +
                        (words / span * 18).coerceIn(0.0, 100.0) * weights[2] +
                        minOf(100.0, hooks * 16.0 + 20) * weights[3] +
                        minOf(100.0, questions * 35.0 + 20) * weights[4] +
                        (if (j > i) 75.0 else 40.0) * weights[5]
                    (weighted / weightTotal).toInt().coerceIn(1, 99)
                }
                val speakerCount = speakers?.size ?: 0
                val bonus = (if (speakerCount >= 2) 8 + (if (questions > 0) 4 else 0) else 0) +
                    minOf(8, specific * 2)
                val score = if (weights == null) rawScore + bonus else (rawScore + bonus).coerceAtMost(99)
                if ((weights == null || score >= minScore) && score > (best?.score ?: Int.MIN_VALUE)) {
                    best = Window(i, j, end, score, words, hooks, questions, speakerCount)
                }
            }
        }
        val window = best ?: break
        val start = valid[window.first].start
        val span = window.end - start
        val text = valid.subList(window.first, window.last + 1).joinToString(" ") { it.text }
        val title = text.trim().split(whitespace, limit = 9).take(8).joinToString(" ")
        val reason = "${window.hooks} hook cues · ${window.questions} questions · " +
            "${(window.words / span * 60).toInt()} words/min · ${span.toInt()}s" +
            if (window.speakers >= 2) " · ${window.speakers} speakers" else ""
        chosen += MomentCandidate(start, window.end, text, window.score, title, reason,
            opening = valid[window.first].text.take(240), closing = valid[window.last].text.take(240))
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
