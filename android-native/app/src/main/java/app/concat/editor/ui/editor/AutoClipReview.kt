// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil

internal data class AutoClipSource(
    val timeline: String, val clip: String, val media: String, val track: String,
    val offset: Double, val length: Double, val path: String, val total: Double,
) {
    init {
        require(listOf(timeline, clip, media, track, path).all { it.isNotBlank() })
        require(offset.isFinite() && length.isFinite() && total.isFinite() &&
            offset >= 0 && length > 0 && offset + length <= total + 0.001)
    }
    companion object
}

/** Identity is the original source window, not its mutable score or draft trim. */
internal data class MomentId(val start: Double, val end: Double) {
    init { require(start.isFinite() && end.isFinite() && start >= 0 && end > start) }
}
internal val MomentCandidate.id get() = MomentId(start, end)

internal data class MomentTrim(val start: Double, val end: Double) {
    init { require(start.isFinite() && end.isFinite() && start >= 0 && end >= start) }
    fun inside(id: MomentId) = start >= id.start && end <= id.end && end > start
    fun inSource(length: Double) = start >= 0 && end <= length + 0.000001 && end > start
}
internal fun MomentCandidate.withTrim(trim: MomentTrim?, sourceLength: Double? = null): MomentCandidate {
    if (trim == null) return this
    require(if (sourceLength == null) trim.inside(id) else trim.inSource(sourceLength)) { "Trim must stay inside the source." }
    return copy(start = trim.start, end = trim.end)
}

/** The write-ahead plan uses real, frame-aligned source and timeline ranges. */
internal data class PlannedMoment(
    val id: MomentId, val sourceStart: Double, val duration: Double, val timelineStart: Double,
) {
    init {
        require(sourceStart.isFinite() && duration.isFinite() && timelineStart.isFinite() &&
            sourceStart >= 0 && duration > 0 && timelineStart >= 0)
    }
}
internal data class ReviewClip(
    val id: String, val media: String, val track: String,
    val sourceStart: Double, val duration: Double, val timelineStart: Double,
)

internal fun planMomentAppend(
    source: AutoClipSource, fps: Double, timelineEnd: Double,
    chosen: List<MomentCandidate>, trims: Map<MomentId, MomentTrim>,
): List<PlannedMoment> {
    require(timelineEnd.isFinite() && timelineEnd >= 0 && fps.isFinite() && fps > 0)
    require(chosen.map { it.id }.distinct().size == chosen.size)
    val ordered = chosen.map { it to it.withTrim(trims[it.id], source.length) }.sortedBy { it.second.start }
    val ranges = momentSourceRanges(source.offset, source.length, source.total, fps, ordered.map { it.second })
    var at = ceil(timelineEnd * fps - 1e-7) / fps
    return ordered.zip(ranges).map { (moment, range) ->
        PlannedMoment(moment.first.id, range.first, range.second, at).also { at += range.second }
    }
}

/** Each separate project starts at zero and has an independent source window. */
internal fun planSeparateMoment(source: AutoClipSource, fps: Double, moment: MomentCandidate, trim: MomentTrim?): PlannedMoment {
    val adjusted = moment.withTrim(trim, source.length)
    val range = momentSourceRanges(source.offset, source.length, source.total, fps, listOf(adjusted)).single()
    return PlannedMoment(moment.id, range.first, range.second, 0.0)
}

/** The last visible frame is strictly before the exclusive end of the trim. */
internal fun momentPreviewRange(
    source: AutoClipSource, moment: MomentCandidate, trim: MomentTrim?, fps: Double, clipStart: Double,
): Pair<Double, Double> {
    require(clipStart.isFinite() && clipStart >= 0)
    val (from, length) = momentSourceRanges(source.offset, source.length, source.total, fps,
        listOf(moment.withTrim(trim, source.length))).single()
    val start = clipStart + from - source.offset
    return start to (start + length - 1.0 / fps).coerceAtLeast(start)
}

internal sealed interface AppendRecovery {
    data object NotApplied : AppendRecovery
    data class Applied(val receipts: Map<MomentId, String>) : AppendRecovery
    data object Ambiguous : AppendRecovery
}

