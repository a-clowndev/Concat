// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.app.Application
import android.Manifest
import android.content.pm.PackageManager
import android.widget.VideoView
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.core.content.ContextCompat
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.concat.editor.ai.providers.AiPlan
import app.concat.editor.ai.providers.AiTask
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import app.concat.editor.R
import app.concat.editor.ai.jobs.ClipJobConfig
import app.concat.editor.ai.jobs.projectClipJob
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.concat.editor.concat
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.timecode
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import java.io.File

/** The review owns no native timeline. Opening a native project is an explicit navigation action. */
@Composable
internal fun AiClipReviewScreen(project: String, analysisId: String?, session: Int,
    onBack: () -> Unit, onOpenEditor: (String, String?) -> Unit) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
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
    var quickMoment by remember { mutableStateOf<MomentCandidate?>(null) }
    var trimMoment by remember { mutableStateOf<MomentCandidate?>(null) }
    var correctionMoment by remember { mutableStateOf<MomentCandidate?>(null) }
    var previewMoment by remember { mutableStateOf<MomentCandidate?>(null) }
    var previewFrom by remember { mutableStateOf<Double?>(null) }
    var renderSettings by rememberSaveable { mutableStateOf(false) }
    var rankSettings by rememberSaveable { mutableStateOf(false) }
    var stockPicker by remember { mutableStateOf(false) }
    var copyingAssets by remember { mutableStateOf(false) }
    var notificationAsked by rememberSaveable { mutableStateOf(false) }
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        val action = afterPermission; afterPermission = null; action?.invoke()
    }
    fun startWork(action: () -> Unit) {
        if (!notificationAsked && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationAsked = true; afterPermission = action
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else action()
    }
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
    val editable = !state.running && !queueRunning && !saving && !copyingAssets && afterPermission == null && state.pending.isEmpty() &&
        state.batch == null && state.automatic == null && source != null
    val selectedIds = state.selected ?: state.candidates.map { it.id }.toSet()
    val selected = state.candidates.filter { it.id in selectedIds }
    val options = state.jobOptions ?: defaultClipOptions()
    val outputFps = rememberOutputFps(file?.takeIf { readable }, options.fps)
    fun compatible(moment: MomentCandidate) = (state.drafts[moment.id]?.editChoice ?: "none") in
        editorialChoices(moment, state.trims[moment.id], options.nativeTemplate != null, source, outputFps)
    val layoutReady = options.layoutReady && options.managedAssets.all { File(it).isFile }
    fun canMakeProject(moment: MomentCandidate) = editable && readable && layoutReady && compatible(moment)
    fun canUseProject(moment: MomentCandidate) = editable && (state.editableOutput(moment.id) != null || canMakeProject(moment))
    val outputReady = selected.isNotEmpty() && selected.all(::canUseProject)
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        if (uris.isNotEmpty() && editable) scope.launch {
            copyingAssets = true
            try {
                val current = model.state.value.jobOptions ?: defaultClipOptions()
                val paths = uris.take(10 - current.assets.size).map { uri ->
                    val kind = if (context.contentResolver.getType(uri)?.startsWith("image/") == true) "image" else "video"
                    copyLayoutAsset(context, uri, kind)
                }
                model.setOptions(current.copy(broll = "", brollPaths = (current.assets + paths).distinct().take(10)))
                error = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Could not import B-roll." }
            finally { copyingAssets = false }
        }
    }
    val relink = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(model::relinkSource)
    }
    fun flushAnd(action: () -> Unit) {
        if (saving || state.running || copyingAssets) return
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
    fun create(export: Boolean, moments: List<MomentCandidate> = selected, open: Boolean = false, newCopy: Boolean = false) {
        error = null
        startWork {
            model.separateOutputs(null, moments, export, options.captions, options.style, options.placement,
                options.title, options.watermark, options.zoom, optionsOverride = options.copy(export = export),
                onEditableReady = if (open) { path -> onOpenEditor(path, null) } else null, newProjectCopy = newCopy)
        }
    }
    if (stockPicker) PixabayPickerDialog(onClose = { stockPicker = false }, onPicked = {
        val current = model.state.value.jobOptions ?: defaultClipOptions()
        model.setOptions(current.copy(broll = "", brollPaths = (current.assets + it.absolutePath).distinct().take(10)))
        stockPicker = false
    })
    if (renderSettings) AlertDialog(onDismissRequest = { if (!copyingAssets) renderSettings = false },
        title = { Text(stringResource(R.string.phoneAiReview_sharedSettings)) },
        text = { Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(stringResource(R.string.phoneAiReview_plainExplain), color = ConcatColors.fgMuted)
            if (state.outputs.isNotEmpty()) Text(stringResource(R.string.phoneAiReview_keepEditedProjects), color = ConcatColors.fgMuted)
            if (state.hasEstimatedSegmentTiming) Text(stringResource(R.string.phoneAiReview_segmentTiming), color = ConcatColors.fgMuted)
            TextButton(enabled = editable, onClick = { model.setOptions(defaultClipOptions()) }) { Text(stringResource(R.string.phoneAiReview_resetRecipe)) }
            Text(stringResource(R.string.phoneAiReview_preserveOverrides), style = ConcatType.label, color = ConcatColors.fgMuted)
            ClipRenderOptions(options, editable, model::setOptions,
                { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                { stockPicker = true }, previewSource = file?.takeIf { readable }?.absolutePath,
                previewTitle = selected.firstOrNull()?.title.orEmpty(), previewCaption = selected.firstOrNull()?.text.orEmpty(),
                previewOffset = (source?.offset ?: 0.0) + (selected.firstOrNull()?.let { state.trims[it.id]?.start ?: it.start } ?: 0.0))
            if (copyingAssets) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = ConcatColors.warn) }
        } }, confirmButton = { TextButton(enabled = !copyingAssets, onClick = { renderSettings = false }) { Text(stringResource(R.string.phoneAiReview_done)) } })
    if (rankSettings) {
        val default = remember { app.aiSettings.plan(AiTask.MOMENT) }
        var plan by remember { mutableStateOf(state.momentPlanJson.takeIf { it.isNotBlank() }?.let { runCatching { AiPlan.fromJson(it) }.getOrNull() } ?: default) }
        var target by remember { mutableDoubleStateOf(state.target) }
        var count by remember { mutableIntStateOf(state.limit) }
        AlertDialog(onDismissRequest = { rankSettings = false }, title = { Text(stringResource(R.string.phoneAiReview_rerank)) },
            text = { Column(Modifier.heightIn(max = 430.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.phoneAiReview_rerankExplain), color = ConcatColors.fgMuted)
                PlanPicker("Ranking provider", default, plan, editable) { plan = it.copy(customPrompt = plan.customPrompt, strategy = plan.strategy) }
                MomentStrategyControls(plan, editable) { plan = it }
                ClipOptionChoices("Target duration", listOf(15, 30, 45, 60, 90).map { it.toString() to "${it}s" }, target.toInt().toString(), editable) { target = it.toDouble() }
                Text("Maximum moments: $count")
                Slider(count.toFloat(), { count = it.toInt() }, valueRange = 1f..6f, steps = 4, enabled = editable)
                if (!plan.strategy.acceptsTarget(target)) Text(stringResource(R.string.phoneAiReview_strategyBounds), color = ConcatColors.warn)
            } }, confirmButton = { TextButton(enabled = editable && state.lines.isNotEmpty() && plan.strategy.acceptsTarget(target), onClick = {
                rankSettings = false; model.setMomentPlan(plan); startWork { model.rank(target, count) }
            }) { Text(stringResource(R.string.phoneAiReview_rankSaved)) } }, dismissButton = { TextButton(onClick = { rankSettings = false }) { Text(stringResource(R.string.phoneAiReview_cancel)) } })
    }
    quickMoment?.let { moment ->
        val draft = state.drafts[moment.id] ?: MomentDraft()
        QuickMomentDialog(moment, options.withQuickStyle(draft.renderOverride), file?.takeIf { readable }?.absolutePath,
            (source?.offset ?: 0.0) + (state.trims[moment.id]?.start ?: moment.start), draft.editChoice, state.trims[moment.id], source, outputFps,
            onClose = { quickMoment = null }, onSave = { value, all, choice ->
                model.setDrafts(quickEditDrafts(state.drafts, selectedIds, moment.id, value, all, choice)); quickMoment = null
            }, onReset = { model.setDraft(moment.id, draft.copy(renderOverride = null, editChoice = "none")); quickMoment = null })
    }
    trimMoment?.let { moment ->
        if (source != null) ReviewTrimDialog(source, moment, state.trims[moment.id],
            onClose = { trimMoment = null }, onSave = { model.setTrim(moment, it); trimMoment = null })
    }
    correctionMoment?.let { moment ->
        var seek by remember(moment.id) { mutableStateOf<Double?>(null) }
        MomentCorrectionDialog(moment, moment.withTrim(state.trims[moment.id], source?.length), state.lines,
            state.drafts[moment.id], seek ?: -1.0, onSeek = { seek = it },
            onPlay = { previewFrom = seek; previewMoment = moment }, onClose = { correctionMoment = null },
            onSave = { model.setDraft(moment.id, it); correctionMoment = null })
    }
    previewMoment?.let { moment ->
        if (source != null && readable && file != null) ReviewPlaybackDialog(file, source, moment, state.trims[moment.id], previewFrom) {
            previewMoment = null; previewFrom = null
        }
    }
    BackHandler { if (!state.running && !saving && !copyingAssets) flushAnd(onBack) }
    LaunchedEffect(state.analysisId) {
        if (state.analysisId.isNotBlank() && !state.running) model.persistReview()
    }
    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { flushAnd(onBack) }, enabled = !state.running && !saving && !copyingAssets) { Text(stringResource(R.string.phoneAiReview_back)) }
            Text(stringResource(R.string.phoneAiReview_review), modifier = Modifier.weight(1f), style = ConcatType.title, color = ConcatColors.fg)
            Box {
                TextButton(onClick = { more = true }, enabled = !state.running && !saving && source != null) { Text(stringResource(R.string.phoneAiReview_more)) }
                DropdownMenu(more, onDismissRequest = { more = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.phoneAiReview_append)) },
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
                    DropdownMenuItem(text = { Text(stringResource(R.string.phoneAiReview_renderMenu)) }, enabled = editable,
                        onClick = { more = false; renderSettings = true })
                    DropdownMenuItem(text = { Text(stringResource(R.string.phoneAiReview_rerank)) }, enabled = editable && state.lines.isNotEmpty(),
                        onClick = { more = false; rankSettings = true })
                    DropdownMenuItem(text = { Text(stringResource(R.string.phoneAiReview_relink)) },
                        enabled = state.sourceIdentity != null && !queueRunning,
                        onClick = { more = false; relink.launch(arrayOf("video/*")) })
                }
            }
        }
        if (source != null) {
            Text(file?.name.orEmpty(), color = ConcatColors.fgMuted, style = ConcatType.label)
            if (verified == null && physicallyReadable) {
                Text(stringResource(R.string.phoneAiReview_checking), color = ConcatColors.fgMuted)
            } else if (!readable) {
                Text(stringResource(R.string.phoneAiReview_offline), color = ConcatColors.warn)
                OutlinedButton(onClick = { relink.launch(arrayOf("video/*")) },
                    enabled = !state.running && !queueRunning && state.sourceIdentity != null,
                    modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiReview_relink)) }
                if (state.sourceIdentity == null) Text(stringResource(R.string.phoneAiReview_legacy), color = ConcatColors.fgMuted)
            }
        }
        if (queueRunning) Text(stringResource(R.string.phoneAiReview_queueActive), color = ConcatColors.fgMuted)
        state.speechMetrics?.let { stats ->
            val duration=state.source?.length ?: 0.0
            if(duration>0) Text("Local ASR benchmark · ${stats.model}\n" +
                "${"%.1f".format(stats.elapsedMs/1000.0)}s · ${"%.2f".format(stats.rtf(duration))} RTF · " +
                "${stats.peakPssKb/1024} MiB sampled app PSS · thermal ${if(stats.thermal<0) "unknown" else stats.thermal.toString()}",
                color=ConcatColors.fgMuted)
        }
        if(state.speakersAnalyzed) {
            val count=state.lines.mapNotNull { it.speaker }.distinct().size
            Text("Speaker analysis · $count attributed identities · unknown speech remains unlabeled",color=ConcatColors.fgMuted)
        }
        if (state.running) {
            Text(state.stage, color = ConcatColors.fg)
            LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            if (state.stage != "Loading review") TextButton(onClick = model::cancel) { Text(stringResource(R.string.phoneAiReview_cancel)) }
        }
        (error ?: state.error)?.let { Text(it, color = ConcatColors.warn) }
        if (state.pending.isNotEmpty()) Text(stringResource(R.string.phoneAiReview_recoverAppend), color = ConcatColors.warn)
        if (state.batch != null || state.automatic != null) {
            Text(stringResource(R.string.phoneAiReview_resumeBatchNotice), color = ConcatColors.fg)
            OutlinedButton(onClick = { startWork {
                val automatic = state.automatic
                if (state.batch != null) model.resumeBatch(null)
                else if (automatic != null && state.lines.isEmpty() && source != null && file != null) {
                    val cfg = ClipJobConfig(state.speechModel, state.language, automatic.target, automatic.count,
                        true, state.transcriptPlanJson.ifBlank { app.aiSettings.plan(AiTask.TRANSCRIPT).json().toString() },
                        state.momentPlanJson.ifBlank { app.aiSettings.plan(AiTask.MOMENT).json().toString() },
                        automatic.options ?: options)
                    val job = projectClipJob(state.originProject.ifBlank { project }, file.name, source, file.absolutePath,
                        cfg, state.analysisId)
                    if (!saving) {
                        saving = true
                        scope.launch {
                            try {
                                model.flushReview()
                                if (app.clipQueue.submitProject(job) != null) onBack()
                                else error = app.clipQueue.message.value ?: "Could not resume background analysis."
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { error = e.message ?: "Could not save review." }
                            finally { saving = false }
                        }
                    }
                } else model.resumeAutomatic(null)
            } },
                enabled = !state.running && !queueRunning && !saving, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiReview_resume)) }
            if (state.batch != null) TextButton(onClick = model::clearBatch, enabled = !state.running && !queueRunning) { Text(stringResource(R.string.phoneAiReview_clearBatch)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.phoneAiReview_selected, selected.size, state.candidates.size), color = ConcatColors.fg, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                model.selectMoments(if (selected.size == state.candidates.size) emptySet() else state.candidates.map { it.id }.toSet())
            }, enabled = editable && state.candidates.isNotEmpty()) {
                Text(stringResource(if (selected.size == state.candidates.size) R.string.phoneAiReview_clear else R.string.phoneAiReview_selectAll))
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
                Text(stringResource(R.string.phoneAiReview_noMoments), color = ConcatColors.fgMuted)
            }
            itemsIndexed(state.candidates, key = { _, item -> "${item.start}:${item.end}" }) { index, moment ->
                val trim = state.trims[moment.id]
                val actual = moment.withTrim(trim, source?.length)
                val output = state.editableOutput(moment.id)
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
                    if (moment.reason.isNotBlank()) Text(moment.reason, color = ConcatColors.fgMuted, style = ConcatType.label)
                    ReviewEditorialDetails(moment)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(enabled = editable && readable, onClick = { previewFrom = null; previewMoment = moment }) { Text(stringResource(R.string.phoneAiReview_play)) }
                        TextButton(enabled = editable, onClick = { trimMoment = moment }) { Text(stringResource(R.string.phoneAiReview_trim)) }
                        TextButton(enabled = editable, onClick = { quickMoment = moment }) { Text(stringResource(R.string.phoneAiReview_quick)) }
                        TextButton(enabled = editable && readable, onClick = { correctionMoment = moment }) { Text(stringResource(R.string.phoneAiReview_words)) }
                    }
                    if (output == null && !compatible(moment)) Text(stringResource(R.string.phoneAiReview_invalidEdit), color = ConcatColors.warn)
                    OutlinedButton(onClick = {
                        if (output != null) flushAnd { onOpenEditor(output.project, null) }
                        else create(false, listOf(moment), open = true)
                    }, enabled = if (output != null) !state.running && !queueRunning && !saving else canMakeProject(moment),
                        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiReview_advanced)) }
                    if (output != null) {
                        TextButton(onClick = { create(false, listOf(moment), open = true, newCopy = true) },
                            enabled = canMakeProject(moment)) { Text(stringResource(R.string.phoneAiReview_newProjectCopy)) }
                    }
                    state.batch?.let { batch ->
                        val failure = batch.failures[moment.id]
                        if (moment.id in batch.completed) {
                            Text(stringResource(R.string.phoneAiReview_batchItemDone), color = ConcatColors.fgMuted)
                        } else if (failure != null) {
                            Text(failure, color = ConcatColors.warn)
                            TextButton(onClick = { startWork { model.resumeBatch(null, moment.id) } },
                                enabled = !state.running && !queueRunning && !saving) {
                                Text(stringResource(R.string.phoneAiReview_retryMoment))
                            }
                        }
                    }
                }
            }
        }
        if (!layoutReady) Text(stringResource(R.string.phoneAiReview_missingAssets), color = ConcatColors.warn)
        OutlinedButton(onClick = { renderSettings = true }, enabled = editable, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiReview_optionalRender)) }
        OutlinedButton(onClick = { create(false) }, enabled = outputReady, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiReview_create)) }
        Button(onClick = { create(true) }, enabled = outputReady, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.phoneAiReview_export, selected.size)) }
    }
}

