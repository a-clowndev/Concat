// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.Manifest
import android.app.ActivityManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.content.Context
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
import androidx.compose.foundation.verticalScroll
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
    incomingLink: String? = null, onLinkConsumed: () -> Unit = {},
    incomingJobId: String? = null, onJobConsumed: () -> Unit = {}) {
    val context = LocalContext.current
    val app = context.applicationContext.concat
    val queue = app.clipQueue
    val jobs by queue.jobs.collectAsStateWithLifecycle()
    val running by queue.running.collectAsStateWithLifecycle()
    val message by queue.message.collectAsStateWithLifecycle()
    val models by app.models.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val defaults = remember(context) { context.getSharedPreferences("ai-clip-defaults", Context.MODE_PRIVATE) }
    fun defaultOptions(): BatchOptions = runCatching {
        val saved = defaults.getString("render", null) ?: return@runCatching defaultClipOptions()
        readBatchOptions(Properties().apply { load(StringReader(saved)) }, "render")
    }.getOrDefault(defaultClipOptions())
    fun defaultLanguage(): String? = defaults.getString("language", context.resources.configuration.locales[0].language.takeIf { it == "id" } ?: "auto")
        ?.takeUnless { it == "auto" }
    val recommendedModel = remember(context) {
        val am = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().apply { am.getMemoryInfo(this) }
        recommendedClipModel(memory.totalMem, am.isLowRamDevice)
    }
    var setup by rememberSaveable { mutableStateOf(false) }
    var showLink by rememberSaveable { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf("") }
    var permission by rememberSaveable { mutableStateOf(false) }
    var inputs by rememberSaveable(stateSaver = inputSaver) { mutableStateOf(emptyList<ClipJobInput>()) }
    var overrides by remember { mutableStateOf(emptyMap<String, ClipSourceOverride>()) }
    var overrideInput by remember { mutableStateOf<ClipJobInput?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loadingAssets by remember { mutableStateOf(false) }
    var stock by remember { mutableStateOf(false) }
    var resultTab by rememberSaveable { mutableStateOf(false) }
    var historyTab by rememberSaveable { mutableStateOf(false) }
    var advancedSetup by rememberSaveable { mutableStateOf(false) }
    var productionSetup by rememberSaveable { mutableStateOf(false) }
    var options by rememberSaveable(stateSaver = optionsSaver) { mutableStateOf(defaultOptions()) }
    var automatic by rememberSaveable { mutableStateOf(defaults.getBoolean("automatic", false)) }
    var longVideoBase by rememberSaveable { mutableStateOf(defaults.getBoolean("longVideoBase", true)) }
    var count by rememberSaveable { mutableIntStateOf(defaults.getInt("count", 3).coerceIn(1, 6)) }
    var target by rememberSaveable { mutableDoubleStateOf(defaults.getInt("target", 45).coerceIn(15, 90).toDouble()) }
    val defaultT = remember { app.aiSettings.plan(AiTask.TRANSCRIPT) }
    val defaultM = remember { app.aiSettings.plan(AiTask.MOMENT) }
    var transcript by rememberSaveable(stateSaver = planSaver) { mutableStateOf(defaultT) }
    var moment by rememberSaveable(stateSaver = planSaver) { mutableStateOf(defaultM) }
    var language by rememberSaveable { mutableStateOf(defaultLanguage()) }
    var model by rememberSaveable { mutableStateOf(defaults.getString("model", null)) }
    fun saveDefaults() {
        // Never store media file paths or provider secrets as global defaults.
        val render = StringWriter().apply {
            Properties().apply { options.forTemplate().write(this, "render") }.store(this@apply, null)
        }.toString()
        defaults.edit().putString("render", render).putString("language", language ?: "auto")
            .putString("model", model).putInt("target", target.toInt()).putInt("count", count)
            .putBoolean("automatic", automatic).putBoolean("longVideoBase", longVideoBase).apply()
    }
    var showGuide by rememberSaveable { mutableStateOf(false) }
    var focusJob by rememberSaveable { mutableStateOf<String?>(null) }
    var notificationJob by rememberSaveable { mutableStateOf<String?>(null) }
    val queueListState = rememberLazyListState()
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
        setup = false; inputs = emptyList(); overrides = emptyMap(); options = defaultOptions()
        language = defaultLanguage(); model = defaults.getString("model", null)
        target = defaults.getInt("target", 45).coerceIn(15,90).toDouble()
        automatic = defaults.getBoolean("automatic", false); count = defaults.getInt("count",3).coerceIn(1,6)
        longVideoBase = defaults.getBoolean("longVideoBase", true)
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) runCatching { queue.galleryInputs(uris) }.onSuccess {
            queue.releaseUnusedInputs(inputs.filter { old -> it.none { new -> old.value == new.value } })
            inputs = it; overrides = emptyMap(); setup = true; resultTab = false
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
    LaunchedEffect(transcript.remote, language) {
        if (transcript.remote && language !in listOf(null, "id", "en")) language = null
    }
    LaunchedEffect(models.info.transcribers, language) {
        // Keep compatible explicit selection; prefer installed compatible models,
        // then RAM recommendation, then another model available for this language.
        if (compatible.isNotEmpty() && compatible.none { it.id == model }) model =
            chooseAutoClipModel(models.info.transcribers, model, language)
                ?: recommendedModel.takeIf { id -> compatible.any { it.id == id } } ?: compatible.first().id
    }
    LaunchedEffect(incomingLink) {
        if (incomingLink != null) { link = incomingLink; permission = false; showLink = true; onLinkConsumed() }
    }
    LaunchedEffect(incomingJobId, jobs.map { it.id }) {
        if (incomingJobId != null) {
            if (jobs.none { it.id == incomingJobId }) info = context.getString(R.string.aiClipQueue_job_not_found)
            else if (setup) notificationJob = incomingJobId
            else { resultTab = false; focusJob = incomingJobId }
            onJobConsumed()
        }
    }
    LaunchedEffect(focusJob, resultTab, setup, jobs.map { it.id }) {
        if (!resultTab && !setup && focusJob != null) {
            val index = jobs.indexOfFirst { it.id == focusJob }
            if (index >= 0) queueListState.scrollToItem(index)
        }
    }
    BackHandler { if (setup) confirmDiscard = true else onBack() }
    if (showGuide) AlertDialog(onDismissRequest = { showGuide = false }, title = { Text(stringResource(R.string.aiClipQueue_guide)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.aiClipQueue_guide_sources))
            Text(stringResource(R.string.aiClipQueue_guide_ai))
            Text(stringResource(R.string.aiClipQueue_guide_review))
            Text(stringResource(R.string.aiClipQueue_guide_background))
            Text(stringResource(R.string.aiClipQueue_guide_results))
        } }, confirmButton = { TextButton(onClick = { showGuide = false }) { Text(stringResource(R.string.phoneAiClip_ok)) } })
    notificationJob?.let { id ->
        jobs.firstOrNull { it.id == id }?.let { job ->
            AlertDialog(onDismissRequest = { notificationJob = null },
                title = { Text(job.input.name) },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                    QueueJobCard(job, queue, onOpen = { _, _ ->
                        // Keep the unsaved setup in this screen. The queue remains available
                        // once the draft has been submitted/discarded.
                        notificationJob = null; focusJob = job.id
                    }, onRemove = { notificationJob = null; confirmRemove = job },
                        onClone = { notificationJob = null; confirmClone = job }, focused = true,
                        showReviewActions = false)
                } },
                confirmButton = { TextButton(onClick = { notificationJob = null }) { Text(stringResource(R.string.phoneAiClip_ok)) } })
        }
    }
    overrideInput?.let { input ->
        SourceOverrideDialog(input, overrides[input.value], target, count, automatic, moment, options,
            onSave = { overrides = overrides + (input.value to it); overrideInput = null },
            onReset = { overrides = overrides - input.value; overrideInput = null },
            onClose = { overrideInput = null })
    }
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
                try { info = "Freed " + (queue.cleanUnusedStaging(options.managedAssets + overrides.values.flatMap { it.render.managedAssets }) / 1_000_000) + " MB." }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e.message ?: "Cleanup failed; files retained." }
                finally { archiveBusy = false }
            }
        }) { Text(stringResource(R.string.phoneAiClip_clean)) } }, dismissButton = { TextButton(onClick = { confirmClean = false }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    info?.let { value -> AlertDialog(onDismissRequest = { info = null }, text = { Text(value) },
        confirmButton = { TextButton(onClick = { info = null }) { Text(stringResource(R.string.phoneAiClip_ok)) } }) }
    if (confirmClearCache) AlertDialog(onDismissRequest = { confirmClearCache = false }, title = { Text(stringResource(R.string.phoneAiClip_clearReusableSpeechCache2)) },
        text = { Text(stringResource(R.string.aiClipQueue_clear_cache_explained)) },
        confirmButton = { TextButton(onClick = {
            confirmClearCache = false
            scope.launch {
                archiveBusy = true
                try { queue.clearSpeechCache() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = e.message ?: "Could not clear speech cache." }
                finally { archiveBusy = false }
            }
        }) { Text(stringResource(R.string.phoneAiClip_clearCache)) } },
        dismissButton = { TextButton(onClick = { confirmClearCache = false }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    if (showLink) AlertDialog(onDismissRequest = { showLink = false }, title = { Text(stringResource(R.string.phoneAiClip_addVideoLinks)) },
        text = { Column {
            Text(stringResource(R.string.phoneAiClip_oneAuthorizedHttpsVideoLink), color = ConcatColors.fgMuted)
            OutlinedTextField(link, { link = it.take(16000) }, label = { Text(stringResource(R.string.phoneAiClip_videoUrls)) }, modifier = Modifier.fillMaxWidth())
            TextButton(onClick = { clipboard.getText()?.text?.let { link = it.take(16000); permission = false } }) {
                Text(stringResource(R.string.aiClipQueue_paste_link))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(permission, { permission = it }); Text(stringResource(R.string.phoneAiClip_iHavePermissionToDownload))
            }
        } }, confirmButton = { TextButton(enabled = permission && link.isNotBlank(), onClick = {
            runCatching { link.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.distinct().map { queue.linkInput(it, permission) }.distinctBy { it.value }.toList().also { require(it.size in 1..20) { "Choose 1–20 distinct videos." } } }
                .onSuccess { queue.releaseUnusedInputs(inputs); inputs = it; overrides = emptyMap(); showLink = false; setup = true; resultTab = false }
                .onFailure { error = it.message ?: "Invalid link" }
        }) { Text(stringResource(R.string.phoneAiClip_configure)) } }, dismissButton = { TextButton(onClick = { showLink = false }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    confirmRemove?.let { job -> AlertDialog(onDismissRequest = { confirmRemove = null }, title = { Text(stringResource(R.string.phoneAiClip_removeJobRecord)) },
        text = { Text(stringResource(R.string.phoneAiClip_theSourceProjectCompletedEditable)) },
        confirmButton = { TextButton(onClick = { queue.remove(job.id); confirmRemove = null }) { Text(stringResource(R.string.phoneAiClip_remove)) } },
        dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text(stringResource(R.string.phoneAiClip_cancel)) } }) }
    confirmClone?.let { job ->
        var retryTarget by remember(job.id) { mutableDoubleStateOf(job.config.target) }
        var retryCount by remember(job.id) { mutableIntStateOf(job.config.count) }
        var retryPlan by remember(job.id) { mutableStateOf(AiPlan.fromJson(job.config.momentPlan)) }
        var updateSpeech by remember(job.id) { mutableStateOf(false) }
        val currentRanking = remember(job.id) { app.aiSettings.plan(AiTask.MOMENT) }
        AlertDialog(onDismissRequest = { confirmClone = null }, title = { Text("Retry analysis with settings") },
            text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Keep this source video and its saved transcript. Adjust the duration or ranking criteria and find moments again.", color = ConcatColors.fgMuted)
                ClipOptionChoices("Target duration", (listOf(10, 15, 20, 30, 45, 60, 90) + retryTarget.toInt()).distinct().sorted()
                    .map { it.toString() to "${it}s" }, retryTarget.toInt().toString()) { retryTarget = it.toDouble() }
                ClipOptionChoices("Maximum clips", (1..6).map { it.toString() to "Top $it" }, retryCount.toString()) { retryCount = it.toInt() }
                PlanPicker(stringResource(R.string.phoneAiClip_rankingProvider), currentRanking, retryPlan, true) {
                    retryPlan = it.copy(customPrompt = retryPlan.customPrompt, strategy = retryPlan.strategy)
                }
                MomentStrategyControls(retryPlan, true) { retryPlan = it }
                if (!retryPlan.strategy.acceptsTarget(retryTarget)) Text("Choose a target within the strategy bounds, or reset its duration limits.", color = ConcatColors.warn)
                OptionToggle("Use current speech provider settings (may transcribe again)", updateSpeech, true) { updateSpeech = it }
            } },
            confirmButton = { TextButton(enabled = retryPlan.strategy.acceptsTarget(retryTarget) && (!retryPlan.remote || retryPlan.routes.any { it.enabled }),
                onClick = { confirmClone = null; queue.retryWithSettings(job.id, retryTarget, retryCount, retryPlan, updateSpeech) }) {
                Text(stringResource(R.string.phoneAiClip_resumeRetry))
            } },
            dismissButton = { TextButton(onClick = { confirmClone = null }) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
    }
    (error ?: message ?: models.error)?.let { value -> AlertDialog(onDismissRequest = {
        error = null; queue.dismissMessage(); app.models.dismissError()
    }, text = { Text(value) }, confirmButton = { TextButton(onClick = {
        error = null; queue.dismissMessage(); app.models.dismissError()
    }) { Text(stringResource(R.string.phoneAiClip_ok)) } }) }
    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { if (setup) confirmDiscard = true else onBack() }) { Text(stringResource(if (running && !setup) R.string.phoneAiClip_minimizeQueue else R.string.phoneAiClip_back)) }
            Text(if (setup) stringResource(R.string.phoneAiClip_configureClips) else stringResource(R.string.phoneAiClip_aiClip), style = ConcatType.title, color = ConcatColors.fg)
        }
        if (setup) {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("Sources · " + inputs.size, style = ConcatType.heading)
                    inputs.forEach { input ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(input.name + if (input.value in overrides) " · Custom" else "", color = ConcatColors.fgMuted, modifier = Modifier.weight(1f))
                            TextButton(onClick = { overrideInput = input }) { Text("Customize") }
                        }
                    }
                    Text(stringResource(R.string.aiClipQueue_source_first_hour), color = ConcatColors.fgMuted)
                    ContentPresetControls(options, !loadingAssets) { options = it }
                    TextButton(onClick = { advancedSetup = !advancedSetup }) { Text(if (advancedSetup) "Hide advanced settings" else "Advanced settings") }
                    if (advancedSetup) {
                    PlanPicker(stringResource(R.string.phoneAiClip_speechProvider), defaultT, transcript, true) { transcript = it; if (it.remote && language !in listOf(null, "id", "en")) language = null }
                    PlanPicker(stringResource(R.string.phoneAiClip_rankingProvider), defaultM, moment, true) { moment = it.copy(customPrompt = moment.customPrompt, strategy = moment.strategy) }
                    MomentStrategyControls(moment, true) { moment = it }
                    if (!moment.strategy.acceptsTarget(target)) Text("Choose a duration within the strategy bounds.", color = ConcatColors.warn)
                    }
                    SpeechLanguagePicker(if (transcript.remote) CAPTION_LANGUAGES.take(3) else CAPTION_LANGUAGES, language) { language = it }
                    if (requireLocal) {
                        Text(stringResource(R.string.phoneAiClip_whisperSpeechModel), style = ConcatType.heading)
                        ClipOptionChoices(stringResource(R.string.phoneAiClip_chooseModel), compatible.map { it.id to (it.label + if (it.downloaded) " · Ready" else " · Download") }, model.orEmpty()) { model = it }
                        val recommended = compatible.firstOrNull { it.id == recommendedModel }
                        recommended?.let { suggestion ->
                            TextButton(onClick = { model = suggestion.id }) {
                                Text(stringResource(R.string.aiClipQueue_recommended_model, suggestion.label))
                            }
                        }
                        ModelPicker(compatible, model, models.downloads, { model = it.id }, app.models::download)
                        Text(stringResource(R.string.phoneAiClip_missingModelsAreDownloadedWith), color = ConcatColors.fgMuted)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(longVideoBase, { longVideoBase = it })
                            Text(stringResource(R.string.phoneAiClip_useBaseQ51Instead))
                        }
                    }
                    ClipOptionChoices(stringResource(R.string.phoneAiClip_workflow), listOf("review" to stringResource(R.string.phoneAiClip_manualReview), "auto" to stringResource(R.string.phoneAiClip_automaticExport)), if (automatic) "auto" else "review") {
                        automatic = it == "auto"
                    }
                    ClipOptionChoices(stringResource(R.string.phoneAiClip_targetDuration), listOf(15,30,45,60,90).map { it.toString() to "${it}s" }, target.toInt().toString()) { target = it.toDouble() }
                    ClipOptionChoices(stringResource(R.string.phoneAiClip_maximumClips), (1..6).toList().map { it.toString() to "Top $it" }, count.toString()) { count = it.toInt() }
                    TextButton(onClick = { productionSetup = !productionSetup }) { Text(if (productionSetup) "Hide production settings" else "Optional production settings") }
                    if (productionSetup) ClipRenderOptions(options, !loadingAssets, { options = it }, {
                        broll.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    }, { stock = true }, previewSource = inputs.firstOrNull { it.kind == ClipInputKind.GALLERY }?.value)
                    TextButton(onClick = { saveDefaults(); info = context.getString(R.string.aiClipQueue_defaults_saved) }) {
                        Text(stringResource(R.string.aiClipQueue_save_defaults))
                    }
                    if (loadingAssets) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            Button(modifier = Modifier.fillMaxWidth(), enabled = !loadingAssets && inputs.isNotEmpty() && options.layoutReady && overrides.values.all { it.render.layoutReady } &&
                (!requireLocal || compatible.any { it.id == model }) &&
                (!transcript.remote || (transcript.routes.any { it.enabled } && language in listOf(null, "id", "en"))) && (!moment.remote || moment.routes.any { it.enabled }) && moment.strategy.acceptsTarget(target),
                onClick = {
                    val config = ClipJobConfig(model.orEmpty(), language ?: "auto", target, count, automatic,
                        transcript.json().toString(), moment.json().toString(), options.copy(export = true), longVideoBase)
                    if (queue.submit(inputs, config, startImmediately = false, overrides = overrides)) {
                        saveDefaults(); setup = false; inputs = emptyList(); overrides = emptyMap(); options = defaultOptions(); startQueue()
                    }
                }) { Text("Add " + inputs.size + " to queue") }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { gallery.launch(arrayOf("video/*")) }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.phoneAiClip_addVideos)) }
                OutlinedButton(onClick = { showLink = true; permission = false }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.phoneAiClip_addLinks)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!resultTab && !historyTab, { resultTab = false; historyTab = false }, label = { Text("Queue · " + jobs.size) })
                FilterChip(resultTab, { resultTab = true; historyTab = false }, label = { Text(stringResource(R.string.phoneAiClip_results)) })
                FilterChip(historyTab, { historyTab = true; resultTab = false }, label = { Text("History") })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { if (running) queue.pauseAll() else startQueue() }) { Text(if (running) stringResource(R.string.phoneAiClip_pauseAll) else stringResource(R.string.phoneAiClip_start)) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { showGuide = true }) { Text(stringResource(R.string.aiClipQueue_guide)) }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton(onClick = { confirmClearCache = true }, enabled = !running && !archiveBusy) { Text(stringResource(R.string.phoneAiClip_clearReusableSpeechCache)) }
                TextButton(onClick = { confirmClean = true }, enabled = !running && !archiveBusy) { Text(stringResource(R.string.phoneAiClip_cleanUnusedStaging)) }
                TextButton(onClick = { restore.launch(arrayOf("application/zip", "application/octet-stream")) }, enabled = !running && !archiveBusy) { Text(stringResource(R.string.phoneAiClip_restoreProject)) }
            }
            if (archiveBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (historyTab) {
                AnalysisHistory(jobs, onOpen, Modifier.weight(1f))
            } else if (resultTab) {
                ClipResultsLibrary(jobs, onOpen, Modifier.weight(1f), if (!running && !archiveBusy) ::backupProject else null)
            } else LazyColumn(Modifier.weight(1f), state = queueListState, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (jobs.isEmpty()) item { Text(stringResource(R.string.phoneAiClip_addVideosOrAuthorizedLinks), color = ConcatColors.fgMuted) }
                items(jobs, key = { it.id }) { job ->
                    QueueJobCard(job, queue, onOpen, { confirmRemove = job }, { confirmClone = job },
                        if (!running && !archiveBusy && job.project.isNotBlank() && !queue.isLocked(job.project)) { { backupProject(job.project) } } else null,
                        focused = job.id == focusJob)
                }
            }
        }
    }
}

