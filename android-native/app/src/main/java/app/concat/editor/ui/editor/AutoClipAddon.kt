// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.app.Application
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.api.*
import app.concat.editor.concat
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.timecode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor

internal data class AutoClipSource(
    val timeline: String, val clip: String, val media: String, val track: String,
    val offset: Double, val length: Double, val path: String, val total: Double,
) {
    fun matches(view: ProjectView) = capture(view, clip) == this

    companion object {
        fun capture(view: ProjectView, id: String): AutoClipSource? {
            val c = view.clip(id) ?: return null
            val m = view.mediaOf(c) ?: return null
            val total = m.duration ?: return null
            if (c.kind != ClipKind.Video || c.speed != 1.0 || !total.isFinite() ||
                !c.sourceStart.isFinite() || !c.duration.isFinite() || c.sourceStart < 0 ||
                c.duration <= 0 || c.sourceStart + c.duration > total + 0.001) return null
            return AutoClipSource(view.timelineId, c.id, c.mediaId, c.trackId,
                c.sourceStart, c.duration, m.path, total)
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
    val appended: Set<MomentCandidate> = emptySet(),
    val error: String? = null,
)

internal class AutoClipViewModel(application: Application, private val path: String) : AndroidViewModel(application) {
    private val api = application.concat.api
    val state = MutableStateFlow(AutoClipState())
    private val tracker = JobTracker("captions", ::event)

    init { viewModelScope.launch { api.rawEvents.collect { tracker.offer(it) } } }

    private fun event(value: JSONObject) {
        when (value.optString("event")) {
            "captions.progress" -> state.update { it.copy(stage = value.optString("stage"),
                progress = value.optDouble("fraction", 0.0).toFloat().coerceIn(0f, 1f)) }
            "captions.done" -> {
                tracker.stop()
                val lines = CaptionSegment.list(value.optJSONArray("segments")).map { SpeechLine(it.start, it.end, it.text) }
                state.update { it.copy(running = false, lines = lines, error = if (lines.isEmpty()) "No speech found." else null) }
            }
            "captions.failed" -> {
                tracker.stop()
                state.update { it.copy(running = false, error = if (value.wasCancelled()) null else "Transcription failed.") }
            }
        }
    }

    fun start(source: AutoClipSource, model: String, language: String?) {
        if (state.value.running) return
        state.value = AutoClipState(source, running = true, stage = "Transcribing")
        tracker.expect()
        viewModelScope.launch {
            try {
                check(source.matches(api.get(path))) { "Source changed. Select it again." }
                tracker.start(api.captionsTranscribe(path, source.clip, model, language))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                tracker.stop()
                state.update { it.copy(running = false, error = e.message ?: "Transcription could not start.") }
            }
        }
    }

    fun cancel() {
        val id = tracker.job ?: return
        viewModelScope.launch {
            try { api.captionsCancel(id) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { state.update { it.copy(error = "Could not cancel transcription.") } }
        }
    }

    fun rank(target: Double, count: Int) {
        val before = state.value
        val source = before.source ?: return
        if (before.running || before.lines.isEmpty()) return
        state.update { it.copy(running = true, stage = "Ranking moments", candidates = emptyList(), error = null) }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.Default) { findMoments(before.lines, source.length, target, count) }
                state.update { it.copy(running = false, candidates = result,
                    error = if (result.isEmpty()) "No moments match this duration. Try a shorter target." else null) }
            } catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) {
                state.update { it.copy(running = false, error = e.message ?: "Invalid speech timing.") }
            }
            catch (e: Exception) { state.update { it.copy(running = false, error = "Could not rank moments.") } }
        }
    }

    fun reset() { if (!state.value.running) state.value = AutoClipState() }

    fun append(editor: EditorViewModel, chosen: List<MomentCandidate>, done: (String?) -> Unit) {
        val review = state.value
        val source = review.source
        if (source == null || chosen.isEmpty() ||
            chosen.any { it !in review.candidates || it in review.appended }) {
            done("Pick moments that have not been added.")
            return
        }
        editor.edit("Auto Clip") {
            try {
                val view = api.get(path)
                check(source.matches(view)) { "Source changed. Transcribe again." }
                val fps = view.fps
                val ranges = momentSourceRanges(source.offset, source.length, source.total, fps, chosen)
                val command = JSONObject().put("op", "addMomentRanges").put("mediaId", source.media)
                    .put("trackId", source.track).put("start", ceil(view.duration * fps - 1e-7) / fps)
                    .put("ranges", JSONArray().apply { ranges.forEach { (start, len) -> put(JSONArray().put(start).put(len)) } })
                val result = api.apply(path, command)
                api.save(path)
                state.update { it.copy(appended = it.appended + chosen) }
                done(null)
                result
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { done(e.message ?: "Could not append moments."); throw e }
        }
    }
}

