// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import app.concat.editor.ConcatApplication
import app.concat.editor.BuildConfig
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
        it.project == path && it.status in setOf(ClipJobStatus.RUNNING, ClipJobStatus.WAITING)
    }

    fun dismissMessage() { message.value = null }

    private fun action(block: (ClipJobQueue) -> Unit) {
        try { block(requireNotNull(repository) { "The saved queue is unavailable." }) }
        catch (e: Exception) { message.value = e.message?.take(400) ?: "Queue operation failed." }
    }

    /** SAF's persistent grant lets a job continue after the user leaves the screen/restarts. */
    fun galleryInputs(uris: List<Uri>): List<ClipJobInput> = uris.distinct().take(20).map { uri ->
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
        if (YoutubeMediaLink.isYoutube(value)) {
            require(authorized) { "Confirm you have permission to download this video." }
            YoutubeMediaLink.canonical(value)
        }
        return ClipJobInput(ClipInputKind.LINK, uri.toString(), if (YoutubeMediaLink.isYoutube(value)) "YouTube video" else
            uri.path.orEmpty().substringAfterLast('/').take(100).ifBlank { "Linked video" }, authorized)
    }

    fun releaseUnusedInputs(inputs: List<ClipJobInput>) {
        for (input in inputs.filter { it.kind == ClipInputKind.GALLERY }.distinctBy { it.value }) {
            if (jobs.value.none { it.input.kind == ClipInputKind.GALLERY && it.input.value == input.value })
                runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(input.value), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    fun submit(inputs: List<ClipJobInput>, config: ClipJobConfig, startImmediately: Boolean = true): Boolean {
        return try {
            requireNotNull(repository) { "The saved queue is unavailable." }.add(inputs.map { input -> ClipQueueJob(input, config) })
            if (startImmediately) start()
            true
        } catch (e: Exception) {
            message.value = safeError(e)
            false
        }
    }

    /** Explicit cleanup, only for managed staging files with no known job/review/project reference. */
    suspend fun cleanUnusedStaging(draftAssets: List<String>): Long {
        val lease = "cleanup-" + UUID.randomUUID()
        check(!running.value && app.exports.state.value !is ExportState.Running && app.analysis.begin(lease) {}) {
            "Finish active work before cleaning storage."
        }
        try {
            val protected = mutableSetOf<String>()
            fun retain(path: String) { if (path.isNotBlank()) protected += File(path).canonicalPath }
            draftAssets.forEach(::retain)
            jobs.value.forEach { job -> retain(job.localFile); job.config.render.assets.forEach(::retain) }
            // All saved reviews, including ones whose queue record was removed.
            withContext(Dispatchers.IO) {
                File(app.filesDir, "auto-clip-reviews").listFiles().orEmpty().filter { it.extension == "properties" }.forEach { file ->
                    val review = AutoClipReviewStore(file).load() // fail closed on corrupted review
                    review.source?.path?.takeIf { File(it).isAbsolute }?.let(::retain)
                    listOf(review.jobOptions, review.automatic?.options, review.batch?.options).filterNotNull()
                        .flatMap { it.assets }.forEach(::retain)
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
                            && file.canonicalPath !in protected && !file.name.endsWith(".source.json")) {
                            val size = file.length()
                            if (file.delete()) bytes += size
                        } else if (file.isDirectory && file.list()?.isEmpty() == true) file.delete()
                    }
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
                defaultClipOptions().copy(export = true, resolution = 480, fps = 24)),
            localFile = source.absolutePath)
        requireNotNull(repository).add(listOf(job))
        start()
        return job.id
    }

    fun move(id: String, delta: Int) = action { it.move(id, delta) }
    fun retry(id: String) { action { it.requeue(id) }; start() }
    fun exportSelected(id: String) { action { it.enqueueRender(id) }; start() }

    fun remove(id: String) = action { repo ->
        val old = requireNotNull(repo.get(id))
        require(old.status != ClipJobStatus.RUNNING)
        repo.remove(id)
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
            requested = status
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
                        repo.update(job.id) { it.copy(status = final,
                            stage = when (final) {
                                ClipJobStatus.REVIEW -> "Ready to review"
                                ClipJobStatus.COMPLETE -> "Complete"
                                ClipJobStatus.PAUSED -> "Paused · resume when ready"
                                ClipJobStatus.CANCELLED -> "Cancelled · checkpoints kept"
                                else -> "Failed"
                            }, progress = if (final in setOf(ClipJobStatus.COMPLETE, ClipJobStatus.REVIEW)) 1f else it.progress,
                            error = error.take(2000)) }
                        currentId = null; requested = null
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

    private fun progress(repo: ClipJobQueue, id: String, stage: String, fraction: Float) {
        repo.progress(id, stage, fraction)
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
            if (transfer != null) progress(repo, job.id, "Downloading ${info.label} · ${(transfer.fraction * 100).toInt()}%", transfer.fraction)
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
        // Only a job's unreferenced staging directory, never general media or projects.
        withContext(Dispatchers.IO) {
            if (directory.exists()) directory.deleteRecursively()
            check(directory.mkdirs())
        }
        val file = when (job.input.kind) {
            ClipInputKind.LINK -> {
                if (YoutubeMediaLink.isYoutube(job.input.value)) {
                    require(job.input.authorizedYoutube)
                    YoutubeMediaDownload.download(app, job.input.value, directory) {
                        progress(repo, job.id, "Downloading video", it)
                    }
                } else DirectMediaDownload.download(job.input.value, directory) { copied, total ->
                    progress(repo, job.id, "Downloading video · ${copied / 1_000_000} MB",
                        if (total > 0) (copied.toDouble()/total).toFloat() else 0f)
                }
            }
            ClipInputKind.GALLERY -> withContext(Dispatchers.IO) {
                val uri = Uri.parse(job.input.value)
                require(uri.scheme == "content")
                val ext = job.input.name.substringAfterLast('.', "mp4").lowercase()
                    .takeIf { it in setOf("mp4", "mov", "mkv", "webm", "m4v", "avi", "3gp", "ts") } ?: "mp4"
                val target = File(directory, "source.$ext")
                var keep = false
                try {
                    val length = app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                    check(directory.usableSpace > maxOf(16L * 1024 * 1024, length + 16L * 1024 * 1024)) { "Not enough storage for source video." }
                    val input = app.contentResolver.openInputStream(uri) ?: error("The selected video cannot be opened.")
                    input.use { stream -> target.outputStream().buffered().use { out ->
                        DirectMediaDownload.copyBounded(stream, out, length, DirectMediaDownload.MAX_BYTES) { copied, total ->
                            progress(repo, job.id, "Copying video · ${copied / 1_000_000} MB",
                                if (total > 0) (copied.toDouble()/total).toFloat() else 0f)
                        }
                    } }
                    currentCoroutineContext().ensureActive()
                    keep = true; target
                } finally { if (!keep) target.delete() }
            }
        }
        repo.update(job.id) { it.copy(localFile = file.absolutePath) }
        return file
    }

    private suspend fun prepare(repo: ClipJobQueue, job: ClipQueueJob): AutoClipSource {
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
            require(duration <= 3600.0) { "Select a source no longer than one hour." }
            val seconds = kotlin.math.floor(duration * view.fps) / view.fps
            require(seconds > 0)
            val track = view.tracks.first().id
            view = app.api.apply(path, JSONObject().put("op", "addMomentRanges").put("mediaId", imported.id)
                .put("trackId", track).put("start", 0.0).put("ranges", JSONArray().put(JSONArray().put(0.0).put(seconds))))
            app.api.save(path)
        }
        val snapshot = AutoClipReviewStore.forProject(app.filesDir, path).load()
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
            val active = AutoClipViewModel(app, path, owner)
            vm = active
            controller = active
            val loaded = active.state.first { !it.running }
            if (requested != null) return@supervisorScope requested!!
            if (loaded.source != null) check(loaded.source == source)
            val cfg = job.config
            val plans = AiPlan.fromJson(cfg.transcriptPlan) to AiPlan.fromJson(cfg.momentPlan)
            val language = cfg.language.takeUnless { it == "auto" }
            val chosenModel = loaded.speechModel.ifBlank {
                if (cfg.longVideoBase && source.length > 600 && cfg.localModel in setOf("small", "small-q5_1")) "base-q5_1" else cfg.localModel
            }
            if (job.phase == ClipJobPhase.ANALYSIS && loaded.lines.isEmpty()) {
                val modelWait = async { ensureModel(repo, job, chosenModel) }
                while (!modelWait.isCompleted && requested == null) delay(100)
                if (requested != null) { modelWait.cancelAndJoin(); return@supervisorScope requested!! }
                modelWait.await()
            }
            tracker = launch {
                active.state.collect { st -> if (st.running) progress(repo, job.id, st.stage, st.progress) }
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
                try { if (active.state.value.source != null) active.flushReview() } finally { active.releaseQueueController() }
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
        job.project.takeIf { it.isNotBlank() }?.let { runCatching { AutoClipReviewStore.forProject(app.filesDir, it).load() }.getOrNull() }
    }
}
