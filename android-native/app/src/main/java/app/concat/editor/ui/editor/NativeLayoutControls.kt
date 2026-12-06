// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.api.TemplateCard
import app.concat.editor.concat
import app.concat.editor.media.DirectMediaDownload
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Copy private document-picker media once. It survives UI dismissal, job
 * restart, and permission expiry, and is covered by the queue's asset cleanup. */
internal suspend fun copyLayoutAsset(context: Context, uri: Uri, kind: String): String = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val mime = resolver.getType(uri).orEmpty()
    val display = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }.orEmpty()
    val extension = display.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,10}")) }
        ?: android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        ?: when (kind) { "image" -> "png"; "audio" -> "m4a"; else -> "mp4" }
    val label = display.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}_ -]"), "_").take(60)
    val dir = File(context.filesDir, "ai-clip-assets").apply { mkdirs() }
    val file = File(dir, (label.ifBlank { kind }) + "-" + UUID.randomUUID() + "." + extension)
    var retained = false
    try {
        val input = resolver.openInputStream(uri) ?: error("Could not open selected file.")
        input.use { stream -> file.outputStream().buffered().use { output ->
            DirectMediaDownload.copyBounded(stream, output, -1L, DirectMediaDownload.MAX_BYTES) { _, _ -> }
        } }
        val info = context.applicationContext.concat.api.request(JSONObject().put("method", "media.probe").put("path", file.absolutePath)) as JSONObject
        require(info.optString("kind") == kind) { "Choose a valid $kind file." }
        retained = true
        file.absolutePath
    } finally { if (!retained) file.delete() }
}

