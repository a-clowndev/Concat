// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.app.Application
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.res.stringResource
import app.concat.editor.R
import app.concat.editor.models.chooseAutoClipModel
import app.concat.editor.models.supportsAutoClipLanguage
import app.concat.editor.models.whisperMemoryPreflight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.api.*
import app.concat.editor.ai.*
import app.concat.editor.ai.providers.AiEngine
import app.concat.editor.ai.providers.AiPlan
import app.concat.editor.ai.providers.AiTask
import app.concat.editor.ai.providers.AiWaitContext
import app.concat.editor.ai.providers.AiDiagnostics
import app.concat.editor.ai.providers.AiQuotaPaused
import app.concat.editor.ai.providers.Kata
import app.concat.editor.ai.providers.runAiPlan
import app.concat.editor.concat
import app.concat.editor.media.StripKey
import app.concat.editor.media.PixabayCredentials
import app.concat.editor.media.PixabayStock
import app.concat.editor.media.sourceVideoFormat
import app.concat.editor.ai.jobs.ClipJobConfig
import app.concat.editor.ai.jobs.ClipQueueJob
import app.concat.editor.ai.jobs.projectClipJob
import app.concat.editor.export.ExportState
import app.concat.editor.export.ExportChoice
import app.concat.editor.export.ExportQuality
import kotlinx.coroutines.flow.first
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.timecode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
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

