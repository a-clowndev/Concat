// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.concat.editor.ai.providers.AiPlan
import app.concat.editor.api.CaptionStyleCard
import app.concat.editor.concat
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType

internal fun defaultClipOptions() = BatchOptions(true, true, "concat.highlight", "bottom",
    true, "", false, aspect = "portrait", resolution = 1080, quality = "Recommended")

@Composable
internal fun PlanPicker(label: String, default: AiPlan, selected: AiPlan, enabled: Boolean, onSelect: (AiPlan) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(label, style = ConcatType.heading)
    Box {
        OutlinedButton(enabled = enabled, onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(if (!selected.remote) "Local (offline)" else selected.routes.filter { it.enabled }.joinToString { it.label }.ifBlank { "No active provider" })
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Settings default") }, onClick = { open = false; onSelect(default) })
            DropdownMenuItem(text = { Text("Local (offline)") }, onClick = { open = false; onSelect(AiPlan()) })
            if (default.remote) default.routes.filter { it.enabled }.forEach { route ->
                DropdownMenuItem(text = { Text(route.label + " · " + route.model) }, onClick = {
                    open = false; onSelect(default.copy(routes = listOf(route)))
                })
            }
        }
    }
    if (selected.remote) Text("Uses your configured provider. Source audio or transcript is sent off-device; provider charges/quotas may apply.",
        color = ConcatColors.fgMuted, style = ConcatType.label)
}

@Composable
internal fun ClipOptionChoices(label: String, values: List<Pair<String, String>>, selected: String, enabled: Boolean = true, change: (String) -> Unit) {
    Text(label, style = ConcatType.heading)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.forEach { (value, title) -> FilterChip(selected == value, { change(value) }, label = { Text(title) }, enabled = enabled) }
    }
}

@Composable
private fun OptionToggle(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change, enabled = enabled)
        Text(label, color = ConcatColors.fg)
    }
}

@Composable
internal fun ClipRenderOptions(options: BatchOptions, enabled: Boolean, change: (BatchOptions) -> Unit, onGallery: () -> Unit, onStock: () -> Unit) {
    val app = LocalContext.current.applicationContext.concat
    val locale = LocalContext.current.resources.configuration.locales[0].language
    var styles by remember { mutableStateOf(emptyList<CaptionStyleCard>()) }
    LaunchedEffect(locale) { styles = runCatching { app.api.captionStyles(locale) }.getOrDefault(emptyList()) }
    ClipOptionChoices("Canvas", listOf("portrait" to "9:16", "landscape" to "16:9", "square" to "1:1", "source" to "Original"), options.aspect, enabled) { change(options.copy(aspect = it)) }
    ClipOptionChoices("Reframe", listOf("fit" to "Full frame", "cover" to "Center fill", "face" to "Follow face"), options.reframe, enabled) { change(options.copy(reframe = it)) }
    OptionToggle("Transcript captions", options.captions, enabled) { change(options.copy(captions = it)) }
    if (options.captions) {
        if (styles.isNotEmpty() && enabled) CaptionStyleCards(styles, options.style) { change(options.copy(style = it)) }
        else ClipOptionChoices("Caption style", listOf("classic", "highlight", "karaoke", "pop", "flash", "box", "subtle").map { "concat." + it to it },
            options.style, enabled) { change(options.copy(style = it)) }
        ClipOptionChoices("Position", listOf("bottom", "middle", "top").map { it to it }, options.placement, enabled) { change(options.copy(placement = it)) }
        ClipOptionChoices("Words on screen", CAPTION_LAYOUTS.map { it.first to stringResource(it.second) }, options.captionLayout, enabled) { change(options.copy(captionLayout = it)) }
        OptionToggle("Highlight spoken keywords", options.keywordHighlight, enabled) { change(options.copy(keywordHighlight = it)) }
    }
    OptionToggle("Opening title", options.title, enabled) { change(options.copy(title = it)) }
    OptionToggle("Timed emoji cues", options.autoEmoji, enabled) { change(options.copy(autoEmoji = it)) }
    OptionToggle("Hook zoom", options.hookZoom, enabled) { change(options.copy(hookZoom = it)) }
    OptionToggle("Gentle zoom", options.zoom, enabled) { change(options.copy(zoom = it)) }
    OptionToggle("Animated progress bar", options.progress, enabled) { change(options.copy(progress = it)) }
    OptionToggle("Intro / outro fade", options.fade, enabled) { change(options.copy(fade = it)) }
    OutlinedTextField(options.watermark, { change(options.copy(watermark = it.take(60))) }, label = { Text("Watermark") }, enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(options.emoji, { change(options.copy(emoji = it.take(20))) }, label = { Text("Custom emoji / text") }, enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth())
    Text("B-roll · " + options.assets.size + "/10", style = ConcatType.heading)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onGallery, enabled = enabled && options.assets.size < 10) { Text("Gallery") }
        OutlinedButton(onClick = onStock, enabled = enabled && options.assets.size < 10) { Text("Pixabay") }
    }
    options.assets.forEach { path ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(java.io.File(path).name, modifier = Modifier.weight(1f), color = ConcatColors.fgMuted)
            TextButton(enabled = enabled, onClick = { change(options.copy(broll = "", brollPaths = options.assets - path)) }) { Text("Remove") }
        }
    }
    OptionToggle("Automatic spoken-keyword / interval placements", options.autoBroll, enabled) { change(options.copy(autoBroll = it)) }
    OptionToggle("B-roll sweep transition", options.brollTransition, enabled) { change(options.copy(brollTransition = it)) }
    ClipOptionChoices("MP4 resolution", listOf(480, 720, 1080, 1440, 2160).map { it.toString() to "${it}p" }, options.resolution.toString(), enabled) { change(options.copy(resolution = it.toInt())) }
    ClipOptionChoices("Frame rate", listOf(0, 24, 25, 30, 50, 60).map { it.toString() to if (it == 0) "Original" else "${it} fps" }, options.fps.toString(), enabled) { change(options.copy(fps = it.toInt())) }
    ClipOptionChoices("Quality", listOf("Smaller", "Recommended", "Higher").map { it to it }, options.quality, enabled) { change(options.copy(quality = it)) }
}