/** The native command is atomic. A partial or ambiguous match must never be retried blindly. */
internal fun recoverMomentAppend(source: AutoClipSource, pending: List<PlannedMoment>, clips: List<ReviewClip>): AppendRecovery {
    require(pending.isNotEmpty())
    fun same(a: Double, b: Double) = abs(a - b) <= 0.001
    val matches = pending.map { p ->
        clips.filter { c -> c.id != source.clip && c.media == source.media && c.track == source.track &&
            same(c.sourceStart, p.sourceStart) && same(c.duration, p.duration) && same(c.timelineStart, p.timelineStart) }
    }
    if (matches.all { it.isEmpty() }) return AppendRecovery.NotApplied
    if (matches.any { it.size != 1 } || matches.map { it.single().id }.distinct().size != pending.size)
        return AppendRecovery.Ambiguous
    return AppendRecovery.Applied(pending.zip(matches).associate { (p, c) -> p.id to c.single().id })
}

internal data class MomentOutput(
    val id: MomentId, val sourceStart: Double, val duration: Double, val project: String,
    val published: String = "",
    val config: String = "",
    val note: String = "",
    val publishedRevision: String = "",
    val publishedSettings: String = "",
)

internal data class BatchOptions(
    val export: Boolean, val captions: Boolean, val style: String, val placement: String,
    val title: Boolean, val watermark: String, val zoom: Boolean, val broll: String = "",
    val progress: Boolean = false, val emoji: String = "", val fade: Boolean = false,
    val aspect: String = "portrait", val reframe: String = "fit", val resolution: Int = 0,
    val fps: Int = 0, val quality: String = "", val keywordHighlight: Boolean = true,
    val autoEmoji: Boolean = false, val hookZoom: Boolean = false,
    val brollPaths: List<String> = emptyList(), val autoBroll: Boolean = false,
    val brollTransition: Boolean = false, val captionLayout: String = "style",
    val stockBroll: Boolean = false,
    val background: String = "none",
    val backgroundColor: String = "#101114",
    val sourceVolume: Int = 100,
    val nativeTemplate: NativeTemplatePlan? = null,
    val podcast: PodcastSplit? = null,
    val contentPreset: ContentPreset = ContentPreset.AUTO,
    val localSpeakers: Boolean = false,
    val maxSpeakers: Int = 16,
    val speakerCaptions: Boolean = false,
) {
    init {
        require(aspect in setOf("source", "portrait", "landscape", "square"))
        require(reframe in setOf("fit", "cover", "face", "dominant"))
        require(resolution in setOf(0, 480, 720, 1080, 1440, 2160) && fps in setOf(0, 24, 25, 30, 50, 60))
        require(quality in setOf("", "Smaller", "Recommended", "Higher") && brollPaths.size <= 10)
        require(captionLayout in setOf("style", "short", "twoLines", "oneWord"))
        require(background in setOf("none", "blur", "color") && backgroundColor.matches(Regex("#[0-9A-Fa-f]{6}")))
        require(sourceVolume in 0..100)
        require(nativeTemplate == null || podcast == null)
        require(maxSpeakers in 1..32)
    }
    val assets: List<String> get() = (listOf(broll).filter { it.isNotBlank() } + brollPaths).distinct()
    val managedAssets: List<String> get() = (assets + nativeTemplate?.assets.orEmpty() + listOfNotNull(podcast?.cameraPath).filter { it.isNotBlank() }).distinct()
    val layoutReady: Boolean get() = (nativeTemplate?.ready ?: true) && (podcast?.ready ?: true)


    fun fingerprint(): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(listOf(captions, style, placement, title, watermark, zoom, broll, progress, emoji, fade,
            aspect, reframe, resolution, fps, quality, keywordHighlight, autoEmoji, hookZoom,
            brollPaths.joinToString("\u0001"), autoBroll, brollTransition, captionLayout)
            .let { if (stockBroll) it + "stock-broll-v1" else it }
            .let { if (background != "none" || sourceVolume != 100) it + listOf("quick-style-v1", background, backgroundColor, sourceVolume) else it }
            .let { if (nativeTemplate == null && podcast == null) it else it + listOf("native-layout-v1", nativeTemplate?.fingerprint().orEmpty(), podcast?.fingerprint().orEmpty()) }
            .let { if (speakerCaptions) it + "speaker-labels-v1" else it }
            .joinToString("\u0000").toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

internal data class PendingBatch(val ids: List<MomentId>, val options: BatchOptions,
    val completed: Set<MomentId> = emptySet(), val failures: Map<MomentId, String> = emptyMap(),
    val previousProject: String = "") {
    init {
        require(ids.size in 1..6 && ids.distinct().size == ids.size)
        require(previousProject.isEmpty() || ids.size == 1)
        require(completed.all { it in ids } && failures.keys.all { it in ids && it !in completed })
    }

    fun record(id: MomentId, error: String?): PendingBatch =
        if (error == null) copy(completed = completed + id, failures = failures - id)
        else copy(completed = completed - id, failures = failures + (id to error.take(500)))
}

internal data class AutomaticPipeline(val target: Double, val count: Int, val options: BatchOptions? = null) {
    init { require(target in 10.0..90.0 && count in 1..6) }
}

/** Content identity is independent from the source timeline and file name. */
internal data class SourceAssetIdentity(val bytes: Long, val sha256: String) {
    init { require(bytes > 0 && sha256.matches(Regex("[a-f0-9]{64}"))) }
    companion object {
        fun read(file: File): SourceAssetIdentity {
            require(file.isFile && file.canRead()) { "Source file is unavailable. Relink the original video." }
            val size = file.length()
            val modified = file.lastModified()
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            require(size == file.length() && modified == file.lastModified()) { "Source changed while reading." }
            return SourceAssetIdentity(size, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
        }
    }
}

internal data class AutoClipState(
    val source: AutoClipSource? = null,
    val running: Boolean = false,
    val stage: String = "",
    val progress: Float = 0f,
    val lines: List<SpeechLine> = emptyList(),
    val candidates: List<MomentCandidate> = emptyList(),
    val trims: Map<MomentId, MomentTrim> = emptyMap(),
    // Keep receipts even after undo: redo restores the native clip ID.
    val receipts: Map<MomentId, String> = emptyMap(),
    val pending: List<PlannedMoment> = emptyList(),
    val target: Double = 30.0,
    val limit: Int = 3,
    val error: String? = null,
    val transcriptProvider: String = "Local speech",
    val momentProvider: String = "Local",
    val speechModel: String = "",
    val language: String = "auto",
    val resumeToken: String = "",
    val outputs: List<MomentOutput> = emptyList(),
    val batch: PendingBatch? = null,
    val automatic: AutomaticPipeline? = null,
    val transcriptPlanJson: String = "",
    val momentPlanJson: String = "",
    val jobOptions: BatchOptions? = null,
    val selected: Set<MomentId>? = null,
    val drafts: Map<MomentId, MomentDraft> = emptyMap(),
    val quotaPaused: Boolean = false,
    val analysisId: String = "",
    val originProject: String = "",
    val sourceAssetPath: String = "",
    val sourceIdentity: SourceAssetIdentity? = null,
    val speakersAnalyzed: Boolean = false,
    val speechMetrics: SpeechRunMetrics? = null,
    val needsRanking: Boolean = false,
    val archivedDrafts: Boolean = false,
) {
    val hasEstimatedSegmentTiming: Boolean
        get() = transcriptProvider.contains("estimated segment timing", ignoreCase = true)

    fun editableOutput(id: MomentId): MomentOutput? =
        outputs.lastOrNull { it.id == id && File(it.project, "concat.json").isFile }

    fun assetFile(project: String = originProject): File? = source?.let {
        File(sourceAssetPath.ifBlank { it.path }).let { file ->
            if (file.isAbsolute) file else File(project, file.path)
        }
    }
    fun relink(file: File): AutoClipState {
        requireNotNull(source) { "No saved analysis." }
        val expected = requireNotNull(sourceIdentity) { "This legacy review has no verified source fingerprint. Restore its original file first." }
        require(SourceAssetIdentity.read(file) == expected) { "Selected file does not match the original video." }
        return copy(sourceAssetPath = file.absolutePath)
    }
    fun appendable(chosen: List<MomentCandidate>, existing: Set<String>) = chosen.filterNot { added(it, existing) }
    fun added(moment: MomentCandidate, existing: Set<String>) = receipts[moment.id]?.let { it in existing } == true
}

/**
 * Private, versioned snapshot, not part of the portable project document.
 * Atomic replacement and fsync avoid a half-written review after interruption.
 * Only completed transcription/rank results and append plans are durable.
 */
/** A receipt only proves the saved native project revision that produced it. */
internal fun projectRevision(project: File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    // The manifest contains the project settings, but the edit itself is project.concat.
    // Earlier versions may still store the full edit in the manifest.
    val manifest = File(project, "concat.json")
    val document = File(project, "project.concat")
    for (file in listOf(manifest, document).filter { it.isFile }) {
        digest.update(file.name.toByteArray(Charsets.UTF_8))
        digest.update(java.nio.ByteBuffer.allocate(8).putLong(file.length()).array())
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
    }
    require(manifest.isFile || document.isFile) { "Saved project revision is unavailable." }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}
internal fun MomentOutput.matchesPublishedRevision(revision: String): Boolean =
    published.isNotBlank() && publishedRevision.isNotBlank() && publishedRevision == revision

/** Independent receipts survive a replacement of the source analysis or deletion of its project.
 * Per-output atomic files avoid rewriting other jobs' result history.
 */
internal class ClipOutputHistory(private val directory: File) {
    fun record(outputs: List<MomentOutput>) {
        if (outputs.isEmpty()) return
        check(directory.isDirectory || directory.mkdirs())
        for (output in outputs) {
            val name = java.security.MessageDigest.getInstance("SHA-256")
                .digest(output.project.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
            val file = File(directory, "$name.properties")
            if (runCatching { read(file) }.getOrNull() == output) continue
            val p = Properties().apply {
                setProperty("start", output.id.start.toString()); setProperty("end", output.id.end.toString())
                setProperty("source", output.sourceStart.toString()); setProperty("duration", output.duration.toString())
                setProperty("project", output.project); setProperty("published", output.published)
                setProperty("config", output.config); setProperty("note", output.note)
                setProperty("revision", output.publishedRevision); setProperty("settings", output.publishedSettings)
            }
            val temp = File.createTempFile("result-", ".tmp", directory)
            try {
                FileOutputStream(temp).use { p.store(it, null); it.fd.sync() }
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { temp.delete() }
        }
    }
    private fun read(file: File): MomentOutput {
        require(file.length() in 1..65536)
        val p = Properties().apply { file.inputStream().use(::load) }
        fun get(key: String) = requireNotNull(p.getProperty(key))
        return MomentOutput(MomentId(get("start").toDouble(), get("end").toDouble()),
            get("source").toDouble(), get("duration").toDouble(), get("project"), get("published"),
            get("config"), get("note"), p.getProperty("revision", ""), p.getProperty("settings", ""))
    }
    fun load(): List<MomentOutput> = directory.listFiles().orEmpty().filter { it.extension == "properties" }
        .sortedByDescending { it.lastModified() }.mapNotNull { runCatching { read(it) }.getOrNull() }
}

internal class AutoClipReviewStore(
    private val file: File, private val history: ClipOutputHistory? = null,
    private val anchorProject: String? = null,
) {
    private fun analysisStore(id: String): AutoClipReviewStore =
        forAnalysis(requireNotNull(file.parentFile?.parentFile), id)

    private fun stable(state: AutoClipState): AutoClipState {
        if (state.source == null || anchorProject == null) return state
        // Version-one reviews had no ID. Derive it once from their immutable origin.
        val id = state.analysisId.ifBlank {
            UUID.nameUUIDFromBytes((anchorProject + "\u0000" + state.resumeToken + "\u0000" +
                state.source.toString()).toByteArray(Charsets.UTF_8)).toString()
        }
        return state.copy(analysisId = id, originProject = state.originProject.ifBlank { anchorProject },
            sourceAssetPath = state.sourceAssetPath.ifBlank { requireNotNull(state.assetFile(anchorProject)).absolutePath })
    }

    private fun saveAlias(id: String) {
        val properties = Properties().apply { setProperty("version", "alias-1"); setProperty("analysisId", id) }
        val parent = requireNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val temp = File.createTempFile("review-alias-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { properties.store(it, null); it.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }
    fun save(state: AutoClipState) {
        val source = state.source
        if (anchorProject != null) {
            // Archive the previous legacy review before replacing the project pointer.
            val previous = if (file.isFile) try {
                load()
            } catch (e: IllegalArgumentException) {
                // Invalid data (including a broken analysis pointer) must not
                // permanently block a new analysis. Preserve the unreadable
                // pointer and leave the referenced analysis untouched.
                val backup = File(file.parentFile, file.name + ".unreadable-" + UUID.randomUUID())
                val temp = File.createTempFile("unreadable-", ".tmp", file.parentFile)
                try {
                    file.inputStream().use { input -> FileOutputStream(temp).use { out -> input.copyTo(out); out.fd.sync() } }
                    Files.move(temp.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } finally { temp.delete() }
                AutoClipState()
            } else AutoClipState()
            if (previous.source != null && previous.analysisId.isNotBlank()) {
                val archive = analysisStore(previous.analysisId)
                if (!archive.file.isFile) archive.save(previous)
                // Preserve the original v1 file, not merely the converted fields.
                val header = Properties().apply { file.inputStream().use(::load) }
                if (header.getProperty("version") == "1") {
                    val backup = File(file.parentFile, file.name + ".legacy")
                    if (!backup.isFile) {
                        val temp = File.createTempFile("legacy-", ".tmp", file.parentFile)
                        try {
                            file.inputStream().use { input -> FileOutputStream(temp).use { out -> input.copyTo(out); out.fd.sync() } }
                            Files.move(temp.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        } finally { temp.delete() }
                    }
                }
            }
            if (source == null) {
                if (file.exists() && !file.delete()) error("Could not clear current review pointer.")
            } else {
                val durable = stable(state)
                analysisStore(durable.analysisId).save(durable)
                saveAlias(durable.analysisId)
            }
            return
        }
        // Migrate old receipts before clearing/replacing the only legacy snapshot.
        if (history != null && state.outputs.isEmpty() && file.isFile)
            history.record(runCatching { load().outputs }.getOrDefault(emptyList()))
        history?.record(state.outputs)
        if (source == null) {
            if (file.exists() && !file.delete()) error("Could not clear saved Auto Clip review.")
            return
        }
        val p = Properties()
        fun put(key: String, value: Any) { p.setProperty(key, value.toString()) }
        fun id(key: String, value: MomentId) { put("$key.start", value.start); put("$key.end", value.end) }
        put("version", 1)
        put("analysisId", state.analysisId); put("originProject", state.originProject)
        put("sourceAssetPath", state.sourceAssetPath)
        state.sourceIdentity?.let {
            put("sourceIdentity.bytes", it.bytes); put("sourceIdentity.sha256", it.sha256)
        }
        put("source.timeline", source.timeline); put("source.clip", source.clip)
        put("source.media", source.media); put("source.track", source.track)
        put("source.offset", source.offset); put("source.length", source.length)
        put("source.path", source.path); put("source.total", source.total)
        put("target", state.target); put("limit", state.limit); put("needsRanking", state.needsRanking); put("archivedDrafts", state.archivedDrafts)
        put("transcriptProvider", state.transcriptProvider); put("momentProvider", state.momentProvider)
        put("speechModel", state.speechModel); put("language", state.language); put("resumeToken", state.resumeToken)
        put("transcriptPlan", state.transcriptPlanJson); put("momentPlan", state.momentPlanJson)
        state.jobOptions?.let { put("jobOptions.exists", true); it.write(p, "jobOptions") }
        state.selected?.let { selected ->
            put("selected.count", selected.size)
            selected.forEachIndexed { i, key -> id("selected.$i", key) }
        }
        put("drafts", state.drafts.size)
        state.drafts.entries.forEachIndexed { i, (key, draft) ->
            id("draft.$i", key)
            draft.title?.let { put("draft.$i.title", it) }
            put("draft.$i.editChoice", draft.editChoice)
            draft.renderOverride?.let { put("draft.$i.render.exists", true); it.write(p, "draft.$i.render") }
            put("draft.$i.corrections", draft.corrections.size)
            draft.corrections.entries.forEachIndexed { j, (word, text) ->
                put("draft.$i.word.$j.line", word.line); put("draft.$i.word.$j.word", word.word); put("draft.$i.word.$j.text", text)
            }
        }
        put("speakersAnalyzed", state.speakersAnalyzed)
        state.speechMetrics?.let {
            put("speechMetrics.elapsedMs", it.elapsedMs); put("speechMetrics.peakPssKb",it.peakPssKb)
            put("speechMetrics.thermal",it.thermal); put("speechMetrics.model",it.model)
        }
        put("lines", state.lines.size)
        state.lines.forEachIndexed { i, line ->
            put("line.$i.start", line.start); put("line.$i.end", line.end); put("line.$i.text", line.text)
            line.speaker?.let { put("line.$i.speaker", it) }
            put("line.$i.words", line.words.size)
            line.words.forEachIndexed { j, word ->
                val key = "line.$i.word.$j"
                put("$key.start", word.start); put("$key.end", word.end)
                put("$key.text", word.text); put("$key.keyword", word.keyword)
            }
        }
        put("candidates", state.candidates.size)
        state.candidates.forEachIndexed { i, m ->
            id("candidate.$i", m.id); put("candidate.$i.text", m.text); put("candidate.$i.score", m.score)
            put("candidate.$i.title", m.title); put("candidate.$i.reason", m.reason)
            put("candidate.$i.post", m.postCaption); put("candidate.$i.hashtags", m.hashtags)
            put("candidate.$i.advice", m.editAdvice); put("candidate.$i.opening", m.opening); put("candidate.$i.closing", m.closing)
            m.cutMiddle?.let { put("candidate.$i.cutStart", it.first); put("candidate.$i.cutEnd", it.second) }
            m.hookReorder?.let { put("candidate.$i.hookStart", it.first); put("candidate.$i.hookEnd", it.second) }
        }
        put("trims", state.trims.size)
        state.trims.entries.forEachIndexed { i, (key, trim) ->
            id("trim.$i", key); put("trim.$i.from", trim.start); put("trim.$i.to", trim.end)
        }
        put("receipts", state.receipts.size)
        state.receipts.entries.forEachIndexed { i, (key, clip) ->
            id("receipt.$i", key); put("receipt.$i.clip", clip)
        }
        put("outputs", state.outputs.size)
        state.outputs.forEachIndexed { i, output ->
            val key = "output.$i"
            id(key, output.id); put("$key.source", output.sourceStart); put("$key.duration", output.duration)
            put("$key.project", output.project); put("$key.published", output.published); put("$key.config", output.config); put("$key.note", output.note); put("$key.revision", output.publishedRevision); put("$key.settings", output.publishedSettings)
        }
        state.batch?.let { batch ->
            put("batch.ids", batch.ids.size)
            batch.ids.forEachIndexed { i, moment ->
                id("batch.id.$i", moment)
                if (moment in batch.completed) put("batch.id.$i.complete", true)
                batch.failures[moment]?.let { put("batch.id.$i.error", it) }
            }
            batch.options.write(p, "batch")
            if (batch.previousProject.isNotEmpty()) put("batch.previousProject", batch.previousProject)
        }
        state.automatic?.let { automatic ->
            put("automatic.target", automatic.target); put("automatic.count", automatic.count)
            automatic.options?.let { put("automatic.options.exists", true); it.write(p, "automatic.options") }
        }
        put("pending", state.pending.size)
        state.pending.forEachIndexed { i, m ->
            id("pending.$i", m.id); put("pending.$i.source", m.sourceStart)
            put("pending.$i.duration", m.duration); put("pending.$i.timeline", m.timelineStart)
        }
        val parent = requireNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs()) { "Could not create review storage." }
        val temp = File.createTempFile("review-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { out -> p.store(out, null); out.fd.sync() }
            require(temp.length() <= MAX_BYTES) { "Auto Clip review is too large to save." }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    fun load(): AutoClipState {
        if (!file.exists()) return AutoClipState()
        require(file.length() in 1..MAX_BYTES) { "Invalid Auto Clip review size." }
        val p = Properties().apply { file.inputStream().use(::load) }
        fun s(key: String) = requireNotNull(p.getProperty(key)) { "Missing review field: $key" }
        fun d(key: String) = s(key).toDouble().also { require(it.isFinite()) }
        fun n(key: String, max: Int) = s(key).toInt().also { require(it in 0..max) }
        fun id(key: String) = MomentId(d("$key.start"), d("$key.end"))
        if (s("version") == "alias-1") {
            require(file.parentFile?.name == "auto-clip-reviews") { "Invalid analysis pointer." }
            val id = s("analysisId")
            val session = analysisStore(id).load()
            require(session.source != null && session.analysisId == id) { "Saved analysis is unavailable." }
            return session
        }
        require(s("version") == "1") { "Unsupported Auto Clip review version." }
        val source = AutoClipSource(s("source.timeline"), s("source.clip"), s("source.media"), s("source.track"),
            d("source.offset"), d("source.length"), s("source.path"), d("source.total"))
        val target = d("target").also { require(it in 10.0..90.0) }
        val limit = n("limit", 6).also { require(it >= 1) }
        val lines = List(n("lines", 100_000)) { i ->
            val words = List(p.getProperty("line.$i.words", "0").toInt().also { require(it in 0..10000) }) { j ->
                val key = "line.$i.word.$j"
                TimedSpeechWord(d("$key.start"), d("$key.end"), s("$key.text"), p.getProperty("$key.keyword", "false").toBoolean()).also {
                    require(it.start >= 0 && it.end >= it.start && it.end <= source.length + 0.001)
                }
            }
            SpeechLine(d("line.$i.start"), d("line.$i.end"), s("line.$i.text"), words,
                p.getProperty("line.$i.speaker")?.toInt()?.also { require(it in 1..32) }).also {
                require(it.start >= 0 && it.end >= it.start && it.end <= source.length + 0.001)
            }
        }
        val candidates = List(n("candidates", 6)) { i ->
            val key = id("candidate.$i")
            require(key.end <= source.length + 0.001)
            MomentCandidate(key.start, key.end, s("candidate.$i.text"), n("candidate.$i.score", 99),
                s("candidate.$i.title"), s("candidate.$i.reason"), p.getProperty("candidate.$i.post", ""),
                p.getProperty("candidate.$i.hashtags", ""), p.getProperty("candidate.$i.advice", ""),
                p.getProperty("candidate.$i.opening", ""), p.getProperty("candidate.$i.closing", ""),
                p.getProperty("candidate.$i.cutStart")?.toDouble()?.let { it to s("candidate.$i.cutEnd").toDouble() },
                p.getProperty("candidate.$i.hookStart")?.toDouble()?.let { it to s("candidate.$i.hookEnd").toDouble() })
        }
        require(candidates.map { it.id }.distinct().size == candidates.size)
        val trims = List(n("trims", 6)) { i ->
            val key = id("trim.$i")
            val trim = MomentTrim(d("trim.$i.from"), d("trim.$i.to"))
            require(key in candidates.map { it.id } && trim.inSource(source.length))
            key to trim
        }.toMap()
        val receipts = List(n("receipts", 10_000)) { i ->
            id("receipt.$i") to s("receipt.$i.clip").also { require(it.isNotBlank()) }
        }.toMap()
        val pending = List(n("pending", 6)) { i ->
            PlannedMoment(id("pending.$i"), d("pending.$i.source"), d("pending.$i.duration"), d("pending.$i.timeline"))
        }
        require(pending.all { it.id in candidates.map { c -> c.id } })
        val outputs = List(p.getProperty("outputs", "0").toInt().also { require(it in 0..10000) }) { i ->
            val key = "output.$i"
            MomentOutput(id(key), d("$key.source"), d("$key.duration"), s("$key.project"), s("$key.published"),
                p.getProperty("$key.config", ""), p.getProperty("$key.note", ""), p.getProperty("$key.revision", ""), p.getProperty("$key.settings", "")).also {
                require(it.duration > 0 && it.sourceStart >= source.offset && it.sourceStart + it.duration <= source.offset + source.length + 0.001)
            }
        }
        val batchCount = p.getProperty("batch.ids", "0").toInt().also { require(it in 0..6) }
        val batch = if (batchCount == 0) null else {
            val ids = List(batchCount) { id("batch.id.$it") }
            require(ids.all { candidate -> candidates.any { m -> m.id == candidate } })
            val completed = ids.filterIndexed { i, _ -> p.getProperty("batch.id.$i.complete") == "true" }.toSet()
            val failures = ids.mapIndexedNotNull { i, moment ->
                p.getProperty("batch.id.$i.error")?.take(500)?.let { moment to it }
            }.toMap()
            PendingBatch(ids, readBatchOptions(p, "batch"), completed, failures, p.getProperty("batch.previousProject", ""))
        }
        val automatic = p.getProperty("automatic.target")?.let {
            AutomaticPipeline(d("automatic.target"), n("automatic.count", 6),
                if (p.getProperty("automatic.options.exists") == "true") readBatchOptions(p, "automatic.options") else null)
        }
        val selected = p.getProperty("selected.count")?.let {
            List(n("selected.count", 6)) { i -> id("selected.$i") }.toSet().also { ids ->
                require(ids.all { key -> candidates.any { it.id == key } })
            }
        }
        val drafts = List(p.getProperty("drafts", "0").toInt().also { require(it in 0..6) }) { i ->
            val key = id("draft.$i")
            require(candidates.any { it.id == key })
            val corrections = List(n("draft.$i.corrections", 20000)) { j ->
                val word = CaptionEditKey(n("draft.$i.word.$j.line", 100000), s("draft.$i.word.$j.word").toInt())
                require(word.line in lines.indices && (if (word.word == -1) lines[word.line].words.isEmpty() else word.word in lines[word.line].words.indices))
                word to s("draft.$i.word.$j.text")
            }.toMap()
            key to MomentDraft(p.getProperty("draft.$i.title"), corrections,
                if (p.getProperty("draft.$i.render.exists") == "true") readBatchOptions(p, "draft.$i.render") else null,
                p.getProperty("draft.$i.editChoice", "none"))
        }.toMap()
        return stable(AutoClipState(source = source, lines = lines, candidates = candidates, trims = trims,
            receipts = receipts, pending = pending, target = target, limit = limit,
            transcriptProvider = p.getProperty("transcriptProvider", "Local speech"),
            momentProvider = p.getProperty("momentProvider", "Local"),
            speechModel = p.getProperty("speechModel", ""), language = p.getProperty("language", "auto"),
            resumeToken = p.getProperty("resumeToken", "").takeIf { it.matches(Regex("[A-Za-z0-9-]{0,80}")) } ?: "",
            outputs = outputs, batch = batch, automatic = automatic,
            transcriptPlanJson = p.getProperty("transcriptPlan", "").take(256000),
            momentPlanJson = p.getProperty("momentPlan", "").take(256000),
            jobOptions = if (p.getProperty("jobOptions.exists") == "true") readBatchOptions(p, "jobOptions") else null,
            selected = selected, drafts = drafts, needsRanking = p.getProperty("needsRanking", "false").toBooleanStrict(),
            archivedDrafts = p.getProperty("archivedDrafts", "false").toBooleanStrict(),
            analysisId = p.getProperty("analysisId", ""), originProject = p.getProperty("originProject", ""),
            sourceAssetPath = p.getProperty("sourceAssetPath", ""),
            speakersAnalyzed = p.getProperty("speakersAnalyzed", "false").toBooleanStrict(),
            speechMetrics = p.getProperty("speechMetrics.elapsedMs")?.let {
                SpeechRunMetrics(s("speechMetrics.model"),it.toLong(),s("speechMetrics.peakPssKb").toLong(),s("speechMetrics.thermal").toInt())
            },
            sourceIdentity = p.getProperty("sourceIdentity.sha256")?.let {
                SourceAssetIdentity(s("sourceIdentity.bytes").toLong(), it)
            }))
    }

    companion object {
        private const val MAX_BYTES = 32L * 1024 * 1024
        fun forAnalysis(filesDir: File, id: String): AutoClipReviewStore {
            require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) { "Invalid analysis ID." }
            return AutoClipReviewStore(File(File(filesDir, "auto-clip-analyses"), "$id.properties"),
                ClipOutputHistory(File(filesDir, "ai-clip-results")))
        }
        /** Keep the prior edits in History when new ranking or speech invalidates their anchors. */
        fun archiveDrafts(filesDir: File, previous: AutoClipState) {
            if (previous.source == null || previous.analysisId.isBlank() ||
                (previous.drafts.isEmpty() && previous.trims.isEmpty())) return
            val identity = listOf(previous.analysisId, previous.resumeToken, previous.candidates.map { it.id },
                previous.trims, previous.drafts).hashCode()
            val id = UUID.nameUUIDFromBytes("draft-history:${previous.analysisId}:$identity".toByteArray(Charsets.UTF_8)).toString()
            val archive = forAnalysis(filesDir, id)
            if (!archive.file.isFile) archive.save(previous.copy(analysisId = id, archivedDrafts = true,
                outputs = emptyList(), automatic = null, batch = null, pending = emptyList(), needsRanking = false))
        }

        fun all(filesDir: File): List<AutoClipReviewStore> =
            listOf("auto-clip-analyses", "auto-clip-reviews").flatMap { directory ->
                File(filesDir, directory).listFiles().orEmpty().filter { it.extension == "properties" }
                    .map { AutoClipReviewStore(it) }
            }
        fun forProject(filesDir: File, project: String): AutoClipReviewStore {
            val name = java.security.MessageDigest.getInstance("SHA-256")
                .digest(File(project).absolutePath.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) } + ".properties"
            return AutoClipReviewStore(File(File(filesDir, "auto-clip-reviews"), name), ClipOutputHistory(File(filesDir, "ai-clip-results")), File(project).absolutePath)
        }
    }
}
