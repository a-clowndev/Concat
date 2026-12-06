// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import org.json.JSONArray
import org.json.JSONObject
import java.util.Properties
import java.io.StringReader
import java.io.StringWriter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.ai.jobs.*
import app.concat.editor.ai.providers.AiTask
import app.concat.editor.ai.providers.AiPlan
import app.concat.editor.R
import app.concat.editor.concat
import app.concat.editor.media.DirectMediaDownload
import app.concat.editor.media.ProjectArchive
import app.concat.editor.models.chooseAutoClipModel
import app.concat.editor.models.supportsAutoClipLanguage
import app.concat.editor.ui.editor.*
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import java.io.File
import kotlinx.coroutines.*

private val optionsSaver = Saver<BatchOptions, String>(save = { options ->
    StringWriter().apply { Properties().apply { options.write(this, "render") }.store(this@apply, null) }.toString()
}, restore = { readBatchOptions(Properties().apply { load(StringReader(it)) }, "render") })
private val planSaver = Saver<AiPlan, String>(save = { it.json().toString() }, restore = { AiPlan.fromJson(it) })
private val inputSaver = Saver<List<ClipJobInput>, String>(save = { inputs ->
    JSONArray().apply { inputs.forEach { put(JSONObject().put("kind", it.kind.name).put("value", it.value)
        .put("name", it.name).put("authorized", it.authorizedYoutube)) } }.toString()
}, restore = { value ->
    val a = JSONArray(value)
    (0 until a.length()).map { i -> a.getJSONObject(i).let {
        ClipJobInput(ClipInputKind.valueOf(it.getString("kind")), it.getString("value"), it.getString("name"), it.getBoolean("authorized"))
    } }
})