@Composable
internal fun MomentCorrectionDialog(moment: MomentCandidate, actual: MomentCandidate, lines: List<SpeechLine>, saved: MomentDraft?, position: Double,
    onSeek: (Double) -> Unit, onPlay: () -> Unit, onClose: () -> Unit, onSave: (MomentDraft) -> Unit) {
    var title by remember(moment.id) { mutableStateOf(saved?.title ?: moment.title) }
    var corrections by remember(moment.id) { mutableStateOf(saved?.corrections.orEmpty()) }
    val draft = MomentDraft(title, corrections)
    val items = remember(lines, actual, draft) { captionEditItems(lines, actual.start, actual.end, draft) }
    var picked by remember { mutableStateOf<CaptionEditKey?>(null) }
    var text by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onClose, title = { Text("Edit moment") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title, { title = it.take(100) }, label = { Text("Opening title") }, modifier = Modifier.fillMaxWidth())
            TextButton(onClick = onPlay) { Text("Loop moment") }
            Text("Tap a word or segment to correct it. Blank removes it. Original timestamps stay intact.", color = ConcatColors.fgMuted)
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 210.dp)) {
                items(items.size) { i ->
                    val item = items[i]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { picked = item.key; text = item.text.take(200); onSeek(item.start) }, modifier = Modifier.weight(1f)) {
                            Text("%.2fs · %s".format(item.start, item.text.ifBlank { "[removed]" }),
                                color = if (position >= item.start && position < item.end) ConcatColors.accent else ConcatColors.fg)
                        }
                        if (item.key in corrections) TextButton(onClick = { corrections = corrections - item.key; picked = null }) { Text("Reset") }
                    }
                }
            }
            if (picked != null) {
                OutlinedTextField(text, { text = it.take(200) }, label = { Text("Correct text") }, modifier = Modifier.fillMaxWidth())
                Row {
                    TextButton(onClick = { picked?.let { corrections = corrections + (it to text) }; picked = null }) { Text("Apply") }
                    TextButton(onClick = { picked?.let { corrections = corrections + (it to "") }; picked = null }) { Text("Remove word") }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { onSave(MomentDraft(title, picked?.let { corrections + (it to text) } ?: corrections)) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}
