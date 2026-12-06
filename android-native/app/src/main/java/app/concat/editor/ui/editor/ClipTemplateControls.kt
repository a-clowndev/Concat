// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.concat
import app.concat.editor.media.sourceVideoFormat
import java.io.File
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.io.StringWriter
import java.util.Properties

private data class SavedClipTemplate(val name: String, val version: Int, val options: BatchOptions)

@Composable
internal fun ClipTemplateControls(options: BatchOptions, enabled: Boolean, change: (BatchOptions) -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("ai-render-templates", android.content.Context.MODE_PRIVATE) }
    var open by remember { mutableStateOf(false) }
    var saved by remember(prefs) { mutableStateOf(runCatching {
        val array = JSONArray(prefs.getString("recipes", "[]") ?: "[]")
        List(minOf(array.length(), 30)) { i ->
            val item = array.getJSONObject(i)
            SavedClipTemplate(item.getString("name"), item.getInt("version"),
                readBatchOptions(Properties().apply { load(StringReader(item.getString("options"))) }, "recipe").forTemplate())
        }
    }.getOrDefault(emptyList())) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("Editing templates / save current") }
    if (!open) return
    var name by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<SavedClipTemplate?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val builtIns = listOf(
        SavedClipTemplate("Podcast · two synchronized cameras", 1, defaultClipOptions().copy(captions = true, title = true, podcast = PodcastSplit(), aspect = "portrait", reframe = "fit", zoom = false, hookZoom = false)),
        SavedClipTemplate("Podcast · active speaker", 1, defaultClipOptions().copy(aspect = "portrait", captions = true, title = true, reframe = "dominant", captionLayout = "short", hookZoom = true)),
        SavedClipTemplate("Gaming · full frame + blur", 1, defaultClipOptions().copy(aspect = "portrait", reframe = "fit", background = "blur", captions = false, title = false)),
        SavedClipTemplate("Fancam · follow face", 1, defaultClipOptions().copy(aspect = "portrait", reframe = "face", captions = false, title = false, progress = false, hookZoom = false)),
        SavedClipTemplate("Education · readable", 1, defaultClipOptions().copy(aspect = "portrait", captions = true, title = true, style = "concat.editorial", captionLayout = "twoLines", background = "color"))
    )
    AlertDialog(onDismissRequest = { open = false }, title = { Text("Reusable AI render templates") },
        text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Save current canvas, crop, captions, hook, audio and export recipe. B-roll files and network consent stay with the current job.", color = ConcatColors.fgMuted)
            (builtIns + saved).forEach { item ->
                OutlinedButton(onClick = { pending = item }, modifier = Modifier.fillMaxWidth()) {
                    Text("${item.name} · v${item.version}")
                }
            }
            OutlinedTextField(name, { name = it.take(60) }, label = { Text("Name for current settings") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            TextButton(enabled = name.isNotBlank(), onClick = {
                val label = name.trim()
                val version = (saved.firstOrNull { it.name.equals(label, true) }?.version ?: 0) + 1
                val entry = SavedClipTemplate(label, version, options.forTemplate())
                val next = (saved.filterNot { it.name.equals(label, true) } + entry).takeLast(30)
                val array = JSONArray().apply { next.forEach { recipe ->
                    val encoded = StringWriter().apply {
                        Properties().apply { recipe.options.write(this, "recipe") }.store(this@apply, null)
                    }.toString()
                    put(JSONObject().put("name", recipe.name).put("version", recipe.version).put("options", encoded))
                } }
                if (prefs.edit().putString("recipes", array.toString()).commit()) {
                    saved = next; name = ""; error = null
                } else error = "Could not save recipe."
            }) { Text("Save new version of current settings") }
            error?.let { Text(it, color = ConcatColors.warn) }
            pending?.let { Text("Apply ${it.name}? This replaces render settings, not source media, B-roll files, or current consent.", color = ConcatColors.fg) }
        } },
        confirmButton = { TextButton(onClick = { pending?.let { change(options.applyTemplate(it.options)) }; open = false }) { Text(if (pending == null) "Done" else "Apply template") } },
        dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } })
}

