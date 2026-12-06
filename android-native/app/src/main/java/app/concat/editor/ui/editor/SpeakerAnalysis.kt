// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import kotlin.math.sqrt

/** Measured on the actual device, excluding cached transcripts and model downloads.
 * PSS is the entire app's sampled memory, not an isolated model allocation. */
internal data class SpeechRunMetrics(val model: String, val elapsedMs: Long, val peakPssKb: Long, val thermal: Int) {
    init { require(model.length <= 80 && elapsedMs > 0 && peakPssKb >= 0 && thermal in -1..6) }
    fun rtf(duration: Double) = elapsedMs/1000.0/duration
}

/** Speaker IDs belong to this source only; null/0 means ambiguous or unavailable. */
internal data class SpeakerSpan(val start: Double, val end: Double, val speaker: Int) {
    init { require(start.isFinite() && end.isFinite() && start >= 0 && end > start && speaker in 0..32) }
}

internal enum class ContentPreset(val label: String, val guidance: String) {
    AUTO("Auto / general", ""),
    PODCAST("Podcast", "Prefer self-contained exchanges, compelling questions with answers, and distinct perspectives."),
    INTERVIEW("Interview", "Prefer a revealing question and a complete answer; avoid cutting away the context."),
    TALKING_HEAD("Talking head", "Prefer clear claims, stories and complete explanations."),
    GAMING("Gaming", "Prefer spoken reactions and decisive commentary; do not invent gameplay events from transcript alone."),
    TUTORIAL("Tutorial", "Prefer complete actionable steps and explanations; preserve prerequisites."),
    EDUCATIONAL("Educational", "Prefer a standalone fact or explanation with its supporting reasoning."),
    CUSTOM("Custom", "")
}
internal val ContentPreset.dialogue get() = this in setOf(ContentPreset.PODCAST, ContentPreset.INTERVIEW)

/** Cheap transcript-only recommendation, never claims to classify unseen video. */
internal fun recommendContentPreset(lines: List<SpeechLine>): ContentPreset {
    val speakers = lines.mapNotNull { it.speaker }.distinct()
    if (speakers.size >= 2 && lines.count { it.text.trimEnd().endsWith('?') } >= 2)
        return ContentPreset.PODCAST
    val text = lines.take(250).joinToString(" ") { it.text }.lowercase()
    val choices = mapOf(
        ContentPreset.TUTORIAL to listOf("langkah","selanjutnya","klik","install","step","click"),
        ContentPreset.EDUCATIONAL to listOf("fakta","penelitian","contoh","karena","research","example"),
        ContentPreset.GAMING to listOf("clutch","spawn","respawn","kill","ranked","checkpoint"),
        ContentPreset.TALKING_HEAD to listOf("pengalaman","cerita","menurut saya","story","experience"))
    val scores = choices.map { (preset,words) -> preset to words.sumOf { word ->
        Regex("\\b"+Regex.escape(word)+"\\b").findAll(text).count().coerceAtMost(3)
    } }.sortedByDescending { it.second }
    return scores.first().first.takeIf { scores[0].second >= 4 && scores[0].second >= scores[1].second+2 }
        ?: ContentPreset.AUTO
}

/** Stable anonymous IDs across inference windows via actual speaker embeddings.
 * Never merge ambiguous candidates. A missing or marginal embedding is unknown, not a guess. */
internal class SpeakerIdentity(private val maxSpeakers: Int = 16) {
    private val prototypes = mutableListOf<FloatArray>()
    init { require(maxSpeakers in 1..32) }
    fun assign(embedding: FloatArray?, used: Set<Int>): Int? {
        if (embedding == null || embedding.isEmpty() || embedding.any { !it.isFinite() }) return null
        val norm = sqrt(embedding.sumOf { it.toDouble()*it })
        if (norm <= 1e-9) return null
        val normalized = FloatArray(embedding.size) { (embedding[it]/norm).toFloat() }
        if (prototypes.any { it.size != normalized.size }) return null
        val scores = prototypes.mapIndexed { i,p -> (i+1) to p.indices.sumOf { p[it].toDouble()*normalized[it] } }
            .sortedByDescending { it.second }
        val best = scores.firstOrNull()
        if (best != null && best.second >= .65 && best.first !in used &&
            (scores.size == 1 || best.second - scores[1].second >= .10)) {
            return best.first
        }
        if (best != null && best.second >= .45) return null
        if (prototypes.size >= maxSpeakers) return null
        prototypes += normalized
        return prototypes.size
    }
}

/** Attribution requires a dominant, non-overlapping speaker for most of a real timed unit. */
internal fun speakerFor(start: Double, end: Double, spans: List<SpeakerSpan>): Int? {
    if (!start.isFinite() || !end.isFinite() || end <= start) return null
    val scores = spans.asSequence().filter { it.end > start && it.start < end }.groupBy { it.speaker }
        .map { (id, parts) ->
            var cursor = start
            var covered = 0.0
            for (part in parts.sortedBy { it.start }) {
                val a = maxOf(start, cursor, part.start)
                val b = minOf(end, part.end)
                if (b > a) { covered += b-a; cursor = b }
            }
            id to covered
        }.sortedByDescending { it.second }
    val best = scores.firstOrNull() ?: return null
    return best.first.takeIf { it != 0 && best.second >= (end-start)*.65 &&
        (scores.size == 1 || scores[1].second <= (end-start)*.20) }
}

/** Preserve timestamps and text; split clearly timed words only at verified speaker changes. */
internal fun attributeSpeakers(lines: List<SpeechLine>, spans: List<SpeakerSpan>): List<SpeechLine> {
    val sorted = spans.sortedBy { it.start }
    var from = 0
    return lines.flatMap { line ->
        // Keep nearby overlap candidates; never assume the preceding segment's ID.
        while (from < sorted.size && sorted[from].end <= line.start) from++
        val relevant = sorted.asSequence().drop(from).takeWhile { it.start < line.end }.toList()
        val words = line.words
        if (words.isEmpty() || words.joinToString(" ") { it.text.trim() }.replace(Regex("\\s+")," ").trim() !=
            line.text.replace(Regex("\\s+")," ").trim() ||
            words.any { it.end <= it.start || !it.start.isFinite() || !it.end.isFinite() } ||
            words.zipWithNext().any { (a,b) -> a.end > b.start } ||
            words.first().start < line.start || words.last().end > line.end) {
            listOf(line.copy(speaker = speakerFor(line.start,line.end,relevant)))
        } else {
            val groups = mutableListOf<Pair<Int?, MutableList<TimedSpeechWord>>>()
            for (word in words) {
                val speaker = speakerFor(word.start,word.end,relevant)
                if (groups.isEmpty() || groups.last().first != speaker) groups += speaker to mutableListOf(word)
                else groups.last().second += word
            }
            if (groups.size <= 1) listOf(line.copy(speaker = groups.firstOrNull()?.first))
            else groups.map { (speaker, group) ->
                SpeechLine(group.first().start,group.last().end,group.joinToString(" ") { it.text.trim() },group,speaker)
            }
        }
    }.let { attributed ->
        // Existing ASR segments can overlap; never make downstream order invalid.
        if (attributed.zipWithNext().any { (a,b) -> b.start < a.start || b.end < a.end })
            lines.map { it.copy(speaker = speakerFor(it.start,it.end,sorted)) }
        else attributed
    }
}
internal fun SpeechLine.withSpeakerLabel(): String = speaker?.let { "Speaker $it: $text" } ?: text