/** Project-independent queue; the original native editor is the review/edit surface. */
@Composable
internal fun AiClipQueueScreen(onBack: () -> Unit, onOpen: (String, String?) -> Unit,
    incomingLink: String? = null, onLinkConsumed: () -> Unit = {}) {
    val context = LocalContext.current
    val app = context.applicationContext.concat
    val queue = app.clipQueue
    val jobs by queue.jobs.collectAsStateWithLifecycle()
    val running by queue.running.collectAsStateWithLifecycle()
    val message by queue.message.collectAsStateWithLifecycle()
    val models by app.models.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var setup by rememberSaveable { mutableStateOf(false) }
    var showLink by rememberSaveable { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf("") }
    var permission by rememberSaveable { mutableStateOf(false) }
    var inputs by rememberSaveable(stateSaver = inputSaver) { mutableStateOf(emptyList<ClipJobInput>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loadingAssets by remember { mutableStateOf(false) }
    var stock by remember { mutableStateOf(false) }
    var resultTab by rememberSaveable { mutableStateOf(false) }
    var options by rememberSaveable(stateSaver = optionsSaver) { mutableStateOf(defaultClipOptions()) }
    var automatic by rememberSaveable { mutableStateOf(false) }
    var longVideoBase by rememberSaveable { mutableStateOf(false) }
    var count by rememberSaveable { mutableIntStateOf(3) }
    var target by rememberSaveable { mutableDoubleStateOf(30.0) }
    val defaultT = remember { app.aiSettings.plan(AiTask.TRANSCRIPT) }
    val defaultM = remember { app.aiSettings.plan(AiTask.MOMENT) }
    var transcript by rememberSaveable(stateSaver = planSaver) { mutableStateOf(defaultT) }
    var moment by rememberSaveable(stateSaver = planSaver) { mutableStateOf(defaultM) }
    var language by rememberSaveable { mutableStateOf<String?>(context.resources.configuration.locales[0].language.takeIf { it == "id" }) }
    var model by rememberSaveable { mutableStateOf<String?>(null) }
    val compatible = models.info.transcribers.filter { it.supportsAutoClipLanguage(language) }
    val requireLocal = !transcript.remote || transcript.fallbackLocal
    var archiveBusy by remember { mutableStateOf(false) }
    var confirmClean by remember { mutableStateOf(false) }
    var backupPath by rememberSaveable { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    val backup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val path = backupPath
        backupPath = null
        if (uri != null && path != null) scope.launch {
            archiveBusy = true
            val lease = "archive-" + java.util.UUID.randomUUID().toString()
            try {
                check(!queue.isLocked(path) && app.analysis.begin(lease) {}) { "Finish active work first." }
                try {
                    val stream = context.contentResolver.openOutputStream(uri, "w") ?: error("Cannot open backup file.")
                    stream.use { ProjectArchive.backup(app.api, path, it) }
                    info = "Project archive saved, including referenced media."
                } finally { app.analysis.finish(lease) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Backup failed." }
            finally { archiveBusy = false }
        }
    }
    fun backupProject(path: String) {
        backupPath = path
        backup.launch(File(path).name.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".concat.zip")
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            archiveBusy = true
            val lease = "restore-" + java.util.UUID.randomUUID().toString()
            try {
                check(app.analysis.begin(lease) {}) { "Finish active work first." }
                try {
                    val stream = context.contentResolver.openInputStream(uri) ?: error("Unable to read archive.")
                    val restored = stream.use { ProjectArchive.restore(app.api, app.projectsDir, it) }
                    info = "Restored a separate project: " + File(restored).name
                } finally { app.analysis.finish(lease) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Restore failed." }
            finally { archiveBusy = false }
        }
    }
    var confirmClearCache by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<ClipQueueJob?>(null) }
    var confirmClone by remember { mutableStateOf<ClipQueueJob?>(null) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    var notificationAsked by rememberSaveable { mutableStateOf(false) }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { queue.start() }
    fun startQueue() {
        if (!notificationAsked && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationAsked = true
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else queue.start()
    }
    fun discardDraft() {
        queue.releaseUnusedInputs(inputs)
        setup = false; inputs = emptyList(); options = defaultClipOptions()
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) runCatching { queue.galleryInputs(uris) }.onSuccess {
            queue.releaseUnusedInputs(inputs.filter { old -> it.none { new -> old.value == new.value } })
            inputs = it; setup = true; resultTab = false
        }.onFailure { error = "Could not retain access to selected videos. Choose files from Android's document picker." }
    }
    val broll = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            loadingAssets = true
            try {
                val paths = withContext(Dispatchers.IO) {
                    val dir = File(app.filesDir, "ai-clip-assets").apply { mkdirs() }
                    uris.take(10 - options.assets.size).map { uri ->
                        val mime = context.contentResolver.getType(uri).orEmpty()
                        val extension = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "mp4"
                        val display = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        }.orEmpty().substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}_ -]"), "_").take(70)
                        val file = File(dir, display + "-" + java.util.UUID.randomUUID().toString() + "." + extension)
                        var keep = false
                        try {
                            val stream = context.contentResolver.openInputStream(uri) ?: error("Media unavailable")
                            stream.use { input -> file.outputStream().buffered().use { output ->
                                DirectMediaDownload.copyBounded(input, output, -1L, DirectMediaDownload.MAX_BYTES) { _, _ -> }
                            } }
                            keep = true; file.absolutePath
                        } finally { if (!keep) file.delete() }
                    }
                }
                options = options.copy(broll = "", brollPaths = (options.assets + paths).distinct().take(10))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "Could not copy the selected B-roll." }
            finally { loadingAssets = false }
        }
    }
    LaunchedEffect(Unit) { app.models.refresh() }
    LaunchedEffect(models.info.transcribers, language) {
        if (compatible.none { it.id == model }) model = chooseAutoClipModel(models.info.transcribers, model, language) ?: compatible.firstOrNull()?.id
    }
    LaunchedEffect(incomingLink) {
        if (incomingLink != null) { link = incomingLink; permission = false; showLink = true; onLinkConsumed() }
    }
    BackHandler { if (setup) confirmDiscard = true else onBack() }
    if (confirmDiscard) AlertDialog(onDismissRequest = { confirmDiscard = false },
        title = { Text(stringResource(R.string.phoneAiClip_discardClipSetup)) }, text = { Text(stringResource(R.string.phoneAiClip_queuedJobsProjectsAndExports)) },
        confirmButton = { TextButton(onClick = { confirmDiscard = false; discardDraft() }) { Text(stringResource(R.string.phoneAiClip_discard)) } },
        dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.phoneAiClip_keepEditing)) } })
    if (stock) PixabayPickerDialog(onClose = { stock = false }, onPicked = {
        options = options.copy(broll = "", brollPaths = (options.assets + it.absolutePath).distinct().take(10)); stock = false
    })
    if (confirmClean) AlertDialog(onDismissRequest = { confirmClean = false }, title = { Text(stringResource(R.string.phoneAiClip_cleanUnusedStagingFiles)) },
        text = { Text(stringResource(R.string.phoneAiClip_checksSavedJobsReviewsAnd)) },
        confirmButton = { TextButton(onClick = {
            confirmClean = false
            scope.launch {
                archiveBusy = true
                try { info = "Freed " + (queue.cleanUnusedStaging(options.assets) / 1_000_000) + " MB." }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e.message ?: "Cleanup failed; files retained." }
                finally { archiveBusy = false }
            }
        }) { Text(stringResource(R.string.phoneAiClip_clean)) } }, dismissButton = { TextButton(onClick = { confirmClean = false }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    info?.let { value -> AlertDialog(onDismissRequest = { info = null }, text = { Text(value) },
        confirmButton = { TextButton(onClick = { info = null }) { Text(stringResource(R.string.phoneAiClip_ok)) } }) }
    if (confirmClearCache) AlertDialog(onDismissRequest = { confirmClearCache = false }, title = { Text(stringResource(R.string.phoneAiClip_clearReusableSpeechCache2)) },
        text = { Text(stringResource(R.string.phoneAiClip_onlyCachedLocalTranscriptsAre)) },
        confirmButton = { TextButton(onClick = { confirmClearCache = false; scope.launch(Dispatchers.IO) { app.transcriptCache.clear() } }) { Text(stringResource(R.string.phoneAiClip_clearCache)) } },
        dismissButton = { TextButton(onClick = { confirmClearCache = false }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    if (showLink) AlertDialog(onDismissRequest = { showLink = false }, title = { Text(stringResource(R.string.phoneAiClip_addVideoLinks)) },
        text = { Column {
            Text(stringResource(R.string.phoneAiClip_oneAuthorizedHttpsVideoLink), color = ConcatColors.fgMuted)
            OutlinedTextField(link, { link = it.take(16000) }, label = { Text(stringResource(R.string.phoneAiClip_videoUrls)) }, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(permission, { permission = it }); Text(stringResource(R.string.phoneAiClip_iHavePermissionToDownload))
            }
        } }, confirmButton = { TextButton(enabled = permission && link.isNotBlank(), onClick = {
            runCatching { link.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.distinct().take(20).map { queue.linkInput(it, permission) }.toList() }
                .onSuccess { inputs = it; showLink = false; setup = true; resultTab = false }
                .onFailure { error = it.message ?: "Invalid link" }
        }) { Text(stringResource(R.string.phoneAiClip_configure)) } }, dismissButton = { TextButton(onClick = { showLink = false }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    confirmRemove?.let { job -> AlertDialog(onDismissRequest = { confirmRemove = null }, title = { Text(stringResource(R.string.phoneAiClip_removeJobRecord)) },
        text = { Text(stringResource(R.string.phoneAiClip_theSourceProjectCompletedEditable)) },
        confirmButton = { TextButton(onClick = { queue.remove(job.id); confirmRemove = null }) { Text(stringResource(R.string.phoneAiClip_remove)) } },
        dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text(stringResource(R.string.phoneAiClip_cancel)) } }) }
    confirmClone?.let { job -> AlertDialog(onDismissRequest = { confirmClone = null }, title = { Text(stringResource(R.string.phoneAiClip_retryWithCurrentProviderSettings)) },
        text = { Text(stringResource(R.string.phoneAiClip_startFromThePreviousRender)) },
        confirmButton = { TextButton(onClick = {
            confirmClone = null
            inputs = listOf(job.input)
            options = job.config.render
            language = job.config.language.takeUnless { it == "auto" }
            model = job.config.localModel.ifBlank { null }
            target = job.config.target; count = job.config.count; automatic = job.config.automatic
            longVideoBase = job.config.longVideoBase
            transcript = defaultT; moment = defaultM
            if (transcript.remote && language !in listOf(null, "id", "en")) language = null
            setup = true; resultTab = false
        }) { Text(stringResource(R.string.phoneAiClip_configureNewJob)) } },
        dismissButton = { TextButton(onClick = { confirmClone = null }) { Text(stringResource(R.string.phoneAiClip_cancel)) } }) }
    (error ?: message ?: models.error)?.let { value -> AlertDialog(onDismissRequest = {
        error = null; queue.dismissMessage(); app.models.dismissError()
    }, text = { Text(value) }, confirmButton = { TextButton(onClick = {
        error = null; queue.dismissMessage(); app.models.dismissError()
    }) { Text(stringResource(R.string.phoneAiClip_ok)) } }) }
    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { if (setup) confirmDiscard = true else onBack() }) { Text(stringResource(R.string.phoneAiClip_back)) }
            Text(if (setup) stringResource(R.string.phoneAiClip_configureClips) else stringResource(R.string.phoneAiClip_aiClip), style = ConcatType.title, color = ConcatColors.fg)
        }
        if (setup) {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("Sources · " + inputs.size, style = ConcatType.heading)
                    inputs.forEach { Text(it.name, color = ConcatColors.fgMuted) }
                    PlanPicker(stringResource(R.string.phoneAiClip_speechProvider), defaultT, transcript, true) { transcript = it; if (it.remote && language !in listOf(null, "id", "en")) language = null }
                    PlanPicker(stringResource(R.string.phoneAiClip_rankingProvider), defaultM, moment, true) { moment = it }
                    SpeechLanguagePicker(if (transcript.remote) CAPTION_LANGUAGES.take(3) else CAPTION_LANGUAGES, language) { language = it }
                    if (requireLocal) {
                        Text(stringResource(R.string.phoneAiClip_whisperSpeechModel), style = ConcatType.heading)
                        ClipOptionChoices(stringResource(R.string.phoneAiClip_chooseModel), compatible.map { it.id to (it.label + if (it.downloaded) " · Ready" else " · Download") }, model.orEmpty()) { model = it }
                        ModelPicker(compatible, model, models.downloads, { model = it.id }, app.models::download)
                        Text(stringResource(R.string.phoneAiClip_missingModelsAreDownloadedWith), color = ConcatColors.fgMuted)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(longVideoBase, { longVideoBase = it })
                            Text(stringResource(R.string.phoneAiClip_useBaseQ51Instead))
                        }
                    }
                    ClipOptionChoices(stringResource(R.string.phoneAiClip_workflow), listOf("review" to stringResource(R.string.phoneAiClip_manualReview), "auto" to stringResource(R.string.phoneAiClip_automaticExport)), if (automatic) "auto" else "review") {
                        automatic = it == "auto"; if (automatic && count !in setOf(1,3,6)) count = 3
                    }
                    ClipOptionChoices(stringResource(R.string.phoneAiClip_targetDuration), listOf(15,30,45,60,90).map { it.toString() to "${it}s" }, target.toInt().toString()) { target = it.toDouble() }
                    ClipOptionChoices(stringResource(R.string.phoneAiClip_maximumClips), (if (automatic) listOf(1,3,6) else (1..6).toList()).map { it.toString() to "Top $it" }, count.toString()) { count = it.toInt() }
                    ClipRenderOptions(options, !loadingAssets, { options = it }, {
                        broll.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    }, { stock = true }, previewSource = inputs.firstOrNull { it.kind == ClipInputKind.GALLERY }?.value)
                    if (loadingAssets) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            Button(modifier = Modifier.fillMaxWidth(), enabled = !loadingAssets && inputs.isNotEmpty() &&
                (!requireLocal || compatible.any { it.id == model }) &&
                (!transcript.remote || transcript.routes.any { it.enabled }) && (!moment.remote || moment.routes.any { it.enabled }),
                onClick = {
                    val config = ClipJobConfig(model.orEmpty(), language ?: "auto", target, count, automatic,
                        transcript.json().toString(), moment.json().toString(), options.copy(export = true), longVideoBase)
                    if (queue.submit(inputs, config, startImmediately = false)) { setup = false; inputs = emptyList(); startQueue() }
                }) { Text("Add " + inputs.size + " to queue") }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { gallery.launch(arrayOf("video/*")) }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.phoneAiClip_addVideos)) }
                OutlinedButton(onClick = { showLink = true; permission = false }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.phoneAiClip_addLinks)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!resultTab, { resultTab = false }, label = { Text("Queue · " + jobs.size) })
                FilterChip(resultTab, { resultTab = true }, label = { Text(stringResource(R.string.phoneAiClip_results)) })
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { if (running) queue.pauseAll() else startQueue() }) { Text(if (running) stringResource(R.string.phoneAiClip_pauseAll) else stringResource(R.string.phoneAiClip_start)) }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton(onClick = { confirmClearCache = true }, enabled = !running && !archiveBusy) { Text(stringResource(R.string.phoneAiClip_clearReusableSpeechCache)) }
                TextButton(onClick = { confirmClean = true }, enabled = !running && !archiveBusy) { Text(stringResource(R.string.phoneAiClip_cleanUnusedStaging)) }
                TextButton(onClick = { restore.launch(arrayOf("application/zip", "application/octet-stream")) }, enabled = !running && !archiveBusy) { Text(stringResource(R.string.phoneAiClip_restoreProject)) }
            }
            if (archiveBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (resultTab) {
                ClipResultsLibrary(jobs, onOpen, Modifier.weight(1f), if (!running && !archiveBusy) ::backupProject else null)
            } else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (jobs.isEmpty()) item { Text(stringResource(R.string.phoneAiClip_addVideosOrAuthorizedLinks), color = ConcatColors.fgMuted) }
                items(jobs, key = { it.id }) { job ->
                    QueueJobCard(job, queue, onOpen, { confirmRemove = job }, { confirmClone = job },
                        if (!running && !archiveBusy && job.project.isNotBlank() && !queue.isLocked(job.project)) { { backupProject(job.project) } } else null)
                }
            }
        }
    }
}

