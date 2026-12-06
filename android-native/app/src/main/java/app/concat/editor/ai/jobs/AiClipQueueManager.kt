// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import app.concat.editor.ConcatApplication
import app.concat.editor.BuildConfig
import app.concat.editor.R
import app.concat.editor.ai.providers.AiQuotaPaused
import app.concat.editor.ai.providers.AiPlan
import app.concat.editor.ai.providers.AiTask
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import app.concat.editor.export.ExportState
import app.concat.editor.media.DirectMediaDownload
import app.concat.editor.media.sourceVideoFormat
import app.concat.editor.media.YoutubeMediaDownload
import app.concat.editor.media.YoutubeMediaLink
import app.concat.editor.models.supportsAutoClipLanguage
import app.concat.editor.ui.editor.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/**
 * A process-owned serial scheduler. The worker creates/open native projects, invokes
 * the same Auto Clip controller as the editor, and holds one foreground lease for
 * the entire queue. No Activity, editor view model or preview is needed to render.
 * A killed process recovers RUNNING as PAUSED; user explicitly resumes.
 */
internal class AiClipQueueManager(private val app: ConcatApplication) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val opened = runCatching { ClipJobQueue(File(app.filesDir, "ai-clip-queue.properties")) }
    private val repository = opened.getOrNull()
    val jobs = repository?.jobs ?: MutableStateFlow(emptyList<ClipQueueJob>())
    val message = MutableStateFlow<String?>(when { repository == null -> "Saved AI Clip queue could not be read. Existing files are preserved."; repository.recoveredFromBackup -> "Recovered the last valid queue snapshot. Check the most recent job changes."; else -> null })
    val running = MutableStateFlow(false)
    private var worker: Job? = null
    private var acquisition: Deferred<AutoClipSource>? = null
    private var controller: AutoClipViewModel? = null
    private var currentId: String? = null
    private var requested: ClipJobStatus? = null
    private var stopAfterCurrent = false
    private var owner = ""
    private val rendering = MutableStateFlow<String?>(null)
    fun markRendering(path: String?) { rendering.value = path }

    fun isLocked(path: String): Boolean = rendering.value == path || jobs.value.any {
        it.project == path && (it.status in activeClipStatuses || it.status == ClipJobStatus.WAITING)
    }

    fun dismissMessage() { message.value = null }

    private fun action(block: (ClipJobQueue) -> Unit) {
        try { block(requireNotNull(repository) { "The saved queue is unavailable." }); describeActive() }
        catch (e: Exception) { message.value = e.message?.take(400) ?: "Queue operation failed." }
    }

    /** SAF's persistent grant lets a job continue after the user leaves the screen/restarts. */
    fun galleryInputs(uris: List<Uri>): List<ClipJobInput> = uris.distinct().also { require(it.size <= 20) { "Choose at most 20 videos." } }.map { uri ->
        require(uri.scheme == "content") { "Use the Android document picker." }
        app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val name = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()?.take(160)?.ifBlank { null } ?: "Video"
        ClipJobInput(ClipInputKind.GALLERY, uri.toString(), name)
    }

    fun linkInput(value: String, authorized: Boolean): ClipJobInput {
        require(authorized) { "Confirm you have permission to download this video." }
        val uri = DirectMediaDownload.validate(value)
        val webVideo = YoutubeMediaLink.isSupported(value)
        val canonical = if (webVideo) YoutubeMediaLink.canonical(value) else uri.toString()
        return ClipJobInput(ClipInputKind.LINK, canonical, if (webVideo) YoutubeMediaLink.providerName(value) + " video" else
            uri.path.orEmpty().substringAfterLast('/').take(100).ifBlank { "Linked video" }, authorized)
    }

    fun releaseUnusedInputs(inputs: List<ClipJobInput>) {
        for (input in inputs.filter { it.kind == ClipInputKind.GALLERY }.distinctBy { it.value }) {
            if (jobs.value.none { it.input.kind == ClipInputKind.GALLERY && it.input.value == input.value })
                runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(input.value), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    fun submit(inputs: List<ClipJobInput>, config: ClipJobConfig, startImmediately: Boolean = true, overrides: Map<String, ClipSourceOverride> = emptyMap()): Boolean {
        return try {
            requireNotNull(repository) { "The saved queue is unavailable." }.add(snapshotClipJobs(inputs, config, overrides))
            describeActive()
            if (startImmediately) start()
            true
        } catch (e: Exception) {
            message.value = safeError(e)
            false
        }
    }

    /** Called only after the originating native editor has saved and closed.
     * A waiting record is durable before the existing worker can claim it. */
    fun submitProject(job: ClipQueueJob): String? = try {
        val repo = requireNotNull(repository) { "The saved queue is unavailable." }
        require(job.input.kind == ClipInputKind.PROJECT)
        check(!isLocked(job.project)) { "This project already has active or queued AI work." }
        check(File(job.localFile).isFile) { "The selected source file is missing." }
        // Old queue records pointed at the current project alias. Pin any
        // valid previous review before this new job can replace that alias.
        val legacy = repo.jobs.value.filter { it.project == job.project && it.reviewId.isBlank() }
        if (legacy.size == 1) {
            val store = AutoClipReviewStore.forProject(app.filesDir, job.project)
            val previous = runCatching { store.load() }.getOrNull()
            if (previous?.source != null && previous.analysisId.isNotBlank()) {
                store.save(previous)
                repo.pinReview(legacy.single().id, previous.analysisId)
            }
        }
        val existing = repo.jobs.value.firstOrNull { it.reviewId == job.reviewId }
        val id = if (existing != null) {
            check((existing.sourceSnapshot == null || existing.sourceSnapshot == job.sourceSnapshot) && existing.project == job.project)
            repo.requeue(existing.id).id
        } else {
            repo.add(listOf(job))
            job.id
        }
        describeActive()
        start()
        id
    } catch (e: Exception) {
        message.value = safeError(e)
        null
    }

    private fun reviewStore(job: ClipQueueJob, path: String = job.project): AutoClipReviewStore =
        if (job.reviewId.isNotBlank()) AutoClipReviewStore.forAnalysis(app.filesDir, job.reviewId)
        else AutoClipReviewStore.forProject(app.filesDir, path)

    suspend fun clearSpeechCache() {
        val lease = "speech-cache-" + UUID.randomUUID()
        check(!running.value && app.exports.state.value !is ExportState.Running && app.analysis.beginPreview(lease) {}) {
            "Finish active jobs before clearing speech cache."
        }
        try {
            withContext(Dispatchers.IO) {
                app.transcriptCache.clear()
                val decoded = File(app.filesDir, "auto-clip-pcm")
                check(!decoded.exists() || decoded.deleteRecursively()) { "Could not clear all cached audio." }
            }
        } finally { app.analysis.finish(lease) }
    }

    /** Explicit cleanup, only for managed staging files with no known job/review/project reference. */
    suspend fun cleanUnusedStaging(draftAssets: List<String>): Long {
        val lease = "cleanup-" + UUID.randomUUID()
        check(!running.value && app.exports.state.value !is ExportState.Running && app.analysis.begin(lease) {}) {
            "Finish active work before cleaning storage."
        }
        try {
            val protected = mutableSetOf<String>()
            val resumeTokens = mutableSetOf<String>()
            val queueStaging = jobs.value.map { File(app.filesDir, "ai-clip-sources/${it.id}").canonicalPath }
            fun retain(path: String) { if (path.isNotBlank()) protected += File(path).canonicalPath }
            draftAssets.forEach(::retain)
            jobs.value.forEach { job -> retain(job.localFile); job.config.render.managedAssets.forEach(::retain) }
            // All saved reviews, including ones whose queue record was removed.
            withContext(Dispatchers.IO) {
                AutoClipReviewStore.all(app.filesDir).forEach { store ->
                    val review = store.load() // fail closed on corrupted review
                    review.source?.path?.takeIf { File(it).isAbsolute }?.let(::retain)
                    review.sourceAssetPath.takeIf { it.isNotBlank() }?.let(::retain)
                    review.resumeToken.takeIf { it.isNotBlank() }?.let { resumeTokens += it }
                    (listOf(review.jobOptions, review.automatic?.options, review.batch?.options) + review.drafts.values.map { it.renderOverride }).filterNotNull()
                        .flatMap { it.managedAssets }.forEach(::retain)
                }
            }
            val paths = (app.api.listProjects().map { it.path } + app.projectsDir.listFiles().orEmpty()
                .filter { File(it, "concat.json").isFile }.map { it.absolutePath }).distinct()
            for (path in paths) {
                // All bin media are external references and must be retained.
                val view = app.api.open(path)
                try { view.media.forEach { m -> retain(File(m.path).let { if (it.isAbsolute) it else File(path, m.path) }.path) } }
                finally { app.api.close(path, save = false) }
            }
            return withContext(Dispatchers.IO) {
                val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
                var bytes = 0L
                for (folder in listOf("ai-clip-assets", "ai-clip-sources")) {
                    val root = File(app.filesDir, folder)
                    root.walkBottomUp().filter { it != root }.forEach { file ->
                        if (file.isFile && file.lastModified() < cutoff && file.canonicalPath.startsWith(root.canonicalPath + File.separator)
                            && file.canonicalPath !in protected
                            && queueStaging.none { file.canonicalPath.startsWith(it + File.separator) }
                            && !file.name.endsWith(".source.json")) {
                            val size = file.length()
                            if (file.delete()) bytes += size
                        } else if (file.isDirectory && file.list()?.isEmpty() == true) file.delete()
                    }
                }
                // Decoded PCM is a regenerable analysis cache; retain fresh checkpoints.
                File(app.filesDir, "auto-clip-pcm").listFiles().orEmpty().filter {
                    it.lastModified() < cutoff
                }.forEach { file ->
                    val size = file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    if (file.deleteRecursively()) bytes += size
                }
                // Old remote checkpoints whose review token has been replaced or removed.
                File(app.filesDir, "auto-clip-remote").listFiles().orEmpty().filter {
                    it.name !in resumeTokens && it.lastModified() < cutoff
                }.forEach { file ->
                    val size = file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    if (file.deleteRecursively()) bytes += size
                }
                // These are downloads that never became a project source.
                app.cacheDir.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("youtube-") && it.lastModified() < cutoff }
                    .forEach { file -> val size = file.walkTopDown().filter { it.isFile }.sumOf { it.length() }; if (file.deleteRecursively()) bytes += size }
                bytes
            }
        } finally { app.analysis.finish(lease) }
    }

    /** Emulator-only entry: exercise the real persistent runner with a completed speech fixture. */
    internal fun smokeEnqueueReview(project: String, source: File, options: BatchOptions): String {
        check(BuildConfig.SMOKE)
        val local = AiPlan().json().toString()
        val job = ClipQueueJob(ClipJobInput(ClipInputKind.LINK, "https://example.invalid/smoke.mp4", "Smoke"),
            ClipJobConfig("", "id", 30.0, 1, false, local, local, options.copy(export = true)),
            project = project, localFile = source.absolutePath, phase = ClipJobPhase.RENDER)
        requireNotNull(repository).add(listOf(job))
        start()
        return job.id
    }

    /** Real local-ASR emulator gate. Input has already been copied by the test driver;
     * everything after staging, including model installation, uses the ordinary queue. */
    internal fun smokeEnqueueSource(source: File): String {
        check(BuildConfig.SMOKE)
        val local = AiPlan().json().toString()
        val job = ClipQueueJob(ClipJobInput(ClipInputKind.LINK, "https://example.invalid/speech.mp4", "Indonesian speech fixture"),
            ClipJobConfig("tiny-q5_1", "id", 15.0, 1, true, local, local,
                defaultClipOptions().copy(export = true, resolution = 480, fps = 24, localSpeakers = true)),
            localFile = source.absolutePath)
        requireNotNull(repository).add(listOf(job))
        start()
        return job.id
    }

    fun move(id: String, delta: Int) = action { it.move(id, delta) }
    fun retry(id: String) { action { it.requeue(id) }; start() }

    fun retryWithSettings(id: String, target: Double, count: Int, ranking: AiPlan, useCurrentSpeechSettings: Boolean) {
        scope.launch {
        try {
            val repo = requireNotNull(repository)
            val job = requireNotNull(repo.get(id))
            val t = if (useCurrentSpeechSettings) app.aiSettings.plan(AiTask.TRANSCRIPT) else AiPlan.fromJson(job.config.transcriptPlan)
            val m = ranking
            require(m.strategy.acceptsTarget(target)) { "Choose a duration within the strategy bounds." }
            require(!t.remote || t.routes.any { it.enabled }) { "Enable a speech provider or choose local speech in settings." }
            require(!m.remote || m.routes.any { it.enabled }) { "Enable a ranking provider or choose local ranking in settings." }
            require(!t.remote || job.config.language in setOf("auto", "id", "en")) {
                "The saved language is incompatible with the remote speech provider. Create a separate job for that language."
            }
            // Validate replacement before making the persistent state transition.
            val compatible = if (!t.remote || t.fallbackLocal)
                app.api.models().transcribers.filter { it.supportsAutoClipLanguage(job.config.language.takeUnless { it == "auto" }) }
            else emptyList()
            val selectedModel = if ((!t.remote || t.fallbackLocal) && compatible.none { it.id == job.config.localModel }) {
                val am = app.getSystemService(android.app.ActivityManager::class.java)
                val memory = android.app.ActivityManager.MemoryInfo().apply { am.getMemoryInfo(this) }
                val recommended = recommendedClipModel(memory.totalMem, am.isLowRamDevice)
                compatible.firstOrNull { it.id == recommended }?.id ?: compatible.firstOrNull()?.id
                    ?: error("No compatible local speech model.")
            } else job.config.localModel
            val cfg = job.config.copy(
                transcriptPlan = if (useCurrentSpeechSettings) t.json().toString() else job.config.transcriptPlan,
                momentPlan = m.json().toString(), localModel = selectedModel, target = target, count = count)
            if (job.project.isNotBlank()) {
                withContext(Dispatchers.IO) {
                    val previous = AutoClipReviewStore.forProject(app.filesDir, job.project).load()
                    refreshQueueReview(previous, cfg)
                }
            }
            require(repo.get(id) == job) { "The queue job changed; select retry again." }
            repo.reconfigure(id, cfg.transcriptPlan, cfg.momentPlan, cfg.localModel, cfg.target, cfg.count)
            describeActive()
            start()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { message.value = safeError(e) }
        }
    }

    private fun describeActive() {
        if (owner.isBlank()) return
        val job = jobs.value.firstOrNull { it.id == currentId }
        app.analysis.describe(owner, job?.id, job?.input?.name, jobs.value.count { it.status == ClipJobStatus.WAITING })
    }

    fun exportSelected(id: String) { action { it.enqueueRender(id) }; start() }

    fun remove(id: String) = action { repo ->
        val old = requireNotNull(repo.get(id))
        require(old.status !in activeClipStatuses)
        repo.remove(id)
        AnalysisService.clearFinished(app, id)
        // No source file deletion if a native project might refer to it. Published files
        // and project folders are exclusively managed by Concat/Android's existing UI.
        if (old.project.isBlank()) {
            File(app.filesDir, "ai-clip-sources/${old.id}").deleteRecursively()
        }
        if (old.input.kind == ClipInputKind.GALLERY && repo.jobs.value.none { it.input.kind == ClipInputKind.GALLERY && it.input.value == old.input.value }) {
            runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(old.input.value), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    fun pause(id: String) = requestStop(id, ClipJobStatus.PAUSED)
    fun cancel(id: String) = requestStop(id, ClipJobStatus.CANCELLED)

    private fun requestStop(id: String, status: ClipJobStatus) {
        if (currentId == id) {
            if (requested != null) return
            requested = status
            action { it.stopping(id) }
            app.analysis.stopping(owner, app.getString(R.string.aiClipQueue_stopping))
            val active = controller
            if (active != null && active.state.value.running) active.cancel()
            else acquisition?.cancel()
        } else action { repo ->
            val item = requireNotNull(repo.get(id))
            if (item.status == ClipJobStatus.WAITING)
                repo.update(id) { it.copy(status = status, stage = status.name.lowercase().replaceFirstChar { c -> c.uppercase() }) }
        }
    }

    fun pauseAll() {
        stopAfterCurrent = true
        currentId?.let { requestStop(it, ClipJobStatus.PAUSED) }
    }

    fun start() {
        val repo = repository ?: return
        if (running.value || worker?.isActive == true || repo.jobs.value.none { it.status == ClipJobStatus.WAITING }) return
        if (app.exports.state.value is ExportState.Running) {
            message.value = "Wait for the current export to finish, then start the queue."
            return
        }
        owner = "queue-" + UUID.randomUUID()
        if (!app.analysis.begin(owner, ::pauseAll)) {
            message.value = "Another Auto Clip operation is running. Queue saved; start it when ready."
            return
        }
        stopAfterCurrent = false
        running.value = true
        worker = scope.launch {
            try {
                while (!stopAfterCurrent) {
                    val job = repo.claim() ?: break
                    currentId = job.id; requested = null
                    AnalysisService.clearFinished(app, job.id)
                    describeActive()
                    app.analysis.update(owner, app.getString(R.string.aiClipQueue_preparing), 0f)
                    var terminal = ClipJobStatus.FAILED
                    var error = ""
                    try {
                        terminal = runJob(repo, job)
                    } catch (e: CancellationException) {
                        terminal = requested ?: ClipJobStatus.PAUSED
                        error = if (requested == null) "Interrupted; resume when ready." else ""
                    } catch (e: AiQuotaPaused) {
                        terminal = requested ?: ClipJobStatus.PAUSED
                        error = if (requested == null) safeError(e) else ""
                    } catch (e: Exception) {
                        terminal = requested ?: ClipJobStatus.FAILED
                        error = if (requested == null) safeError(e) else ""
                    } finally {
                        val final = requested ?: terminal
                        val finished = repo.update(job.id) { it.copy(status = final,
                            stage = when (final) {
                                ClipJobStatus.REVIEW -> "Ready to review"
                                ClipJobStatus.COMPLETE -> "Complete"
                                ClipJobStatus.PAUSED -> "Paused · resume when ready"
                                ClipJobStatus.CANCELLED -> "Cancelled · checkpoints kept"
                                else -> "Failed"
                            }, progress = if (final in setOf(ClipJobStatus.COMPLETE, ClipJobStatus.REVIEW)) 1f else it.progress,
                            error = error.take(2000),
                            step = when (final) {
                                ClipJobStatus.COMPLETE -> ClipJobStep.EXPORT
                                ClipJobStatus.REVIEW -> ClipJobStep.MOMENTS
                                else -> it.step
                            }) }
                        AnalysisService.notifyFinished(app, finished)
                        currentId = null; requested = null
                        describeActive()
                    }
                }
            } catch (e: Exception) {
                message.value = "Queue stopped: ${safeError(e)}"
            } finally {
                running.value = false
                app.analysis.finish(owner)
                currentId = null; requested = null
            }
        }
    }

    private fun safeError(e: Exception): String {
        // Never expose signed link queries or provider response bodies in job cards.
        return (e.message ?: "AI Clip operation failed.").replace(Regex("https?://\\S+"), "[link]").take(500)
    }

    private fun progress(repo: ClipJobQueue, id: String, stage: String, fraction: Float, step: ClipJobStep? = null) {
        val job = repo.get(id) ?: return
        if (job.status != ClipJobStatus.RUNNING) return
        repo.progress(id, stage, fraction, step)
        app.analysis.update(owner, stage, fraction)
    }

    private suspend fun ensureModel(repo: ClipJobQueue, job: ClipQueueJob, modelId: String) {
        val plan = AiPlan.fromJson(job.config.transcriptPlan)
        if (plan.remote && !plan.fallbackLocal) return
        val info = app.api.models().transcribers.firstOrNull { it.id == modelId }
            ?: error("Select a local multilingual speech model.")
        require(info.supportsAutoClipLanguage(job.config.language.takeUnless { it == "auto" })) { "Incompatible local speech model." }
        if (info.downloaded) return
        val store = app.models
        store.dismissError(); store.refresh()
        store.state.first { it.info.transcribers.any { m -> m.id == info.id } || it.error != null }
        store.state.value.error?.let { error(it) }
        store.download(info)
        store.state.first { state ->
            val transfer = state.downloads[info.id]
            if (transfer != null) progress(repo, job.id, "Downloading ${info.label} · ${(transfer.fraction * 100).toInt()}%", transfer.fraction, ClipJobStep.MODEL)
            state.info.transcribers.any { it.id == info.id && it.downloaded } || state.error != null
        }
        store.state.value.error?.let { error(it) }
        check(app.api.models().transcribers.any { it.id == info.id && it.downloaded }) { "Speech model is not installed." }
    }

    private suspend fun sourceFile(repo: ClipJobQueue, job: ClipQueueJob): File {
        val directory = File(app.filesDir, "ai-clip-sources/${job.id}")
        val existing = job.localFile.takeIf { it.isNotBlank() }?.let(::File)
        if (existing != null) {
            check(existing.isFile && existing.length() > 0) { "The saved source file is missing." }
            return existing
        }
        check(job.project.isBlank()) { "A saved project has no source checkpoint." }
        // Preserve per-job partial downloads. Downloaders own their checkpoint
        // validation and publication; an untrusted partial is never used as a source.
        withContext(Dispatchers.IO) {
            check(directory.isDirectory || directory.mkdirs())
        }
        val file = when (job.input.kind) {
            ClipInputKind.PROJECT -> error("The saved project source checkpoint is missing.")
            ClipInputKind.LINK -> {
                require(job.input.authorizedYoutube) { "Confirm authorization for this link before downloading." }
                if (YoutubeMediaLink.isSupported(job.input.value)) {
                    YoutubeMediaDownload.download(app, job.input.value, directory, persistComplete = true) {
                        progress(repo, job.id, "Downloading video", it)
                    }
                } else DirectMediaDownload.download(job.input.value, directory, persistComplete = true) { copied, total ->
                    progress(repo, job.id, "Downloading video · ${copied / 1_000_000} MB",
                        if (total > 0) (copied.toDouble()/total).toFloat() else 0f)
                }
            }
            ClipInputKind.GALLERY -> withContext(Dispatchers.IO) {
                val uri = Uri.parse(job.input.value)
                require(uri.scheme == "content")
                val ext = job.input.name.substringAfterLast('.', "mp4").lowercase()
                    .takeIf { it in setOf("mp4", "mov", "mkv", "webm", "m4v", "avi", "3gp", "ts") } ?: "mp4"
                // Legacy releases wrote directly to source.<ext>. A new name
                // distinguishes atomically completed copies from old torn files.
                val target = File(directory, "source-complete.$ext")
                if (target.isFile && target.length() > 0) return@withContext target
                val partial = File(directory, "source.$ext.part")
                check(!partial.exists() || partial.delete()) { "Could not reset incomplete source copy." }
                try {
                    val length = app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                    // Locally selected documents need not obey the network's 1GB cap.
                    // Leave storage for decoding/export, while bounding unknown-size streams.
                    val available = directory.usableSpace
                    val reserve = maxOf(128L * 1024 * 1024, available / 10)
                    val limit = available - reserve
                    require(limit > 0 && (length < 0 || length <= limit)) { "Not enough storage for source video." }
                    val input = app.contentResolver.openInputStream(uri) ?: error("The selected video cannot be opened.")
                    input.use { stream -> FileOutputStream(partial).use { raw ->
                        val out = raw.buffered()
                        DirectMediaDownload.copyBounded(stream, out, length, limit) { copied, total ->
                            progress(repo, job.id, "Copying video · ${copied / 1_000_000} MB",
                                if (total > 0) (copied.toDouble()/total).toFloat() else 0f)
                        }
                        out.flush()
                        raw.fd.sync()
                    } }
                    currentCoroutineContext().ensureActive()
                    Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    target
                } finally { if (partial.exists()) partial.delete() }
            }
        }
        repo.update(job.id) { it.copy(localFile = file.absolutePath) }
        return file
    }

    private suspend fun prepare(repo: ClipJobQueue, job: ClipQueueJob): AutoClipSource {
        job.sourceSnapshot?.let { snapshot ->
            val saved = withContext(Dispatchers.IO) { reviewStore(job).load() }
            check(saved.source == null || saved.source == snapshot) { "Saved analysis source does not match this job." }
            if (saved.lines.isNotEmpty() && (!job.refreshPlans || refreshQueueReview(saved, job.config).lines.isNotEmpty())) return snapshot
            check(job.phase == ClipJobPhase.ANALYSIS) { "Saved analysis is unavailable." }
            app.api.open(job.project)
            check(snapshot.matches(app.api.get(job.project))) { "Saved source changed. Create a new job to analyze the changed video." }
            check(File(job.localFile).isFile) { "The selected source file is missing." }
            return snapshot
        }
        // A completed transcript belongs to its saved analysis, not a mutable timeline.
        if (job.project.isNotBlank()) {
            val saved = withContext(Dispatchers.IO) { reviewStore(job).load() }
            if (saved.source != null && saved.lines.isNotEmpty() &&
                (!job.refreshPlans || refreshQueueReview(saved, job.config).lines.isNotEmpty())) return saved.source
        }
        val file = sourceFile(repo, job)
        var path = requireNotNull(repo.get(job.id)).project
        val name = ("AI Clip " + job.input.name.substringBeforeLast('.').take(40) + " " + job.id.take(8))
            .replace(Regex("[^A-Za-z0-9 _-]"), "_")
        if (path.isBlank()) {
            val matching = app.api.listProjects().filter { it.name == name && File(it.path).isDirectory }
            require(matching.size <= 1) { "Ambiguous recovered project. Inspect it before retrying." }
            path = if (matching.size == 1) matching.single().path.also { app.api.open(it) }
                else {
                    val format = sourceVideoFormat(app.api.request(JSONObject().put("method", "media.probe").put("path", file.absolutePath)) as JSONObject)
                    app.api.createProject(app.projectsDir.absolutePath, name, format.width, format.height, format.rateNum, format.rateDen)
                }
            repo.update(job.id) { it.copy(project = path) }
        } else app.api.open(path)
        var view = app.api.get(path)
        val videos = view.clips.filter { it.kind == ClipKind.Video }
        if (videos.isEmpty()) {
            val imported = view.media.firstOrNull { it.path == file.absolutePath || File(it.path).name == file.name }
                ?: run {
                    view = app.api.import(path, file.absolutePath)
                    view.media.firstOrNull { it.id == view.createdId } ?: error("No imported source media.")
                }
            val duration = requireNotNull(imported.duration) { "Not a video with a readable duration." }
            val seconds = clipQueueAnalysisSeconds(duration, view.fps)
            if (duration > 3600.0) repo.update(job.id) {
                it.copy(notice = app.getString(R.string.aiClipQueue_source_first_hour))
            }
            require(seconds > 0)
            val track = view.tracks.first().id
            view = app.api.apply(path, JSONObject().put("op", "addMomentRanges").put("mediaId", imported.id)
                .put("trackId", track).put("start", 0.0).put("ranges", JSONArray().put(JSONArray().put(0.0).put(seconds))))
            app.api.save(path)
        }
        val snapshot = reviewStore(job, path).load()
        val candidate = snapshot.source ?: view.clips.firstOrNull { it.kind == ClipKind.Video }?.let { AutoClipSource.capture(view, it.id) }
        requireNotNull(candidate) { "No normal-speed source clip." }
        check(candidate.matches(view)) { "Saved source changed. Create a new job to analyze the changed video." }
        return candidate
    }

    private suspend fun runJob(repo: ClipJobQueue, job: ClipQueueJob): ClipJobStatus = supervisorScope {
        var path = job.project
        var tracker: Job? = null
        var vm: AutoClipViewModel? = null
        try {
            acquisition = async { prepare(repo, job) }
            val source = checkNotNull(acquisition).await()
            acquisition = null
            path = requireNotNull(repo.get(job.id)).project
            if (requested != null) return@supervisorScope requested!!
            if (job.sourceSnapshot != null) withContext(Dispatchers.IO) {
                // Publish the new analysis pointer only once; retries and old
                // completed jobs always use their own immutable analysis ID.
                if (reviewStore(job).load().source == null) {
                    require(job.phase == ClipJobPhase.ANALYSIS)
                    AutoClipReviewStore.forProject(app.filesDir, path).save(seedProjectReview(job))
                }
            }
            if (job.refreshPlans) {
                withContext(Dispatchers.IO) {
                    val store = reviewStore(job, path)
                    val previous = store.load()
                    val revised = refreshQueueReview(previous, job.config)
                    if (revised != previous) store.save(revised)
                }
                repo.update(job.id) { it.copy(refreshPlans = false) }
            }
            if (requested != null) return@supervisorScope requested!!
            val active = AutoClipViewModel(app, path, owner, analysisId = job.reviewId.takeIf { it.isNotBlank() })
            vm = active
            controller = active
            val loaded = active.state.first { !it.running }
            if (requested != null) return@supervisorScope requested!!
            if (loaded.source != null) check(loaded.source == source)
            val cfg = job.config
            val plans = AiPlan.fromJson(cfg.transcriptPlan) to AiPlan.fromJson(cfg.momentPlan)
            val language = cfg.language.takeUnless { it == "auto" }
            val chosenModel = loaded.speechModel.ifBlank {
                if (cfg.longVideoBase && source.length > 480 && cfg.localModel in setOf("small", "small-q5_1")) "base-q5_1" else cfg.localModel
            }
            if (job.phase == ClipJobPhase.ANALYSIS && loaded.lines.isEmpty()) {
                progress(repo, job.id, "Preparing speech model", 0f, ClipJobStep.MODEL)
                val modelWait = async { ensureModel(repo, job, chosenModel) }
                while (!modelWait.isCompleted && requested == null) delay(100)
                if (requested != null) { modelWait.cancelAndJoin(); return@supervisorScope requested!! }
                modelWait.await()
            }
            tracker = launch {
                active.state.collect { st ->
                    if (st.running) {
                        val step = when {
                            st.batch != null || job.phase == ClipJobPhase.RENDER -> ClipJobStep.EXPORT
                            st.lines.isNotEmpty() -> ClipJobStep.MOMENTS
                            else -> ClipJobStep.TRANSCRIPT
                        }
                        progress(repo, job.id, st.stage, st.progress, step)
                    }
                }
            }
            when {
                loaded.batch != null -> active.resumeBatch(null)
                job.phase == ClipJobPhase.RENDER -> {
                    require(loaded.source != null && loaded.candidates.isNotEmpty()) { "No saved review for export." }
                    val chosen = loaded.candidates.filter { it.id in (loaded.selected ?: loaded.candidates.map { m -> m.id }.toSet()) }
                    require(chosen.isNotEmpty()) { "Choose at least one moment in the native review." }
                    val opts = (loaded.jobOptions ?: cfg.render).copy(export = true)
                    active.separateOutputs(null, chosen, true, opts.captions, opts.style, opts.placement,
                        opts.title, opts.watermark, opts.zoom, optionsOverride = opts)
                }
                loaded.automatic != null -> active.resumeAutomatic(null)
                loaded.source == null -> {
                    if (cfg.automatic) active.startAutomatic(null, source, chosenModel.ifBlank { null }, language,
                        AutomaticPipeline(cfg.target, cfg.count, cfg.render.copy(export = true)), plans.first, plans.second)
                    else active.startQueuedReview(source, chosenModel.ifBlank { null }, language, cfg.target, cfg.count,
                        plans.first, plans.second, cfg.render)
                }
                loaded.candidates.isEmpty() -> active.resumeQueuedReview()
            }
            var done = active.state.first { !it.running }
            // A previous "create projects" batch may have been paused before the
            // queued export request. Finish it and publish its same selected IDs.
            if (requested == null && done.error == null && job.phase == ClipJobPhase.RENDER &&
                loaded.batch?.options?.export == false && done.batch == null) {
                val previous = requireNotNull(loaded.batch)
                val opts = previous.options.copy(export = true)
                val chosen = done.candidates.filter { it.id in previous.ids }
                active.separateOutputs(null, chosen, true, opts.captions, opts.style, opts.placement,
                    opts.title, opts.watermark, opts.zoom, optionsOverride = opts)
                done = active.state.first { !it.running }
            }
            active.flushReview()
            if (requested != null) return@supervisorScope requested!!
            done.error?.takeIf { it.isNotBlank() }?.let { if (done.quotaPaused) throw AiQuotaPaused(it) else error(it) }
            check(done.candidates.isNotEmpty()) { "No moments were found." }
            if (cfg.automatic || job.phase == ClipJobPhase.RENDER) {
                val expectedIds = if (job.phase == ClipJobPhase.RENDER)
                    (loaded.batch?.ids?.toSet() ?: loaded.selected ?: loaded.candidates.map { it.id }.toSet())
                    else done.candidates.take(cfg.count).map { it.id }.toSet()
                check(done.batch == null && done.automatic == null && expectedIds.isNotEmpty() &&
                    expectedIds.all { id -> done.outputs.any { it.id == id && it.published.isNotBlank() } }) {
                    "Export incomplete; resume the saved batch."
                }
                ClipJobStatus.COMPLETE
            } else ClipJobStatus.REVIEW
        } finally {
            acquisition = null
            withContext(NonCancellable) {
            try {
            tracker?.cancelAndJoin()
            // Controller cancellation calls native cancel and waits for its terminal event.
            vm?.let { active ->
                if (active.state.value.running) { active.cancel(); active.state.first { !it.running } }
                try {
                    if (active.state.value.source != null) {
                        active.flushReview()
                        val reviewId = active.state.value.analysisId
                        if (reviewId.isNotBlank()) repo.pinReview(job.id, reviewId)
                    }
                } finally { active.releaseQueueController() }
            }
            } finally {
            controller = null
            markRendering(null)
            val closing = repo.get(job.id)?.project?.ifBlank { path }.orEmpty()
            if (closing.isNotBlank()) runCatching { app.api.close(closing, save = false) }
            }
            }
        }
    }

    suspend fun review(job: ClipQueueJob): AutoClipState? = withContext(Dispatchers.IO) {
        job.project.takeIf { it.isNotBlank() }?.let { runCatching { reviewStore(job, it).load() }.getOrNull() }
    }
}
