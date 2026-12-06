// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.app.Application
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.concat.editor.concat
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The review owns no native timeline. Opening a native project is an explicit navigation action. */
@Composable
internal fun AiClipReviewScreen(project: String, analysisId: String?, session: Int,
    onBack: () -> Unit, onOpenEditor: (String, String?) -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val app = application.concat
    val model: AutoClipViewModel = viewModel(
        key = "review:${analysisId ?: project}:$session",
        factory = viewModelFactory { initializer { AutoClipViewModel(application, project, analysisId = analysisId) } },
    )
    val state by model.state.collectAsStateWithLifecycle()
    val queueRunning by app.clipQueue.running.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var error by remember { mutableStateOf<String?>(null) }
    var more by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val source = state.source
    val file = state.assetFile(project)
    val physicallyReadable = file?.isFile == true && file.canRead()
    val verified by produceState<Boolean?>(null, file, state.sourceIdentity) {
        value = if (!physicallyReadable) false else withContext(Dispatchers.IO) {
            runCatching {
                state.sourceIdentity == null || SourceAssetIdentity.read(requireNotNull(file)) == state.sourceIdentity
            }.getOrDefault(false)
        }
    }
    val readable = physicallyReadable && verified == true
    val editable = !state.running && !queueRunning && !saving && state.pending.isEmpty() &&
        state.batch == null && state.automatic == null && source != null
    val selectedIds = state.selected ?: state.candidates.map { it.id }.toSet()
    val selected = state.candidates.filter { it.id in selectedIds }
    val options = state.jobOptions ?: defaultClipOptions()
    val outputReady = editable && selected.isNotEmpty() && readable && options.layoutReady
    val relink = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(model::relinkSource)
    }
    fun flushAnd(action: () -> Unit) {
        if (saving || state.running) return
        saving = true
        scope.launch {
            try {
                if (state.source != null) model.flushReview()
                action()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Could not save review." }
            finally { saving = false }
        }
    }
    fun create(export: Boolean) {
        model.separateOutputs(null, selected, export, options.captions, options.style, options.placement,
            options.title, options.watermark, options.zoom, optionsOverride = options.copy(export = export))
    }
    BackHandler { if (!state.running && !saving) flushAnd(onBack) }
    LaunchedEffect(state.analysisId) {
        if (state.analysisId.isNotBlank() && !state.running) model.persistReview()
    }
    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { flushAnd(onBack) }, enabled = !state.running && !saving) { Text("Back") }
            Text("Review moments", modifier = Modifier.weight(1f), style = ConcatType.title, color = ConcatColors.fg)
            Box {
                TextButton(onClick = { more = true }, enabled = !state.running && !saving && source != null) { Text("More") }
                DropdownMenu(more, onDismissRequest = { more = false }) {
                    DropdownMenuItem(text = { Text("Append to original timeline") },
                        enabled = !queueRunning && File(project).isDirectory,
                        onClick = {
                            more = false
                            flushAnd {
                                // Archived analyses must not append through a newer project's review pointer.
                                scope.launch {
                                    val active = withContext(Dispatchers.IO) {
                                        runCatching { AutoClipReviewStore.forProject(app.filesDir, project).load() }.getOrNull()
                                    }
                                    if (active?.analysisId == state.analysisId) onOpenEditor(project, "autoclip")
                                    else error = "This is an archived review. Open the current analysis to append."
                                }
                            }
                        })
                    DropdownMenuItem(text = { Text("Relink original video") },
                        enabled = state.sourceIdentity != null && !queueRunning,
                        onClick = { more = false; relink.launch(arrayOf("video/*")) })
                }
            }
        }
        if (source != null) {
            Text(file?.name.orEmpty(), color = ConcatColors.fgMuted, style = ConcatType.label)
            if (verified == null && physicallyReadable) {
                Text("Checking original media…", color = ConcatColors.fgMuted)
            } else if (!readable) {
                Text("Original media is offline or changed. Your moments and projects are preserved.", color = ConcatColors.warn)
                OutlinedButton(onClick = { relink.launch(arrayOf("video/*")) },
                    enabled = !state.running && !queueRunning && state.sourceIdentity != null,
                    modifier = Modifier.fillMaxWidth()) { Text("Relink original video") }
                if (state.sourceIdentity == null) Text("Legacy analysis: restore its original recorded path.", color = ConcatColors.fgMuted)
            }
        }
        if (queueRunning) Text("Queue is active. Wait before changing this review.", color = ConcatColors.fgMuted)
        if (state.running) {
            Text(state.stage, color = ConcatColors.fg)
            LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            if (state.stage != "Loading review") TextButton(onClick = model::cancel) { Text("Cancel") }
        }
        (error ?: state.error)?.let { Text(it, color = ConcatColors.warn) }
        if (state.pending.isNotEmpty()) Text("Recover the saved append in the original timeline before continuing.", color = ConcatColors.warn)
        if (state.batch != null || state.automatic != null) {
            Text("An unfinished batch is saved. Resume it to keep completed projects.", color = ConcatColors.fg)
            OutlinedButton(onClick = { if (state.batch != null) model.resumeBatch(null) else model.resumeAutomatic(null) },
                enabled = !state.running && !queueRunning && !saving, modifier = Modifier.fillMaxWidth()) { Text("Resume saved work") }
            if (state.batch != null) TextButton(onClick = model::clearBatch, enabled = !state.running && !queueRunning) { Text("Clear pending batch only") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${selected.size} of ${state.candidates.size} selected", color = ConcatColors.fg, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                model.selectMoments(if (selected.size == state.candidates.size) emptySet() else state.candidates.map { it.id }.toSet())
            }, enabled = editable && state.candidates.isNotEmpty()) {
                Text(if (selected.size == state.candidates.size) "Clear" else "Select all")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(1, 3, 6).filter { it <= state.candidates.size }.forEach { count ->
                FilterChip(selectedIds == state.candidates.take(count).map { it.id }.toSet(),
                    { model.selectMoments(state.candidates.take(count).map { it.id }.toSet()) },
                    label = { Text("Top $count") }, enabled = editable)
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.candidates.isEmpty() && !state.running) item {
                Text("No saved moments. Retry analysis from the queue.", color = ConcatColors.fgMuted)
            }
            itemsIndexed(state.candidates, key = { _, item -> "${item.start}:${item.end}" }) { index, moment ->
                val trim = state.trims[moment.id]
                val actual = moment.withTrim(trim, source?.length)
                val output = state.outputs.lastOrNull { it.id == moment.id && File(it.project).isDirectory }
                Column(Modifier.fillMaxWidth().background(ConcatColors.raised, RoundedCornerShape(12.dp)).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Checkbox(moment.id in selectedIds, enabled = editable, onCheckedChange = {
                            model.selectMoments(if (it) selectedIds + moment.id else selectedIds - moment.id)
                        })
                        ReviewThumbnail(file?.takeIf { readable }, (source?.offset ?: 0.0) + actual.start)
                        Column(Modifier.weight(1f)) {
                            Text((state.drafts[moment.id]?.title ?: moment.title).ifBlank { "Moment ${index + 1}" },
                                style = ConcatType.heading, color = ConcatColors.fg)
                            Text("%.1f–%.1fs · %.1fs".format(actual.start, actual.end, actual.end - actual.start),
                                color = ConcatColors.fgMuted, style = ConcatType.label)
                            Text("Score ${moment.score}", color = ConcatColors.accent, style = ConcatType.label)
                        }
                    }
                    Text(moment.text.take(180), color = ConcatColors.fg)
                    if (output != null) {
                        OutlinedButton(onClick = { flushAnd { onOpenEditor(output.project, null) } },
                            enabled = !state.running && !queueRunning && !saving, modifier = Modifier.fillMaxWidth()) { Text("Open editable project") }
                    }
                }
            }
        }
        OutlinedButton(onClick = { create(false) }, enabled = outputReady, modifier = Modifier.fillMaxWidth()) { Text("Create editable projects") }
        Button(onClick = { create(true) }, enabled = outputReady, modifier = Modifier.fillMaxWidth()) { Text("Export selected (${selected.size})") }
    }
}

@Composable
private fun ReviewThumbnail(file: File?, at: Double) {
    val thumbnail by produceState<Bitmap?>(null, file, at) {
        value = if (file == null) null else withContext(Dispatchers.IO) {
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    if (Build.VERSION.SDK_INT >= 27) retriever.getScaledFrameAtTime((at * 1e6).toLong(),
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 100)
                    else null
                } finally { retriever.release() }
            }.getOrNull()
        }
    }
    Box(Modifier.size(72.dp, 54.dp).background(ConcatColors.well, RoundedCornerShape(6.dp)),
        contentAlignment = Alignment.Center) {
        thumbnail?.let { Image(it.asImageBitmap(), "Source thumbnail", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}
