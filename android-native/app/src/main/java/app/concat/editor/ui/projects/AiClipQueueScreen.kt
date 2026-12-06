// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.content.Intent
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.ai.jobs.*
import app.concat.editor.ai.providers.AiTask
import app.concat.editor.ai.providers.AiPlan
import app.concat.editor.concat
import app.concat.editor.media.DirectMediaDownload
import app.concat.editor.models.chooseAutoClipModel
import app.concat.editor.models.supportsAutoClipLanguage
import app.concat.editor.ui.editor.*
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import java.io.File
import kotlinx.coroutines.*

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
    var setup by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf("") }
    var permission by remember { mutableStateOf(false) }
    var inputs by remember { mutableStateOf(emptyList<ClipJobInput>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loadingAssets by remember { mutableStateOf(false) }
    var stock by remember { mutableStateOf(false) }
    var resultTab by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(defaultClipOptions()) }
    var automatic by remember { mutableStateOf(false) }
    var longVideoBase by remember { mutableStateOf(false) }
    var count by remember { mutableIntStateOf(3) }
    var target by remember { mutableDoubleStateOf(30.0) }
    val defaultT = remember { app.aiSettings.plan(AiTask.TRANSCRIPT) }
    val defaultM = remember { app.aiSettings.plan(AiTask.MOMENT) }
    var transcript by remember { mutableStateOf(defaultT) }
    var moment by remember { mutableStateOf(defaultM) }
    var language by remember { mutableStateOf<String?>(context.resources.configuration.locales[0].language.takeIf { it == "id" }) }
    var model by remember { mutableStateOf<String?>(null) }
    val compatible = models.info.transcribers.filter { it.supportsAutoClipLanguage(language) }
    val requireLocal = !transcript.remote || transcript.fallbackLocal
    var confirmClearCache by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<ClipQueueJob?>(null) }
    var confirmClone by remember { mutableStateOf<ClipQueueJob?>(null) }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) runCatching { queue.galleryInputs(uris) }.onSuccess {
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
                        val file = File(dir, java.util.UUID.randomUUID().toString() + "." + extension)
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
    BackHandler { if (setup) setup = false else onBack() }
    if (stock) PixabayPickerDialog(onClose = { stock = false }, onPicked = {
        options = options.copy(broll = "", brollPaths = (options.assets + it.absolutePath).distinct().take(10)); stock = false
    })
    if (confirmClearCache) AlertDialog(onDismissRequest = { confirmClearCache = false }, title = { Text("Clear reusable speech cache?") },
        text = { Text("Only cached local transcripts are deleted. Saved projects, job reviews and exports stay intact.") },
        confirmButton = { TextButton(onClick = { confirmClearCache = false; scope.launch(Dispatchers.IO) { app.transcriptCache.clear() } }) { Text("Clear cache") } },
        dismissButton = { TextButton(onClick = { confirmClearCache = false }) { Text("Cancel") } })
    if (showLink) AlertDialog(onDismissRequest = { showLink = false }, title = { Text("Add video links") },
        text = { Column {
            Text("One authorized HTTPS video link per line. For YouTube, only public single videos with a supported download format; no private, member, login or protected streams.", color = ConcatColors.fgMuted)
            OutlinedTextField(link, { link = it.take(16000) }, label = { Text("Video URLs") }, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(permission, { permission = it }); Text("I have permission to download and edit these videos.")
            }
        } }, confirmButton = { TextButton(enabled = permission && link.isNotBlank(), onClick = {
            runCatching { link.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.distinct().take(20).map { queue.linkInput(it, permission) }.toList() }
                .onSuccess { inputs = it; showLink = false; setup = true; resultTab = false }
                .onFailure { error = it.message ?: "Invalid link" }
        }) { Text("Configure") } }, dismissButton = { TextButton(onClick = { showLink = false }) { Text("Cancel") } })
    confirmRemove?.let { job -> AlertDialog(onDismissRequest = { confirmRemove = null }, title = { Text("Remove job record?") },
        text = { Text("The source project, completed editable clips, and published videos are retained. Unused staging files for this job are removed.") },
        confirmButton = { TextButton(onClick = { queue.remove(job.id); confirmRemove = null }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text("Cancel") } }) }
    confirmClone?.let { job -> AlertDialog(onDismissRequest = { confirmClone = null }, title = { Text("Retry with current provider settings?") },
        text = { Text("Start from the previous render settings and current provider routes. Adjust any option before submitting a new job. Existing reviews and results stay unchanged.") },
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
        }) { Text("Configure new job") } },
        dismissButton = { TextButton(onClick = { confirmClone = null }) { Text("Cancel") } }) }
    (error ?: message ?: models.error)?.let { value -> AlertDialog(onDismissRequest = {
        error = null; queue.dismissMessage(); app.models.dismissError()
    }, text = { Text(value) }, confirmButton = { TextButton(onClick = {
        error = null; queue.dismissMessage(); app.models.dismissError()
    }) { Text("OK") } }) }
    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { if (setup) setup = false else onBack() }) { Text("Back") }
            Text(if (setup) "Configure clips" else "AI Clip", style = ConcatType.title, color = ConcatColors.fg)
        }
        if (setup) {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("Sources · " + inputs.size, style = ConcatType.heading)
                    inputs.forEach { Text(it.name, color = ConcatColors.fgMuted) }
                    PlanPicker("Speech provider", defaultT, transcript, true) { transcript = it; if (it.remote && language !in listOf(null, "id", "en")) language = null }
                    PlanPicker("Ranking provider", defaultM, moment, true) { moment = it }
                    SpeechLanguagePicker(if (transcript.remote) CAPTION_LANGUAGES.take(3) else CAPTION_LANGUAGES, language) { language = it }
                    if (requireLocal) {
                        Text("Whisper speech model", style = ConcatType.heading)
                        ClipOptionChoices("Choose model", compatible.map { it.id to (it.label + if (it.downloaded) " · Ready" else " · Download") }, model.orEmpty()) { model = it }
                        ModelPicker(compatible, model, models.downloads, { model = it.id }, app.models::download)
                        Text("Missing models are downloaded with progress before processing.", color = ConcatColors.fgMuted)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(longVideoBase, { longVideoBase = it })
                            Text("Use Base Q5_1 instead of Small for videos over 10 minutes")
                        }
                    }
                    ClipOptionChoices("Workflow", listOf("review" to "Manual review", "auto" to "Automatic export"), if (automatic) "auto" else "review") {
                        automatic = it == "auto"; if (automatic && count !in setOf(1,3,6)) count = 3
                    }
                    ClipOptionChoices("Target duration", listOf(15,30,45,60,90).map { it.toString() to "${it}s" }, target.toInt().toString()) { target = it.toDouble() }
                    ClipOptionChoices("Maximum clips", (if (automatic) listOf(1,3,6) else (1..6).toList()).map { it.toString() to "Top $it" }, count.toString()) { count = it.toInt() }
                    ClipRenderOptions(options, !loadingAssets, { options = it }, {
                        broll.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    }, { stock = true })
                    if (loadingAssets) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            Button(modifier = Modifier.fillMaxWidth(), enabled = !loadingAssets && inputs.isNotEmpty() &&
                (!requireLocal || compatible.any { it.id == model }) &&
                (!transcript.remote || transcript.routes.any { it.enabled }) && (!moment.remote || moment.routes.any { it.enabled }),
                onClick = {
                    val config = ClipJobConfig(model.orEmpty(), language ?: "auto", target, count, automatic,
                        transcript.json().toString(), moment.json().toString(), options.copy(export = true), longVideoBase)
                    queue.submit(inputs, config); setup = false; inputs = emptyList()
                }) { Text("Add " + inputs.size + " to queue") }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { gallery.launch(arrayOf("video/*")) }, modifier = Modifier.weight(1f)) { Text("Add videos") }
                OutlinedButton(onClick = { showLink = true; permission = false }, modifier = Modifier.weight(1f)) { Text("Add links") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!resultTab, { resultTab = false }, label = { Text("Queue · " + jobs.size) })
                FilterChip(resultTab, { resultTab = true }, label = { Text("Results") })
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { if (running) queue.pauseAll() else queue.start() }) { Text(if (running) "Pause all" else "Start") }
            }
            TextButton(onClick = { confirmClearCache = true }, enabled = !running) { Text("Clear reusable speech cache") }
            if (resultTab) {
                ClipResultsLibrary(jobs, onOpen, Modifier.weight(1f))
            } else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (jobs.isEmpty()) item { Text("Add videos or authorized links to start AI clipping.", color = ConcatColors.fgMuted) }
                items(jobs, key = { it.id }) { job ->
                    QueueJobCard(job, queue, onOpen, { confirmRemove = job }, { confirmClone = job })
                }
            }
        }
    }
}

