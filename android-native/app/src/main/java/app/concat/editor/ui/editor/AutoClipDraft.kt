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
    put("background", background); put("backgroundColor", backgroundColor); put("sourceVolume", sourceVolume)
    nativeTemplate?.let { template ->
        put("nativeTemplate.path", template.path); put("nativeTemplate.name", template.name)
        put("nativeTemplate.digest", template.digest); put("nativeTemplate.slots", template.slots.size)
        template.slots.forEachIndexed { i, slot ->
            put("nativeTemplate.slot.$i.id", slot.id); put("nativeTemplate.slot.$i.name", slot.name)
            put("nativeTemplate.slot.$i.kind", slot.kind); put("nativeTemplate.slot.$i.seconds", slot.seconds)
            put("nativeTemplate.slot.$i.role", slot.role); put("nativeTemplate.slot.$i.asset", slot.asset)
            put("nativeTemplate.slot.$i.offset", slot.offset)
        }
    }
    podcast?.let { put("podcast.exists", true); put("podcast.camera", it.cameraPath); put("podcast.offset", it.offset) }
    put("contentPreset", contentPreset.name); put("localSpeakers", localSpeakers)
    put("maxSpeakers", maxSpeakers); put("speakerCaptions", speakerCaptions)
    put("assets", brollPaths.size)
    brollPaths.forEachIndexed { i, path -> put("asset.$i", path) }
}
internal fun readBatchOptions(p: Properties, key: String): BatchOptions {
    fun v(name: String, fallback: String = "") = p.getProperty("$key.$name", fallback)
    fun b(name: String, fallback: Boolean = false) = v(name, fallback.toString()).toBooleanStrict()
    fun n(name: String, fallback: Int = 0) = v(name, fallback.toString()).toInt()
    val template = v("nativeTemplate.path").takeIf { it.isNotBlank() }?.let { path ->
        NativeTemplatePlan(path, v("nativeTemplate.name"), v("nativeTemplate.digest"),
            List(n("nativeTemplate.slots").also { require(it in 1..20) }) { i ->
                val k = "nativeTemplate.slot.$i"
                NativeSlotBinding(v("$k.id"), v("$k.name"), v("$k.kind"), v("$k.seconds").toDouble(),
                    v("$k.role"), v("$k.asset"), v("$k.offset", "0").toDouble())
            })
    }
    val podcast = if (b("podcast.exists")) PodcastSplit(v("podcast.camera"), v("podcast.offset", "0").toDouble()) else null
    return BatchOptions(b("export"), b("captions", true), v("style", "concat.highlight"), v("placement", "bottom"),
        b("title"), v("watermark"), b("zoom"), v("broll"), b("progress"), v("emoji"), b("fade"),
        v("aspect", "portrait"), v("reframe", "fit"), n("resolution"), n("fps"), v("quality"),
        b("keywordHighlight", true), b("autoEmoji"), b("hookZoom"),
        List(n("assets").also { require(it in 0..10) }) { v("asset.$it").also { path -> require(path.isNotBlank()) } },
        b("autoBroll"), b("brollTransition"), v("captionLayout", "style"), b("stockBroll"),
        v("background", "none"), v("backgroundColor", "#101114"), n("sourceVolume", 100), template, podcast,
        ContentPreset.valueOf(v("contentPreset", "AUTO")), b("localSpeakers"), n("maxSpeakers", 16), b("speakerCaptions"))
}

/** Correct a source word or segment within its original timing bounds. */
internal data class CaptionEditKey(val line: Int, val word: Int) {
    init { require(line >= 0 && word >= -1) }
}
internal data class MomentDraft(val title: String? = null, val corrections: Map<CaptionEditKey, String> = emptyMap(), val renderOverride: BatchOptions? = null, val editChoice: String = "none") {
    init { require(editChoice in setOf("none", "cut", "hook")); require(title == null || title.length <= 100); require(corrections.size <= 20000 && corrections.values.all { it.length <= 200 }) }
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
            if (words.isEmpty()) null else SpeechLine(words.first().start, words.last().end, words.joinToString(" ") { it.text }, words, line.speaker)
        }
    }
}