@Composable
private fun QueueJobCard(job: ClipQueueJob, queue: AiClipQueueManager, onOpen: (String, String?) -> Unit,
    onRemove: () -> Unit, onClone: () -> Unit, onBackup: (() -> Unit)? = null) {
    val clipboard = LocalClipboardManager.current
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val sourceName = if (job.input.kind == ClipInputKind.GALLERY) "Gallery" else "Link"
    Column(Modifier.fillMaxWidth().background(ConcatColors.raised, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(job.input.name, style = ConcatType.heading, color = ConcatColors.fg)
        Text(job.stage, color = if (job.status == ClipJobStatus.FAILED) ConcatColors.warn else ConcatColors.accent)
        Text(job.config.language.uppercase() + " · " + job.config.target.toInt() + "s · Top " + job.config.count +
            " · " + job.config.render.resolution + "p · " + (if (job.config.automatic) "Auto" else "Review"),
            color = ConcatColors.fgMuted)
        TextButton(onClick = { showDetails = !showDetails }) { Text(if (showDetails) stringResource(R.string.phoneAiClip_hideDetails) else stringResource(R.string.phoneAiClip_jobDetails)) }
        if (showDetails) {
            val speech = remember(job.config.transcriptPlan) { runCatching { AiPlan.fromJson(job.config.transcriptPlan) }.getOrNull() }
            val ranking = remember(job.config.momentPlan) { runCatching { AiPlan.fromJson(job.config.momentPlan) }.getOrNull() }
            fun label(plan: AiPlan?) = if (plan?.remote == true) plan.routes.filter { it.enabled }.joinToString { it.label } +
                if (plan.fallbackLocal) " + local fallback" else "" else "Local"
            Text("$sourceName · ${job.phase.name} · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(job.created))}", color = ConcatColors.fgMuted)
            Text("Speech: ${label(speech)} · ${job.config.localModel.ifBlank { "Automatic" }}", color = ConcatColors.fg)
            Text("Ranking: ${label(ranking)}", color = ConcatColors.fg)
            Text("Canvas: ${job.config.render.aspect} · FPS: ${job.config.render.fps.takeIf { it > 0 } ?: "Original"} · ${job.config.render.quality}", color = ConcatColors.fgMuted)
            Text("Progress: ${(job.progress * 100).toInt()}%", color = ConcatColors.fgMuted)
        }
        if (job.status == ClipJobStatus.RUNNING) LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
        if (job.error.isNotBlank()) {
            Text(job.error, color = ConcatColors.warn)
            TextButton(onClick = { clipboard.setText(AnnotatedString(job.error)) }) { Text(stringResource(R.string.phoneAiClip_copyError)) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            when (job.status) {
                ClipJobStatus.WAITING -> {
                    TextButton(onClick = { queue.move(job.id, -1) }) { Text(stringResource(R.string.phoneAiClip_moveUp)) }
                    TextButton(onClick = { queue.move(job.id, 1) }) { Text(stringResource(R.string.phoneAiClip_moveDown)) }
                    TextButton(onClick = { queue.pause(job.id) }) { Text(stringResource(R.string.phoneAiClip_pause)) }
                    TextButton(onClick = { queue.cancel(job.id) }) { Text(stringResource(R.string.phoneAiClip_cancel)) }
                }
                ClipJobStatus.RUNNING -> {
                    TextButton(onClick = { queue.pause(job.id) }) { Text(stringResource(R.string.phoneAiClip_pause)) }
                    TextButton(onClick = { queue.cancel(job.id) }) { Text(stringResource(R.string.phoneAiClip_cancel)) }
                }
                ClipJobStatus.PAUSED, ClipJobStatus.CANCELLED, ClipJobStatus.FAILED -> {
                    TextButton(onClick = { queue.retry(job.id) }) { Text(stringResource(R.string.phoneAiClip_resumeRetry)) }
                    TextButton(onClick = onClone) { Text(stringResource(R.string.phoneAiClip_retryWithSettings)) }
                }
                ClipJobStatus.REVIEW, ClipJobStatus.COMPLETE -> {
                    TextButton(onClick = { onOpen(job.project, "autoclip") }) { Text(stringResource(R.string.phoneAiClip_reviewEdit)) }
                    TextButton(onClick = { queue.exportSelected(job.id) }) { Text(stringResource(R.string.phoneAiClip_exportSelected)) }
                }
            }
            if (onBackup != null) TextButton(onClick = onBackup) { Text(stringResource(R.string.phoneAiClip_backupProject)) }
            if (job.status != ClipJobStatus.RUNNING) TextButton(onClick = onRemove) { Text(stringResource(R.string.phoneAiClip_remove)) }
        }
    }
}

@Composable
private fun ClipResultsLibrary(jobs: List<ClipQueueJob>, onOpen: (String, String?) -> Unit, modifier: Modifier, onBackup: ((String) -> Unit)?) {
    val context = LocalContext.current
    val app = context.applicationContext.concat
    var outputs by remember { mutableStateOf(emptyList<MomentOutput>()) }
    var deleteExport by remember { mutableStateOf<MomentOutput?>(null) }
    var removed by remember { mutableStateOf(emptySet<String>()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(jobs.map { it.id to it.status }) {
        val paths = (jobs.filter { it.status != ClipJobStatus.RUNNING }.map { it.project } + runCatching { app.api.listProjects().map { it.path } }.getOrDefault(emptyList()))
            .filter { it.isNotBlank() }.distinct().filterNot { app.clipQueue.isLocked(it) }
        outputs = withContext(Dispatchers.IO) {
            val history = ClipOutputHistory(File(app.filesDir, "ai-clip-results"))
            val legacy = paths.flatMap { runCatching { AutoClipReviewStore.forProject(app.filesDir, it).load().outputs }.getOrDefault(emptyList()) }
            val saved = history.load()
            history.record(legacy.filter { old -> saved.none { it.project == old.project } })
            (saved + legacy).distinctBy { it.project }.map { output ->
                    val present = output.published.isNotBlank() && runCatching {
                        app.contentResolver.openFileDescriptor(Uri.parse(output.published), "r")?.use { it.statSize != 0L } ?: false
                    }.getOrDefault(false)
                    if (present) output else output.copy(published = "")
                }
        }
    }
    deleteExport?.let { output -> AlertDialog(onDismissRequest = { deleteExport = null },
        title = { Text(stringResource(R.string.phoneAiClip_deletePublishedVideo)) }, text = { Text(stringResource(R.string.phoneAiClip_onlyTheExportedMp4Is)) },
        confirmButton = { TextButton(onClick = {
            deleteExport = null
            val uri = Uri.parse(output.published)
            runCatching {
                require(uri.scheme == "content" && uri.authority == "media")
                check(context.contentResolver.delete(uri, null, null) == 1) { "Video not found." }
            }.onSuccess { removed = removed + output.published }.onFailure { error = "Could not delete this video. Use Android's gallery to manage it." }
        }) { Text(stringResource(R.string.phoneAiClip_deleteExport), color = ConcatColors.warn) } },
        dismissButton = { TextButton(onClick = { deleteExport = null }) { Text(stringResource(R.string.phoneAiClip_cancel)) } }) }
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        error?.let { item { Text(it, color = ConcatColors.warn) } }
        if (outputs.isEmpty()) item { Text(stringResource(R.string.phoneAiClip_noSeparateClipsYet), color = ConcatColors.fgMuted) }
        items(outputs, key = { it.project }) { output ->
            Column(Modifier.fillMaxWidth().background(ConcatColors.raised, RoundedCornerShape(12.dp)).padding(12.dp)) {
                Text(File(output.project).name, style = ConcatType.heading)
                Text("%.1f seconds".format(output.duration), color = ConcatColors.fgMuted)
                if (output.note.isNotBlank()) Text(output.note, color = ConcatColors.warn)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(enabled = File(output.project).isDirectory, onClick = { onOpen(output.project, null) }) { Text(stringResource(R.string.phoneAiClip_openProject)) }
                    if (onBackup != null && File(output.project).isDirectory) TextButton(onClick = { onBackup(output.project) }) { Text(stringResource(R.string.phoneAiClip_backupProject)) }
                    if (output.published.isNotBlank() && output.published !in removed) {
                        val uri = Uri.parse(output.published)
                        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                            .onFailure { error = "Published file unavailable." } }) { Text(stringResource(R.string.phoneAiClip_play)) }
                        TextButton(onClick = { runCatching { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4")
                            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share clip")) }
                            .onFailure { error = "Could not share file." } }) { Text(stringResource(R.string.phoneAiClip_share)) }
                        TextButton(onClick = { deleteExport = output }) { Text(stringResource(R.string.phoneAiClip_deleteMp4)) }
                    }
                }
            }
        }
    }
}
