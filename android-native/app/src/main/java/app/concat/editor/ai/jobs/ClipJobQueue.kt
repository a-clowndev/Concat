// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

import app.concat.editor.ui.editor.BatchOptions
import app.concat.editor.ui.editor.applyTemplate
import app.concat.editor.ui.editor.AutoClipState
import app.concat.editor.ui.editor.AutoClipSource
import app.concat.editor.ui.editor.AutomaticPipeline
import app.concat.editor.ui.editor.readBatchOptions
import app.concat.editor.ui.editor.write
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ClipJobStatus { WAITING, RUNNING, STOPPING, PAUSED, CANCELLED, FAILED, REVIEW, COMPLETE }
internal enum class ClipJobPhase { ANALYSIS, RENDER }
internal enum class ClipJobStep { SOURCE, MODEL, TRANSCRIPT, MOMENTS, EXPORT }
internal val activeClipStatuses = setOf(ClipJobStatus.RUNNING, ClipJobStatus.STOPPING)
internal enum class ClipInputKind { GALLERY, LINK, PROJECT }

internal data class ClipJobInput(val kind: ClipInputKind, val value: String, val name: String,
    val authorizedYoutube: Boolean = false) {
    init { require(value.isNotBlank() && value.length <= 8192 && name.isNotBlank() && name.length <= 160) }
}

/** A per-job snapshot. Provider JSON contains route metadata, never credential secrets. */
internal data class ClipJobConfig(
    val localModel: String, val language: String, val target: Double, val count: Int,
    val automatic: Boolean, val transcriptPlan: String, val momentPlan: String,
    val render: BatchOptions, val longVideoBase: Boolean = false,
) {
    init {
        require(target.isFinite() && target in 10.0..90.0 && count in 1..6)
        require(localModel.length <= 80 && language.length in 1..20)
        require(transcriptPlan.length <= 256000 && momentPlan.length <= 256000)
    }
}

/** Per-source settings are resolved at submission, never read from mutable UI defaults. */
internal data class ClipSourceOverride(
    val target: Double, val count: Int, val automatic: Boolean,
    val momentPlan: String, val render: BatchOptions,
) {
    fun resolve(base: ClipJobConfig): ClipJobConfig = base.copy(
        target = target, count = count, automatic = automatic, momentPlan = momentPlan,
        render = base.render.applyTemplate(render))
}

internal fun snapshotClipJobs(inputs: List<ClipJobInput>, base: ClipJobConfig,
    overrides: Map<String, ClipSourceOverride> = emptyMap()): List<ClipQueueJob> {
    val unique = inputs.distinctBy { it.kind to it.value }
    require(unique.size in 1..20) { "Choose between 1 and 20 distinct videos per batch." }
    return unique.map { input ->
        val config = overrides[input.value]?.resolve(base) ?: base
        require(config.render.layoutReady) { "Fill all layout slots for ${input.name}." }
        ClipQueueJob(input, config)
    }
}

internal data class ClipQueueJob(
    val input: ClipJobInput, val config: ClipJobConfig,
    val id: String = UUID.randomUUID().toString(),
    val created: Long = System.currentTimeMillis(),
    val status: ClipJobStatus = ClipJobStatus.WAITING,
    val phase: ClipJobPhase = ClipJobPhase.ANALYSIS,
    val project: String = "", val localFile: String = "",
    val stage: String = "Waiting", val progress: Float = 0f, val error: String = "",
    val step: ClipJobStep = ClipJobStep.SOURCE,
    val refreshPlans: Boolean = false,
    val notice: String = "",
    val sourceSnapshot: AutoClipSource? = null,
    val reviewId: String = "",
) {
    init {
        require(id.matches(Regex("[a-f0-9-]{36}")) && progress.isFinite() && progress in 0f..1f)
        require(reviewId.isBlank() || runCatching { UUID.fromString(reviewId).toString() == reviewId }.getOrDefault(false))
        require(if (input.kind == ClipInputKind.PROJECT) sourceSnapshot != null && project.isNotBlank() &&
            localFile.isNotBlank() && reviewId.isNotBlank() else sourceSnapshot == null)
        require(project.length <= 4096 && localFile.length <= 4096 && error.length <= 2000 && stage.length <= 240 && notice.length <= 400)
    }
}