internal fun outputFingerprint(options: BatchOptions, candidate: MomentCandidate, draft: MomentDraft?): String {
    val parts = listOf(options.fingerprint(), candidate.title, draft?.title.orEmpty()) +
        draft?.corrections.orEmpty().entries.sortedWith(compareBy({ it.key.line }, { it.key.word })).flatMap {
            listOf(it.key.line.toString(), it.key.word.toString(), it.value)
        }
    val fingerprintParts = if (draft?.editChoice == null || draft.editChoice == "none") parts else parts + listOf(draft.editChoice, candidate.cutMiddle.toString(), candidate.hookReorder.toString())
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest(fingerprintParts.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** New analyses start with only the original footage. Every decoration is opt-in. */
internal fun plainClipOptions() = BatchOptions(export = false, captions = false, style = "concat.highlight",
    placement = "bottom", title = false, watermark = "", zoom = false, aspect = "source",
    resolution = 1080, quality = "Recommended")

/** Source-relative review bounds converted to absolute media milliseconds, without a timeline. */
internal fun reviewPlaybackBounds(source: AutoClipSource, moment: MomentCandidate, trim: MomentTrim?): Pair<Int, Int> {
    val range = moment.withTrim(trim, source.length)
    val from = kotlin.math.ceil((source.offset + range.start) * 1000).toLong()
    val end = kotlin.math.floor((source.offset + range.end) * 1000).toLong()
    require(from >= 0 && end > from && end <= Int.MAX_VALUE) { "Moment cannot be previewed." }
    return from.toInt() to end.toInt()
}

/** Proposed edits are opt-in, and must remain valid for the current source trim. */
internal fun editorialChoices(moment: MomentCandidate, trim: MomentTrim?, fixedLayout: Boolean,
    source: AutoClipSource? = null, fps: Double? = null): Set<String> {
    val from = trim?.start ?: moment.start
    val to = trim?.end ?: moment.end
    return buildSet {
        add("none")
        if (!fixedLayout) {
            fun frameValid(choice: String): Boolean {
                if (source == null) return true // Legacy callers without output frame information.
                if (fps == null) return false // Wait for the actual output frame grid.
                return runCatching {
                    val range = planMomentAppend(source, fps, 0.0, listOf(moment),
                        trim?.let { mapOf(moment.id to it) }.orEmpty()).single()
                    editorialSlices(range, source.offset, fps, moment, choice)
                }.isSuccess
            }
            if (moment.cutMiddle?.let { it.first > from && it.second < to } == true && frameValid("cut")) add("cut")
            if (moment.hookReorder?.let { it.first > from && it.second <= to } == true && frameValid("hook")) add("hook")
        }
    }
}

/** Apply styling to chosen moments without erasing their title, corrections or own edit choices. */
internal fun quickEditDrafts(drafts: Map<MomentId, MomentDraft>, selected: Set<MomentId>, moment: MomentId,
    options: BatchOptions, all: Boolean, editChoice: String): Map<MomentId, MomentDraft> {
    val ids = if (all) selected + moment else setOf(moment)
    return drafts + ids.associateWith { id ->
        val old = drafts[id] ?: MomentDraft()
        old.copy(renderOverride = options.forTemplate(), editChoice = if (id == moment) editChoice else old.editChoice)
    }
}

/** Per-clip Quick Edit overrides only visual/audio styling. Export settings,
 * asset references and stock consent remain batch-owned. */
internal fun BatchOptions.withQuickStyle(styleOptions: BatchOptions?): BatchOptions = styleOptions?.let {
    copy(captions = it.captions, style = it.style, placement = it.placement, title = it.title,
        watermark = it.watermark, zoom = it.zoom, progress = it.progress, emoji = it.emoji,
        fade = it.fade, reframe = it.reframe, keywordHighlight = it.keywordHighlight,
        autoEmoji = it.autoEmoji, hookZoom = it.hookZoom, captionLayout = it.captionLayout,
        background = it.background, backgroundColor = it.backgroundColor, sourceVolume = it.sourceVolume)
} ?: this

/** Reusable render recipes are data, not a second timeline or renderer.
 * No file path, key, or opt-in network consent is persisted in a recipe. */
internal fun BatchOptions.forTemplate(): BatchOptions = copy(broll = "", brollPaths = emptyList(), stockBroll = false,
    nativeTemplate = nativeTemplate?.withoutAssets(), podcast = podcast?.copy(cameraPath = ""))
internal fun BatchOptions.applyTemplate(template: BatchOptions): BatchOptions =
    template.copy(broll = broll, brollPaths = brollPaths, stockBroll = stockBroll, export = export,
        contentPreset = contentPreset, localSpeakers = localSpeakers, maxSpeakers = maxSpeakers,
        speakerCaptions = speakerCaptions,
        nativeTemplate = template.nativeTemplate?.let { incoming ->
            incoming.copy(slots = incoming.slots.map { slot ->
                if (slot.asset.isNotBlank()) slot else slot.copy(asset = nativeTemplate?.takeIf { it.digest == incoming.digest }
                    ?.slots?.firstOrNull { it.id == slot.id && it.role == slot.role }?.asset.orEmpty())
            })
        },
        podcast = template.podcast?.let { incoming -> if (incoming.cameraPath.isNotBlank()) incoming else incoming.copy(cameraPath = podcast?.cameraPath.orEmpty()) })



/** All ranges are absolute source times, snapped to the same frame grid as the
 * original window. Explicitly reject edits made invalid by later trimming. */
internal fun editorialSlices(range: PlannedMoment, sourceOffset: Double, fps: Double,
    candidate: MomentCandidate, choice: String): List<Pair<Double, Double>> {
    if (choice == "none") return listOf(range.sourceStart to range.duration)
    val suggestion = when (choice) { "cut" -> candidate.cutMiddle; "hook" -> candidate.hookReorder; else -> null }
        ?: error("This editorial suggestion is no longer available. Reset Quick Edit.")
    val start = range.sourceStart
    val end = start + range.duration
    val a = kotlin.math.round((suggestion.first + sourceOffset) * fps) / fps
    val b = kotlin.math.round((suggestion.second + sourceOffset) * fps) / fps
    require(a >= start + 0.99 / fps && b >= a + 0.99 / fps && b <= end + 0.001) {
        "The suggested edit is outside this trim. Adjust trim or clear the suggestion."
    }
    if (choice == "cut") require(b <= end - 0.99 / fps) { "The middle cut must leave footage on both sides." }
    val segments = if (choice == "cut") listOf(start to a, b to end) else listOf(a to b, start to a, b to end)
    return segments.filter { it.second - it.first >= 0.99 / fps }.map { it.first to (it.second - it.first) }
}

internal fun editorialCaptionWindow(lines: List<SpeechLine>, slices: List<Pair<Double, Double>>, offset: Double): List<SpeechLine> {
    var cursor = 0.0
    return slices.flatMap { (start, length) ->
        captionWindow(lines, (start - offset).coerceAtLeast(0.0), length).map { line ->
            line.copy(start = line.start + cursor, end = line.end + cursor,
                words = line.words.map { it.copy(start = it.start + cursor, end = it.end + cursor) })
        }.also { cursor += length }
    }
}

/** Native library layout and source bindings, not a parallel renderer.
 * The primary slot supplies original speech. Other moment/camera video slots
 * are muted copies; asset slots retain the creator's own sound settings. */
internal data class NativeSlotBinding(
    val id: String, val name: String, val kind: String, val seconds: Double,
    val role: String = "asset", val asset: String = "", val offset: Double = 0.0,
) {
    init {
        require(id.isNotBlank() && id.length <= 160 && name.length <= 240)
        require(kind in setOf("video", "image", "audio") && seconds.isFinite() && seconds >= 0)
        require(role in setOf("primary", "moment", "asset", "camera") && (role == "asset" || kind == "video"))
        require(asset.length <= 4096 && offset.isFinite() && offset in -86400.0..86400.0)
    }
    val ready get() = role in setOf("primary", "moment") || asset.isNotBlank()
}

internal data class NativeTemplatePlan(val path: String, val name: String, val digest: String, val slots: List<NativeSlotBinding>) {
    init {
        require(path.isNotBlank() && path.length <= 4096 && name.length <= 240 && digest.matches(Regex("[a-f0-9]{64}")))
        require(slots.size in 1..20 && slots.map { it.id }.distinct().size == slots.size)
        require(slots.count { it.role == "primary" } == 1)
    }
    val ready get() = slots.all { it.ready }
    val assets get() = slots.mapNotNull { it.asset.takeIf { path -> path.isNotBlank() && it.role in setOf("asset", "camera") } }.distinct()
    fun withoutAssets() = copy(slots = slots.map { it.copy(asset = "") })
    fun fingerprint(): String = layoutHash(listOf(path, name, digest) + slots.flatMap { listOf(it.id, it.kind, it.role, it.asset, it.offset.toString(), it.seconds.toString()) })
}

internal data class PodcastSplit(val cameraPath: String = "", val offset: Double = 0.0) {
    init { require(cameraPath.length <= 4096 && offset.isFinite() && offset in -86400.0..86400.0) }
    val ready get() = cameraPath.isNotBlank()
    fun fingerprint() = layoutHash(listOf(cameraPath, offset.toString()))
}

internal fun layoutHash(parts: List<String>): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(parts.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

/** Map a native slot's timeline placement onto an explicit source window.
 * Fixed templates can use a shorter prefix; never read outside the selected
 * moment or outside a synchronized camera file. Intro/outro stay in the template. */
internal fun templateSourceStart(momentStart: Double, momentDuration: Double, timelineStart: Double,
    primaryStart: Double, clipDuration: Double, offset: Double, fileDuration: Double, fps: Double): Double {
    require(listOf(momentStart, momentDuration, timelineStart, primaryStart, clipDuration, offset, fileDuration, fps).all { it.isFinite() })
    require(momentStart >= 0 && momentDuration > 0 && clipDuration > 0 && fps > 0)
    val relative = timelineStart - primaryStart
    val tolerance = 0.001
    require(relative >= -tolerance && relative + clipDuration <= momentDuration + tolerance) {
        "The selected moment is too short for the fixed native template. Extend its trim or choose a shorter template."
    }
    val start = momentStart + relative + offset
    require(start >= -tolerance && start + clipDuration <= fileDuration + tolerance) {
        "The synced video does not cover the selected template range. Check the camera timing or choose another file."
    }
    return start.coerceAtLeast(0.0)
}

/** Fit both independent cameras inside their own half of the native canvas. */
internal fun stackedCameraScale(width: Int, height: Int, canvasWidth: Int, canvasHeight: Int): Double {
    require(minOf(width, height, canvasWidth, canvasHeight) > 0)
    val fullFit = minOf(canvasWidth.toDouble() / width, canvasHeight.toDouble() / height)
    val halfFit = minOf(canvasWidth.toDouble() / width, canvasHeight / 2.0 / height)
    return halfFit / fullFit
}