internal class AutoClipViewModel(application: Application, private val path: String,
    private val externalOwner: String? = null, analysisId: String? = null) : AndroidViewModel(application) {
    private val app = application.concat
    private val api = app.api
    private val ai = application.concat.aiSettings
    private val foreground = application.concat.analysis
    private val processScope = application.concat.scope
    private val owner = externalOwner ?: UUID.randomUUID().toString()
    private val remoteRoot = File(application.filesDir, "auto-clip-remote")
    private val workRoot = File(application.cacheDir, "auto-clip-remote")
    private val pcmRoot = File(application.filesDir, "auto-clip-pcm")
    private val store = if (analysisId == null) AutoClipReviewStore.forProject(application.filesDir, path)
        else AutoClipReviewStore.forAnalysis(application.filesDir, analysisId)
    private val disk = Mutex()
    val state = MutableStateFlow(AutoClipState(running = true, stage = "Loading review"))
    private val tracker = JobTracker("captions", ::event)
    private var remoteJob: Job? = null
    private var afterTranscript: (() -> Unit)? = null
    @Volatile private var batchCancel = false
    private var batchExporting = false
    private var localCacheKey: String? = null
    private var remotePcm: File? = null
    private var speechWatch: Job? = null
    private var speechStarted = 0L
    private var peakPssKb = 0L
    private var thermalPeak = -1

    private fun startSpeechMetrics() {
        speechWatch?.cancel()
        speechStarted=android.os.SystemClock.elapsedRealtime()
        peakPssKb=0; thermalPeak=-1
        speechWatch=viewModelScope.launch {
            while(true) {
                val (pss,thermal)=withContext(Dispatchers.IO) {
                    val memory=android.os.Debug.getPss().coerceAtLeast(0L)
                    val heat=if(android.os.Build.VERSION.SDK_INT>=29) runCatching {
                        getApplication<Application>().getSystemService(android.os.PowerManager::class.java).currentThermalStatus
                    }.getOrDefault(-1) else -1
                    memory to heat
                }
                peakPssKb=maxOf(peakPssKb,pss)
                thermalPeak=maxOf(thermalPeak,thermal.coerceIn(-1,6))
                kotlinx.coroutines.delay(1000)
            }
        }
    }

    private fun stopSpeechMetrics(complete: Boolean): SpeechRunMetrics? {
        speechWatch?.cancel(); speechWatch=null
        val started=speechStarted
        speechStarted=0
        return if(complete && started>0) SpeechRunMetrics(state.value.speechModel,
            (android.os.SystemClock.elapsedRealtime()-started).coerceAtLeast(1),peakPssKb,thermalPeak) else null
    }

    init {
        viewModelScope.launch {
            try {
                state.value = withContext(Dispatchers.IO) { store.load() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.value = AutoClipState(error = "Saved review could not be restored. Start a new analysis to replace it.") }
        }
        viewModelScope.launch { api.rawEvents.collect { tracker.offer(it) } }
        viewModelScope.launch {
            state.collect { current ->
                if (externalOwner == null && current.running) foreground.update(owner, current.stage, current.progress)
                else if (externalOwner == null) foreground.finish(owner)
            }
        }
    }

    private fun beginAnalysis(): Boolean {
        if (externalOwner != null && foreground.state.value?.owner == owner) return true
        if (externalOwner == null && foreground.begin(owner, ::cancel)) return true
        state.update { it.copy(error = "Another analysis is running, or foreground work is unavailable.") }
        return false
    }

    override fun onCleared() {
        if (batchExporting) app.exports.cancel()
        if (externalOwner == null) foreground.finish(owner)
        val job = tracker.job
        tracker.stop()
        if (job != null) processScope.launch { runCatching { api.captionsCancel(job) } }
        super.onCleared()
    }

    /** Queue owns this instance and only releases it after its native work is terminal. */
    fun releaseQueueController() {
        check(externalOwner != null && !state.value.running)
        tracker.stop()
        viewModelScope.cancel()
    }

    suspend fun flushReview() = checkpoint()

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

    private fun completeTranscript(lines: List<SpeechLine>, provider: String) {
        val metrics=stopSpeechMetrics(provider=="Local speech" && lines.isNotEmpty())
        if (provider == "Local speech") {
            val key = localCacheKey
            val source = state.value.source
            if (key != null && source != null && lines.isNotEmpty()) processScope.launch(Dispatchers.IO) {
                runCatching { app.transcriptCache.save(key, source, lines) }
            }
        }
        localCacheKey = null
        val continuation = afterTranscript
        afterTranscript = null
        val advance = continuation != null && lines.isNotEmpty()
        state.update { it.copy(running = advance, stage = if (advance) "Preparing ranking" else "",
            lines = lines, transcriptProvider = provider, speechMetrics=metrics, error = if (lines.isEmpty()) "No speech found." else null) }
        viewModelScope.launch {
            try {
                checkpoint()
                if (advance && state.value.running && state.value.stage == "Preparing ranking") continuation?.invoke()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.update { it.copy(running = false, error = "Could not save transcript.") } }
        }
    }

    private fun event(value: JSONObject) {
        when (value.optString("event")) {
            "captions.progress" -> state.update { it.copy(stage = value.optString("stage"),
                progress = value.optDouble("fraction", 0.0).toFloat().coerceIn(0f, 1f)) }
            "captions.done" -> {
                tracker.stop()
                val lines = CaptionSegment.list(value.optJSONArray("segments")).map { segment ->
                    val words = segment.words?.let { array -> (0 until array.length()).mapNotNull { i ->
                        val word = array.optJSONObject(i) ?: return@mapNotNull null
                        val start = word.optDouble("start")
                        val end = word.optDouble("end")
                        if (!start.isFinite() || !end.isFinite() || start < 0 || end < start) null
                        else TimedSpeechWord(start, end, word.optString("text"), word.optBoolean("keyword"))
                    } }.orEmpty()
                    SpeechLine(segment.start, segment.end, segment.text, words)
                }
                completeTranscript(lines, "Local speech")
            }
            "captions.failed" -> {
                stopSpeechMetrics(false)
                tracker.stop()
                afterTranscript = null
                state.update { it.copy(running = false, error = if (value.wasCancelled()) "Transcription cancelled. Start a new analysis to try again." else value.errorMessage("Transcription failed.")) }
                persistReview()
            }
        }
    }

    fun start(source: AutoClipSource, model: String?, language: String?, automatic: AutomaticPipeline? = null,
        continuation: (() -> Unit)? = null, transcriptPlan: AiPlan = ai.plan(AiTask.TRANSCRIPT),
        momentPlan: AiPlan = ai.plan(AiTask.MOMENT), jobOptions: BatchOptions? = null,
        target: Double = 30.0, count: Int = 3) {
        if (state.value.running || state.value.pending.isNotEmpty()) return
        if (!beginAnalysis()) return
        afterTranscript = continuation
        state.value = AutoClipState(source, running = true, stage = "Transcribing",
            speechModel = model.orEmpty(), language = language ?: "auto", resumeToken = UUID.randomUUID().toString(),
            automatic = automatic, target = automatic?.target ?: target, limit = automatic?.count ?: count,
            transcriptPlanJson = transcriptPlan.json().toString(), momentPlanJson = momentPlan.json().toString(),
            jobOptions = jobOptions ?: automatic?.options, analysisId = UUID.randomUUID().toString(),
            originProject = File(path).absolutePath,
            sourceAssetPath = File(source.path).let { if (it.isAbsolute) it else File(path, it.path) }.absolutePath)
        runTranscription()
    }

    private fun automaticRank(editor: EditorViewModel?, plan: AutomaticPipeline, leaseHeld: Boolean) {
        rank(plan.target, plan.count, leaseHeld = leaseHeld) { ranked ->
            val options = plan.options ?: state.value.jobOptions ?: BatchOptions(true, true, "concat.highlight", "bottom", false, "", false)
            separateOutputs(editor, ranked.take(plan.count), options.export, options.captions, options.style,
                options.placement, options.title, options.watermark, options.zoom, leaseHeld = true, optionsOverride = options)
        }
    }

    fun startAutomatic(editor: EditorViewModel?, source: AutoClipSource, model: String?, language: String?, plan: AutomaticPipeline,
        transcriptPlan: AiPlan = ai.plan(AiTask.TRANSCRIPT), momentPlan: AiPlan = ai.plan(AiTask.MOMENT)) {
        start(source, model, language, plan, { automaticRank(editor, plan, leaseHeld = true) }, transcriptPlan, momentPlan, plan.options)
    }

    fun startQueuedReview(source: AutoClipSource, model: String?, language: String?, target: Double, count: Int,
        transcriptPlan: AiPlan, momentPlan: AiPlan, options: BatchOptions) {
        start(source, model, language, continuation = { rank(target, count, leaseHeld = true) },
            transcriptPlan = transcriptPlan, momentPlan = momentPlan, jobOptions = options, target = target, count = count)
    }

    fun resumeQueuedReview() {
        val before = state.value
        if (before.running || before.source == null || before.pending.isNotEmpty()) return
        if (before.lines.isNotEmpty()) { rank(before.target, before.limit); return }
        if (!beginAnalysis()) return
        afterTranscript = { rank(before.target, before.limit, leaseHeld = true) }
        state.update { it.copy(running = true, stage = "Transcribing", error = null, quotaPaused = false,
            resumeToken = it.resumeToken.ifBlank { UUID.randomUUID().toString() }) }
        runTranscription()
    }

    fun resumeAutomatic(editor: EditorViewModel?) {
        val before = state.value
        val plan = before.automatic ?: return
        if (before.running || before.source == null || before.batch != null || before.pending.isNotEmpty()) return
        if (before.lines.isNotEmpty()) {
            automaticRank(editor, plan, leaseHeld = false)
            return
        }
        if (!beginAnalysis()) return
        afterTranscript = { automaticRank(editor, plan, leaseHeld = true) }
        state.update { it.copy(running = true, stage = "Transcribing", progress = 0f, error = null, quotaPaused = false,
            resumeToken = it.resumeToken.ifBlank { UUID.randomUUID().toString() }) }
        runTranscription()
    }

    fun clearAutomatic() {
        if (state.value.running) return
        state.update { it.copy(automatic = null, error = null) }
        persistReview()
    }

    fun resumeTranscription() {
        val before = state.value
        if (before.running || before.source == null || before.lines.isNotEmpty() || before.pending.isNotEmpty()) return
        if (!beginAnalysis()) return
        afterTranscript = null
        state.update { it.copy(running = true, stage = "Transcribing", progress = 0f, error = null, quotaPaused = false,
            resumeToken = it.resumeToken.ifBlank { UUID.randomUUID().toString() }) }
        runTranscription()
    }

    /** Decode the saved source window even if its original timeline item is gone. */
    private suspend fun <T> withAnalysisClip(source: AutoClipSource, file: File,
        action: suspend (project: String, clipId: String) -> T): T {
        val original = File(source.path).let { if (it.isAbsolute) it else File(path, it.path) }
        val originalView = try { api.get(path) }
        catch (e: ApiException) { if (e.code == "notOpen") null else throw e }
        if (originalView != null && source.matches(originalView) && original.canonicalFile == file.canonicalFile) {
            return action(path, source.clip)
        }
        return withContext(Dispatchers.IO) {
            val root = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "ai-clip-analysis-").toFile()
            val project = File(root, "Analysis").absolutePath
            try {
                val format = sourceVideoFormat(api.request(JSONObject().put("method", "media.probe")
                    .put("path", file.absolutePath)) as JSONObject)
                api.createTemporaryProject(root, "Analysis", format.width, format.height, format.rateNum, format.rateDen)
                val imported = api.import(project, file.absolutePath)
                val media = imported.createdId ?: error("Could not import the saved analysis source.")
                val view = api.apply(project, JSONObject().put("op", "addMomentRanges").put("mediaId", media)
                    .put("trackId", imported.tracks.first().id).put("start", 0.0)
                    .put("ranges", JSONArray().put(JSONArray().put(source.offset).put(source.length))))
                val clip = view.clips.single { it.mediaId == media && it.kind == ClipKind.Video }
                check(kotlin.math.abs(clip.sourceStart - source.offset) <= 0.00005 &&
                    kotlin.math.abs(clip.duration - source.length) <= 0.00005) { "Could not restore the exact analysis window." }
                action(project, clip.id)
            } finally {
                withContext(NonCancellable) {
                    val closed = try {
                        api.close(project, save = false)
                        true
                    } catch (e: ApiException) {
                        if (e.code != "notOpen") android.util.Log.w("AutoClip", "Analysis project close failed", e)
                        e.code == "notOpen"
                    }
                    if (closed) root.deleteRecursively()
                }
            }
        }
    }

    private suspend fun startNative(snapshot: AutoClipState, source: AutoClipSource, file: File) {
        val wantedLanguage = snapshot.language.takeUnless { it == "auto" }
        val available = requireNotNull(api.models().transcribers.firstOrNull { it.id == snapshot.speechModel && it.downloaded }) {
            "Download a local speech model or configure remote ASR."
        }
        require(available.supportsAutoClipLanguage(wantedLanguage)) {
            "This speech model is English-only. Start a new analysis and choose a multilingual model for Bahasa Indonesia or Auto."
        }
        state.update { it.copy(stage = "Checking local transcript cache") }
        val key = withContext(Dispatchers.IO) { app.transcriptCache.key(file, source, snapshot.speechModel, snapshot.language) }
        localCacheKey = key
        val cached = withContext(Dispatchers.IO) { app.transcriptCache.load(key) }
        if (cached != null) { completeTranscript(cached, "Local speech · cached"); return }
        val manager=getApplication<Application>().getSystemService(android.app.ActivityManager::class.java)
        val memory=android.app.ActivityManager.MemoryInfo().apply { manager.getMemoryInfo(this) }
        require(whisperMemoryPreflight(available,memory.availMem)) {
            "Not enough available RAM for ${available.label}. Close other apps or choose a smaller Whisper model."
        }
        state.update { it.copy(stage = "Transcribing") }
        tracker.expect()
        startSpeechMetrics()
        withContext(NonCancellable) {
            val job = withAnalysisClip(source, file) { project, clipId ->
                api.captionsTranscribe(project, clipId, snapshot.speechModel, wantedLanguage)
            }
            tracker.start(job)
        }
    }

    /** The same source stream/window as native Whisper, not an arbitrary media upload. */
    private suspend fun remoteAudio(source: AutoClipSource, snapshot: AutoClipState, file: File,
        plan: app.concat.editor.ai.providers.AiPlan): app.concat.editor.ai.providers.AiResult<List<SpeechLine>> {
        require(source.length <= 3600.0) { "Remote ASR supports up to one hour per source clip." }
        val work = withContext(Dispatchers.IO) {
            workRoot.mkdirs()
            java.nio.file.Files.createTempDirectory(workRoot.toPath(), "audio-").toFile()
        }
        val chunk = File(work, "chunk.pcm")
        val resume = File(remoteRoot, snapshot.resumeToken)
        try {
            val pcm = withContext(Dispatchers.IO) {
                val key = app.transcriptCache.key(file, source, "pcm-f32-16000-v1", "")
                pcmRoot.mkdirs()
                val cached = File(pcmRoot, "$key.pcm")
                val expected = kotlin.math.round(source.length * 16000).toLong() * 4
                if (cached.isFile && cached.length() == expected) {
                    cached.setLastModified(System.currentTimeMillis())
                    state.update { it.copy(stage = "Reusing decoded audio", progress = 1f) }
                    return@withContext cached
                }
                val partial = File(pcmRoot, "$key.part")
                val cutoff = System.currentTimeMillis() - 24L * 3600 * 1000
                var budget = 512L * 1024 * 1024 - expected
                pcmRoot.listFiles().orEmpty().filter { it.isFile && it != cached && it != partial }
                    .sortedByDescending { it.lastModified() }.forEach {
                        budget -= it.length()
                        if (budget < 0 || it.lastModified() < cutoff || it.extension == "part") it.delete()
                    }
                check(pcmRoot.usableSpace > expected + 16L * 1024 * 1024) { "Not enough storage for decoded audio." }
                try {
                    withAnalysisClip(source, file) { project, clipId ->
                        partial.outputStream().buffered().use { output ->
                            val totalSamples = kotlin.math.round(source.length * 16000).toLong()
                            var from = 0L
                            while (from < totalSamples) {
                                currentCoroutineContext().ensureActive()
                                val count = minOf(60L * 16000, totalSamples - from)
                                api.captionsAudioChunk(project, clipId, from / 16000.0, count / 16000.0, chunk.absolutePath)
                                check(chunk.length() == count * 4) { "Incomplete decoded audio window." }
                                chunk.inputStream().use { it.copyTo(output) }
                                from += count
                                state.update { it.copy(stage = "Decoding source audio", progress = from.toFloat() / totalSamples) }
                            }
                        }
                    }
                    check(partial.length() == expected) { "Incomplete decoded audio." }
                    check(app.transcriptCache.key(file, source, "pcm-f32-16000-v1", "") == key) { "Source changed during audio decode." }
                    currentCoroutineContext().ensureActive()
                    java.nio.file.Files.move(partial.toPath(), cached.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                    cached
                } finally { partial.delete() }
            }
            remotePcm = pcm
            resume.mkdirs()
            return withContext(AiWaitContext { stage -> state.update { it.copy(stage = stage) } }) {
                runAiPlan(plan.copy(fallbackLocal = false), "Local speech",
                    local = { error("Remote plan required.") },
                    onAttempt = { label -> state.update { it.copy(stage = label, progress = 0f) } },
                    remote = { route ->
                        AiEngine.transcribe(route, ai.key(route), pcm, snapshot.language, work, resume) { progress ->
                            state.update { it.copy(progress = progress / 100f) }
                        }.map { SpeechLine(it.a, it.b, it.w,
                            if (route.isGeminiLiveTranscribe) emptyList() else listOf(TimedSpeechWord(it.a, it.b, it.w))) }
                    })
            }
        } finally { withContext(NonCancellable + Dispatchers.IO) { work.deleteRecursively() } }
    }

    private fun runTranscription() {
        val snapshot = state.value
        val source = snapshot.source ?: return
        remoteJob = viewModelScope.launch {
            try {
                val file = verifiedAsset()
                checkpoint()
                val plan = snapshot.transcriptPlanJson.takeIf { it.isNotBlank() }?.let { AiPlan.fromJson(it) } ?: ai.plan(AiTask.TRANSCRIPT)
                if (!plan.remote) { startNative(snapshot, source, file); return@launch }
                val result = try { remoteAudio(source, snapshot, file, plan) }
                catch (e: CancellationException) { throw e }
                catch (e: AiQuotaPaused) { throw e }
                catch (e: Exception) {
                    if (!plan.fallbackLocal) throw e
                    state.update { it.copy(stage = "Local fallback") }
                    startNative(snapshot, source, file)
                    return@launch
                }
                val provider = result.source + when {
                    result.route?.isGeminiLiveTranscribe == true -> " (experimental · estimated segment timing)"
                    result.route?.isGeminiEstimatedTiming == true -> " (estimated timing)"
                    else -> ""
                }
                state.update { it.copy(lines = result.value, transcriptProvider = provider) }
                checkpoint()
                withContext(Dispatchers.IO) {
                    File(remoteRoot, snapshot.resumeToken).deleteRecursively()
                    remotePcm?.delete()
                    remotePcm = null
                }
                completeTranscript(result.value, provider)
            } catch (e: CancellationException) {
                stopSpeechMetrics(false)
                afterTranscript = null
                val job = tracker.job
                tracker.stop()
                if (job != null) withContext(NonCancellable) { runCatching { api.captionsCancel(job) } }
                state.update { it.copy(running = false, error = "Transcription cancelled. Resume to retry.") }
                throw e
            } catch (e: Exception) {
                stopSpeechMetrics(false)
                afterTranscript = null
                tracker.stop()
                state.update { it.copy(running = false, error = AiDiagnostics.describe(e), quotaPaused = e is AiQuotaPaused) }
            }
        }
    }

    fun cancel() {
        afterTranscript = null
        if (state.value.running && state.value.stage == "Preparing ranking") {
            state.update { it.copy(running = false, error = "Automatic pipeline cancelled. Transcript saved.") }
            return
        }
        if (state.value.running && state.value.stage.startsWith("Batch")) {
            batchCancel = true
            if (batchExporting) app.exports.cancel()
            return
        }
        if (remoteJob?.isActive == true) { remoteJob?.cancel(); return }
        val id = tracker.job ?: return
        viewModelScope.launch {
            try { api.captionsCancel(id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.update { it.copy(error = "Could not cancel transcription.") } }
        }
    }

    fun rank(target: Double, count: Int, leaseHeld: Boolean = false, onRanked: ((List<MomentCandidate>) -> Unit)? = null) {
        val before = state.value
        val source = before.source ?: return
        if ((before.running && !leaseHeld) || before.lines.isEmpty() || before.pending.isNotEmpty() || before.batch != null) {
            if (leaseHeld) state.update { it.copy(running = false) }
            return
        }
        if (!leaseHeld && !beginAnalysis()) return
        state.update { it.copy(running = true, stage = "Ranking moments", progress = 0f, error = null, quotaPaused = false) }
        remoteJob = viewModelScope.launch {
            try {
                val options = before.jobOptions ?: defaultClipOptions()
                val rankedLines = if (options.localSpeakers && !before.speakersAnalyzed) {
                    val work = withContext(Dispatchers.IO) {
                        workRoot.mkdirs()
                        java.nio.file.Files.createTempDirectory(workRoot.toPath(), "speaker-").toFile()
                    }
                    try {
                        val file = verifiedAsset()
                        val spans = withAnalysisClip(source, file) { project, clipId ->
                            LocalSpeakerDiarization.analyze(File(app.filesDir,"speaker-models"),
                                File(work,"window.pcm"),source.length,options.maxSpeakers,decode = { start, length, output ->
                                    // captionsAudioChunk is bounded to 60 seconds. Assemble a
                                    // larger inference window without estimating sample positions.
                                    val samples = kotlin.math.round(length*16000).toLong()
                                    val startSample = kotlin.math.round(start*16000).toLong()
                                    val chunk = File(work,"audio.pcm")
                                    output.outputStream().buffered().use { out ->
                                        var at = 0L
                                        while(at < samples) {
                                            currentCoroutineContext().ensureActive()
                                            val n = minOf(60L*16000,samples-at)
                                            api.captionsAudioChunk(project,clipId,(startSample+at).toDouble()/16000,
                                                n.toDouble()/16000,chunk.absolutePath)
                                            check(chunk.length()==n*4) { "Incomplete audio for speaker analysis." }
                                            chunk.inputStream().use { it.copyTo(out) }
                                            at += n
                                        }
                                    }
                                },progress = { stage, fraction -> state.update { it.copy(stage=stage,progress=fraction) } })
                        }
                        val attributed = withContext(Dispatchers.Default) { attributeSpeakers(before.lines,spans) }
                        state.update { it.copy(lines=attributed,speakersAnalyzed=true,stage="Ranking moments",progress=0f) }
                        checkpoint()
                        attributed
                    } finally { withContext(NonCancellable+Dispatchers.IO) { work.deleteRecursively() } }
                } else before.lines
                val preset = if(options.contentPreset == ContentPreset.AUTO) recommendContentPreset(rankedLines)
                    else options.contentPreset
                val plan = before.momentPlanJson.takeIf { it.isNotBlank() }?.let { AiPlan.fromJson(it) } ?: ai.plan(AiTask.MOMENT)
                val result = withContext(AiWaitContext { stage -> state.update { it.copy(stage = stage) } }) {
                    runAiPlan(plan, "Local",
                        local = { withContext(Dispatchers.Default) {
                            val rankingContext = currentCoroutineContext()
                            findMoments(rankedLines, source.length, target, count, plan.strategy.minSeconds,
                                plan.strategy.maxSeconds, plan.strategy.minScore, plan.strategy.weights.takeIf { plan.strategy.active },
                                preset, rankingContext::ensureActive)
                        } },
                        onAttempt = { label -> state.update { it.copy(stage = label, progress = 0f) } },
                        remote = { route ->
                            val lines = rankedLines.filter { it.text.isNotBlank() }
                            require(lines.isNotEmpty() && lines.all { it.start.isFinite() && it.end.isFinite() &&
                                it.start >= 0 && it.end >= it.start && it.end <= source.length + 0.001 } &&
                                lines.zipWithNext().all { (a,b) -> b.start >= a.start && b.end >= a.end }) {
                                "Invalid transcript timing; transcribe again."
                            }
                            AiEngine.moments(route, ai.key(route), lines.map { Kata(it.withSpeakerLabel(), it.start, it.end) },
                                target, plan.customPrompt, count, plan.strategy, preset.guidance) { progress ->
                                state.update { it.copy(progress = progress / 100f) }
                            }.map { MomentCandidate(it.a, it.b, it.teks, it.skor, it.judul, it.alasan, it.postCaption, it.hashtags, it.editAdvice, it.opening, it.closing, it.cutMiddle, it.hookReorder) }
                                .filter { it.end <= source.length + 0.001 }
                        })
                }
                if (result.value.isEmpty()) {
                    state.update { it.copy(running = false, needsRanking = true,
                        error = noMomentsMessage(rankedLines, source.length, target, plan.strategy.minSeconds,
                            plan.strategy.maxSeconds, plan.strategy.minScore, result.source == "Local")) }
                    checkpoint()
                    return@launch
                }
                val ids = result.value.map { it.id }.toSet()
                if ((before.trims.keys + before.drafts.keys).any { it !in ids }) {
                    withContext(Dispatchers.IO) { AutoClipReviewStore.archiveDrafts(app.filesDir, before) }
                }
                val continueBatch = onRanked != null && result.value.isNotEmpty()
                state.update { it.copy(running = continueBatch, candidates = result.value, momentProvider = result.source,
                    trims = it.trims.filterKeys { key -> key in ids }, drafts = it.drafts.filterKeys { key -> key in ids }.mapValues { (key, draft) ->
                        if (it.candidates.firstOrNull { c -> c.id == key }?.let { old ->
                                result.value.firstOrNull { c -> c.id == key }?.let { new -> old.cutMiddle == new.cutMiddle && old.hookReorder == new.hookReorder }
                            } == true) draft else draft.copy(editChoice = "none")
                    },
                    selected = it.selected?.intersect(ids) ?: ids, target = target, limit = count,
                    needsRanking = false, error = null) }
                checkpoint()
                if (continueBatch) onRanked?.invoke(result.value)
            } catch (e: CancellationException) {
                state.update { it.copy(running = false, error = "Ranking cancelled.") }; throw e
            } catch (e: Exception) {
                state.update { it.copy(running = false, error = AiDiagnostics.describe(e), quotaPaused = e is AiQuotaPaused) }
            }
        }
    }

    fun setTrim(moment: MomentCandidate, trim: MomentTrim?) {
        val id = moment.id
        if (state.value.running || state.value.pending.isNotEmpty() || state.value.batch != null || moment !in state.value.candidates) return
        if (trim != null && !trim.inSource(state.value.source?.length ?: return)) return
        state.update { it.copy(trims = if (trim == null) it.trims - id else it.trims + (id to trim)) }
        persistReview()
    }

    fun selectMoments(ids: Set<MomentId>) {
        val current = state.value
        if (current.running || current.batch != null || current.automatic != null || current.pending.isNotEmpty()) return
        state.update { it.copy(selected = ids.intersect(it.candidates.map { c -> c.id }.toSet())) }
        persistReview()
    }

    fun setDraft(id: MomentId, draft: MomentDraft) = setDrafts(mapOf(id to draft))

    fun setDrafts(drafts: Map<MomentId, MomentDraft>) {
        val current = state.value
        if (current.running || current.batch != null || current.automatic != null || current.pending.isNotEmpty() ||
            !drafts.keys.all { id -> current.candidates.any { it.id == id } }) return
        require(drafts.values.all { draft -> draft.corrections.keys.all { key -> key.line in current.lines.indices &&
            (if (key.word == -1) current.lines[key.line].words.isEmpty() else key.word in current.lines[key.line].words.indices) } })
        state.update { it.copy(drafts = it.drafts + drafts) }
        persistReview()
    }

    fun setMomentPlan(plan: AiPlan) {
        val current = state.value
        if (current.running || current.pending.isNotEmpty() || current.batch != null || current.automatic != null) return
        state.update { it.copy(momentPlanJson = plan.json().toString()) }
        persistReview()
    }

    fun setOptions(options: BatchOptions) {
        if (state.value.running || state.value.batch != null || state.value.automatic != null) return
        state.update { it.copy(jobOptions = options) }; persistReview()
    }

    fun reset() {
        if (state.value.running || state.value.pending.isNotEmpty() || state.value.batch != null || state.value.automatic != null) return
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

    private fun segmentsFor(review: AutoClipState, clip: Clip, id: MomentId? = null, highlight: Boolean = true,
        speakerLabels: Boolean = review.jobOptions?.speakerCaptions == true): List<CaptionSegment> {
        val source = requireNotNull(review.source)
        return captionWindow(correctedLines(review.lines, id?.let { review.drafts[it] }),
            (clip.sourceStart - source.offset).coerceAtLeast(0.0), clip.duration,
            allowSegmentClipping = review.hasEstimatedSegmentTiming).map { line ->
            // Native caption resplitting preserves an untimed-text segment.
            // Do not manufacture a word timestamp for the speaker label.
            val labeled = speakerLabels && line.speaker != null
            CaptionSegment(line.start, line.end, if(labeled) line.withSpeakerLabel() else line.text, JSONArray().apply {
                if (!labeled) line.words.forEach { word ->
                    put(JSONObject().put("start", word.start).put("end", word.end)
                        .put("text", word.text).put("keyword", highlight && (word.keyword || isClipKeyword(word.text))))
                }
            })
        }
    }

    /** Each output uses a fresh native project, independent of the input project's edits. */
    /** A replacement URI is copied into managed storage and verified before changing the review. */
    fun relinkSource(uri: android.net.Uri) {
        val before = state.value
        val expected = before.sourceIdentity ?: return
        if (before.running || before.source == null || !beginAnalysis()) return
        state.update { it.copy(running = true, stage = "Verifying original source", error = null) }
        remoteJob = viewModelScope.launch {
            var target: File? = null
            var committed = false
            try {
                val replacement = withContext(Dispatchers.IO) {
                    val file = File(app.mediaDir, "relinked-${UUID.randomUUID()}." +
                        File(before.source.path).extension.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }.orEmpty().ifBlank { "mp4" })
                    target = file
                    require(app.mediaDir.usableSpace > expected.bytes) { "Not enough free space for the original video." }
                    val context = getApplication<Application>()
                    requireNotNull(context.contentResolver.openInputStream(uri)) { "Could not open selected video." }.use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(128 * 1024)
                            var total = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                require(total <= expected.bytes) { "Selected file does not match original video." }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    before.relink(file)
                }
                disk.withLock {
                    withContext(NonCancellable + Dispatchers.IO) { store.save(replacement); committed = true }
                    state.value = replacement.copy(error = null)
                }
            } catch (e: CancellationException) {
                state.value = before.copy(error = "Relink cancelled.")
                throw e
            } catch (e: Exception) {
                state.value = before.copy(error = e.message ?: "Could not relink source.")
            } finally {
                if (!committed) withContext(NonCancellable + Dispatchers.IO) { target?.delete() }
            }
        }
    }

    /** Never silently use another video for an existing transcript. */
    private suspend fun verifiedAsset(): File {
        val snapshot = state.value
        val file = requireNotNull(snapshot.assetFile(path)) { "No source file." }
        val actual = withContext(Dispatchers.IO) { SourceAssetIdentity.read(file) }
        require(snapshot.sourceIdentity == null || snapshot.sourceIdentity == actual) {
            "Source file content changed. Relink the original video."
        }
        // Legacy reviews can only establish identity from their recorded original path.
        state.update { it.copy(sourceAssetPath = file.absolutePath, sourceIdentity = actual) }
        return file
    }

    private suspend fun hasPublishedFile(output: MomentOutput): Boolean = withContext(Dispatchers.IO) {
        if (output.published.isBlank()) return@withContext false
        try {
            app.contentResolver.openFileDescriptor(android.net.Uri.parse(output.published), "r")?.use {
                it.statSize != 0L
            } ?: false
        } catch (_: java.io.IOException) { false }
        catch (_: SecurityException) { false }
    }

    fun separateOutputs(editor: EditorViewModel?, chosen: List<MomentCandidate>, export: Boolean,
        captions: Boolean, style: String, placement: String, title: Boolean, watermark: String, zoom: Boolean,
        brollFile: File? = null, leaseHeld: Boolean = false, resume: Boolean = false,
        progressBar: Boolean = false, emoji: String = "", fade: Boolean = false, optionsOverride: BatchOptions? = null,
        onEditableReady: ((String) -> Unit)? = null, retryMoment: MomentId? = null, newProjectCopy: Boolean = false) {
        val review = state.value
        val source = review.source ?: return
        require(onEditableReady == null || (editor == null && !export && chosen.size == 1))
        require(!newProjectCopy || (!resume && !export && chosen.size == 1))
        if (review.batch != null && !resume) {
            state.update { it.copy(running = false, error = "Resume or clear the saved batch first.") }
            return
        }
        if ((review.running && !leaseHeld) || review.pending.isNotEmpty() || chosen.isEmpty() || chosen.size > 6 ||
            chosen.any { it !in review.candidates }) {
            if (leaseHeld) state.update { it.copy(running = false) }
            return
        }
        if (export && app.exports.state.value is ExportState.Running) {
            state.update { it.copy(running = false, error = "Wait for the existing export to finish.") }; return
        }
        if (!leaseHeld && !beginAnalysis()) return
        batchCancel = false
        batchExporting = false
        val lastChoice = app.exports.lastChoice
        val baseOptions = optionsOverride?.copy(export = export) ?: BatchOptions(export, captions, style, placement, title, watermark.take(60), zoom,
            brollFile?.absolutePath.orEmpty(), progressBar, emoji.take(20), fade,
            resolution = lastChoice.shortSide, fps = lastChoice.fps ?: 0, quality = lastChoice.quality.name)
        val batchOptions = if (export && baseOptions.resolution == 0)
            baseOptions.copy(resolution = lastChoice.shortSide) else baseOptions
        val previousProject = if (newProjectCopy) review.editableOutput(chosen.single().id)?.project.orEmpty() else ""
        val pending = if (resume) requireNotNull(review.batch).copy(options = batchOptions)
            else PendingBatch(chosen.map { it.id }, batchOptions, previousProject = previousProject)
        require(retryMoment == null || retryMoment in pending.failures)
        state.update { it.copy(running = true, stage = "Batch preparing", progress = 0f, error = null) }
        var readyProject: String? = null
        var planSaved = false
        val work: suspend () -> ProjectView? = {
            try {
                state.update { it.copy(batch = pending, automatic = null) }
                checkpoint()
                planSaved = true
                var sourceFile: File? = null
                val usedStockIds = mutableSetOf<Long>()
                // Successful entries are durable. Retry only outstanding entries, or one failed row.
                for (candidate in chosen.sortedBy { review.trims[it.id]?.start ?: it.start }) {
                    val id = candidate.id
                    if (batchCancel) break
                    val batch = requireNotNull(state.value.batch)
                    if (retryMoment != null && id != retryMoment) continue
                    if (id in batch.completed) {
                        val saved = review.editableOutput(id)
                        if (saved != null && (!batch.options.export || hasPublishedFile(saved))) continue
                        state.update { it.copy(batch = batch.copy(completed = batch.completed - id)) }
                    }
                    val completed = requireNotNull(state.value.batch).completed.size
                    state.update { it.copy(stage = "Batch project ${completed + 1}/${pending.ids.size}",
                        progress = completed.toFloat() / pending.ids.size) }
                    val draft = review.drafts[id]
                    val options = batchOptions.withQuickStyle(draft?.renderOverride)
                    val config = outputFingerprint(options, candidate, draft)
                    var existing = review.editableOutput(id)?.takeUnless { it.project == pending.previousProject }
                    val name = ((draft?.title ?: candidate.title).ifBlank { "Moment ${completed + 1}" }.take(35)
                        .replace(Regex("[^A-Za-z0-9 _-]"), "_").ifBlank { "Moment" } +
                        "-" + UUID.randomUUID().toString().take(8))
                    var target: String? = null
                    try {
                        if (existing == null) {
                            val file = sourceFile ?: verifiedAsset().also { sourceFile = it }
                            require(options.layoutReady && options.managedAssets.all { File(it).isFile }) {
                                "Layout or B-roll media is missing. Clear the batch and rebind its media."
                            }
                            val format = if (options.aspect == "source" || options.fps == 0)
                                sourceVideoFormat(api.request(JSONObject().put("method", "media.probe")
                                    .put("path", file.absolutePath)) as JSONObject) else null
                            val rateNum = if (options.fps > 0) options.fps.toLong() else checkNotNull(format).rateNum
                            val rateDen = if (options.fps > 0) 1L else checkNotNull(format).rateDen
                            val fps = rateNum.toDouble() / rateDen
                            val range = planSeparateMoment(source, fps, candidate, review.trims[id])
                            val slices = editorialSlices(range, source.offset, fps, candidate, draft?.editChoice ?: "none")
                            if (options.nativeTemplate != null) {
                                require(draft?.editChoice == null || draft.editChoice == "none") {
                                    "Fixed native templates preserve their own timing. Clear the proposed cut/reorder or choose a standard recipe."
                                }
                                val native = instantiateMomentTemplate(api, app.projectsDir.absolutePath, name,
                                    options.nativeTemplate, file.absolutePath, range, options.sourceVolume) { created ->
                                    check(created != path)
                                    target = created
                                    if (externalOwner?.startsWith("queue-") == true) app.clipQueue.markRendering(created)
                                }
                                if (options.captions) for (clip in native.primary) {
                                    val timed = segmentsFor(review, clip, range.id, options.keywordHighlight, options.speakerCaptions)
                                    if (timed.isNotEmpty()) api.captionsPlace(native.path, clip.id, timed, options.placement,
                                        "medium", options.style, captionLayout(options.captionLayout))
                                }
                                api.save(native.path)
                                existing = MomentOutput(range.id, range.sourceStart, range.duration, native.path, config = config,
                                    note = "Native template ${options.nativeTemplate.name} · fixed layout timing; original source preserved.")
                                state.update { st -> st.copy(outputs = st.outputs + checkNotNull(existing)) }
                                checkpoint()
                            } else {
                            val (width, height) = when (options.aspect) {
                                "portrait" -> 1080 to 1920
                                "landscape" -> 1920 to 1080
                                "square" -> 1080 to 1080
                                else -> checkNotNull(format).let { it.width to it.height }
                            }
                            val created = api.createProject(app.projectsDir.absolutePath, name, width, height,
                                rateNum, rateDen)
                            check(created != path && api.get(created).name == name) { "Could not identify created project." }
                            target = created
                            if (externalOwner?.startsWith("queue-") == true) app.clipQueue.markRendering(created)
                            val imported = api.import(created, file.absolutePath)
                            val media = imported.createdId ?: imported.media.firstOrNull { it.path == file.absolutePath }?.id
                                ?: error("Could not identify output media.")
                            val lane = imported.tracks.firstOrNull()?.id ?: error("Output has no picture lane.")
                            var output = api.apply(created, JSONObject().put("op", "addMomentRanges").put("mediaId", media)
                                .put("trackId", lane).put("start", 0.0)
                                .put("ranges", JSONArray().apply { slices.forEach { (from, length) -> put(JSONArray().put(from).put(length)) } }))
                            val clips = output.clips.filter { it.mediaId == media && it.kind == ClipKind.Video }.sortedBy { it.start }
                            check(clips.size == slices.size && clips.zip(slices).all { (clip, slice) ->
                                kotlin.math.abs(clip.sourceStart - slice.first) < 1.0 / output.fps &&
                                    kotlin.math.abs(clip.duration - slice.second) < 1.0 / output.fps
                            }) { "Output source ranges differ." }
                            val totalDuration = clips.sumOf { it.duration }
                            options.podcast?.let { split ->
                                output = applyPodcastSplit(api, created, output, clips, split)
                            }
                            if (options.background != "none") {
                                val background = JSONObject().put("kind", options.background)
                                if (options.background == "color") background.put("color", options.backgroundColor)
                                else background.put("amount", 0.5)
                                output = api.apply(created, Commands.setTimelineBackground(output.timelineId, background))
                            }
                            if (options.sourceVolume != 100) {
                                output = api.apply(created, Commands.batch(clips.map { clip -> Commands.updateClip(clip.id, JSONObject()
                                    .put("volume", options.sourceVolume / 100.0).put("muted", options.sourceVolume == 0)) }))
                            }
                            val corrected = correctedLines(review.lines, draft)
                            val spoken = editorialCaptionWindow(corrected, clips.map { it.sourceStart to it.duration }, source.offset)
                            val cues = clipCues(spoken, totalDuration)
                            val labels = withContext(Dispatchers.IO) {
                                options.assets.associateWith { asset ->
                                    runCatching { JSONObject(File(asset + ".source.json").readText()).optString("tags") }.getOrDefault("")
                                }
                            }
                            val notes = mutableListOf<String>()
                            if (options.podcast != null) notes += "Two synchronized editable cameras; main speech retained."
                            if (slices.size > 1) notes += "Editorial ${draft?.editChoice} applied · ${"%.1f".format(totalDuration)}s output; original source window preserved."
                            val stockSlots = mutableListOf<BrollSlot>()
                            if (options.stockBroll) {
                                val key = runCatching { PixabayCredentials(app).get() }.getOrDefault("")
                                if (key.isBlank()) notes += "Automatic Pixabay B-roll skipped: no saved API key."
                                else {
                                    val search = stockSearchSlots(spoken, totalDuration)
                                    for ((index, suggestion) in search.withIndex()) {
                                        if (batchCancel) throw CancellationException("Batch paused")
                                        currentCoroutineContext().ensureActive()
                                        state.update { it.copy(stage = "B-roll: ${index + 1}/${search.size} · ${suggestion.query}") }
                                        try {
                                            val cache = File(app.cacheDir, "pixabay-queries")
                                            val stock = PixabayStock.choose(PixabayStock.search(key, suggestion.query, cache),
                                                suggestion.query, suggestion.duration, usedStockIds) ?: continue
                                            val asset = PixabayStock.downloadAsset(stock, app.mediaDir, cache)
                                            usedStockIds += stock.id
                                            stockSlots += BrollSlot(suggestion.at, suggestion.duration, asset.absolutePath)
                                        } catch (e: CancellationException) { throw e }
                                        catch (_: Exception) {
                                            notes += "Some automatic stock B-roll was skipped; check the Pixabay key, connection and quota."
                                            break
                                        }
                                    }
                                }
                                if (stockSlots.isEmpty() && notes.isEmpty()) notes += "No relevant automatic stock B-roll found."
                            }
                            val slots: List<BrollSlot> = if (stockSlots.isNotEmpty()) stockSlots else
                                planBroll(options.assets, totalDuration, cues, options.autoBroll, completed, spoken, labels)
                            if (slots.isNotEmpty()) {
                                val newLane = api.apply(created, Commands.addTrack(bottom = false))
                                val laneId = newLane.createdId ?: newLane.tracks.last().id
                                val importedAssets = mutableMapOf<String, String>()
                                for (slot in slots) {
                                    val overlayMedia = importedAssets[slot.asset] ?: run {
                                        val overlay = api.import(created, slot.asset)
                                        (overlay.createdId ?: overlay.media.firstOrNull { it.path == slot.asset }?.id
                                            ?: error("Could not identify B-roll media.")).also { importedAssets[slot.asset] = it }
                                    }
                                    val at = kotlin.math.floor(slot.at * output.fps) / output.fps
                                    val withOverlay = api.apply(created, Commands.addClip(overlayMedia, laneId, at, ripple = false))
                                    val broll = withOverlay.clip(withOverlay.createdId) ?: error("Could not identify B-roll clip.")
                                    val length = kotlin.math.floor(minOf(slot.duration, totalDuration - at, broll.duration) * output.fps) / output.fps
                                    require(length >= 1.0 / output.fps) { "B-roll is too short." }
                                    val edits = mutableListOf(Commands.updateClip(broll.id, JSONObject().put("muted", true).put("volume", 0.0)))
                                    withOverlay.mediaOf(broll)?.takeIf { it.width > 0 && it.height > 0 }?.let { dimensions ->
                                        val wr = output.width.toDouble() / dimensions.width
                                        val hr = output.height.toDouble() / dimensions.height
                                        edits += Commands.setClipTransform(broll.id, (maxOf(wr, hr) / minOf(wr, hr)).coerceIn(1.0, 8.0), 0.0, 0.0, 0.0)
                                    }
                                    if (broll.duration > length + 0.001) edits += Commands.trimClip(broll.id, "end", length - broll.duration, ripple = false)
                                    if (options.brollTransition && length >= .5) {
                                        val f = minOf(.2 / length, .25)
                                        for ((t, x) in listOf(0.0 to -1.0, f to 0.0, (1-f) to 0.0, 1.0 to 1.0)) {
                                            edits += Commands.setClipKey(broll.id, "offsetX", t, x)
                                            edits += Commands.setClipKey(broll.id, "opacity", t, if (t == 0.0 || t == 1.0) 0.0 else 1.0)
                                        }
                                    }
                                    output = api.apply(created, Commands.batch(edits))
                                    if (options.brollTransition) applyBrollRibbon(api, created, at, length, output.fps, output.width.toDouble() / output.height)
                                }
                            }
                            if (options.captions) for (clip in clips) {
                                val timed = segmentsFor(review, clip, range.id, options.keywordHighlight, options.speakerCaptions)
                                if (timed.isNotEmpty()) output = api.captionsPlace(created, clip.id, timed, options.placement, "medium", options.style, captionLayout(options.captionLayout))
                            }
                            val decoration = mutableListOf<JSONObject>()
                            if (options.title) output = applyOpeningTitle(api, created, totalDuration, options.style, draft?.title ?: candidate.title)
                            if (options.watermark.isNotBlank()) decoration += Commands.addTextClip(0.0,
                                Commands.textStyle(options.watermark.take(60), 0.035, "#FFFFFF").put("opacity", 0.75).put("maxWidth", 0.85),
                                duration = totalDuration).put("offsetY", -0.42)
                            if (options.emoji.isNotBlank()) decoration += Commands.addTextClip(0.0,
                                Commands.textStyle(options.emoji.take(20), 0.09, "#FFFFFF"), duration = minOf(totalDuration, 3.0))
                                .put("offsetY", -0.12)
                            if (options.fade) for ((index, clip) in clips.withIndex()) {
                                if (clip.duration < 1.0) continue
                                val fraction = minOf(0.3 / clip.duration, 0.25)
                                val fades = JSONObject()
                                if (index == 0) {
                                    decoration += Commands.setClipKey(clip.id, "opacity", 0.0, 0.0)
                                    decoration += Commands.setClipKey(clip.id, "opacity", fraction, 1.0)
                                    fades.put("fadeIn", 0.3)
                                }
                                if (index == clips.lastIndex) {
                                    decoration += Commands.setClipKey(clip.id, "opacity", 1.0 - fraction, 1.0)
                                    decoration += Commands.setClipKey(clip.id, "opacity", 1.0, 0.0)
                                    fades.put("fadeOut", 0.3)
                                }
                                if (fades.length() > 0) decoration += Commands.updateClip(clip.id, fades)
                            }
                            if (options.autoEmoji) for (cue in cues) {
                                decoration += Commands.addTextClip(cue.at,
                                    Commands.textStyle(cue.emoji, .085, "#FFFFFF"), duration = cue.end - cue.at).put("offsetY", -.12)
                            }
                            for (clip in clips) {
                                val localCues = clipCues(captionWindow(corrected, clip.sourceStart - source.offset, clip.duration), clip.duration)
                                val dimensions = output.mediaOf(clip)
                                val cover = if (dimensions != null && dimensions.width > 0 && dimensions.height > 0) {
                                    val w = output.width.toDouble() / dimensions.width
                                    val h = output.height.toDouble() / dimensions.height
                                    (maxOf(w,h) / minOf(w,h)).coerceAtMost(8.0)
                                } else 1.0
                                val baseScale = if (options.reframe == "fit") 1.0 else cover
                                var faceKeys: List<FancamTransformKey> = emptyList()
                                if (options.podcast == null && options.reframe in setOf("face", "dominant")) {
                                    try {
                                        state.update { it.copy(stage = "Batch tracking face " + (completed + 1) + "/" + pending.ids.size) }
                                        faceKeys = withContext(Dispatchers.IO) {
                                            val start = clip.sourceStart
                                            val end = start + clip.duration
                                            val hints = corrected.mapNotNull { line -> line.speaker?.let { id ->
                                                if(line.end>line.start && line.end+source.offset>start && line.start+source.offset<end)
                                                    SpeakerSpan(line.start+source.offset,line.end+source.offset,id) else null
                                            } }
                                            val result = if (options.reframe == "dominant") lacakWajahDominan(file.absolutePath, start, end,
                                                speakerAt = { t -> speakerFor(maxOf(start,t-.08),minOf(end,t+.08),hints) }) {
                                                if (batchCancel) throw CancellationException("Batch paused")
                                            } else {
                                            var config: FancamConfig? = null
                                            for (fraction in listOf(.15, .5, .8)) {
                                                if (batchCancel) throw CancellationException("Batch paused")
                                                val time = start + clip.duration * fraction
                                                val frame = pilihFrameFancam(file.absolutePath, time)
                                                try {
                                                    val face = primaryFaceIndex(frame.faces)
                                                    if (face >= 0) { config = FancamConfig(time, frame.faces[face], 1.0); break }
                                                } finally { frame.bitmap.recycle() }
                                            }
                                            val selectedFace = config ?: error("No face detected")
                                            lacakFancam(file.absolutePath, start, end, selectedFace) {
                                                if (batchCancel) throw CancellationException("Batch paused")
                                            }
                                            }
                                            planFancamTransformKeys(start, end, result.width, result.height, output.width, output.height, 1.0, result.path::at, result.path.jumpTimes)
                                        }
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { notes += "Face tracking unavailable; used centered fill." }
                                }
                                if (options.podcast == null && (options.reframe != "fit" || options.zoom || options.hookZoom)) {
                                    val keys = if (faceKeys.isNotEmpty()) faceKeys else {
                                        val times = (listOf(0.0, clip.duration) + if (options.hookZoom)
                                            (listOf(0.0) + localCues.map { it.at }).flatMap { t -> listOf(t, t+.25,t+.8,t+1.4) } else emptyList())
                                            .map { it.coerceIn(0.0, clip.duration) }.distinct().sorted()
                                        times.map { FancamTransformKey(it/clip.duration, baseScale, 0.0, 0.0) }
                                    }
                                    val first = keys.first()
                                    decoration += Commands.setClipTransform(clip.id, first.scale, first.offsetX, first.offsetY, 0.0)
                                    for (k in keys) {
                                        val z = hookZoomAt(k.at * clip.duration, clip.duration, localCues, options.zoom, options.hookZoom)
                                        decoration += Commands.setClipKey(clip.id, "scale", k.at, (k.scale*z).coerceAtMost(8.0))
                                        decoration += Commands.setClipKey(clip.id, "offsetX", k.at, (k.offsetX*z).coerceIn(-3.0,3.0))
                                        decoration += Commands.setClipKey(clip.id, "offsetY", k.at, (k.offsetY*z).coerceIn(-3.0,3.0))
                                    }
                                }
                            }
                            if (decoration.isNotEmpty()) output = api.apply(created, Commands.batch(decoration))
                            if (options.progress) {
                                val width = output.width.toDouble() / output.height.coerceAtLeast(1) * 0.09
                                val shape = JSONObject().put("kind", "square").put("width", width)
                                    .put("height", 0.009).put("fill", "#C6F43C").put("stroke", "")
                                val bar = api.apply(created, Commands.addShapeClip(0.0, shape, "Progress", totalDuration))
                                val barId = bar.createdId ?: error("Could not identify progress shape.")
                                api.apply(created, Commands.batch(listOf(
                                    Commands.setClipTransform(barId, 1.0, -0.4455, 0.46, 0.0),
                                    Commands.setClipKey(barId, "stretchX", 0.0, 0.1),
                                    Commands.setClipKey(barId, "stretchX", 1.0, 10.0),
                                    Commands.setClipKey(barId, "offsetX", 0.0, -0.4455),
                                    Commands.setClipKey(barId, "offsetX", 1.0, 0.0))))
                            }
                            val credits = JSONArray()
                            slots.map { it.asset }.distinct().forEach { asset ->
                                val sidecar = File(asset + ".source.json")
                                if (sidecar.isFile && sidecar.length() <= 65536) runCatching { credits.put(JSONObject(sidecar.readText())) }
                            }
                            if (credits.length() > 0) File(created, "ai-clip-sources.json").writeText(credits.toString())
                            api.save(created)
                            val saved = MomentOutput(range.id, range.sourceStart, range.duration, created, config = config, note = notes.distinct().joinToString(" "))
                            existing = saved
                            state.update { it.copy(outputs = it.outputs + saved) }
                            checkpoint()
                            }
                        } else {
                            val existingPath = checkNotNull(existing).project
                            check(existingPath != path)
                            target = existingPath
                            if (externalOwner?.startsWith("queue-") == true) app.clipQueue.markRendering(existingPath)
                            api.open(existingPath)
                            val creditFile = File(existingPath, "ai-clip-sources.json")
                            if (creditFile.isFile && creditFile.length() <= 65536) runCatching {
                                val credits = JSONArray(creditFile.readText())
                                for (i in 0 until credits.length()) credits.optJSONObject(i)?.optLong("id")?.takeIf { it > 0 }?.let(usedStockIds::add)
                            }
                        }
                        val saved = checkNotNull(existing)
                        val projectPath = checkNotNull(target)
                        val revision = withContext(Dispatchers.IO) { projectRevision(File(projectPath)) }
                        val choice = ExportChoice(options.resolution.takeIf { it > 0 } ?: lastChoice.shortSide,
                            options.fps.takeIf { it > 0 }, options.quality.takeIf { it.isNotBlank() }?.let { ExportQuality.valueOf(it) }
                                ?: ExportQuality.Recommended)
                        val exportSettings = "${choice.shortSide}:${choice.fps ?: 0}:${choice.quality.name}"
                        val publishedStillPresent = options.export && saved.matchesPublishedRevision(revision) &&
                            saved.publishedSettings == exportSettings && hasPublishedFile(saved)
                        if (options.export && !batchCancel && !publishedStillPresent) {
                            val output = api.get(projectPath)
                            state.update { it.copy(stage = "Batch export ${completed + 1}/${pending.ids.size}") }
                            app.exports.dismiss()
                            batchExporting = true
                            app.exports.start(projectPath, output.name, output.width, output.height, choice).getOrThrow()
                            if (batchCancel) app.exports.cancel()
                            // The same export manager publishes the real engine output.
                            val terminal = app.exports.state.first { status ->
                                if (status is ExportState.Running) state.update { it.copy(
                                    stage = "Batch export " + (completed + 1) + "/" + pending.ids.size + " · " + (status.fraction * 100).toInt() + "%",
                                    progress = ((completed + status.fraction) / pending.ids.size).coerceIn(0f, 1f)) }
                                status is ExportState.Done || status is ExportState.Failed
                            }
                            batchExporting = false
                            if (terminal is ExportState.Failed) {
                                if (terminal.cancelled && batchCancel) break
                                error("Export failed: ${terminal.message}")
                            }
                            terminal as ExportState.Done
                            check(terminal.file.isFile && terminal.file.length() > 0) { "Export did not create a file." }
                            val published = terminal.published?.toString()
                            if (published == null) {
                                error("Output was rendered but could not be published. Open the separate project to export again.")
                            }
                            state.update { st -> st.copy(outputs = st.outputs.map { if (it == saved) it.copy(published = published, publishedRevision = revision, publishedSettings = exportSettings) else it }) }
                            checkpoint()
                        }
                        readyProject = projectPath
                        state.update { current ->
                            val updated = requireNotNull(current.batch).record(id, null)
                            current.copy(batch = updated, progress = updated.completed.size.toFloat() / pending.ids.size)
                        }
                        checkpoint()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val detail = e.message ?: "Could not process this moment."
                        state.update { it.copy(batch = requireNotNull(it.batch).record(id, detail)) }
                        checkpoint()
                    } finally {
                        if (batchExporting) app.exports.cancel()
                        batchExporting = false
                        val closing = target
                        if (closing != null && closing != path) withContext(NonCancellable) {
                            runCatching { api.close(closing, save = false) }
                        }
                        if (externalOwner?.startsWith("queue-") == true) app.clipQueue.markRendering(null)
                    }
                }
                if (batchCancel) state.update { it.copy(error = "Batch cancelled. Completed projects and exports are preserved. Resume when ready.") }
                else {
                    val finished = requireNotNull(state.value.batch)
                    if (finished.completed.size == finished.ids.size) {
                        state.update { it.copy(batch = null) }
                        checkpoint()
                    } else {
                        val detail = finished.failures.values.firstOrNull().orEmpty()
                        state.update { it.copy(error = "${finished.completed.size}/${finished.ids.size} completed. $detail".trim()) }
                    }
                }
                if (editor != null) api.get(path) else null
            } catch (e: CancellationException) {
                if (batchExporting) app.exports.cancel()
                if (!batchCancel) throw e else null
            } catch (e: Exception) {
                state.update { it.copy(error = e.message ?: "Batch stopped. Completed projects are preserved.") }
                runCatching { api.get(path) }.getOrNull()
            } finally {
                batchExporting = false
                state.update { if (planSaved) it.copy(running = false) else it.copy(running = false, batch = review.batch, automatic = review.automatic) }
            }
        }
        if (editor != null) editor.edit("Auto Clip separate projects", work)
        else remoteJob = viewModelScope.launch {
            work()
            val finished = state.value
            if (!batchCancel && finished.error == null && finished.batch == null && !finished.running) {
                readyProject?.let { onEditableReady?.invoke(it) }
            }
        }
    }

    fun resumeBatch(editor: EditorViewModel?, retryMoment: MomentId? = null) {
        val snapshot = state.value
        val plan = snapshot.batch ?: return
        if (snapshot.running || snapshot.pending.isNotEmpty()) return
        val chosen = plan.ids.mapNotNull { id -> snapshot.candidates.firstOrNull { it.id == id } }
        if (chosen.size != plan.ids.size) {
            state.update { it.copy(error = "Saved candidates are missing. Clear the batch.") }
            return
        }
        val o = plan.options
        separateOutputs(editor, chosen, o.export, o.captions, o.style, o.placement, o.title, o.watermark, o.zoom,
            o.broll.takeIf { it.isNotBlank() }?.let { File(it) }, resume = true,
            progressBar = o.progress, emoji = o.emoji, fade = o.fade, optionsOverride = o, retryMoment = retryMoment)
    }

    fun clearBatch() {
        if (state.value.running) return
        state.update { it.copy(batch = null, error = null) }
        persistReview()
    }

    /** Captions go through the original native caption lane/styling engine. */
    fun captionAdded(editor: EditorViewModel, style: String, placement: String, size: String) {
        val review = state.value
        val source = review.source ?: return
        if (review.running || review.pending.isNotEmpty() || review.receipts.isEmpty()) return
        state.update { it.copy(running = true, stage = "Adding captions", error = null) }
        editor.edit("Auto Clip captions") {
            var latest: ProjectView? = null
            try {
                var view = api.get(path)
                check(view.timelineId == source.timeline) { "Open the original timeline." }
                val attached = api.request(JSONObject().put("method", "captions.list").put("path", path)) as JSONArray
                val captioned = (0 until attached.length()).mapNotNull { attached.optJSONObject(it)?.optString("heardIn") }.toSet()
                var applied = 0
                for (id in review.receipts.values.distinct()) {
                    val clip = view.clip(id) ?: continue
                    if (id in captioned || clip.mediaId != source.media || clip.speed != 1.0 ||
                        clip.sourceStart < source.offset || clip.sourceStart + clip.duration > source.offset + source.length + 0.001) continue
                    val segments = segmentsFor(review, clip, review.receipts.entries.firstOrNull { it.value == id }?.key)
                    if (segments.isEmpty()) continue
                    view = api.captionsPlace(path, id, segments, placement, size, style, null)
                    latest = view
                    api.save(path)
                    applied++
                }
                if (applied == 0) state.update { it.copy(error = "No uncaptioned added clips with complete speech were found.") }
                latest ?: view
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                state.update { it.copy(error = "Could not place all captions. Existing captions are preserved; retry will skip captioned clips.") }
                latest ?: runCatching { api.get(path) }.getOrNull()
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
internal fun AutoClipAddon(model: AutoClipViewModel, editor: EditorViewModel, preferred: String?, close: () -> Unit,
    enqueue: (ClipQueueJob) -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val editing by editor.ui.collectAsStateWithLifecycle()
    val store = editor.models
    val models by store.state.collectAsStateWithLifecycle()
    val notificationContext = LocalContext.current
    var notificationAsked by remember { mutableStateOf(false) }
    var afterNotification by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        val action = afterNotification
        afterNotification = null
        action?.invoke()
    }
    fun startAnalysisAction(action: () -> Unit) {
        if (!notificationAsked && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(notificationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationAsked = true
            afterNotification = action
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else action()
    }
    val view = editing.view
    val source = state.source
    val clips = view?.clips.orEmpty().filter { view?.let { v -> AutoClipSource.capture(v, it.id) } != null }
    var clipId by remember { mutableStateOf(preferred) }
    var speechModel by remember { mutableStateOf<String?>(null) }
    val defaultLanguage = LocalContext.current.resources.configuration.locales[0].language.takeIf { it == "id" }
    var language by remember { mutableStateOf<String?>(defaultLanguage) }

    var target by remember(state.target) { mutableDoubleStateOf(state.target) }
    var count by remember(state.limit) { mutableIntStateOf(state.limit) }
    val actualIds = view?.clips.orEmpty().filter { it.mediaId == source?.media }.map { it.id }.toSet()
    val available = state.candidates
    val checked = state.selected ?: available.map { it.id }.toSet()
    val selected = available.filter { it.id in checked }
    val appendSelected = state.appendable(selected, actualIds)
    var expanded by remember { mutableStateOf<MomentId?>(null) }
    var captionStyle by remember { mutableStateOf("concat.highlight") }
    var captionPlacement by remember { mutableStateOf("bottom") }
    var batchOptions by remember { mutableStateOf(false) }
    var automaticCount by remember { mutableStateOf<Int?>(null) }
    var render by remember(state.jobOptions) { mutableStateOf(state.jobOptions ?: defaultClipOptions()) }
    fun changeRender(value: BatchOptions) { render = value; if (source != null) model.setOptions(value) }
    val outputFps = rememberOutputFps(state.assetFile(editor.path), render.fps)
    var editMoment by remember { mutableStateOf<MomentCandidate?>(null) }
    var quickMoment by remember { mutableStateOf<MomentCandidate?>(null) }
    var confirmClearBatch by remember { mutableStateOf(false) }
    var stockPicker by remember { mutableStateOf(false) }
    var brollError by remember { mutableStateOf<String?>(null) }
    var outputError by remember { mutableStateOf<String?>(null) }
    var brollLoading by remember { mutableStateOf(false) }
    val pickerScope = rememberCoroutineScope()
    val brollPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        if (uris.isNotEmpty()) pickerScope.launch {
            brollLoading = true
            try { val assets = uris.take(10 - render.assets.size).map { editor.copyAddonMedia(it).absolutePath }; changeRender(render.copy(broll = "", brollPaths = (render.assets + assets).distinct().take(10))); brollError = null }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { brollError = "Could not read B-roll." }
            finally { brollLoading = false }
        }
    }
    val sourceValid = view != null && source?.matches(view) == true
    val busy = state.running || editing.busy
    val needsRecovery = state.pending.isNotEmpty()
    val canResumeBatch = !busy && !needsRecovery && source != null
    val canReview = canResumeBatch && state.batch == null && state.automatic == null
    val app = LocalContext.current.applicationContext.concat
    val activityContext = LocalContext.current
    val media = app.media
    val defaultTranscript = remember { app.aiSettings.plan(AiTask.TRANSCRIPT) }
    val defaultMoment = remember { app.aiSettings.plan(AiTask.MOMENT) }
    var transcriptPlan by remember(state.transcriptPlanJson) { mutableStateOf(state.transcriptPlanJson.takeIf { it.isNotBlank() }?.let { AiPlan.fromJson(it) } ?: defaultTranscript) }
    var momentPlan by remember(state.momentPlanJson) { mutableStateOf(state.momentPlanJson.takeIf { it.isNotBlank() }?.let { AiPlan.fromJson(it) } ?: defaultMoment) }
    fun queueAnalysis(selected: AutoClipSource, duration: Double, limit: Int, automatic: Boolean,
        resume: Boolean = false, options: BatchOptions = render) {
        val file = if (resume) state.assetFile(editor.path) else File(selected.path).let {
            if (it.isAbsolute) it else File(editor.path, it.path)
        }
        if (file == null) return
        val cfg = ClipJobConfig(
            if (resume) state.speechModel else speechModel.orEmpty(),
            if (resume) state.language else language ?: "auto",
            duration, limit, automatic, transcriptPlan.json().toString(), momentPlan.json().toString(),
            options.copy(export = automatic))
        val existingId = state.analysisId.takeIf { resume && it.isNotBlank() }
        enqueue(projectClipJob(editor.path, File(selected.path).name, selected, file.absolutePath, cfg,
            existingId ?: UUID.randomUUID().toString()))
    }
    LaunchedEffect(Unit) { store.refresh() }
    DisposableEffect(editor) { onDispose { editor.stopMomentPreview() } }
    LaunchedEffect(clips, preferred, source) {
        clipId = source?.clip ?: preferred?.takeIf { id -> clips.any { it.id == id } }
            ?: clipId?.takeIf { id -> clips.any { it.id == id } } ?: clips.firstOrNull()?.id
    }
    LaunchedEffect(models.info.transcribers, language) {
        speechModel = chooseAutoClipModel(models.info.transcribers, speechModel, language)
    }
    LaunchedEffect(transcriptPlan.remote) { if (transcriptPlan.remote && language !in listOf(null, "id", "en")) language = null }
    val localReady = models.info.transcribers.any {
        it.id == speechModel && it.downloaded && it.supportsAutoClipLanguage(language)
    }
    val remoteReady = transcriptPlan.remote && transcriptPlan.routes.any { it.enabled }
    // The native Whisper path supports the full list. The Gemini adapters
    // currently offer only explicit Indonesian and English language hints.
    val languageOptions = if (transcriptPlan.remote) CAPTION_LANGUAGES.take(3) else CAPTION_LANGUAGES
    val readyToTranscribe = if (transcriptPlan.remote) remoteReady && (!transcriptPlan.fallbackLocal || localReady) else localReady
    LaunchedEffect(view, state.pending) {
        if (view != null && !editing.busy) model.reconcile(editor, view)
    }
    models.error?.let { message ->
        AlertDialog(onDismissRequest = store::dismissError, text = { Text(message) },
            confirmButton = { TextButton(onClick = store::dismissError) { Text(stringResource(R.string.phoneCommon_ok)) } })
    }
    if (stockPicker) PixabayPickerDialog(initialQuery = suggestedStockQueries(state.lines).firstOrNull() ?: clipCues(state.lines, source?.length ?: 0.0).firstOrNull()?.keyword.orEmpty(), onClose = { stockPicker = false }, onPicked = { changeRender(render.copy(broll = "", brollPaths = (render.assets + it.absolutePath).distinct().take(10))); stockPicker = false })
    val pick = view?.let { v -> clipId?.let { AutoClipSource.capture(v, it) } }
    if (confirmClearBatch) AlertDialog(onDismissRequest = { confirmClearBatch = false },
        title = { Text(stringResource(R.string.phoneAiClip_clearIncompleteBatchPlan)) },
        text = { Text(stringResource(R.string.phoneAiClip_thisOnlyForgetsThePending)) },
        confirmButton = { TextButton(onClick = { confirmClearBatch = false; model.clearBatch() }) { Text(stringResource(R.string.phoneAiClip_clearPlan)) } },
        dismissButton = { TextButton(onClick = { confirmClearBatch = false }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    automaticCount?.let { n ->
        AlertDialog(onDismissRequest = { automaticCount = null },
            title = { Text("Run automatic Top $n?") },
            text = { Text("Transcribe the selected video, rank up to $n moments of about ${target.toInt()} seconds, create separate projects and export to Movies/Concat. Remote providers may consume your quota; the original project is preserved.") },
            confirmButton = { TextButton(onClick = {
                automaticCount = null
                val selectedSource = pick ?: return@TextButton
                val duration = target
                editor.stopMomentPreview()
                startAnalysisAction {
                    queueAnalysis(selectedSource, duration, n, automatic = true)
                }
            }) { Text(stringResource(R.string.phoneAiClip_run)) } },
            dismissButton = { TextButton(onClick = { automaticCount = null }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    }
    editMoment?.let { moment ->
        val actual = moment.withTrim(state.trims[moment.id], source?.length)
        MomentCorrectionDialog(moment, actual, state.lines, state.drafts[moment.id], editing.position - (view?.clip(source?.clip)?.start ?: 0.0),
            onSeek = { t -> editor.scrubTo((view?.clip(source?.clip)?.start ?: 0.0) + t) },
            onPlay = {
                val clip = view?.clip(source?.clip)
                if (source != null && clip != null && view != null) runCatching {
                    momentPreviewRange(source, moment, state.trims[moment.id], view.fps, clip.start)
                }.getOrNull()?.let { editor.playMomentPreview(it.first, it.second, loop = true) }
            },
            onClose = { editMoment = null }, onSave = { model.setDraft(moment.id, it); editMoment = null })
    }
    quickMoment?.let { moment ->
        val current = state.drafts[moment.id] ?: MomentDraft()
        QuickMomentDialog(moment, render.withQuickStyle(current.renderOverride),
            source?.path?.let { if (File(it).isAbsolute) it else File(editor.path, it).absolutePath },
            (source?.offset ?: 0.0) + (state.trims[moment.id]?.start ?: moment.start),
            initialEditChoice = current.editChoice, trim = state.trims[moment.id], analysisSource = source, fps = outputFps,
            onClose = { quickMoment = null },
            onSave = { options, all, editChoice ->
                model.setDrafts(quickEditDrafts(state.drafts, checked, moment.id, options, all, editChoice))
                quickMoment = null
            }, onReset = { model.setDraft(moment.id, current.copy(renderOverride = null, editChoice = "none")); quickMoment = null })
    }
    ToolPanel("Auto Clip", onClose = { if (state.stage !in setOf("Adding moments", "Adding captions") || !state.running) close() }, scroll = false) {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.running && source == null) {
                Text(state.stage, color = ConcatColors.fg)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (source == null) {
                Text(stringResource(R.string.phoneAiClip_video), style = ConcatType.heading)
                if (clips.isEmpty()) Text(stringResource(R.string.phoneAiClip_importAVideoAtNormal), color = ConcatColors.fgMuted)
                clips.forEach { clip ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(clipId == clip.id, { clipId = clip.id }, enabled = !busy)
                        Text(clip.name.ifBlank { "Video" } + " · " + timecode(clip.duration, view?.fps ?: 30.0))
                    }
                }
                ContentPresetControls(render, !busy, ::changeRender)
                PlanPicker(stringResource(R.string.phoneAiClip_speechProvider), defaultTranscript, transcriptPlan, !busy) { transcriptPlan = it }
                PlanPicker(stringResource(R.string.phoneAiClip_momentRankingProvider), defaultMoment, momentPlan, !busy) { momentPlan = it.copy(customPrompt = momentPlan.customPrompt, strategy = momentPlan.strategy) }
                MomentStrategyControls(momentPlan, !busy) { momentPlan = it }
                if (!momentPlan.strategy.acceptsTarget(target)) Text("Choose a duration within the strategy bounds.", color = ConcatColors.warn)
                if (transcriptPlan.remote) {
                    Text("Remote ASR · " + transcriptPlan.routes.filter { it.enabled }.joinToString { it.label }.ifBlank { "No active route" },
                        color = ConcatColors.accent, style = ConcatType.label)
                    Text(stringResource(R.string.phoneAiClip_audioWillBeSentTo), color = ConcatColors.fgMuted)
                }
                Text(stringResource(R.string.common_language), style = ConcatType.heading)
                SpeechLanguagePicker(languageOptions, language, enabled = !busy) { language = it }
                Text(if (transcriptPlan.remote) stringResource(R.string.phoneAiClip_localSpeechModelFallback) else stringResource(R.string.phoneAiClip_localSpeechModel), style = ConcatType.heading)
                Text(stringResource(R.string.phoneAiClip_forBahasaIndonesiaOrAuto), color = ConcatColors.fgMuted)
                if (!models.loaded) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                ModelPicker(models.info.transcribers, speechModel, models.downloads, { speechModel = it.id }, store::download,
                    enabled = !busy, canSelect = { it.supportsAutoClipLanguage(language) })
                if (!localReady && (!transcriptPlan.remote || transcriptPlan.fallbackLocal)) {
                    Text(stringResource(R.string.phoneAiClip_downloadACompatibleLocalModel), color = ConcatColors.warn)
                }
                if (models.loaded && models.info.transcribers.isEmpty()) {
                    OutlinedButton(onClick = store::refresh) { Text(stringResource(R.string.phoneAiClip_reloadModels)) }
                }
                Text(stringResource(R.string.phoneAiClip_backgroundExplain), color = ConcatColors.fgMuted)
                Button(onClick = { if (pick != null) startAnalysisAction { queueAnalysis(pick, target, count, automatic = false) } },
                    enabled = !busy && pick != null && readyToTranscribe && momentPlan.strategy.acceptsTarget(target),
                    modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiClip_transcribeBackground)) }
                OutlinedButton(onClick = { batchOptions = !batchOptions }) { Text(if (batchOptions) stringResource(R.string.phoneAiClip_hideRenderSettings) else stringResource(R.string.phoneAiClip_configureRender)) }
                if (batchOptions) ClipRenderOptions(render, !busy && !brollLoading, ::changeRender, {
                    brollPicker.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                }, { stockPicker = true }, previewSource = pick?.path?.let { if (File(it).isAbsolute) it else File(editor.path, it).absolutePath })
                Text(stringResource(R.string.phoneAiClip_automaticPipeline), style = ConcatType.heading)
                Text(stringResource(R.string.phoneAiClip_transcribeRankSeparateProjectsExport), color = ConcatColors.fgMuted)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(15, 30, 45, 60, 90).forEach { seconds ->
                        FilterChip(target == seconds.toDouble(), { target = seconds.toDouble() }, label = { Text("${seconds}s") }, enabled = !busy)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 3, 6).forEach { n ->
                        OutlinedButton(onClick = { automaticCount = n },
                            enabled = !busy && pick != null && readyToTranscribe && render.layoutReady && momentPlan.strategy.acceptsTarget(target) &&
                                app.exports.state.value !is ExportState.Running) { Text("Top $n") }
                    }
                }
            } else {
                if (state.running) {
                    Text(state.stage, style = ConcatType.heading)
                    if (state.stage in setOf("Ranking moments", "Adding moments", "Adding captions", "Recovering last append")) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    }
                    if (state.stage !in listOf("Adding moments", "Adding captions", "Recovering last append", "Loading review")) {
                        TextButton(onClick = model::cancel) { Text(stringResource(R.string.phoneAiClip_cancel)) }
                    }
                } else {
                    if (!sourceValid) Text("Source clip is no longer on the timeline. Saved moments are still available; append requires the original clip.", color = ConcatColors.warn)
                    if (needsRecovery) {
                        Text(stringResource(R.string.phoneAiClip_aPreviousAppendMustBe), color = ConcatColors.warn)
                        OutlinedButton(onClick = { view?.let { model.reconcile(editor, it) } },
                            enabled = view?.timelineId == source.timeline && !editing.busy) { Text(stringResource(R.string.phoneAiClip_retryRecovery)) }
                    } else if (state.lines.isEmpty()) {
                        Text(stringResource(R.string.phoneAiClip_noCompletedTranscriptIsAvailable), color = ConcatColors.fgMuted)
                        if (state.automatic == null) Button(onClick = { startAnalysisAction {
                            queueAnalysis(source, state.target, state.limit, automatic = false, resume = true)
                        } }, enabled = canReview && sourceValid) { Text(stringResource(R.string.phoneAiClip_resumeTranscription)) }
                    } else {
                        if (state.transcriptProvider.isNotBlank()) Text("Transcript · ${state.transcriptProvider}", color = ConcatColors.fgMuted)
                        Text(if (momentPlan.remote) "Remote ranking · " + momentPlan.routes.filter { it.enabled }.joinToString { it.label }.ifBlank { "No active route" } else "Local ranking",
                            color = ConcatColors.fgMuted, style = ConcatType.label)
                        MomentStrategyControls(momentPlan, canReview) { next -> momentPlan = next; model.setMomentPlan(next) }
                        if (!momentPlan.strategy.acceptsTarget(target)) Text("Choose a duration within the strategy bounds.", color = ConcatColors.warn)
                        Text(stringResource(R.string.phoneAiClip_targetDuration), style = ConcatType.heading)
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(15, 30, 45, 60, 90).forEach { seconds ->
                                FilterChip(target == seconds.toDouble(), { target = seconds.toDouble() },
                                    label = { Text("${seconds}s") }, enabled = canReview)
                            }
                        }
                        Text("Maximum clips: $count")
                        Slider(count.toFloat(), { count = it.toInt() }, valueRange = 1f..6f, steps = 4, enabled = canReview)
                        Button(onClick = { model.rank(target, count) }, enabled = canReview && momentPlan.strategy.acceptsTarget(target)) { Text(stringResource(R.string.phoneAiClip_findMoments)) }
                        OutlinedButton(onClick = {
                            editor.stopMomentPreview()
                            model.rank(target, count) { ranked ->
                                model.separateOutputs(editor, ranked.take(count), true, render.captions, render.style,
                                    render.placement, render.title, render.watermark, render.zoom, leaseHeld = true,
                                    optionsOverride = render.copy(export = true))
                            }
                        }, enabled = canReview && render.layoutReady && momentPlan.strategy.acceptsTarget(target) && !brollLoading && app.exports.state.value !is ExportState.Running) {
                            Text("Rank and export top $count automatically")
                        }
                    }
                    state.automatic?.let { automatic ->
                        Text("Saved automatic pipeline · Top ${automatic.count}", style = ConcatType.heading)
                        Button(onClick = { editor.stopMomentPreview()
                            if (state.lines.isEmpty()) startAnalysisAction {
                                queueAnalysis(source, automatic.target, automatic.count, automatic = true, resume = true,
                                    options = automatic.options ?: render)
                            } else model.resumeAutomatic(editor)
                        },
                            enabled = canResumeBatch, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiClip_resumeAutomaticPipeline)) }
                        TextButton(onClick = model::clearAutomatic, enabled = !busy) { Text(stringResource(R.string.phoneAiClip_continueManuallyInstead)) }
                    }
                    state.batch?.let { batch ->
                        Text("Saved batch · ${batch.ids.size} planned outputs", style = ConcatType.heading)
                        Text(stringResource(R.string.phoneAiClip_resumeUsesTheSavedTrim), color = ConcatColors.fgMuted)
                        Button(onClick = { editor.stopMomentPreview(); model.resumeBatch(editor) },
                            enabled = canResumeBatch, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiClip_resumeBatch)) }
                        TextButton(onClick = { confirmClearBatch = true }, enabled = !busy) { Text(stringResource(R.string.phoneAiClip_clearSavedBatchPlan)) }
                    }
                    if (state.candidates.isNotEmpty()) {
                        Text("Review moments · ${selected.size} selected", style = ConcatType.heading)
                        Text("${state.momentProvider.ifBlank { "Local" }} ranking · Scores are estimates, not predictions of views.", color = ConcatColors.fgMuted, style = ConcatType.label)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(1, 3, 6).forEach { limit ->
                                TextButton(onClick = { model.selectMoments(available.take(limit).map { it.id }.toSet()) },
                                    enabled = canReview && available.size >= limit) { Text("Top $limit") }
                            }
                        }
                        state.candidates.forEachIndexed { index, moment ->
                            val added = state.added(moment, actualIds)
                            val trim = state.trims[moment.id]
                            val actual = moment.withTrim(trim, source.length)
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
                                    Checkbox(checked = moment.id in checked,
                                        onCheckedChange = { yes -> model.selectMoments(if (yes) checked + moment.id else checked - moment.id) },
                                        enabled = canReview)
                                    Box(Modifier.size(width = 76.dp, height = 54.dp).clip(RoundedCornerShape(6.dp))
                                        .background(ConcatColors.well), contentAlignment = Alignment.Center) {
                                        if (thumb != null) Image(thumb, "Moment ${index + 1} thumbnail",
                                            Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                        else Text(stringResource(R.string.phoneAiClip_preview), color = ConcatColors.fgMuted, style = ConcatType.caption)
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text((state.drafts[moment.id]?.title ?: moment.title).ifBlank { "Moment ${index + 1}" },
                                            color = ConcatColors.fg, style = ConcatType.heading)
                                        Text(if (added) "Added to timeline" else "Score ${moment.score}",
                                            color = if (added) ConcatColors.green else ConcatColors.accent, style = ConcatType.label)
                                        Text("%.1f–%.1f s · %.1f s".format(actual.start, actual.end, actual.end - actual.start),
                                            color = ConcatColors.fgMuted, style = ConcatType.label)
                                    }
                                }
                                Text(moment.text.take(if (expanded == moment.id) 1200 else 160), color = ConcatColors.fg)
                                if (moment.reason.isNotBlank()) Text(moment.reason, color = ConcatColors.fgMuted, style = ConcatType.label)
                                if (moment.editAdvice.isNotBlank() || moment.postCaption.isNotBlank() || moment.hashtags.isNotBlank()) {
                                    var adviceOpen by remember(moment.id) { mutableStateOf(false) }
                                    TextButton(onClick = { adviceOpen = !adviceOpen }) { Text(if (adviceOpen) "Hide editorial plan" else "Editorial plan / post text") }
                                    if (adviceOpen) {
                                        Text("Opening: ${moment.opening}\nClosing: ${moment.closing}", color = ConcatColors.fg)
                                        if (moment.editAdvice.isNotBlank()) Text("Suggestions — review in the native timeline before applying:\n${moment.editAdvice}", color = ConcatColors.fgMuted)
                                        if (moment.postCaption.isNotBlank() || moment.hashtags.isNotBlank()) {
                                            val post = listOf(moment.postCaption, moment.hashtags).filter { it.isNotBlank() }.joinToString("\n")
                                            Text(post, color = ConcatColors.fg)
                                            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                                            TextButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(post)) }) { Text("Copy post caption") }
                                        }
                                    }
                                }
                                val cues = remember(state.lines, actual, state.drafts[moment.id]) {
                                    clipCues(captionWindow(correctedLines(state.lines, state.drafts[moment.id]), actual.start, actual.end - actual.start), actual.end - actual.start)
                                }
                                if (cues.isNotEmpty()) Text(cues.take(4).joinToString(" · ") { "%.1fs %s".format(it.at, it.keyword) },
                                    color = ConcatColors.accent, style = ConcatType.caption)
                                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(enabled = canReview && preview != null,
                                        onClick = { preview?.let { editor.playMomentPreview(it.first, it.second, loop = true) } }) { Text(stringResource(R.string.phoneAiClip_play)) }
                                    TextButton(enabled = canReview && preview != null,
                                        onClick = { preview?.let { editor.scrubTo(it.first) } }) { Text(stringResource(R.string.phoneAiClip_start)) }
                                    TextButton(enabled = canReview && preview != null,
                                        onClick = { preview?.let { editor.scrubTo(it.second) } }) { Text(stringResource(R.string.phoneAiClip_end)) }
                                    TextButton(enabled = canReview, onClick = { quickMoment = moment }) { Text("Quick Edit") }
                                    TextButton(enabled = canReview,
                                        onClick = { expanded = if (expanded == moment.id) null else moment.id }) {
                                        Text(if (expanded == moment.id) "Done" else "Trim")
                                    }
                                }
                                if (expanded == moment.id) {
                                    Text(stringResource(R.string.phoneAiClip_trimAcrossTheSourceStart), color = ConcatColors.fgMuted, style = ConcatType.label)
                                    val lower = minOf(actual.start, (moment.start - 30).coerceAtLeast(0.0))
                                    val upper = maxOf(actual.end, (moment.end + 30).coerceAtMost(source.length))
                                    val span = upper - lower
                                    RangeSlider(value = ((actual.start - lower) / span).toFloat().coerceIn(0f, 1f)..((actual.end - lower) / span).toFloat().coerceIn(0f, 1f),
                                        onValueChange = { range ->
                                            val next = MomentTrim(lower + span * range.start, lower + span * range.endInclusive)
                                            if (next.inSource(source.length) && runCatching {
                                                momentSourceRanges(source.offset, source.length, source.total, fps, listOf(moment.withTrim(next, source.length)))
                                            }.isSuccess) model.setTrim(moment, next)
                                        }, onValueChangeFinished = model::persistReview, enabled = canReview)
                                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                                        TextButton(onClick = { model.setTrim(moment, MomentTrim((actual.start - 3).coerceAtLeast(0.0), actual.end)) }, enabled = canReview) { Text(stringResource(R.string.phoneAiClip_start3s)) }
                                        TextButton(onClick = { model.setTrim(moment, MomentTrim(actual.start, (actual.end + 3).coerceAtMost(source.length))) }, enabled = canReview) { Text(stringResource(R.string.phoneAiClip_end3s)) }
                                        TextButton(onClick = { editMoment = moment }, enabled = canReview) { Text(stringResource(R.string.phoneAiClip_editTitleCaptions)) }
                                    }
                                    TextButton(enabled = canReview && trim != null, onClick = {
                                        model.setTrim(moment, null); model.persistReview()
                                    }) { Text(stringResource(R.string.phoneAiClip_resetTrim)) }
                                }
                            }
                        }
                        Button(onClick = { editor.stopMomentPreview(); model.append(editor, appendSelected) {} },
                            enabled = canReview && sourceValid && appendSelected.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.phoneAiClip_appendSelectedToTimeline))
                        }
                        OutlinedButton(onClick = { batchOptions = !batchOptions },
                            enabled = canReview && selected.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                            Text(if (batchOptions) stringResource(R.string.phoneAiClip_hideSeparateOutputOptions) else stringResource(R.string.phoneAiClip_separateProjectsBatchExport))
                        }
                        if (batchOptions) {
                            Text(stringResource(R.string.phoneAiClip_eachSelectedMomentBecomesIts), color = ConcatColors.fgMuted)
                            Text("Quick Edit overrides apply to separate projects; open the editable output for Advanced Edit in the original Concat timeline.", color = ConcatColors.fgMuted)
                            ClipRenderOptions(render, canReview && !brollLoading, ::changeRender, {
                                brollPicker.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            }, { stockPicker = true }, previewSource = source.path.let { if (File(it).isAbsolute) it else File(editor.path, it).absolutePath },
                                previewTitle = selected.firstOrNull()?.let { state.drafts[it.id]?.title ?: it.title }.orEmpty(),
                                previewCaption = selected.firstOrNull()?.text.orEmpty(),
                                previewOffset = source.offset + (selected.firstOrNull()?.let { state.trims[it.id]?.start ?: it.start } ?: 0.0))
                            if (brollLoading) Text(stringResource(R.string.phoneAiClip_readingBRoll))
                            brollError?.let { Text(it, color = ConcatColors.warn) }
                            OutlinedButton(onClick = {
                                editor.stopMomentPreview()
                                model.separateOutputs(editor, selected, false, render.captions, render.style, render.placement, render.title, render.watermark, render.zoom,
                                    optionsOverride = render.copy(export = false))
                            }, enabled = canReview && selected.isNotEmpty() && render.layoutReady && !brollLoading, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiClip_createSeparateProjects)) }
                            Button(onClick = {
                                editor.stopMomentPreview()
                                model.separateOutputs(editor, selected, true, render.captions, render.style, render.placement, render.title, render.watermark, render.zoom,
                                    optionsOverride = render.copy(export = true))
                            }, enabled = canReview && selected.isNotEmpty() && render.layoutReady && !brollLoading, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiClip_createAndExportSelected)) }
                            Text(stringResource(R.string.phoneAiClip_usesTheSelectedRenderSettings), color = ConcatColors.fgMuted)
                        }
                        if (state.outputs.isNotEmpty()) {
                            Text("Separate outputs · ${state.outputs.size}", style = ConcatType.heading)
                            outputError?.let { Text(it, color = ConcatColors.warn) }
                            state.outputs.forEach { output ->
                                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                    .background(ConcatColors.raised).padding(8.dp)) {
                                    Text(File(output.project).name,
                                        color = ConcatColors.fg, style = ConcatType.heading)
                                    Text(if (output.published.isNotBlank()) stringResource(R.string.phoneAiClip_exportedEditableProject) else stringResource(R.string.phoneAiClip_editableProjectOpenFromHome),
                                        color = ConcatColors.fgMuted, style = ConcatType.label)
                                    if (output.note.isNotBlank()) Text(output.note, color = ConcatColors.warn)
                                    if (output.published.isNotBlank()) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        val uri = android.net.Uri.parse(output.published)
                                        TextButton(onClick = {
                                            runCatching {
                                                activityContext.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW)
                                                    .setDataAndType(uri, "video/mp4")
                                                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                            }.onFailure { outputError = "The exported video is unavailable." }
                                        }) { Text(stringResource(R.string.phoneAiClip_playExport)) }
                                        TextButton(onClick = {
                                            runCatching {
                                                val intent = android.content.Intent(android.content.Intent.ACTION_SEND)
                                                    .setType("video/mp4")
                                                    .putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                activityContext.startActivity(android.content.Intent.createChooser(intent, "Share exported moment"))
                                            }.onFailure { outputError = "Could not share this export." }
                                        }) { Text(stringResource(R.string.phoneAiClip_share)) }
                                    }
                                }
                            }
                        }
                        if (state.receipts.values.any { it in actualIds }) {
                            Text(stringResource(R.string.phoneAiClip_captionsForAddedMoments), style = ConcatType.heading)
                            Text(stringResource(R.string.phoneAiClip_reuseTheActualTranscriptTrimmed), color = ConcatColors.fgMuted)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("classic", "highlight", "karaoke", "pop", "flash", "box", "subtle", "citrus", "electric", "editorial", "paper").forEach { name ->
                                    FilterChip(captionStyle == "concat.$name", { captionStyle = "concat.$name" },
                                        label = { Text(name.replaceFirstChar { it.uppercase() }) }, enabled = canReview)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("bottom", "middle", "top").forEach { place ->
                                    FilterChip(captionPlacement == place, { captionPlacement = place },
                                        label = { Text(place) }, enabled = canReview)
                                }
                            }
                            OutlinedButton(onClick = { model.captionAdded(editor, captionStyle, captionPlacement, "medium") },
                                enabled = canReview, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiClip_addCaptionsToAppendedClips)) }
                        }
                        Text(stringResource(R.string.phoneAiClip_theOriginalSourceAndTimeline),
                            color = ConcatColors.fgMuted, style = ConcatType.label)
                    }
                    OutlinedButton(onClick = model::reset, enabled = !busy && !needsRecovery && state.batch == null && state.automatic == null) { Text(stringResource(R.string.phoneAiClip_newAnalysis)) }
                }
            }
            state.error?.let { Text(it, color = ConcatColors.warn) }
        }
    }
}