@Composable
private fun SourceOverrideDialog(input: ClipJobInput, existing: ClipSourceOverride?,
    baseTarget: Double, baseCount: Int, baseAuto: Boolean, baseMoment: AiPlan, baseOptions: BatchOptions,
    onSave: (ClipSourceOverride) -> Unit, onReset: () -> Unit, onClose: () -> Unit) {
    var target by remember(input.value) { mutableDoubleStateOf(existing?.target ?: baseTarget) }
    var count by remember(input.value) { mutableIntStateOf(existing?.count ?: baseCount) }
    var automatic by remember(input.value) { mutableStateOf(existing?.automatic ?: baseAuto) }
    var plan by remember(input.value) { mutableStateOf(existing?.let { runCatching { AiPlan.fromJson(it.momentPlan) }.getOrNull() } ?: baseMoment) }
    var render by remember(input.value) { mutableStateOf(existing?.let { baseOptions.applyTemplate(it.render) } ?: baseOptions) }
    AlertDialog(onDismissRequest = onClose, title = { Text(input.name) },
        text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Override just this source; speech settings and media assets follow the shared batch.", color = ConcatColors.fgMuted)
            ClipOptionChoices("Workflow", listOf("review" to "Review first", "auto" to "Automatic export"), if (automatic) "auto" else "review") { automatic = it == "auto" }
            ClipOptionChoices("Target duration", listOf(15,30,45,60,90).map { it.toString() to "${it}s" }, target.toInt().toString()) { target = it.toDouble() }
            ClipOptionChoices("Maximum clips", (1..6).map { it.toString() to "Top $it" }, count.toString()) { count = it.toInt() }
            MomentStrategyControls(plan, true) { plan = it }
            ClipTemplateControls(render, true) { render = it }
            NativeLayoutControls(render, true) { render = it }
            BackgroundAndAudioOptions(render, true) { render = it }
            if (!plan.strategy.acceptsTarget(target)) Text("Duration is outside the strategy bounds.", color = ConcatColors.warn)
            TextButton(onClick = onReset) { Text("Use shared batch settings") }
        } },
        confirmButton = { TextButton(enabled = render.layoutReady && plan.strategy.acceptsTarget(target) && (!plan.remote || plan.routes.any { it.enabled }),
            onClick = { onSave(ClipSourceOverride(target, count, automatic, plan.json().toString(), render.copy(broll = "", brollPaths = emptyList(), stockBroll = false))) }) { Text("Save source override") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueueJobCard(job: ClipQueueJob, queue: AiClipQueueManager, onOpen: (String, String?) -> Unit,
    onRemove: () -> Unit, onClone: () -> Unit, onBackup: (() -> Unit)? = null,
    focused: Boolean = false, showReviewActions: Boolean = true, readOnly: Boolean = false) {
    val clipboard = LocalClipboardManager.current
    var showDetails by rememberSaveable(job.id) { mutableStateOf(focused) }
    LaunchedEffect(focused) { if (focused) showDetails = true }
    var review by remember(job.project) { mutableStateOf<AutoClipState?>(null) }
    LaunchedEffect(job.status, showDetails) {
        if (showDetails && job.status !in activeClipStatuses) review = queue.review(job)
    }
    val sourceName = when (job.input.kind) {
        ClipInputKind.GALLERY -> "Gallery"
        ClipInputKind.LINK -> "Link"
        ClipInputKind.PROJECT -> "Project video"
    }
    Column(Modifier.fillMaxWidth().background(ConcatColors.raised, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(job.input.name, style = ConcatType.heading, color = ConcatColors.fg)
        Text(if (job.status == ClipJobStatus.STOPPING) stringResource(R.string.aiClipQueue_stopping) else job.stage,
            color = if (job.status == ClipJobStatus.FAILED) ConcatColors.warn else ConcatColors.accent)
        if (job.notice.isNotBlank()) Text(job.notice, color = ConcatColors.warn)
        Text(job.config.language.uppercase() + " · " + job.config.target.toInt() + "s · Top " + job.config.count +
            " · " + (job.config.render.resolution.takeIf { it > 0 }?.let { "${it}p" } ?: "Original") + " · " + (if (job.config.automatic) "Auto" else "Review"),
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
            val labels = listOf(
                stringResource(R.string.aiClipQueue_step_source), stringResource(R.string.aiClipQueue_step_model),
                stringResource(R.string.aiClipQueue_step_transcript), stringResource(R.string.aiClipQueue_step_moments),
                stringResource(R.string.aiClipQueue_step_export))
            ClipJobStep.entries.forEachIndexed { index, step ->
                val complete = step.ordinal < job.step.ordinal || job.status == ClipJobStatus.COMPLETE ||
                    (job.status == ClipJobStatus.REVIEW && step.ordinal <= job.step.ordinal)
                Text((if (complete) "✓ " else if (step == job.step && job.status in activeClipStatuses) "● " else "○ ") + labels[index],
                    color = if (complete || step == job.step) ConcatColors.fg else ConcatColors.fgMuted)
            }
            review?.let { result ->
                if (result.lines.isNotEmpty()) Text(stringResource(R.string.aiClipQueue_actual_speech, result.transcriptProvider), color = ConcatColors.fgMuted)
                if (result.candidates.isNotEmpty()) Text(stringResource(R.string.aiClipQueue_actual_ranking, result.momentProvider), color = ConcatColors.fgMuted)
            }
        }
        if (job.status in activeClipStatuses) LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
        if (job.error.isNotBlank()) {
            Text(job.error, color = ConcatColors.warn)
            TextButton(onClick = { clipboard.setText(AnnotatedString(job.error)) }) { Text(stringResource(R.string.phoneAiClip_copyError)) }
        }
        val reviewAvailable = job.status in setOf(ClipJobStatus.REVIEW, ClipJobStatus.COMPLETE) ||
            (job.project.isNotBlank() && (job.phase == ClipJobPhase.RENDER || job.step == ClipJobStep.EXPORT) &&
                job.status in setOf(ClipJobStatus.FAILED, ClipJobStatus.PAUSED, ClipJobStatus.CANCELLED))
        if (!readOnly && showReviewActions && reviewAvailable) {
            Button(onClick = { onOpen(job.project, job.reviewId.takeIf { it.isNotBlank() }?.let { "review:$it" } ?: "review") }, modifier = Modifier.fillMaxWidth()) { Text("Review moments") }
        }
        if (!readOnly) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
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
                ClipJobStatus.STOPPING -> Text(stringResource(R.string.aiClipQueue_stopping), color = ConcatColors.fgMuted)
                ClipJobStatus.PAUSED, ClipJobStatus.CANCELLED, ClipJobStatus.FAILED -> {
                    TextButton(onClick = { queue.retry(job.id) }) { Text(stringResource(R.string.phoneAiClip_resumeRetry)) }
                    if (job.phase == ClipJobPhase.ANALYSIS) TextButton(onClick = onClone) { Text(stringResource(R.string.phoneAiClip_retryWithSettings)) }
                }
                ClipJobStatus.REVIEW, ClipJobStatus.COMPLETE -> {
                    TextButton(onClick = { queue.exportSelected(job.id) }) { Text(stringResource(R.string.phoneAiClip_exportSelected)) }
                }
            }
            if (onBackup != null) TextButton(onClick = onBackup) { Text(stringResource(R.string.phoneAiClip_backupProject)) }
            if (job.status !in activeClipStatuses) TextButton(onClick = onRemove) { Text(stringResource(R.string.phoneAiClip_remove)) }
        }
    }
}

@Composable
private fun AnalysisHistory(jobs: List<ClipQueueJob>, onOpen: (String, String?) -> Unit, modifier: Modifier) {
    val app = LocalContext.current.applicationContext.concat
    var records by remember { mutableStateOf(emptyList<AutoClipState>()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(jobs.map { it.id to it.status }) {
        try {
            val paths = (jobs.filter { it.status !in activeClipStatuses }.map { it.project } +
                app.api.listProjects().map { it.path }).filter { it.isNotBlank() }.distinct()
            records = withContext(Dispatchers.IO) {
                val archived = File(app.filesDir, "auto-clip-analyses").listFiles().orEmpty()
                    .filter { it.extension == "properties" }.sortedByDescending { it.lastModified() }
                    .mapNotNull { file -> runCatching { AutoClipReviewStore.forAnalysis(app.filesDir, file.nameWithoutExtension).load() }
                        .onFailure { error = "Some saved reviews could not be read; their files are preserved." }.getOrNull() }
                val legacy = paths.filterNot { app.clipQueue.isLocked(it) }.mapNotNull { path ->
                    runCatching { AutoClipReviewStore.forProject(app.filesDir, path).load() }.getOrNull()
                }
                (archived + legacy).filter { it.source != null && it.originProject.isNotBlank() }.distinctBy { it.analysisId }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Could not load analysis history." }
    }
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        error?.let { item { Text(it, color = ConcatColors.warn) } }
        if (records.isEmpty()) item { Text("No saved analyses yet.", color = ConcatColors.fgMuted) }
        items(records, key = { it.analysisId }) { record ->
            Column(Modifier.fillMaxWidth().background(ConcatColors.raised, RoundedCornerShape(12.dp)).padding(12.dp)) {
                Text(record.assetFile()?.name.orEmpty(), style = ConcatType.heading, color = ConcatColors.fg)
                Text("${record.candidates.size} moments · ${record.outputs.size} projects", color = ConcatColors.fgMuted)
                if (record.archivedDrafts) Text(stringResource(R.string.phoneAiReview_priorDrafts), color = ConcatColors.fgMuted)
                if (record.assetFile()?.isFile != true) Text("Original media offline", color = ConcatColors.warn)
                val archived = File(app.filesDir, "auto-clip-analyses/${record.analysisId}.properties").isFile
                Button(enabled = !app.clipQueue.isLocked(record.originProject),
                    onClick = { onOpen(record.originProject, if (archived) "review:${record.analysisId}" else "review") },
                    modifier = Modifier.fillMaxWidth()) { Text("Review moments") }
            }
        }
    }
}

@Composable
private fun ClipResultsLibrary(jobs: List<ClipQueueJob>, onOpen: (String, String?) -> Unit, modifier: Modifier, onBackup: ((String) -> Unit)?) {
    val context = LocalContext.current
    val app = context.applicationContext.concat
    var outputs by remember { mutableStateOf(emptyList<MomentOutput>()) }
    var playing by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteExport by remember { mutableStateOf<MomentOutput?>(null) }
    var removed by remember { mutableStateOf(emptySet<String>()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(jobs.map { it.id to it.status }) {
        val paths = (jobs.filter { it.status !in activeClipStatuses }.map { it.project } + runCatching { app.api.listProjects().map { it.path } }.getOrDefault(emptyList()))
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
    val available = outputs.filter { it.published.isNotBlank() && it.published !in removed }
    playing?.let { uri ->
        val selected = available.firstOrNull { it.published == uri }
        if (selected != null) ClipResultPlayer(selected, available, { playing = it.published }, { playing = null })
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
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val published = output.published.takeIf { it.isNotBlank() && it !in removed }
                    val metadata by produceState(ResultVideoMetadata(), published) {
                        value = if (published == null) ResultVideoMetadata() else withContext(Dispatchers.IO) {
                            resultVideoMetadata(context, Uri.parse(published))
                        }
                    }
                    metadata.thumbnail?.let { bitmap ->
                        Image(bitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.size(width = 76.dp, height = 96.dp),
                            contentScale = ContentScale.Crop)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(File(output.project).name, style = ConcatType.heading, color = ConcatColors.fg)
                        Text("%.1f seconds".format(output.duration) + (metadata.bytes?.let { " · %.1f MB".format(it / 1e6) } ?: ""),
                            color = ConcatColors.fgMuted)
                    }
                }
                if (output.note.isNotBlank()) Text(output.note, color = ConcatColors.warn)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(enabled = File(output.project).isDirectory, onClick = { onOpen(output.project, null) }) { Text(stringResource(R.string.phoneAiClip_openProject)) }
                    if (onBackup != null && File(output.project).isDirectory) TextButton(onClick = { onBackup(output.project) }) { Text(stringResource(R.string.phoneAiClip_backupProject)) }
                    if (output.published.isNotBlank() && output.published !in removed) {
                        val uri = Uri.parse(output.published)
                        TextButton(onClick = { playing = output.published }) { Text(stringResource(R.string.phoneAiClip_play)) }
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

private data class ResultVideoMetadata(val thumbnail: Bitmap? = null, val bytes: Long? = null)

private fun resultVideoMetadata(context: Context, uri: Uri): ResultVideoMetadata {
    val bytes = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize.takeIf { size -> size >= 0 } }
            ?: context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0).takeIf { size -> size >= 0 } else null
            }
    }.getOrNull()
    val thumbnail = runCatching {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= 27)
                mmr.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 240)
            else mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { original ->
                val scaled = Bitmap.createScaledBitmap(original, 160, 240, true)
                if (scaled !== original) original.recycle()
                scaled
            }
        } finally { mmr.release() }
    }.getOrNull()
    return ResultVideoMetadata(thumbnail, bytes)
}

/** Published MP4 playback is separate from the editable project. Never closes/reopens it. */
@Composable
private fun ClipResultPlayer(output: MomentOutput, available: List<MomentOutput>, select: (MomentOutput) -> Unit, close: () -> Unit) {
    var player by remember { mutableStateOf<VideoView?>(null) }
    var problem by remember(output.published) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) runCatching { player?.pause() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth().padding(16.dp).background(ConcatColors.page, RoundedCornerShape(14.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(File(output.project).name, modifier = Modifier.weight(1f), color = ConcatColors.fg, style = ConcatType.heading)
                TextButton(onClick = close) { Text(stringResource(R.string.phoneAiClip_cancel)) }
            }
            key(output.published) {
                AndroidView(
                    factory = { context -> VideoView(context).apply {
                        player = this
                        val anchor = this
                        setMediaController(MediaController(context).apply { setAnchorView(anchor) })
                        setOnPreparedListener { media ->
                            media.isLooping = true
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) start()
                        }
                        setOnErrorListener { _, _, _ -> problem = true; true }
                        setVideoURI(Uri.parse(output.published))
                    } },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 400.dp).aspectRatio(9f / 16f),
                    onReset = null,
                    onRelease = { view -> runCatching { view.stopPlayback() }; if (player === view) player = null },
                    update = {}
                )
            }
            if (problem) Text(stringResource(R.string.aiClipQueue_playback_failed), color = ConcatColors.warn)
            Text(stringResource(R.string.aiClipQueue_loop_playback), color = ConcatColors.fgMuted)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                available.forEachIndexed { index, item ->
                    FilterChip(item.published == output.published, { select(item) }, label = {
                        Text(stringResource(R.string.aiClipQueue_clip_number, index + 1))
                    })
                }
            }
        }
    }
}


/** Deep-link over an open editor without closing or changing its current project.
 * Actions that need exclusive project access are available after a safe close. */
@Composable
internal fun AiClipJobNotificationDialog(jobId: String, onQueueAfterClose: () -> Unit, onDismiss: () -> Unit) {
    val queue = LocalContext.current.applicationContext.concat.clipQueue
    val jobs by queue.jobs.collectAsStateWithLifecycle()
    val job = jobs.firstOrNull { it.id == jobId }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (job == null) stringResource(R.string.phoneAiClip_aiClip) else job.input.name) },
        text = {
            if (job == null) Text(stringResource(R.string.aiClipQueue_job_not_found))
            else Column(Modifier.verticalScroll(rememberScrollState())) {
                QueueJobCard(job, queue, onOpen = { _, _ -> }, onRemove = {}, onClone = {},
                    focused = true, showReviewActions = false, readOnly = true)
                Text(stringResource(R.string.aiClipQueue_pending_navigation), color = ConcatColors.fgMuted)
            }
        },
        confirmButton = { TextButton(onClick = onQueueAfterClose, enabled = job != null) {
            Text(stringResource(R.string.aiClipQueue_open_after_close))
        } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
}
