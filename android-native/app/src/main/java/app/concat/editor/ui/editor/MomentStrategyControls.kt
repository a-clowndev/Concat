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
import app.concat.editor.ai.providers.AiPlan
import app.concat.editor.ai.providers.MomentStrategy
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import org.json.JSONArray
import org.json.JSONObject

internal fun MomentStrategy.acceptsTarget(target: Double): Boolean =
    (minSeconds == 0 || target >= minSeconds) && (maxSeconds == 0 || target <= maxSeconds)

@Composable
internal fun MomentStrategyControls(plan: AiPlan, enabled: Boolean, onChange: (AiPlan) -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("ai-moment-strategies", android.content.Context.MODE_PRIVATE) }
    var show by remember { mutableStateOf(false) }
    var library by remember(prefs) {
        mutableStateOf(runCatching {
            val array = JSONArray(prefs.getString("strategies", "[]") ?: "[]")
            List(minOf(array.length(), 30)) { i -> array.getJSONObject(i) }.map {
                MomentStrategy.fromJson(it.getJSONObject("strategy")) to it.optString("prompt").take(2000)
            }
        }.getOrDefault(emptyList()))
    }
    Text("Moment strategy", style = ConcatType.heading)
    Text("${plan.strategy.name} · v${plan.strategy.version} · score ≥ ${plan.strategy.minScore}", color = ConcatColors.fg)
    Text("Scores are estimates; offline uses transcript heuristics, remote AI can follow the editorial prompt and suggest edits.", color = ConcatColors.fgMuted, style = ConcatType.label)
    OutlinedButton(onClick = { show = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("Strategy builder / saved prompts") }
    if (!show) return

    var draft by remember { mutableStateOf(plan.strategy) }
    var prompt by remember { mutableStateOf(plan.customPrompt) }
    var name by remember { mutableStateOf(draft.name) }
    var minimum by remember { mutableStateOf(draft.minSeconds.toString()) }
    var maximum by remember { mutableStateOf(draft.maxSeconds.toString()) }
    var weights by remember { mutableStateOf(draft.weights) }
    var score by remember { mutableIntStateOf(draft.minScore) }
    var notice by remember { mutableStateOf<String?>(null) }
    var advanced by remember { mutableStateOf(false) }
    fun load(value: MomentStrategy) {
        draft = value; name = value.name; minimum = value.minSeconds.toString()
        maximum = value.maxSeconds.toString(); weights = value.weights; score = value.minScore
        notice = null
    }
    fun value(): MomentStrategy? = runCatching {
        draft.copy(name = name.trim(), minSeconds = minimum.toInt(), maxSeconds = maximum.toInt(),
            weights = weights, minScore = score)
    }.getOrNull()
    fun apply(save: Boolean) {
        val selected = value() ?: run { notice = "Check the name, 0–90s bounds, and nonzero text scoring weights."; return }
        val next = if (save) {
            val version = (library.firstOrNull { it.first.name.equals(selected.name, true) }?.first?.version ?: 0) + 1
            selected.copy(version = version)
        } else selected
        if (save) {
            val updated = (library.filterNot { it.first.name.equals(next.name, true) } + (next to prompt)).takeLast(30)
            val array = JSONArray().apply { updated.forEach { (s,p) -> put(JSONObject().put("strategy",s.json()).put("prompt",p)) } }
            if (!prefs.edit().putString("strategies", array.toString()).commit()) {
                notice = "Could not save strategy."; return
            }
            library = updated
        }
        onChange(plan.copy(strategy = next, customPrompt = prompt))
        show = false
    }
    AlertDialog(onDismissRequest = { show = false }, title = { Text("Moment strategy builder") },
        text = { Column(Modifier.heightIn(max = 470.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ClipOptionChoices("Presets", MomentStrategy.PRESETS.keys.map { it to MomentStrategy.preset(it).name }, draft.preset) {
                // Preset changes never overwrite the user's free prompt.
                load(MomentStrategy.preset(it))
            }
            if (library.isNotEmpty()) {
                Text("Saved strategies", style = ConcatType.heading)
                library.forEach { (saved, text) -> TextButton(onClick = { load(saved); prompt = text }) { Text("${saved.name} · v${saved.version}") } }
            }
            OutlinedTextField(name, { name = it.take(80) }, label = { Text("Strategy name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(prompt, { prompt = it.take(2000) }, label = { Text("Custom editorial prompt (remote ranking)") }, minLines = 3, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(minimum, { minimum = it.filter(Char::isDigit).take(2) }, label = { Text("Min s (0 auto)") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(maximum, { maximum = it.filter(Char::isDigit).take(2) }, label = { Text("Max s (0 auto)") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            Text("Minimum score: $score / 99")
            Slider(score.toFloat(), { score = it.toInt() }, valueRange = 0f..99f)
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide advanced criteria" else "Advanced criteria / weights") }
            if (advanced) {
                listOf("Hook", "Retention estimate", "Topic", "Emotion", "Interaction", "Standalone", "AV evidence (remote if available)").forEachIndexed { i,label ->
                    Text("$label: ${weights[i]}")
                    Slider(weights[i].toFloat(), { v -> weights = weights.mapIndexed { n, old -> if (n == i) v.toInt() else old } }, valueRange = 0f..100f)
                }
                OutlinedTextField(draft.niche, { draft = draft.copy(niche = it.take(300)) }, label = { Text("Niche") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(draft.audience, { draft = draft.copy(audience = it.take(300)) }, label = { Text("Audience") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(draft.style, { draft = draft.copy(style = it.take(300)) }, label = { Text("Editing style") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(draft.platform, { draft = draft.copy(platform = it.take(300)) }, label = { Text("Target platform") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(draft.language, { draft = draft.copy(language = it.take(300)) }, label = { Text("Editorial language") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(draft.skip, { draft = draft.copy(skip = it.take(300)) }, label = { Text("Skip rules") }, modifier = Modifier.fillMaxWidth())
                Row {
                    Checkbox(draft.editSuggestions, { draft = draft.copy(editSuggestions = it) })
                    Text("Suggest cuts, hook reorder, pacing, zoom, SFX, B-roll")
                }
            }
            notice?.let { Text(it, color = ConcatColors.warn) }
            TextButton(onClick = { apply(true) }, enabled = value() != null) { Text("Save reusable strategy and apply") }
        } },
        confirmButton = { TextButton(onClick = { apply(false) }, enabled = value() != null) { Text("Apply to this job") } },
        dismissButton = { TextButton(onClick = { show = false }) { Text("Cancel") } })
}