@Composable
private fun ReviewThumbnail(file: File?, at: Double) {
    // A reused review tile must not retain the previous candidate's frame.
    key(file, at) {
        val thumbnail by produceState<Bitmap?>(null, file, at) {
            value = if (file == null) null else withContext(Dispatchers.IO) {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        val micros = (at * 1e6).toLong()
                        if (Build.VERSION.SDK_INT >= 27) {
                            retriever.getScaledFrameAtTime(micros, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 100)
                        } else {
                            // API 26 is supported by the app but has no scaled-frame API.
                            retriever.getFrameAtTime(micros, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { original ->
                                val scale = minOf(1f, 160f / original.width, 100f / original.height)
                                val scaled = Bitmap.createScaledBitmap(original,
                                    (original.width * scale).toInt().coerceAtLeast(1),
                                    (original.height * scale).toInt().coerceAtLeast(1), true)
                                if (scaled !== original) original.recycle()
                                scaled
                            }
                        }
                    } finally { retriever.release() }
                }.getOrNull()
            }
        }
        Box(Modifier.size(72.dp, 54.dp).background(ConcatColors.well, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center) {
            val frame = thumbnail
            if (frame != null) {
                Image(frame.asImageBitmap(), "Source thumbnail", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                ConcatIcon(ConcatIcons.Film, tint = ConcatColors.fgMuted, size = 22.dp)
            }
        }
    }
}



@Composable
private fun ReviewEditorialDetails(moment: MomentCandidate) {
    if (listOf(moment.postCaption, moment.hashtags, moment.editAdvice, moment.opening, moment.closing).all { it.isBlank() }) return
    var show by remember(moment.id) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    TextButton(onClick = { show = !show }) { Text(stringResource(if (show) R.string.phoneAiReview_hideEditorial else R.string.phoneAiReview_editorial)) }
    if (show) {
        if (moment.opening.isNotBlank()) Text("Opening: ${moment.opening}", color = ConcatColors.fg)
        if (moment.closing.isNotBlank()) Text("Closing: ${moment.closing}", color = ConcatColors.fg)
        if (moment.editAdvice.isNotBlank()) Text("Suggested edits (not applied): ${moment.editAdvice}", color = ConcatColors.fgMuted)
        val post = listOf(moment.postCaption, moment.hashtags).filter { it.isNotBlank() }.joinToString("\n")
        if (post.isNotBlank()) {
            Text(post, color = ConcatColors.fg)
            TextButton(onClick = { clipboard.setText(AnnotatedString(post)) }) { Text(stringResource(R.string.phoneAiReview_copyPost)) }
        }
    }
}

@Composable
private fun ReviewTrimDialog(source: AutoClipSource, moment: MomentCandidate, saved: MomentTrim?,
    onClose: () -> Unit, onSave: (MomentTrim?) -> Unit) {
    var start by remember(moment.id) { mutableStateOf((saved?.start ?: moment.start).toString()) }
    var end by remember(moment.id) { mutableStateOf((saved?.end ?: moment.end).toString()) }
    val trim = runCatching { MomentTrim(start.toDouble(), end.toDouble()) }.getOrNull()
        ?.takeIf { it.inSource(source.length) && it.end - it.start >= .1 }
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.phoneAiReview_trimTitle)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Seconds relative to source window (0–${"%.2f".format(source.length)}). Original media and timeline are unchanged.")
            OutlinedTextField(start, { start = it.take(20) }, label = { Text(stringResource(R.string.phoneAiReview_startSeconds)) }, singleLine = true)
            OutlinedTextField(end, { end = it.take(20) }, label = { Text(stringResource(R.string.phoneAiReview_endSeconds)) }, singleLine = true)
            if (trim == null) Text(stringResource(R.string.phoneAiReview_invalidRange), color = ConcatColors.warn)
            else Text("Duration: ${"%.2f".format(trim.end - trim.start)}s", color = ConcatColors.fgMuted)
            TextButton(onClick = { onSave(null) }) { Text(stringResource(R.string.phoneAiReview_restoreRange)) }
        } }, confirmButton = { TextButton(enabled = trim != null, onClick = { onSave(trim) }) { Text(stringResource(R.string.phoneAiReview_saveTrim)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.phoneAiReview_cancel)) } })
}

