// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.app.Application
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.api.*
import app.concat.editor.ai.providers.AiEngine
import app.concat.editor.ai.providers.AiTask
import app.concat.editor.ai.providers.AiWaitContext
import app.concat.editor.ai.providers.AiDiagnostics
import app.concat.editor.ai.providers.AiQuotaPaused
import app.concat.editor.ai.providers.Kata
import app.concat.editor.ai.providers.runAiPlan
import app.concat.editor.concat
import app.concat.editor.media.StripKey
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.timecode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal fun AutoClipSource.matches(view: ProjectView) = AutoClipSource.capture(view, clip) == this

internal fun AutoClipSource.Companion.capture(view: ProjectView, id: String): AutoClipSource? {
    val c = view.clip(id) ?: return null
    val m = view.mediaOf(c) ?: return null
    val total = m.duration ?: return null
    if (c.kind != ClipKind.Video || c.speed != 1.0) return null
    return runCatching {
        AutoClipSource(view.timelineId, c.id, c.mediaId, c.trackId, c.sourceStart, c.duration, m.path, total)
    }.getOrNull()
}

private fun ProjectView.reviewClips() = clips.filter { it.kind == ClipKind.Video }.map {
    ReviewClip(it.id, it.mediaId, it.trackId, it.sourceStart, it.duration, it.start)
}