@Composable
private fun QueueJobCard(job: ClipQueueJob, queue: AiClipQueueManager, onOpen: (String, String?) -> Unit,
    onRemove: () -> Unit, onClone: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth().background(ConcatColors.raised, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(job.input.name, style = ConcatType.heading, color = ConcatColors.fg)
        Text(job.stage, color = if (job.status == ClipJobStatus.FAILED) ConcatColors.warn else ConcatColors.accent)
        Text(job.config.language.uppercase() + " · " + job.config.target.toInt() + "s · Top " + job.config.count +
            " · " + job.config.render.resolution + "p · " + (if (job.config.automatic) "Auto" else "Review"),
            color = ConcatColors.fgMuted)
        if (job.status == ClipJobStatus.RUNNING) LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
        if (job.error.isNotBlank()) {
            Text(job.error, color = ConcatColors.warn)
            TextButton(onClick = { clipboard.setText(AnnotatedString(job.error)) }) { Text("Copy error") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            when (job.status) {
                ClipJobStatus.WAITING -> {
                    TextButton(onClick = { queue.move(job.id, -1) }) { Text("Move up") }
                    TextButton(onClick = { queue.move(job.id, 1) }) { Text("Move down") }
                    TextButton(onClick = { queue.pause(job.id) }) { Text("Pause") }
                    TextButton(onClick = { queue.cancel(job.id) }) { Text("Cancel") }
                }
                ClipJobStatus.RUNNING -> {
                    TextButton(onClick = { queue.pause(job.id) }) { Text("Pause") }
                    TextButton(onClick = { queue.cancel(job.id) }) { Text("Cancel") }
                }
                ClipJobStatus.PAUSED, ClipJobStatus.CANCELLED, ClipJobStatus.FAILED -> {
                    TextButton(onClick = { queue.retry(job.id) }) { Text("Resume / retry") }
                    TextButton(onClick = onClone) { Text("Retry with settings") }
                }
                ClipJobStatus.REVIEW, ClipJobStatus.COMPLETE -> {
                    TextButton(onClick = { onOpen(job.project, "autoclip") }) { Text("Review / edit") }
                    TextButton(onClick = { queue.exportSelected(job.id) }) { Text("Export selected") }
                }
            }
            if (job.status != ClipJobStatus.RUNNING) TextButton(onClick = onRemove) { Text("Remove") }
        }
    }
}

@Composable
private fun ClipResultsLibrary(jobs: List<ClipQueueJob>, onOpen: (String, String?) -> Unit, modifier: Modifier) {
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
            paths.flatMap { runCatching { AutoClipReviewStore.forProject(app.filesDir, it).load().outputs }.getOrDefault(emptyList()) }
                .distinctBy { it.project }.asReversed().map { output ->
                    val present = output.published.isNotBlank() && runCatching {
                        app.contentResolver.openFileDescriptor(Uri.parse(output.published), "r")?.use { it.statSize != 0L } ?: false
                    }.getOrDefault(false)
                    if (present) output else output.copy(published = "")
                }
        }
    }
    deleteExport?.let { output -> AlertDialog(onDismissRequest = { deleteExport = null },
        title = { Text("Delete published video?") }, text = { Text("Only the exported MP4 is removed. Its editable project and source stay available.") },
        confirmButton = { TextButton(onClick = {
            deleteExport = null
            val uri = Uri.parse(output.published)
            runCatching {
                require(uri.scheme == "content" && uri.authority == "media")
                check(context.contentResolver.delete(uri, null, null) == 1) { "Video not found." }
            }.onSuccess { removed = removed + output.published }.onFailure { error = "Could not delete this video. Use Android's gallery to manage it." }
        }) { Text("Delete export", color = ConcatColors.warn) } },
        dismissButton = { TextButton(onClick = { deleteExport = null }) { Text("Cancel") } }) }
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        error?.let { item { Text(it, color = ConcatColors.warn) } }
        if (outputs.isEmpty()) item { Text("No separate clips yet.", color = ConcatColors.fgMuted) }
        items(outputs, key = { it.project }) { output ->
            Column(Modifier.fillMaxWidth().background(ConcatColors.raised, RoundedCornerShape(12.dp)).padding(12.dp)) {
                Text(File(output.project).name, style = ConcatType.heading)
                Text("%.1f seconds".format(output.duration), color = ConcatColors.fgMuted)
                if (output.note.isNotBlank()) Text(output.note, color = ConcatColors.warn)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(enabled = File(output.project).isDirectory, onClick = { onOpen(output.project, null) }) { Text("Open project") }
                    if (output.published.isNotBlank() && output.published !in removed) {
                        val uri = Uri.parse(output.published)
                        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                            .onFailure { error = "Published file unavailable." } }) { Text("Play") }
                        TextButton(onClick = { runCatching { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4")
                            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share clip")) }
                            .onFailure { error = "Could not share file." } }) { Text("Share") }
                        TextButton(onClick = { deleteExport = output }) { Text("Delete MP4") }
                    }
                }
            }
        }
    }
}
