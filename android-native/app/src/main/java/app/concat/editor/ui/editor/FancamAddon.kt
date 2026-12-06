// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.ai.*
import app.concat.editor.api.*
import app.concat.editor.concat
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.*
import java.io.File

private fun canTrack(clip: Clip) = clip.kind == ClipKind.Video && clip.speed == 1.0 &&
    clip.duration in 0.5..600.0 && clip.rotation == 0.0 && !clip.flipH &&
    clip.crop == null && clip.masks.isEmpty()

@Composable
internal fun FancamAddon(editor: EditorViewModel, view: ProjectView, clip: Clip, position: Double, close: () -> Unit) {
    val api = LocalContext.current.applicationContext.concat.api
    val scope = rememberCoroutineScope()
    val media = view.mediaOf(clip)
    val file = media?.let { File(it.path).let { f -> if (f.isAbsolute) f else File(editor.path, it.path) } }
    val eligible = canTrack(clip) && file?.isFile == true
    val end = clip.sourceStart + clip.duration
    var time by remember(clip.id) { mutableDoubleStateOf(
        (clip.sourceStart + (position - clip.start).coerceIn(0.0, clip.duration)).coerceAtMost(end - 0.001)) }
    var frame by remember { mutableStateOf<FancamPickerFrame?>(null) }
    var faceIndex by remember { mutableIntStateOf(-1) }
    var zoom by remember { mutableDoubleStateOf(1.25) }
    var progress by remember { mutableFloatStateOf(0f) }
    var error by remember { mutableStateOf<String?>(null) }
    var phase by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    val busy = phase != null || applying
    DisposableEffect(frame) {
        val bitmap = frame?.bitmap
        onDispose { bitmap?.recycle() }
    }

    fun detect(auto: Boolean = false) {
        if (!eligible || file == null || busy) return
        frame = null
        faceIndex = -1
        error = null
        phase = "Detecting faces"
        val at = time
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val positions = if (auto) (listOf(at) + listOf(0.2, 0.5, 0.8).map {
                        (clip.sourceStart + clip.duration * it).coerceAtMost(end - 0.001)
                    }).distinct() else listOf(at)
                    var picked: Pair<Double, FancamPickerFrame>? = null
                    for (position in positions) {
                        currentCoroutineContext().ensureActive()
                        val sample = pilihFrameFancam(file.absolutePath, position)
                        picked = position to sample
                        if (sample.faces.isNotEmpty() || position == positions.last()) break
                        sample.bitmap.recycle()
                        picked = null
                    }
                    checkNotNull(picked)
                }
                time = result.first
                frame = result.second
                if (auto) faceIndex = primaryFaceIndex(result.second.faces)
                if (frame?.faces.isNullOrEmpty()) error = "No face detected. Choose another frame."
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Face detection failed." }
            finally { phase = null }
        }
    }

    fun applyTracking() {
        val chosen = frame?.faces?.getOrNull(faceIndex) ?: return
        if (!eligible || file == null || busy) return
        val config = FancamConfig(time, chosen, zoom)
        error = null
        progress = 0f
        phase = "Tracking face"
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val owner = currentCoroutineContext()
                    lacakFancam(file.absolutePath, clip.sourceStart, end, config) {
                        owner.ensureActive()
                        progress = it / 100f
                    }
                }
                applying = true
                editor.edit("Fancam") {
                    try {
                        val current = api.get(editor.path)
                        val target = current.clip(clip.id) ?: error("Clip no longer exists.")
                        check(current.timelineId == view.timelineId && current.width == view.width &&
                            current.height == view.height && target.mediaId == clip.mediaId &&
                            target.sourceStart == clip.sourceStart && target.duration == clip.duration &&
                            target.keys == clip.keys && target.scale == clip.scale &&
                            target.offsetX == clip.offsetX && target.offsetY == clip.offsetY &&
                            canTrack(target) && current.mediaOf(target)?.path == media?.path) {
                            "Clip or canvas changed. Track again."
                        }
                        val keys = planFancamTransformKeys(target.sourceStart, end, result.width, result.height,
                            current.width, current.height, config.zoom, result.path::at)
                        val commands = target.keys.filterKeys { it in setOf("scale", "offsetX", "offsetY") }
                            .flatMap { (property, times) -> times.map { Commands.clearClipKey(target.id, property, it) } }
                            .toMutableList()
                        val first = keys.first()
                        commands += Commands.setClipTransform(target.id, first.scale, first.offsetX, first.offsetY, target.rotation)
                        for (k in keys) {
                            commands += Commands.setClipKey(target.id, "scale", k.at, k.scale)
                            commands += Commands.setClipKey(target.id, "offsetX", k.at, k.offsetX)
                            commands += Commands.setClipKey(target.id, "offsetY", k.at, k.offsetY)
                        }
                        api.apply(editor.path, Commands.batch(commands)).also {
                            api.save(editor.path)
                            close()
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.message ?: "Could not apply tracking."; throw e }
                    finally { applying = false }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Tracking failed." }
            finally { phase = null }
        }
    }

    ToolPanel("Fancam", onClose = { if (!applying) { job?.cancel(); close() } }, scroll = false) {
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!eligible) Text("Select a local 1× video, 0.5–600 seconds, without rotation, flip, crop or mask.")
            else {
                Text("Choose a frame and face")
                Slider(value = time.toFloat(), onValueChange = {
                    time = it.toDouble(); frame = null; faceIndex = -1
                }, valueRange = clip.sourceStart.toFloat()..(end - 0.001).toFloat(), enabled = !busy)
                Text("%.2f s".format(time))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { detect() }, enabled = !busy) { Text("Detect faces") }
                    OutlinedButton(onClick = { detect(auto = true) }, enabled = !busy) { Text("Auto reframe") }
                }
                Text("Auto reframe suggests the largest centered face. Review the subject before applying.", color = ConcatColors.fgMuted)
                frame?.let { sample ->
                    BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(sample.bitmap.width.toFloat() / sample.bitmap.height)) {
                        Image(sample.bitmap.asImageBitmap(), "Choose face", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                        sample.faces.forEachIndexed { index, face ->
                            Box(Modifier.offset(maxWidth * face.x.toFloat(), maxHeight * face.y.toFloat())
                                .size(maxWidth * face.width.toFloat(), maxHeight * face.height.toFloat())
                                .border(2.dp, if (faceIndex == index) ConcatColors.accent else Color.White)
                                .clickable(enabled = !busy) { faceIndex = index })
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        sample.faces.take(4).forEachIndexed { index, _ ->
                            FilterChip(selected = faceIndex == index, onClick = { faceIndex = index },
                                label = { Text("Face ${index + 1}") }, enabled = !busy)
                        }
                    }
                }
                Text("Zoom: ${"%.2f".format(zoom)}×")
                Slider(value = zoom.toFloat(), onValueChange = { zoom = it.toDouble() },
                    valueRange = 1f..2f, enabled = !busy)
                Button(onClick = { confirm = true }, enabled = faceIndex >= 0 && !busy,
                    modifier = Modifier.fillMaxWidth()) { Text("Apply tracking") }
            }
            phase?.let { Text(it); LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth()) }
            if (phase != null) TextButton(onClick = { job?.cancel() }) { Text("Cancel") }
            if (applying) Text("Applying keyframes")
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("Replace transform keyframes?") },
        text = { Text("Tracking replaces scale and position keys of the selected clip. Undo is available.") },
        confirmButton = { TextButton(onClick = { confirm = false; applyTracking() }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}