/** A native editor job keeps the exact selected clip/window and its own review identity.
 * The project is not duplicated and its timeline is never modified by analysis. */
internal fun projectClipJob(project: String, name: String, source: AutoClipSource, file: String,
    config: ClipJobConfig, reviewId: String = UUID.randomUUID().toString()): ClipQueueJob =
    ClipQueueJob(ClipJobInput(ClipInputKind.PROJECT, project, name.take(160).ifBlank { "Project video" }),
        config, project = project, localFile = file, sourceSnapshot = source, reviewId = reviewId)

internal fun seedProjectReview(job: ClipQueueJob): AutoClipState {
    val source = requireNotNull(job.sourceSnapshot)
    val cfg = job.config
    return AutoClipState(source = source, target = cfg.target, limit = cfg.count,
        speechModel = cfg.localModel, language = cfg.language, resumeToken = job.reviewId,
        automatic = if (cfg.automatic) AutomaticPipeline(cfg.target, cfg.count, cfg.render.copy(export = true)) else null,
        transcriptPlanJson = cfg.transcriptPlan, momentPlanJson = cfg.momentPlan, jobOptions = cfg.render,
        analysisId = job.reviewId, originProject = job.project, sourceAssetPath = job.localFile)
}

/** Durable ordered records, single active claim, and explicit recovery after process death. */
internal class ClipJobQueue(private val file: File) {
    private val backup = File(file.parentFile, file.name + ".bak")
    var recoveredFromBackup = false
        private set
    private val mutable = MutableStateFlow(loadRecoverable().map {
        if (it.status in activeClipStatuses) it.copy(status = ClipJobStatus.PAUSED, stage = "Interrupted · resume when ready",
            error = "Android stopped the worker. Completed checkpoints are preserved.") else it
    })
    val jobs = mutable.asStateFlow()

    init { if (file.isFile || recoveredFromBackup) save(mutable.value) }

    @Synchronized fun add(newJobs: List<ClipQueueJob>) {
        require(newJobs.isNotEmpty() && newJobs.all { it.status == ClipJobStatus.WAITING })
        set(mutable.value + newJobs)
    }

    @Synchronized fun get(id: String): ClipQueueJob? = mutable.value.firstOrNull { it.id == id }

    @Synchronized fun claim(): ClipQueueJob? {
        if (mutable.value.any { it.status in activeClipStatuses }) return null
        val next = mutable.value.firstOrNull { it.status == ClipJobStatus.WAITING } ?: return null
        return update(next.id) { it.copy(status = ClipJobStatus.RUNNING, stage = "Preparing", progress = 0f, error = "", step = if (it.phase == ClipJobPhase.RENDER) ClipJobStep.EXPORT else ClipJobStep.SOURCE) }
    }

    @Synchronized fun update(id: String, change: (ClipQueueJob) -> ClipQueueJob): ClipQueueJob {
        val before = get(id) ?: error("Job does not exist.")
        val after = change(before)
        require(after.id == before.id && after.input == before.input && after.config == before.config &&
            after.sourceSnapshot == before.sourceSnapshot && after.reviewId == before.reviewId &&
            (before.sourceSnapshot == null || (after.project == before.project && after.localFile == before.localFile)))
        set(mutable.value.map { if (it.id == id) after else it })
        return after
    }

    /** Associate older/gallery jobs with their durable review after its first save.
     * Once pinned, a later analysis of the same project cannot replace the job's review. */
    @Synchronized fun pinReview(id: String, reviewId: String): ClipQueueJob {
        val before = requireNotNull(get(id))
        require(before.project.isNotBlank() && reviewId.isNotBlank())
        require(before.reviewId.isBlank() || before.reviewId == reviewId)
        if (before.reviewId == reviewId) return before
        val after = before.copy(reviewId = reviewId)
        set(mutable.value.map { if (it.id == id) after else it })
        return after
    }