@Composable
internal fun BackgroundAndAudioOptions(options: BatchOptions, enabled: Boolean, change: (BatchOptions) -> Unit) {
    ClipOptionChoices("Canvas background", listOf("none" to "Original / black", "blur" to "Blurred source", "color" to "Solid color"),
        options.background, enabled) { change(options.copy(background = it)) }
    if (options.background == "color") {
        ClipOptionChoices("Background color", listOf("#101114" to "Charcoal", "#FFFFFF" to "White", "#102438" to "Navy", "#322047" to "Violet"),
            options.backgroundColor, enabled) { change(options.copy(backgroundColor = it)) }
        var hex by remember(options.backgroundColor) { mutableStateOf(options.backgroundColor) }
        OutlinedTextField(hex, { value ->
            hex = value.take(7)
            if (hex.matches(Regex("#[0-9A-Fa-f]{6}"))) change(options.copy(backgroundColor = hex))
        }, enabled = enabled, label = { Text("Custom hex color") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    }
    Text("Source volume: ${options.sourceVolume}%", style = ConcatType.label)
    Slider(options.sourceVolume.toFloat(), { change(options.copy(sourceVolume = it.toInt())) }, valueRange = 0f..100f, enabled = enabled)
}

/** The same source/output frame grid used by separateOutputs, not the preview timeline FPS. */
@Composable
internal fun rememberOutputFps(file: File?, requested: Int): Double? {
    val api = LocalContext.current.applicationContext.concat.api
    if (requested > 0) return requested.toDouble()
    val rate by key(file) { produceState<Double?>(null, file) {
        value = if (file?.isFile == true) {
            runCatching {
                val format = sourceVideoFormat(api.request(JSONObject().put("method", "media.probe")
                    .put("path", file.absolutePath)) as JSONObject)
                format.rateNum.toDouble() / format.rateDen
            }.getOrNull()
        } else null
    } }
    return rate
}

@Composable
internal fun QuickMomentDialog(moment: MomentCandidate, initial: BatchOptions, source: String?, offset: Double,
    initialEditChoice: String, trim: MomentTrim?, analysisSource: AutoClipSource?, fps: Double?, onClose: () -> Unit,
    onSave: (BatchOptions, Boolean, String) -> Unit, onReset: () -> Unit) {
    var value by remember(moment.id) { mutableStateOf(initial) }
    var tab by remember { mutableStateOf(if (initial.nativeTemplate != null) "caption" else "hook") }
    var showPreview by remember { mutableStateOf(false) }
    var all by remember { mutableStateOf(false) }
    val allowed = editorialChoices(moment, trim, initial.nativeTemplate != null, analysisSource, fps)
    val choices = listOf("none" to "Original", "cut" to "Cut middle", "hook" to "Move hook first").filter { it.first in allowed }
    var editChoice by remember(moment.id, allowed) { mutableStateOf(initialEditChoice.takeIf { old -> choices.any { it.first == old } } ?: "none") }
    AlertDialog(onDismissRequest = onClose, title = { Text("Quick Edit · ${moment.title.take(35).ifBlank { "Moment" }}") },
        text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("Score ${moment.score} · ${"%.1f".format(moment.end - moment.start)}s", style = ConcatType.label)
            TextButton(onClick = { showPreview = !showPreview }) { Text(if (showPreview) "Hide style sample" else "Show optional style sample") }
            if (showPreview) ClipCompositionPreview(value, source, moment.title, moment.text, offset, true)
            if (initial.nativeTemplate == null) TextButton(onClick = {
                value = value.withQuickStyle(plainClipOptions()); editChoice = "none"
            }) { Text("Remove per-moment decorations") }
            ClipOptionChoices("Editing tools", if (initial.nativeTemplate != null) listOf("caption" to "Caption", "audio" to "Audio") else listOf("hook" to "Hook", "caption" to "Caption", "layout" to "Layout", "audio" to "Audio"), tab) { tab = it }
            when (tab) {
                "hook" -> {
                    if (choices.size > 1) {
                        ClipOptionChoices("AI edit suggestion", choices, editChoice) { editChoice = it }
                        Text("Applied only to this moment when creating a separate native project. The style sample above does not simulate cuts.", color = ConcatColors.fgMuted)
                    }
                    OptionToggle("Opening title", value.title, true) { value = value.copy(title = it) }
                    if (initial.podcast == null) OptionToggle("Hook zoom", value.hookZoom, true) { value = value.copy(hookZoom = it) }
                    OptionToggle("Semantic emoji", value.autoEmoji, true) { value = value.copy(autoEmoji = it) }
                    OptionToggle("Progress bar", value.progress, true) { value = value.copy(progress = it) }
                }
                "caption" -> {
                    OptionToggle("Captions", value.captions, true) { value = value.copy(captions = it) }
                    if (value.captions) {
                        ClipOptionChoices("Style", listOf("classic","highlight","karaoke","pop","flash","box","subtle","citrus","electric","editorial","paper").map { "concat.$it" to it }, value.style) { value = value.copy(style = it) }
                        ClipOptionChoices("Position", listOf("top","middle","bottom").map { it to it }, value.placement) { value = value.copy(placement = it) }
                        ClipOptionChoices("Words", listOf("style" to "Default","short" to "Short","twoLines" to "Two lines","oneWord" to "One word"), value.captionLayout) { value = value.copy(captionLayout = it) }
                    }
                }
                "layout" -> {
                    if (initial.podcast == null) ClipOptionChoices("Framing", listOf("fit" to "Fit", "cover" to "Fill", "face" to "Face", "dominant" to "Active speaker"), value.reframe) { value = value.copy(reframe = it) }
                    ClipOptionChoices("Background", listOf("none" to "Black","blur" to "Blur","color" to "Solid"), value.background) { value = value.copy(background = it) }
                    OutlinedTextField(value.watermark, { value = value.copy(watermark = it.take(60)) }, label = { Text("Watermark") })
                }
                else -> {
                    Text("Source volume: ${value.sourceVolume}%")
                    Slider(value.sourceVolume.toFloat(), { value = value.copy(sourceVolume = it.toInt()) }, valueRange = 0f..100f)
                    if (initial.nativeTemplate == null) OptionToggle("Intro/outro fade", value.fade, true) { value = value.copy(fade = it) }
                }
            }
            OptionToggle("Apply to all selected moments", all, true) { all = it }
            Text("These overrides are saved for separate editable projects. Advanced Edit stays in the original native timeline.", color = ConcatColors.fgMuted)
            TextButton(onClick = onReset) { Text("Use shared batch settings again") }
        } },
        confirmButton = { TextButton(onClick = { onSave(value, all, editChoice) }) { Text("Save Quick Edit") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}