@Composable
internal fun NativeLayoutControls(options: BatchOptions, enabled: Boolean, change: (BatchOptions) -> Unit) {
    val context = LocalContext.current
    var show by remember { mutableStateOf(false) }
    Text("Native layout", style = ConcatType.heading, color = ConcatColors.fg)
    Text(when {
        options.nativeTemplate != null -> options.nativeTemplate.name + " · " + options.nativeTemplate.slots.size + " slots"
        options.podcast != null -> "Podcast · two synchronized cameras"
        else -> "Standard AI clip recipe"
    }, color = ConcatColors.fgMuted)
    if (!options.layoutReady) Text("Fill missing media slots before starting a job.", color = ConcatColors.warn)
    OutlinedButton(onClick = { show = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("Native templates / two-camera layout") }
    if (!show) return

    val scope = rememberCoroutineScope()
    val api = context.applicationContext.concat.api
    var mode by remember { mutableStateOf(if (options.nativeTemplate != null) "native" else if (options.podcast != null) "podcast" else "standard") }
    var plan by remember { mutableStateOf(options.nativeTemplate) }
    var podcast by remember { mutableStateOf(options.podcast ?: PodcastSplit()) }
    var cards by remember { mutableStateOf(emptyList<TemplateCard>()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var badOffsets by remember { mutableStateOf(emptySet<String>()) }
    var pickTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = pickTarget
        pickTarget = null
        if (uri != null && selected != null) scope.launch {
            loading = true; error = null
            try {
                val path = copyLayoutAsset(context, uri, selected.second)
                if (selected.first == "podcast") podcast = podcast.copy(cameraPath = path)
                else plan = plan?.let { current -> current.copy(slots = current.slots.map {
                    if (it.id == selected.first) it.copy(asset = path) else it
                }) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Could not import slot media." }
            finally { loading = false }
        }
    }
    fun pick(id: String, kind: String) {
        pickTarget = id to kind
        picker.launch(arrayOf("$kind/*"))
    }
    fun updateSlot(id: String, transform: (NativeSlotBinding) -> NativeSlotBinding) {
        plan = plan?.let { current -> current.copy(slots = current.slots.map { if (it.id == id) transform(it) else it }) }
    }
    LaunchedEffect(Unit) {
        try { cards = api.templates().filter { it.slots.size in 1..20 && it.slots.any { slot -> slot.kind == "video" } } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "Could not read native templates." }
    }
    AlertDialog(onDismissRequest = { if (!loading) show = false }, title = { Text("Editable native layout") },
        text = { Column(Modifier.heightIn(max = 465.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            ClipOptionChoices("Layout", listOf("standard" to "AI recipe", "podcast" to "Two cameras", "native" to "Native template"), mode, !loading) {
                mode = it; badOffsets = emptySet(); error = null
            }
            when (mode) {
                "podcast" -> {
                    Text("Portrait split: main video above, synchronized camera below. The main video's speech is kept; camera 2 is muted.", color = ConcatColors.fg)
                    Text(podcast.cameraPath.takeIf { it.isNotBlank() }?.let { File(it).name } ?: "Camera 2 not selected", color = ConcatColors.fgMuted)
                    OutlinedButton(enabled = !loading, onClick = { pick("podcast", "video") }) { Text("Choose camera 2") }
                    CameraOffsetField("podcast", podcast.offset, !loading, { value -> podcast = podcast.copy(offset = value) }) { valid ->
                        badOffsets = if (valid) badOffsets - "podcast" else badOffsets + "podcast"
                    }
                }
                "native" -> {
                    Text("Create or save a project as a native template from Projects first. Fixed template timing is preserved: it uses a compatible prefix of the selected moment. Choose a longer trim if needed. Existing template decorations stay intact.", color = ConcatColors.fgMuted)
                    if (cards.isEmpty() && plan == null) Text("No native template with video slots found.", color = ConcatColors.warn)
                    cards.forEach { card ->
                        OutlinedButton(onClick = { scope.launch {
                            loading = true; error = null; badOffsets = emptySet()
                            try {
                                val first = card.slots.first { it.kind == "video" }.mediaId
                                val digest = nativeTemplateDigest(card.path)
                                val retained = plan?.takeIf { it.digest == digest }?.slots.orEmpty()
                                plan = NativeTemplatePlan(card.path, card.name, digest, card.slots.map { slot ->
                                    retained.firstOrNull { it.id == slot.mediaId } ?: NativeSlotBinding(slot.mediaId, slot.name, slot.kind,
                                        slot.seconds, if (slot.mediaId == first) "primary" else "asset")
                                })
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { error = e.message ?: "Template could not be read." }
                            finally { loading = false }
                        } }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                            Text(card.name + " · " + card.slots.size + " slots")
                        }
                    }
                    plan?.let { selected ->
                        Text(selected.name, style = ConcatType.heading, color = ConcatColors.fg)
                        val posterPath = cards.firstOrNull { it.path == selected.path }?.poster
                        val poster = remember(posterPath) { posterPath?.let { android.graphics.BitmapFactory.decodeFile(it) } }
                        if (poster != null) {
                            Image(poster.asImageBitmap(), "Native template layout poster", Modifier.fillMaxWidth().height(140.dp), contentScale = ContentScale.Fit)
                            Text("Layout poster, not the generated source frame.", color = ConcatColors.fgMuted)
                        }
                        selected.slots.forEach { slot -> key(slot.id) {
                            Text("${slot.name.ifBlank { slot.kind }} · ${slot.kind} · ${"%.1f".format(slot.seconds)}s", color = ConcatColors.fg)
                            if (slot.role == "primary") Text("Primary moment / speech source", color = ConcatColors.fgMuted)
                            else if (slot.kind == "video") {
                                ClipOptionChoices("Binding", listOf("primary" to "Make primary", "moment" to "Same moment", "camera" to "Synced angle", "asset" to "Asset"), slot.role, !loading) { role ->
                                    if (role == "primary") plan = selected.copy(slots = selected.slots.map {
                                        when { it.id == slot.id -> it.copy(role = "primary", asset = "", offset = 0.0)
                                            it.role == "primary" -> it.copy(role = "moment", asset = "", offset = 0.0)
                                            else -> it }
                                    }) else updateSlot(slot.id) { it.copy(role = role, asset = "", offset = 0.0) }
                                    badOffsets = badOffsets - slot.id
                                }
                            }
                            if (slot.role == "asset" || slot.role == "camera") {
                                Text(slot.asset.takeIf { it.isNotBlank() }?.let { File(it).name } ?: "No media selected", color = ConcatColors.fgMuted)
                                OutlinedButton(onClick = { pick(slot.id, slot.kind) }, enabled = !loading) { Text("Choose ${slot.kind}") }
                            }
                            if (slot.role == "camera") CameraOffsetField(slot.id, slot.offset, !loading,
                                { value -> updateSlot(slot.id) { it.copy(offset = value) } }) { valid ->
                                badOffsets = if (valid) badOffsets - slot.id else badOffsets + slot.id
                            }
                        } }
                    }
                }
                else -> Text("Use the existing AI render controls and native editor.", color = ConcatColors.fgMuted)
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = ConcatColors.warn) }
        } },
        confirmButton = { TextButton(enabled = !loading && badOffsets.isEmpty() && (mode != "native" || plan?.ready == true) && (mode != "podcast" || podcast.ready),
            onClick = {
                val next = when (mode) {
                    "native" -> options.copy(nativeTemplate = plan, podcast = null, autoBroll = false, stockBroll = false)
                    "podcast" -> options.copy(nativeTemplate = null, podcast = podcast, aspect = "portrait", reframe = "fit", zoom = false, hookZoom = false)
                    else -> options.copy(nativeTemplate = null, podcast = null)
                }
                change(next); show = false
            }) { Text("Apply layout") } },
        dismissButton = { TextButton(enabled = !loading, onClick = { show = false }) { Text("Cancel") } })
}

@Composable
private fun CameraOffsetField(id: String, offset: Double, enabled: Boolean, change: (Double) -> Unit, valid: (Boolean) -> Unit) {
    var value by remember(id) { mutableStateOf(offset.toString()) }
    val number = value.toDoubleOrNull()?.takeIf { it.isFinite() && it in -86400.0..86400.0 }
    OutlinedTextField(value, { input ->
        value = input.take(16)
        val next = value.toDoubleOrNull()?.takeIf { it.isFinite() && it in -86400.0..86400.0 }
        valid(next != null)
        next?.let(change)
    }, label = { Text("Camera offset (seconds)") }, enabled = enabled, singleLine = true, isError = number == null,
        modifier = Modifier.fillMaxWidth())
    Text("Camera time = primary source time + offset. Use a positive value if the second recording starts earlier.", color = ConcatColors.fgMuted)
}