    /** Progress is live; phase, paths and terminal states are persisted at every transition. */
    @Synchronized fun progress(id: String, stage: String, value: Float, step: ClipJobStep? = null) {
        val before = get(id) ?: return
        if (before.status != ClipJobStatus.RUNNING) return
        val next = mutable.value.map { if (it.id == id) it.copy(stage = stage.take(240), progress = value.coerceIn(0f, 1f),
            step = if (step != null && step.ordinal > it.step.ordinal) step else it.step) else it }
        if (next.first { it.id == id }.step != before.step) set(next)
        else mutable.value = next
    }

    @Synchronized fun stopping(id: String): ClipQueueJob = update(id) {
        require(it.status in activeClipStatuses)
        it.copy(status = ClipJobStatus.STOPPING, stage = "Stopping · saving completed work")
    }

    /** Provider reconfiguration is an explicit exception to immutable job settings.
     * The durable refreshPlans marker forces idempotent review invalidation before claiming work. */
    @Synchronized fun reconfigure(id: String, transcriptPlan: String, momentPlan: String, localModel: String? = null,
        target: Double? = null, count: Int? = null): ClipQueueJob {
        val before = requireNotNull(get(id))
        require(before.phase == ClipJobPhase.ANALYSIS &&
            before.status in setOf(ClipJobStatus.PAUSED, ClipJobStatus.CANCELLED, ClipJobStatus.FAILED))
        val after = before.copy(config = before.config.copy(transcriptPlan = transcriptPlan, momentPlan = momentPlan, localModel = localModel ?: before.config.localModel,
            target = target ?: before.config.target, count = count ?: before.config.count),
            status = ClipJobStatus.WAITING, stage = "Waiting · updated AI settings", progress = 0f,
            error = "", refreshPlans = true, step = ClipJobStep.SOURCE)
        set(mutable.value.map { if (it.id == id) after else it })
        return after
    }

    @Synchronized fun requeue(id: String): ClipQueueJob = update(id) {
        require(it.status in setOf(ClipJobStatus.PAUSED, ClipJobStatus.CANCELLED, ClipJobStatus.FAILED))
        it.copy(status = ClipJobStatus.WAITING, stage = "Waiting", error = "")
    }

    @Synchronized fun enqueueRender(id: String): ClipQueueJob = update(id) {
        require(it.status == ClipJobStatus.REVIEW || it.status == ClipJobStatus.COMPLETE)
        require(it.project.isNotBlank())
        it.copy(phase = ClipJobPhase.RENDER, status = ClipJobStatus.WAITING, stage = "Waiting for export", error = "", progress = 0f)
    }

    @Synchronized fun move(id: String, delta: Int) {
        require(delta == -1 || delta == 1)
        val list = mutable.value.toMutableList()
        val index = list.indexOfFirst { it.id == id && it.status == ClipJobStatus.WAITING }
        if (index < 0) return
        val waiting = list.indices.filter { list[it].status == ClipJobStatus.WAITING }
        val neighbor = waiting.getOrNull(waiting.indexOf(index) + delta) ?: return
        val job = list[index]; list[index] = list[neighbor]; list[neighbor] = job
        set(list)
    }

    @Synchronized fun remove(id: String) {
        require(get(id)?.status !in activeClipStatuses) { "Pause the active job first." }
        set(mutable.value.filterNot { it.id == id })
    }

    private fun set(list: List<ClipQueueJob>) {
        require(list.size <= 200 && list.map { it.id }.distinct().size == list.size)
        require(list.count { it.status in activeClipStatuses } <= 1)
        save(list)
        mutable.value = list
    }