internal class AutoClipViewModel(application: Application, private val path: String) : AndroidViewModel(application) {
    private val api = application.concat.api
    private val ai = application.concat.aiSettings
    private val remoteRoot = File(application.filesDir, "auto-clip-remote")
    private val workRoot = File(application.cacheDir, "auto-clip-remote")
    private val store = AutoClipReviewStore(File(File(application.filesDir, "auto-clip-reviews"),
        MessageDigest.getInstance("SHA-256").digest(File(path).absolutePath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) } + ".properties"))
    private val disk = Mutex()
    val state = MutableStateFlow(AutoClipState(running = true, stage = "Loading review"))
    private val tracker = JobTracker("captions", ::event)
    private var remoteJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                state.value = withContext(Dispatchers.IO) { store.load() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.value = AutoClipState(error = "Saved review could not be restored. Start a new analysis to replace it.") }
        }
        viewModelScope.launch { api.rawEvents.collect { tracker.offer(it) } }
    }

    private suspend fun checkpoint() = disk.withLock {
        val snapshot = state.value
        withContext(Dispatchers.IO) { store.save(snapshot) }
    }

    fun persistReview() {
        if (state.value.stage == "Loading review" && state.value.running) return
        viewModelScope.launch {
            try { checkpoint() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.update { it.copy(error = "Could not save Auto Clip review.") } }
        }
    }

    private fun event(value: JSONObject) {
        when (value.optString("event")) {
            "captions.progress" -> state.update { it.copy(stage = value.optString("stage"),
                progress = value.optDouble("fraction", 0.0).toFloat().coerceIn(0f, 1f)) }
            "captions.done" -> {
                tracker.stop()
                val lines = CaptionSegment.list(value.optJSONArray("segments")).map { SpeechLine(it.start, it.end, it.text) }
                state.update { it.copy(running = false, lines = lines, transcriptProvider = "Local speech", error = if (lines.isEmpty()) "No speech found." else null) }
                persistReview()
            }
            "captions.failed" -> {
                tracker.stop()
                state.update { it.copy(running = false, error = if (value.wasCancelled()) "Transcription cancelled. Start a new analysis to try again." else value.errorMessage("Transcription failed.")) }
                persistReview()
            }
        }
    }

    fun start(source: AutoClipSource, model: String?, language: String?) {
        if (state.value.running || state.value.pending.isNotEmpty()) return
        state.value = AutoClipState(source, running = true, stage = "Transcribing",
            speechModel = model.orEmpty(), language = language ?: "auto", resumeToken = UUID.randomUUID().toString())
        runTranscription()
    }

    fun resumeTranscription() {
        val before = state.value
        if (before.running || before.source == null || before.lines.isNotEmpty() || before.pending.isNotEmpty()) return
        state.update { it.copy(running = true, stage = "Transcribing", progress = 0f, error = null,
            resumeToken = it.resumeToken.ifBlank { UUID.randomUUID().toString() }) }
        runTranscription()
    }

    private suspend fun startNative(snapshot: AutoClipState, source: AutoClipSource) {
        require(snapshot.speechModel.isNotBlank()) { "Download a local speech model or configure remote ASR." }
        check(source.matches(api.get(path))) { "Source changed. Select it again." }
        tracker.expect()
        withContext(NonCancellable) {
            tracker.start(api.captionsTranscribe(path, source.clip, snapshot.speechModel,
                snapshot.language.takeUnless { it == "auto" }))
        }
    }

    /** The same source stream/window as native Whisper, not an arbitrary media upload. */
    private suspend fun remoteAudio(source: AutoClipSource, snapshot: AutoClipState,
        plan: app.concat.editor.ai.providers.AiPlan): app.concat.editor.ai.providers.AiResult<List<SpeechLine>> {
        require(source.length <= 3600.0) { "Remote ASR supports up to one hour per source clip." }
        val work = withContext(Dispatchers.IO) {
            workRoot.mkdirs()
            java.nio.file.Files.createTempDirectory(workRoot.toPath(), "audio-").toFile()
        }
        val pcm = File(work, "source.pcm")
        val chunk = File(work, "chunk.pcm")
        val resume = File(remoteRoot, snapshot.resumeToken)
        try {
            withContext(Dispatchers.IO) {
                pcm.outputStream().buffered().use { output ->
                    var from = 0.0
                    while (from < source.length - 0.00001) {
                        currentCoroutineContext().ensureActive()
                        check(source.matches(api.get(path))) { "Source changed during audio decode." }
                        val count = minOf(60.0, source.length - from)
                        api.captionsAudioChunk(path, source.clip, from, count, chunk.absolutePath)
                        check(chunk.length() == kotlin.math.round(count * 16000).toLong() * 4) { "Incomplete decoded audio window." }
                        chunk.inputStream().use { it.copyTo(output) }
                        from += count
                        state.update { it.copy(stage = "Decoding source audio", progress = (from / source.length).toFloat()) }
                    }
                }
                check(pcm.length() > 0)
                resume.mkdirs()
            }
            return withContext(AiWaitContext { stage -> state.update { it.copy(stage = stage) } }) {
                runAiPlan(plan.copy(fallbackLocal = false), "Local speech",
                    local = { error("Remote plan required.") },
                    onAttempt = { label -> state.update { it.copy(stage = label, progress = 0f) } },
                    remote = { route ->
                        AiEngine.transcribe(route, ai.key(route), pcm, snapshot.language, work, resume) { progress ->
                            state.update { it.copy(progress = progress / 100f) }
                        }.map { SpeechLine(it.a, it.b, it.w) }
                    })
            }
        } finally { withContext(NonCancellable + Dispatchers.IO) { work.deleteRecursively() } }
    }

    private fun runTranscription() {
        val snapshot = state.value
        val source = snapshot.source ?: return
        remoteJob = viewModelScope.launch {
            try {
                check(source.matches(api.get(path))) { "Source changed. Select it again." }
                checkpoint()
                val plan = ai.plan(AiTask.TRANSCRIPT)
                if (!plan.remote) { startNative(snapshot, source); return@launch }
                val result = try { remoteAudio(source, snapshot, plan) }
                catch (e: CancellationException) { throw e }
                catch (e: AiQuotaPaused) { throw e }
                catch (e: Exception) {
                    if (!plan.fallbackLocal) throw e
                    state.update { it.copy(stage = "Local fallback") }
                    startNative(snapshot, source)
                    return@launch
                }
                state.update { it.copy(running = false, lines = result.value, transcriptProvider = result.source,
                    error = if (result.value.isEmpty()) "No speech found." else null) }
                checkpoint()
                withContext(Dispatchers.IO) { File(remoteRoot, snapshot.resumeToken).deleteRecursively() }
            } catch (e: CancellationException) {
                val job = tracker.job
                tracker.stop()
                if (job != null) withContext(NonCancellable) { runCatching { api.captionsCancel(job) } }
                state.update { it.copy(running = false, error = "Transcription cancelled. Resume to retry.") }
                throw e
            } catch (e: Exception) {
                tracker.stop()
                state.update { it.copy(running = false, error = AiDiagnostics.describe(e)) }
            }
        }
    }

    fun cancel() {
        if (remoteJob?.isActive == true) { remoteJob?.cancel(); return }
        val id = tracker.job ?: return
        viewModelScope.launch {
            try { api.captionsCancel(id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.update { it.copy(error = "Could not cancel transcription.") } }
        }
    }

    fun rank(target: Double, count: Int) {
        val before = state.value
        val source = before.source ?: return
        if (before.running || before.lines.isEmpty() || before.pending.isNotEmpty()) return
        state.update { it.copy(running = true, stage = "Ranking moments", progress = 0f, error = null) }
        remoteJob = viewModelScope.launch {
            try {
                check(source.matches(api.get(path))) { "Source changed. Start a new analysis." }
                val plan = ai.plan(AiTask.MOMENT)
                val result = withContext(AiWaitContext { stage -> state.update { it.copy(stage = stage) } }) {
                    runAiPlan(plan, "Local",
                        local = { withContext(Dispatchers.Default) { findMoments(before.lines, source.length, target, count) } },
                        onAttempt = { label -> state.update { it.copy(stage = label, progress = 0f) } },
                        remote = { route ->
                            val lines = before.lines.filter { it.text.isNotBlank() }
                            require(lines.isNotEmpty() && lines.all { it.start.isFinite() && it.end.isFinite() &&
                                it.start >= 0 && it.end >= it.start && it.end <= source.length + 0.001 } &&
                                lines.zipWithNext().all { (a,b) -> b.start >= a.start && b.end >= a.end }) {
                                "Invalid transcript timing; transcribe again."
                            }
                            AiEngine.moments(route, ai.key(route), lines.map { Kata(it.text, it.start, it.end) },
                                target, plan.customPrompt, count) { progress ->
                                state.update { it.copy(progress = progress / 100f) }
                            }.map { MomentCandidate(it.a, it.b, it.teks, it.skor, it.judul, it.alasan) }
                                .filter { it.end <= source.length + 0.001 }
                        })
                }
                val ids = result.value.map { it.id }.toSet()
                state.update { it.copy(running = false, candidates = result.value, momentProvider = result.source,
                    trims = it.trims.filterKeys { key -> key in ids }, target = target, limit = count,
                    error = if (result.value.isEmpty()) "No moments match this duration. Try a shorter target." else null) }
                checkpoint()
            } catch (e: CancellationException) {
                state.update { it.copy(running = false, error = "Ranking cancelled.") }; throw e
            } catch (e: Exception) {
                state.update { it.copy(running = false, error = AiDiagnostics.describe(e)) }
            }
        }
    }

    fun setTrim(moment: MomentCandidate, trim: MomentTrim?) {
        val id = moment.id
        if (state.value.running || state.value.pending.isNotEmpty() || moment !in state.value.candidates) return
        if (trim != null && !trim.inside(id)) return
        state.update { it.copy(trims = if (trim == null) it.trims - id else it.trims + (id to trim)) }
    }

    fun reset() {
        if (state.value.running || state.value.pending.isNotEmpty()) return
        val token = state.value.resumeToken
        state.value = AutoClipState()
        persistReview()
        if (token.isNotBlank()) viewModelScope.launch(Dispatchers.IO) { File(remoteRoot, token).deleteRecursively() }
    }

    /** Called only after the actual project is open. No guesses from a stale UI. */
    fun reconcile(editor: EditorViewModel, view: ProjectView) {
        val before = state.value
        val source = before.source ?: return
        if (before.running || before.pending.isEmpty() || view.timelineId != source.timeline) return
        state.update { it.copy(running = true, stage = "Recovering last append") }
        editor.edit("Recover Auto Clip") {
            try {
                val current = api.get(path)
                check(current.timelineId == source.timeline) { "Open the source timeline to recover the previous append." }
                when (val recovered = recoverMomentAppend(source, before.pending, current.reviewClips())) {
                    AppendRecovery.NotApplied -> state.update { it.copy(pending = emptyList(), error = null) }
                    is AppendRecovery.Applied -> {
                        api.save(path)
                        state.update { it.copy(receipts = it.receipts + recovered.receipts, pending = emptyList(), error = null) }
                    }
                    AppendRecovery.Ambiguous -> state.update { it.copy(error = "Previous append has ambiguous timeline matches. Existing review is preserved; inspect or undo the timeline before retrying recovery.") }
                }
                checkpoint()
                current
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                state.update { it.copy(error = "Could not recover or save the prior append. Retry recovery before adding more.") }
                null
            } finally { state.update { it.copy(running = false) } }
        }
    }

    fun append(editor: EditorViewModel, chosen: List<MomentCandidate>, done: (String?) -> Unit) {
        val review = state.value
        val source = review.source
        if (source == null || chosen.isEmpty() || review.running || review.pending.isNotEmpty() ||
            chosen.any { it !in review.candidates }) {
            done("Pick moments that have not been added.")
            return
        }
        state.update { it.copy(running = true, stage = "Adding moments", error = null) }
        editor.edit("Auto Clip") {
            var applied: ProjectView? = null
            try {
                val view = api.get(path)
                check(source.matches(view)) { "Source changed. Start a new analysis." }
                val existing = view.clips.filter { it.mediaId == source.media }.map { it.id }.toSet()
                check(chosen.none { review.added(it, existing) }) { "A selected moment is already on the timeline." }
                val plan = planMomentAppend(source, view.fps, view.duration, chosen, review.trims)
                state.update { it.copy(pending = plan) }
                checkpoint()
                val command = JSONObject().put("op", "addMomentRanges").put("mediaId", source.media)
                    .put("trackId", source.track).put("start", plan.first().timelineStart)
                    .put("ranges", JSONArray().apply {
                        plan.forEach { put(JSONArray().put(it.sourceStart).put(it.duration)) }
                    })
                val result = api.apply(path, command)
                applied = result
                val recovered = recoverMomentAppend(source, plan, result.reviewClips()) as? AppendRecovery.Applied
                    ?: error("Added clips could not be identified. Recover the pending append before retrying.")
                api.save(path)
                state.update { it.copy(receipts = it.receipts + recovered.receipts, pending = emptyList()) }
                checkpoint()
                done(null)
                result
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val message = e.message ?: "Could not append moments."
                state.update { it.copy(error = message) }
                done(message)
                applied ?: runCatching { api.get(path) }.getOrNull()
            } finally { state.update { it.copy(running = false) } }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AutoClipAddon(model: AutoClipViewModel, editor: EditorViewModel, preferred: String?, close: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val editing by editor.ui.collectAsStateWithLifecycle()
    val store = editor.models
    val models by store.state.collectAsStateWithLifecycle()
    val view = editing.view
    val source = state.source
    val clips = view?.clips.orEmpty().filter { view?.let { v -> AutoClipSource.capture(v, it.id) } != null }
    var clipId by remember { mutableStateOf(preferred) }
    var speechModel by remember { mutableStateOf<String?>(null) }
    var language by remember { mutableStateOf<String?>(null) }
    var target by remember(state.target) { mutableDoubleStateOf(state.target) }
    var count by remember(state.limit) { mutableIntStateOf(state.limit) }
    val actualIds = view?.clips.orEmpty().filter { it.mediaId == source?.media }.map { it.id }.toSet()
    val available = state.candidates.filterNot { state.added(it, actualIds) }
    var checked by remember(state.candidates) { mutableStateOf(available.map { it.id }.toSet()) }
    val selected = available.filter { it.id in checked }
    var expanded by remember { mutableStateOf<MomentId?>(null) }
    val sourceValid = view != null && source?.matches(view) == true
    val busy = state.running || editing.busy
    val needsRecovery = state.pending.isNotEmpty()
    val canReview = !busy && !needsRecovery && sourceValid
    val app = LocalContext.current.applicationContext.concat
    val media = app.media
    val transcriptPlan = remember { app.aiSettings.plan(AiTask.TRANSCRIPT) }
    val momentPlan = remember { app.aiSettings.plan(AiTask.MOMENT) }
    LaunchedEffect(Unit) { store.refresh() }
    DisposableEffect(editor) { onDispose { editor.stopMomentPreview(); model.persistReview() } }
    LaunchedEffect(clips, preferred, source) {
        clipId = source?.clip ?: preferred?.takeIf { id -> clips.any { it.id == id } }
            ?: clipId?.takeIf { id -> clips.any { it.id == id } } ?: clips.firstOrNull()?.id
    }
    LaunchedEffect(models.info.transcribers) {
        if (models.info.transcribers.none { it.id == speechModel && it.downloaded })
            speechModel = models.info.transcribers.firstOrNull { it.downloaded }?.id
    }
    LaunchedEffect(view, state.pending) {
        if (view != null && !editing.busy) model.reconcile(editor, view)
    }
    val pick = view?.let { v -> clipId?.let { AutoClipSource.capture(v, it) } }
    ToolPanel("Auto Clip", onClose = { if (state.stage != "Adding moments" || !state.running) close() }, scroll = false) {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.running && source == null) {
                Text(state.stage, color = ConcatColors.fg)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (source == null) {
                Text("Video", style = ConcatType.heading)
                if (clips.isEmpty()) Text("Import a video at normal speed.", color = ConcatColors.fgMuted)
                clips.forEach { clip ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(clipId == clip.id, { clipId = clip.id }, enabled = !busy)
                        Text(clip.name.ifBlank { "Video" } + " · " + timecode(clip.duration, view?.fps ?: 30.0))
                    }
                }
                if (transcriptPlan.remote) {
                    Text("Remote ASR · " + transcriptPlan.routes.filter { it.enabled }.joinToString { it.label }.ifBlank { "No active route" },
                        color = ConcatColors.accent, style = ConcatType.label)
                    Text("Audio will be sent to your configured provider.", color = ConcatColors.fgMuted)
                }
                Text(if (transcriptPlan.remote) "Local speech model (fallback)" else "Local speech model", style = ConcatType.heading)
                models.info.transcribers.forEach { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(speechModel == item.id, { speechModel = item.id }, enabled = item.downloaded && !busy)
                        Text(item.label, Modifier.weight(1f))
                        if (!item.downloaded) TextButton(onClick = { store.download(item) }) { Text("Download") }
                    }
                }
                Text("Language", style = ConcatType.heading)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(null to "Auto", "id" to "Indonesia", "en" to "English").forEach { (code, label) ->
                        FilterChip(language == code, { language = code }, label = { Text(label) }, enabled = !busy)
                    }
                }
                Button(onClick = { if (pick != null) model.start(pick, speechModel, language) },
                    enabled = !busy && pick != null && (transcriptPlan.remote && transcriptPlan.routes.any { it.enabled } || models.info.transcribers.any { it.id == speechModel && it.downloaded }),
                    modifier = Modifier.fillMaxWidth()) { Text("Transcribe video") }
            } else {
                if (state.running) {
                    Text(state.stage, style = ConcatType.heading)
                    if (state.stage == "Ranking moments" || state.stage == "Adding moments" || state.stage == "Recovering last append") {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    }
                    if (state.stage !in listOf("Adding moments", "Recovering last append", "Loading review")) {
                        TextButton(onClick = model::cancel) { Text("Cancel") }
                    }
                } else {
                    if (!sourceValid) Text("The original source clip was changed or removed. Restore it with Undo or start a new analysis.", color = ConcatColors.warn)
                    if (needsRecovery) {
                        Text("A previous append must be recovered before adding more moments.", color = ConcatColors.warn)
                        OutlinedButton(onClick = { view?.let { model.reconcile(editor, it) } },
                            enabled = view?.timelineId == source.timeline && !editing.busy) { Text("Retry recovery") }
                    } else if (state.lines.isEmpty()) {
                        Text("No completed transcript is available.", color = ConcatColors.fgMuted)
                        Button(onClick = model::resumeTranscription, enabled = canReview) { Text("Resume transcription") }
                    } else {
                        if (state.transcriptProvider.isNotBlank()) Text("Transcript · ${state.transcriptProvider}", color = ConcatColors.fgMuted)
                        Text(if (momentPlan.remote) "Remote ranking · " + momentPlan.routes.filter { it.enabled }.joinToString { it.label }.ifBlank { "No active route" } else "Local ranking",
                            color = ConcatColors.fgMuted, style = ConcatType.label)
                        Text("Target duration", style = ConcatType.heading)
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(15, 30, 45, 60, 90).forEach { seconds ->
                                FilterChip(target == seconds.toDouble(), { target = seconds.toDouble() },
                                    label = { Text("${seconds}s") }, enabled = canReview)
                            }
                        }
                        Text("Maximum clips: $count")
                        Slider(count.toFloat(), { count = it.toInt() }, valueRange = 1f..6f, steps = 4, enabled = canReview)
                        Button(onClick = { model.rank(target, count) }, enabled = canReview) { Text("Find moments") }
                    }
                    if (state.candidates.isNotEmpty()) {
                        Text("Review moments · ${selected.size} selected", style = ConcatType.heading)
                        Text("${state.momentProvider.ifBlank { "Local" }} ranking · Scores are estimates, not predictions of views.", color = ConcatColors.fgMuted, style = ConcatType.label)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(1, 3, 6).forEach { limit ->
                                TextButton(onClick = { checked = available.take(limit).map { it.id }.toSet() },
                                    enabled = canReview && available.size >= limit) { Text("Top $limit") }
                            }
                        }
                        state.candidates.forEachIndexed { index, moment ->
                            val added = state.added(moment, actualIds)
                            val trim = state.trims[moment.id]
                            val actual = moment.withTrim(trim)
                            val fps = view?.fps ?: 30.0
                            val clip = view?.clip(source.clip)
                            val preview = if (sourceValid && clip != null) runCatching {
                                momentPreviewRange(source, moment, trim, fps, clip.start)
                            }.getOrNull() else null
                            val file = File(source.path).let { if (it.isAbsolute) it else File(editor.path, source.path) }
                            // One still per original candidate, not per slider movement.
                            val version = media.version
                            val thumb = if (sourceValid) remember(version, file, moment.id) {
                                media.strip(StripKey(file.absolutePath, source.offset + moment.start,
                                    (source.offset + moment.end).coerceAtMost(source.total), 1, 96))
                            } else null
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                    .background(ConcatColors.raised).padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Checkbox(checked = !added && moment.id in checked,
                                        onCheckedChange = { yes -> checked = if (yes) checked + moment.id else checked - moment.id },
                                        enabled = canReview && !added)
                                    Box(Modifier.size(width = 76.dp, height = 54.dp).clip(RoundedCornerShape(6.dp))
                                        .background(ConcatColors.well), contentAlignment = Alignment.Center) {
                                        if (thumb != null) Image(thumb, "Moment ${index + 1} thumbnail",
                                            Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                        else Text("Preview", color = ConcatColors.fgMuted, style = ConcatType.caption)
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(moment.title.ifBlank { "Moment ${index + 1}" },
                                            color = ConcatColors.fg, style = ConcatType.heading)
                                        Text(if (added) "Added to timeline" else "Score ${moment.score}",
                                            color = if (added) ConcatColors.green else ConcatColors.accent, style = ConcatType.label)
                                        Text("%.1f–%.1f s · %.1f s".format(actual.start, actual.end, actual.end - actual.start),
                                            color = ConcatColors.fgMuted, style = ConcatType.label)
                                    }
                                }
                                Text(moment.text.take(if (expanded == moment.id) 1200 else 160), color = ConcatColors.fg)
                                if (moment.reason.isNotBlank()) Text(moment.reason, color = ConcatColors.fgMuted, style = ConcatType.label)
                                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(enabled = canReview && preview != null,
                                        onClick = { preview?.let { editor.playMomentPreview(it.first, it.second) } }) { Text("Play") }
                                    TextButton(enabled = canReview && preview != null,
                                        onClick = { preview?.let { editor.scrubTo(it.first) } }) { Text("Start") }
                                    TextButton(enabled = canReview && preview != null,
                                        onClick = { preview?.let { editor.scrubTo(it.second) } }) { Text("End") }
                                    TextButton(enabled = canReview && !added,
                                        onClick = { expanded = if (expanded == moment.id) null else moment.id }) {
                                        Text(if (expanded == moment.id) "Done" else "Trim")
                                    }
                                }
                                if (expanded == moment.id && !added) {
                                    Text("Trim within this moment. Start/End show the native timeline frame.", color = ConcatColors.fgMuted, style = ConcatType.label)
                                    val span = moment.end - moment.start
                                    RangeSlider(
                                        value = ((actual.start - moment.start) / span).toFloat().coerceIn(0f, 1f)..
                                            ((actual.end - moment.start) / span).toFloat().coerceIn(0f, 1f),
                                        onValueChange = { range ->
                                            val next = MomentTrim((moment.start + span * range.start).coerceIn(moment.start, moment.end),
                                                (moment.start + span * range.endInclusive).coerceIn(moment.start, moment.end))
                                            if (next.inside(moment.id) && runCatching {
                                                    momentSourceRanges(source.offset, source.length, source.total, fps, listOf(moment.withTrim(next)))
                                                }.isSuccess) model.setTrim(moment, next)
                                        },
                                        onValueChangeFinished = model::persistReview,
                                        enabled = canReview,
                                    )
                                    TextButton(enabled = canReview && trim != null, onClick = {
                                        model.setTrim(moment, null); model.persistReview()
                                    }) { Text("Reset trim") }
                                }
                            }
                        }
                        Button(onClick = { editor.stopMomentPreview(); model.append(editor, selected) {} },
                            enabled = canReview && selected.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                            Text("Append selected to timeline")
                        }
                        Text("The original source and timeline are preserved. Added clips can be edited or undone normally.",
                            color = ConcatColors.fgMuted, style = ConcatType.label)
                    }
                    OutlinedButton(onClick = model::reset, enabled = !busy && !needsRecovery) { Text("New analysis") }
                }
            }
            state.error?.let { Text(it, color = ConcatColors.warn) }
        }
    }
}
