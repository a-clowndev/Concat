// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import java.util.Properties

internal fun BatchOptions.write(p: Properties, key: String) {
    fun put(name: String, value: Any) { p.setProperty("$key.$name", value.toString()) }
    put("export", export); put("captions", captions); put("style", style); put("placement", placement)
    put("title", title); put("watermark", watermark); put("zoom", zoom); put("broll", broll)
    put("progress", progress); put("emoji", emoji); put("fade", fade); put("aspect", aspect)
    put("reframe", reframe); put("resolution", resolution); put("fps", fps); put("quality", quality)
    put("keywordHighlight", keywordHighlight); put("autoEmoji", autoEmoji); put("hookZoom", hookZoom)
    put("autoBroll", autoBroll); put("brollTransition", brollTransition); put("captionLayout", captionLayout); put("stockBroll", stockBroll)
    put("assets", brollPaths.size)
    brollPaths.forEachIndexed { i, path -> put("asset.$i", path) }
}
internal fun readBatchOptions(p: Properties, key: String): BatchOptions {
    fun v(name: String, fallback: String = "") = p.getProperty("$key.$name", fallback)
    fun b(name: String, fallback: Boolean = false) = v(name, fallback.toString()).toBooleanStrict()
    fun n(name: String, fallback: Int = 0) = v(name, fallback.toString()).toInt()
    return BatchOptions(b("export"), b("captions", true), v("style", "concat.highlight"), v("placement", "bottom"),
        b("title"), v("watermark"), b("zoom"), v("broll"), b("progress"), v("emoji"), b("fade"),
        v("aspect", "portrait"), v("reframe", "fit"), n("resolution"), n("fps"), v("quality"),
        b("keywordHighlight", true), b("autoEmoji"), b("hookZoom"),
        List(n("assets").also { require(it in 0..10) }) { v("asset.$it").also { path -> require(path.isNotBlank()) } },
        b("autoBroll"), b("brollTransition"), v("captionLayout", "style"), b("stockBroll"))
}

/** Correct a source word or segment within its original timing bounds. */
internal data class CaptionEditKey(val line: Int, val word: Int) {
    init { require(line >= 0 && word >= -1) }
}
internal data class MomentDraft(val title: String? = null, val corrections: Map<CaptionEditKey, String> = emptyMap()) {
    init { require(title == null || title.length <= 100); require(corrections.size <= 20000 && corrections.values.all { it.length <= 200 }) }
}
internal data class CaptionEditItem(val key: CaptionEditKey, val start: Double, val end: Double, val text: String)
internal fun captionEditItems(lines: List<SpeechLine>, from: Double, to: Double, draft: MomentDraft?): List<CaptionEditItem> =
    lines.flatMapIndexed { i, line ->
        if (line.words.isEmpty()) {
            val key = CaptionEditKey(i, -1)
            if (line.start >= from && line.end <= to && line.end > line.start)
                listOf(CaptionEditItem(key, line.start, line.end, draft?.corrections?.get(key) ?: line.text)) else emptyList()
        } else line.words.mapIndexedNotNull { j, word ->
            val key = CaptionEditKey(i, j)
            if (word.start >= from && word.end <= to && word.end > word.start)
                CaptionEditItem(key, word.start, word.end, draft?.corrections?.get(key) ?: word.text) else null
        }
    }

/** Explicit user edits may split a word. Sub-word timing is estimated inside its
 * measured interval, never extended or confused with provider timestamps. */
internal fun splitCorrectedWord(word: TimedSpeechWord, replacement: String): List<TimedSpeechWord> {
    val parts = replacement.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if (parts.isEmpty()) return emptyList()
    if (parts.size == 1) return listOf(word.copy(text = parts.single()))
    val total = parts.sumOf { it.length + 1 }.toDouble()
    var position = word.start
    return parts.mapIndexed { index, text ->
        val end = if (index == parts.lastIndex) word.end else
            position + (word.end - word.start) * (text.length + 1) / total
        word.copy(start = position, end = end, text = text).also { position = end }
    }
}
internal fun correctedLines(lines: List<SpeechLine>, draft: MomentDraft?): List<SpeechLine> {
    if (draft == null || draft.corrections.isEmpty()) return lines
    return lines.mapIndexedNotNull { i, line ->
        if (line.words.isEmpty()) {
            val text = draft.corrections[CaptionEditKey(i, -1)] ?: line.text
            line.copy(text = text).takeIf { text.isNotBlank() }
        } else {
            val words = line.words.flatMapIndexed { j, word ->
                val text = draft.corrections[CaptionEditKey(i, j)] ?: return@flatMapIndexed listOf(word)
                splitCorrectedWord(word, text)
            }
            if (words.isEmpty()) null else SpeechLine(words.first().start, words.last().end, words.joinToString(" ") { it.text }, words)
        }
    }
}

internal fun outputFingerprint(options: BatchOptions, candidate: MomentCandidate, draft: MomentDraft?): String {
    val parts = listOf(options.fingerprint(), candidate.title, draft?.title.orEmpty()) +
        draft?.corrections.orEmpty().entries.sortedWith(compareBy({ it.key.line }, { it.key.word })).flatMap {
            listOf(it.key.line.toString(), it.key.word.toString(), it.value)
        }
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest(parts.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