/** Playback never imports or mutates a native project. VideoView provides a raw source preview;
 * native project creation still uses the frame-exact engine. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewPlaybackDialog(file: File, source: AutoClipSource, moment: MomentCandidate, trim: MomentTrim?,
    seek: Double?, close: () -> Unit) {
    val bounds = remember(source, moment.id, trim) { runCatching { reviewPlaybackBounds(source, moment, trim) }.getOrNull() }
    val fps = rememberOutputFps(file, 0)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember { mutableStateOf<VideoView?>(null) }
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var seeking by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var position by remember { mutableIntStateOf(bounds?.first ?: 0) }

    fun moveTo(target: Int) {
        val (from, to) = bounds ?: return
        val media = mediaPlayer ?: return
        player?.pause()
        position = target.coerceIn(from, to - 1)
        seeking = true
        media.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { playing = false; player?.pause() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(player, playing, bounds, seeking, dragging) {
        val video = player ?: return@LaunchedEffect
        val (from, to) = bounds ?: return@LaunchedEffect
        if (!playing || seeking || dragging) return@LaunchedEffect
        while (true) {
            val current = video.currentPosition
            if (current >= to) { moveTo(from); break }
            position = current.coerceAtLeast(from)
            delay(16)
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text(moment.title.take(35).ifBlank { stringResource(R.string.phoneAiReview_play) }) }, text = {
        Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (bounds != null && !error) {
                AndroidView(factory = { context -> VideoView(context).apply {
                    player = this
                    setOnPreparedListener { media ->
                        mediaPlayer = media
                        media.setOnSeekCompleteListener {
                            seeking = false
                            if (playing && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) start()
                        }
                        playing = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                        val initial = seek?.let { ((source.offset + it) * 1000).roundToInt() } ?: bounds.first
                        moveTo(initial)
                    }
                    setOnCompletionListener { moveTo(bounds.first) }
                    setOnErrorListener { _, _, _ -> error = true; playing = false; true }
                    setVideoPath(file.absolutePath)
                } }, modifier = Modifier.fillMaxWidth().height(224.dp), onReset = null,
                    onRelease = { view ->
                        view.stopPlayback()
                        if (player === view) { player = null; mediaPlayer = null }
                    }, update = {})
                val (from, to) = bounds
                if (to - from > 1) Slider(
                    value = (position - from).toFloat().coerceIn(0f, (to - from - 1).toFloat()),
                    onValueChange = {
                        if (!dragging) { dragging = true; playing = false; player?.pause() }
                        position = from + it.roundToInt()
                    },
                    onValueChangeFinished = { dragging = false; moveTo(position) },
                    valueRange = 0f..(to - from - 1).toFloat(),
                    enabled = mediaPlayer != null,
                )
                Text("${timecode(position / 1000.0, fps ?: 30.0)} / ${timecode(to / 1000.0, fps ?: 30.0)}", color = ConcatColors.fgMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = mediaPlayer != null && !dragging, onClick = {
                        playing = !playing
                        if (!playing) player?.pause() else if (!seeking) player?.start()
                    }) { Text(stringResource(if (playing) R.string.phoneAiReview_pause else R.string.phoneAiReview_play)) }
                    TextButton(enabled = mediaPlayer != null, onClick = { moveTo(from) }) { Text(stringResource(R.string.phoneAiReview_replay)) }
                    if (fps != null && fps > 0) {
                        val frameMs = 1000 / fps
                        for (step in listOf(-1, 1)) TextButton(enabled = mediaPlayer != null && !seeking && !dragging, onClick = {
                            playing = false
                            val frame = (position / frameMs).roundToInt()
                            moveTo(((frame + step) * frameMs).roundToInt())
                        }) { Text(stringResource(if (step < 0) R.string.phoneAiReview_frameBack else R.string.phoneAiReview_frameForward)) }
                    }
                }
            } else Text(stringResource(R.string.phoneAiReview_previewError), color = ConcatColors.warn)
        }
    }, confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.phoneAiReview_close)) } })
}