@Composable
internal fun AutoClipAddon(model: AutoClipViewModel, editor: EditorViewModel, preferred: String?, close: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    val editing by editor.ui.collectAsStateWithLifecycle()
    val store = editor.models
    val models by store.state.collectAsStateWithLifecycle()
    val view = editing.view
    val clips = view?.clips.orEmpty().filter { view?.let { v -> AutoClipSource.capture(v, it.id) } != null }
    var clipId by remember { mutableStateOf(preferred) }
    var speechModel by remember { mutableStateOf<String?>(null) }
    var language by remember { mutableStateOf<String?>(null) }
    var target by remember { mutableDoubleStateOf(30.0) }
    var count by remember { mutableIntStateOf(3) }
    val available = state.candidates.indices.filter { state.candidates[it] !in state.appended }
    var checked by remember(state.candidates) { mutableStateOf(available.toSet()) }
    val selected = available.filter { it in checked }
    var applying by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { store.refresh() }
    LaunchedEffect(clips, preferred, state.source) {
        clipId = state.source?.clip ?: preferred?.takeIf { id -> clips.any { it.id == id } }
            ?: clipId?.takeIf { id -> clips.any { it.id == id } } ?: clips.firstOrNull()?.id
    }
    LaunchedEffect(models.info.transcribers) {
        if (models.info.transcribers.none { it.id == speechModel && it.downloaded })
            speechModel = models.info.transcribers.firstOrNull { it.downloaded }?.id
    }
    val source = view?.let { v -> clipId?.let { AutoClipSource.capture(v, it) } }
    val busy = state.running || applying || editing.busy
    ToolPanel("Auto Clip", onClose = { if (!applying) close() }, scroll = false) {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.source == null) {
                Text("Video")
                if (clips.isEmpty()) Text("Import a video at normal speed.")
                clips.forEach { clip ->
                    Row {
                        RadioButton(clipId == clip.id, { clipId = clip.id }, enabled = !busy)
                        Text(clip.name.ifBlank { "Video" } + " · " + timecode(clip.duration, view?.fps ?: 30.0))
                    }
                }
                Text("Local speech model")
                models.info.transcribers.forEach { item ->
                    Row {
                        RadioButton(speechModel == item.id, { speechModel = item.id }, enabled = item.downloaded && !busy)
                        Text(item.label, Modifier.weight(1f))
                        if (!item.downloaded) TextButton(onClick = { store.download(item) }) { Text("Download") }
                    }
                }
                Text("Language")
                Row {
                    listOf(null to "Auto", "id" to "Indonesia", "en" to "English").forEach { (code, label) ->
                        FilterChip(language == code, { language = code }, label = { Text(label) }, enabled = !busy)
                    }
                }
                Button(onClick = { if (source != null && speechModel != null) model.start(source, speechModel!!, language) },
                    enabled = !busy && source != null && models.info.transcribers.any { it.id == speechModel && it.downloaded },
                    modifier = Modifier.fillMaxWidth()) { Text("Transcribe video") }
            } else {
                if (state.running) {
                    Text(state.stage)
                    LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    if (state.lines.isEmpty()) TextButton(onClick = model::cancel) { Text("Cancel") }
                } else {
                    if (state.lines.isNotEmpty()) {
                        Text("Target duration")
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf(15, 30, 45, 60, 90).forEach { seconds ->
                                FilterChip(
                                    selected = target == seconds.toDouble(),
                                    onClick = { target = seconds.toDouble() },
                                    label = { Text("${seconds}s") },
                                    enabled = !busy,
                                )
                            }
                        }
                        Text("Maximum clips: $count")
                        Slider(count.toFloat(), { count = it.toInt() }, valueRange = 1f..6f, steps = 4)
                        Button(onClick = { model.rank(target, count) }, enabled = !busy) { Text("Find moments") }
                    }
                    if (state.candidates.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(1, 3, 6).forEach { limit ->
                                TextButton(
                                    onClick = { checked = available.take(limit).toSet() },
                                    enabled = !busy && available.size >= limit,
                                ) { Text("Top $limit") }
                            }
                        }
                    }
                    state.candidates.forEachIndexed { index, moment ->
                        val appended = moment in state.appended
                        Row {
                            Checkbox(
                                checked = !appended && index in checked,
                                onCheckedChange = { value -> checked = if (value) checked + index else checked - index },
                                enabled = !busy && !appended,
                            )
                            Column(Modifier.weight(1f)) {
                                Text("%.1f–%.1f s · Local rank %d".format(moment.start, moment.end, moment.score))
                                if (appended) Text("Added to timeline")
                                Text(moment.text.take(200))
                            }
                        }
                    }
                    if (state.candidates.isNotEmpty()) Button(onClick = {
                        applying = true
                        model.append(editor, selected.map { state.candidates[it] }) { failure ->
                            applying = false
                            error = failure
                        }
                    }, enabled = !busy && selected.isNotEmpty() && view?.let { state.source?.matches(it) } == true,
                        modifier = Modifier.fillMaxWidth()) { Text("Append selected to timeline") }
                    OutlinedButton(onClick = { model.reset(); error = null }, enabled = !busy) { Text("New analysis") }
                }
            }
            (error ?: state.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
