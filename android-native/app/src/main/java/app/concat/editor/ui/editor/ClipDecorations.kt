// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

/** Conservative bilingual cues, based exclusively on real ASR word/segment times. */
private val cueGroups = listOf(
    Triple("💡", "idea", Regex("\\b(ide|tips|solusi|idea|solution|advice|learn|belajar)\\b", RegexOption.IGNORE_CASE)),
    Triple("⚠", "warning", Regex("\\b(jangan|bahaya|risiko|salah|warning|danger|mistake|risk)\\b", RegexOption.IGNORE_CASE)),
    Triple("★", "success", Regex("\\b(sukses|berhasil|menang|success|win|achievement|juara)\\b", RegexOption.IGNORE_CASE)),
    Triple("?", "question", Regex("\\b(kenapa|mengapa|bagaimana|gimana|why|how|what|rahasia|secret)\\b", RegexOption.IGNORE_CASE)),
    Triple("💰", "money", Regex("\\b(uang|harga|bisnis|gratis|money|business|price|free|investasi)\\b", RegexOption.IGNORE_CASE)),
    Triple("⚡", "energy", Regex("\\b(cepat|energi|power|fast|energy|penting|important|wajib|harus|ternyata)\\b", RegexOption.IGNORE_CASE)),
)
internal fun isClipKeyword(text: String) = cueGroups.any { it.third.containsMatchIn(text) }
internal data class ClipCue(val at: Double, val end: Double, val emoji: String, val keyword: String)
internal fun clipCues(lines: List<SpeechLine>, duration: Double): List<ClipCue> {
    val candidates = lines.flatMap { line ->
        if (line.words.isEmpty()) listOf(TimedSpeechWord(line.start, line.end, line.text)) else line.words
    }.sortedBy { it.start }
    val result = mutableListOf<ClipCue>()
    for (word in candidates) {
        val group = cueGroups.firstOrNull { it.third.containsMatchIn(word.text) } ?: continue
        if (word.start < 0 || word.end > duration || word.end <= word.start ||
            (result.lastOrNull()?.let { word.start - it.at < 3.0 } == true)) continue
        val end = minOf(duration, word.start + 1.5)
        if (end - word.start >= 0.25) result += ClipCue(word.start, end, group.first, group.second)
        if (result.size >= 10) break
    }
    return result
}
// Names and approved stock tags are useful even for domain-specific dialogue.
private val commonWords = setOf("yang", "dan", "ini", "itu", "dengan", "untuk", "dari", "kita", "saya", "kamu", "juga",
    "akan", "tidak", "bisa", "karena", "the", "this", "that", "from", "with", "your", "have", "what", "there", "about")
private fun meaningfulTokens(text: String): Set<String> = Regex("[\\p{L}\\p{N}]{3,}")
    .findAll(text.lowercase()).map { it.value }.filter { it !in commonWords && it.any(Char::isLetter) }.toSet()

internal fun suggestedStockQueries(lines: List<SpeechLine>): List<String> {
    return lines.flatMap { meaningfulTokens(it.text) }.groupingBy { it }.eachCount().entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key.length }.thenBy { it.key })
        .take(5).map { it.key }
}

internal data class BrollSlot(val at: Double, val duration: Double, val asset: String)
internal fun planBroll(assets: List<String>, duration: Double, cues: List<ClipCue>, automatic: Boolean, offset: Int, speech: List<SpeechLine> = emptyList(), labels: Map<String, String> = emptyMap()): List<BrollSlot> {
    if (assets.isEmpty() || duration < 2.0) return emptyList()
    val assetTokens = assets.associateWith { meaningfulTokens(it.substringAfterLast('/') + " " + labels[it].orEmpty()) }
    val matching = speech.filter { line -> assetTokens.values.any { tokens -> tokens.intersect(meaningfulTokens(line.text)).isNotEmpty() } }
    val starts = if (automatic) (cues.map { it.at } + matching.map { it.start } + generateSequence(duration * .25) { it + 7.0 }.take(8).toList()).sorted()
        else listOf(duration * .25)
    val result = mutableListOf<BrollSlot>()
    for (start in starts) {
        if (start < 0.5 || start + 1.0 > duration ||
            result.lastOrNull()?.let { start < it.at + it.duration + 2.0 } == true) continue
        val keyword = cues.firstOrNull { kotlin.math.abs(it.at - start) < .05 }?.keyword
        val spoken = meaningfulTokens(speech.filter { it.start < start + 2.5 && it.end > start - 1 }.joinToString(" ") { it.text } + " " + keyword.orEmpty())
        val ranked = assets.map { it to assetTokens.getValue(it).intersect(spoken).size }.maxByOrNull { it.second }
        val asset = ranked?.takeIf { it.second > 0 }?.first ?: assets[(offset + result.size) % assets.size]
        result += BrollSlot(start, minOf(2.5, duration - start), asset)
        if (result.size >= 8) break
    }
    return result
}
internal fun hookZoomAt(seconds: Double, duration: Double, cues: List<ClipCue>, gentle: Boolean, hooks: Boolean): Double {
    val base = if (gentle) 1.0 + .08 * (seconds / duration).coerceIn(0.0, 1.0) else 1.0
    if (!hooks) return base
    val pulse = (listOf(0.0) + cues.map { it.at }).maxOf { at ->
        val delta = seconds - at
        when { delta < 0 -> 0.0; delta < .25 -> delta / .25; delta < .8 -> 1.0; delta < 1.4 -> (1.4 - delta) / .6; else -> 0.0 }
    }
    return base * (1 + .10 * pulse)
}