    private fun loadRecoverable(): List<ClipQueueJob> {
        if (!file.exists() && !backup.exists()) return emptyList()
        return try { load(file) } catch (failure: Exception) {
            if (!backup.isFile) throw failure
            val previous = load(backup)
            if (file.exists()) {
                // Preserve the damaged snapshot before restoring a last known-good generation.
                val retained = File(file.parentFile, file.name + ".corrupt-" + UUID.randomUUID())
                Files.move(file.toPath(), retained.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            recoveredFromBackup = true
            previous
        }
    }

    private fun save(list: List<ClipQueueJob>) {
        val p = Properties()
        p.setProperty("version", "1"); p.setProperty("count", list.size.toString())
        list.forEachIndexed { i, j ->
            val key = "job.$i"
            fun put(field: String, value: Any) { p.setProperty("$key.$field", value.toString()) }
            put("id", j.id); put("created", j.created); put("status", j.status.name); put("phase", j.phase.name)
            put("kind", j.input.kind.name); put("source", j.input.value); put("name", j.input.name); put("authorizedYoutube", j.input.authorizedYoutube)
            put("localModel", j.config.localModel); put("language", j.config.language); put("target", j.config.target)
            put("limit", j.config.count); put("automatic", j.config.automatic)
            put("transcriptPlan", j.config.transcriptPlan); put("momentPlan", j.config.momentPlan); put("longVideoBase", j.config.longVideoBase)
            j.config.render.write(p, "$key.render")
            put("project", j.project); put("localFile", j.localFile); put("stage", j.stage); put("progress", j.progress); put("error", j.error)
            put("step", j.step.name); put("refreshPlans", j.refreshPlans); put("notice", j.notice)
            if (j.reviewId.isNotBlank()) put("reviewId", j.reviewId)
            j.sourceSnapshot?.let { source ->
                put("snapshot.timeline", source.timeline); put("snapshot.clip", source.clip)
                put("snapshot.media", source.media); put("snapshot.track", source.track)
                put("snapshot.offset", source.offset); put("snapshot.length", source.length)
                put("snapshot.path", source.path); put("snapshot.total", source.total)
            }
        }
        val parent = requireNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val temp = File.createTempFile("queue-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { p.store(it, null); it.fd.sync() }
            require(temp.length() <= MAX_BYTES) { "Queue is too large." }
            if (file.isFile) {
                val previous = File.createTempFile("queue-backup-", ".tmp", parent)
                try {
                    file.inputStream().use { input -> FileOutputStream(previous).use { out -> input.copyTo(out); out.fd.sync() } }
                    Files.move(previous.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally { previous.delete() }
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    private fun load(file: File): List<ClipQueueJob> {
        require(file.isFile) { "Queue snapshot unavailable." }
        require(file.length() in 1..MAX_BYTES) { "Invalid queue file size." }
        val p = Properties().apply { file.inputStream().use(::load) }
        require(p.getProperty("version") == "1")
        val count = p.getProperty("count").toInt().also { require(it in 0..200) }
        return List(count) { i ->
            val key = "job.$i"
            fun v(field: String) = requireNotNull(p.getProperty("$key.$field"))
            val input = ClipJobInput(ClipInputKind.valueOf(v("kind")), v("source"), v("name"), v("authorizedYoutube").toBooleanStrict())
            val config = ClipJobConfig(v("localModel"), v("language"), v("target").toDouble(), v("limit").toInt(),
                v("automatic").toBooleanStrict(), v("transcriptPlan"), v("momentPlan"), readBatchOptions(p, "$key.render"), p.getProperty("$key.longVideoBase", "false").toBooleanStrict())
            ClipQueueJob(input, config, v("id"), v("created").toLong(), ClipJobStatus.valueOf(v("status")),
                ClipJobPhase.valueOf(v("phase")), v("project"), v("localFile"), v("stage"), v("progress").toFloat(), v("error"),
                p.getProperty("$key.step")?.let(ClipJobStep::valueOf) ?: ClipJobStep.SOURCE,
                p.getProperty("$key.refreshPlans", "false").toBooleanStrict(), p.getProperty("$key.notice", ""),
                if (input.kind == ClipInputKind.PROJECT) AutoClipSource(v("snapshot.timeline"), v("snapshot.clip"),
                    v("snapshot.media"), v("snapshot.track"), v("snapshot.offset").toDouble(), v("snapshot.length").toDouble(),
                    v("snapshot.path"), v("snapshot.total").toDouble()) else null,
                p.getProperty("$key.reviewId", ""))
        }.also { require(it.map { job -> job.id }.distinct().size == it.size && it.count { job -> job.status in activeClipStatuses } <= 1) }
    }

    private companion object { const val MAX_BYTES = 32L * 1024 * 1024 }
}

/** Reconfigure a paused analysis, never destructive to an in-flight export.
 * Keep the exact source, native projects, outputs and usable speech when only
 * ranking has changed. A repeated call after process death is idempotent. */
internal fun refreshQueueReview(previous: AutoClipState, config: ClipJobConfig): AutoClipState {
    if (previous.source == null) return previous
    // Retain an already chosen compatible model/fallback, including jobs
    // created under an earlier long-video threshold. Finished transcripts
    // remain valid even if their local model has since been uninstalled.
    val small = config.localModel in setOf("small", "small-q5_1")
    val modelExpected = when {
        previous.speechModel == config.localModel ||
            (small && config.longVideoBase && previous.speechModel == "base-q5_1") -> previous.speechModel
        config.longVideoBase && previous.source.length > 480 && small -> "base-q5_1"
        else -> config.localModel
    }
    val speechChanged = previous.transcriptPlanJson != config.transcriptPlan ||
        (previous.lines.isEmpty() && modelExpected.isNotBlank() && previous.speechModel != modelExpected)
    val rankChanged = speechChanged || previous.momentPlanJson != config.momentPlan ||
        previous.target != config.target || previous.limit != config.count
    if (!rankChanged) return previous
    require(previous.batch == null && previous.pending.isEmpty()) {
        "Resume or finish the pending export before changing AI settings."
    }
    return previous.copy(
        running = false, stage = "", progress = 0f, error = null, quotaPaused = false,
        lines = if (speechChanged) emptyList() else previous.lines,
        speakersAnalyzed = !speechChanged && previous.speakersAnalyzed,
        speechMetrics = if (speechChanged) null else previous.speechMetrics,
        transcriptProvider = if (speechChanged) "" else previous.transcriptProvider,
        transcriptPlanJson = config.transcriptPlan,
        speechModel = if (speechChanged) modelExpected else previous.speechModel,
        resumeToken = if (speechChanged) UUID.randomUUID().toString() else previous.resumeToken,
        drafts = if (speechChanged) previous.drafts.mapValues { (_, draft) -> draft.copy(corrections = emptyMap()) } else previous.drafts,
        needsRanking = true,
        momentProvider = "", momentPlanJson = config.momentPlan,
        automatic = if (config.automatic) AutomaticPipeline(config.target, config.count,
            (previous.automatic?.options ?: previous.jobOptions ?: config.render).copy(export = true)) else null,
        target = config.target, limit = config.count,
        jobOptions = previous.jobOptions ?: config.render
    )
}

/** Recommend a multilingual, phone-sized model rather than downloading a large
 * model because it appears first in the registry. User preference still wins. */
internal fun recommendedClipModel(totalMem: Long, lowRam: Boolean): String = when {
    lowRam || totalMem < 3_000_000_000L -> "tiny-q5_1"
    totalMem >= 5_500_000_000L -> "small-q5_1"
    else -> "base-q5_1"
}

/** Limit analysis, not file import or the source media itself. */
internal fun clipQueueAnalysisSeconds(duration: Double, fps: Double): Double {
    require(duration.isFinite() && duration > 0 && fps.isFinite() && fps > 0)
    return (kotlin.math.floor(minOf(duration, 3600.0) * fps) / fps).coerceAtMost(3600.0).also { require(it > 0) }
}
