// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.concat.editor.ai.providers.*
import app.concat.editor.concat
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class RouteEditor(val task: AiTask, val route: AiRoute?)
private data class RouteAction(val task: AiTask, val route: AiRoute)

@Composable
internal fun AiProviderSettings() {
    val context = LocalContext.current.applicationContext
    val ai = context.concat.aiSettings
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var edit by remember { mutableStateOf<RouteEditor?>(null) }
    var enable by remember { mutableStateOf<AiTask?>(null) }
    var remove by remember { mutableStateOf<RouteAction?>(null) }
    var testing by remember { mutableStateOf<RouteAction?>(null) }
    var limits by remember { mutableStateOf<AiRoute?>(null) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val busy = testJob?.isActive == true

    fun change(action: () -> Unit) {
        try { action(); revision++; message = null }
        catch (e: Exception) { message = AiDiagnostics.describe(e) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("AI providers", style = ConcatType.heading)
        Text("Local processing is the default. Remote transcription sends audio; remote moment ranking sends transcript text. Only configured, enabled routes are tried in order.",
            color = ConcatColors.fgMuted, style = ConcatType.label)
        AiTask.entries.forEach { task ->
            val plan = remember(revision, task) { ai.plan(task) }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(ConcatColors.launchPanel).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (task == AiTask.TRANSCRIPT) "Transcription / ASR" else "Moment analysis", style = ConcatType.heading)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (plan.remote) "Configured remote providers" else "Local engine", Modifier.weight(1f))
                    Switch(checked = plan.remote, enabled = !busy && (plan.remote || plan.routes.any { it.enabled }),
                        onCheckedChange = { on ->
                            if (on) enable = task else change { ai.save(task, plan.copy(remote = false)) }
                        })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Allow local fallback", Modifier.weight(1f))
                    Switch(plan.fallbackLocal, { on -> change { ai.save(task, plan.copy(fallbackLocal = on)) } }, enabled = !busy)
                }
                for ((index, route) in plan.routes.withIndex()) {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(ConcatColors.raised).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("${index + 1}. ${route.label}", style = ConcatType.heading)
                                Text("${route.protocol.title} · ${route.model}", color = ConcatColors.fgMuted, style = ConcatType.label)
                                Text(if (ai.hasKey(route)) "Encrypted API key saved" else "No API key saved",
                                    color = ConcatColors.fgMuted, style = ConcatType.caption)
                            }
                            Switch(route.enabled, { on -> change { ai.upsert(task, route.copy(enabled = on), null) } }, enabled = !busy)
                        }
                        val quota = remember(revision, route) { runCatching { AiRequests.snapshot(route) }.getOrNull() }
                        quota?.let {
                            Text(it.limits.summary() + " · Today: " + it.dailyUsed, color = ConcatColors.fgMuted, style = ConcatType.label)
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { edit = RouteEditor(task, route) }, enabled = !busy) { Text("Edit") }
                            TextButton(onClick = { limits = route }, enabled = !busy) { Text("Limits") }
                            TextButton(onClick = { testing = RouteAction(task, route) }, enabled = !busy) { Text("Test") }
                            TextButton(onClick = {
                                change {
                                    val next = plan.routes.toMutableList()
                                    next.removeAt(index); next.add(index - 1, route)
                                    ai.save(task, plan.copy(routes = next))
                                }
                            }, enabled = index > 0 && !busy) { Text("Up") }
                            TextButton(onClick = {
                                change {
                                    val next = plan.routes.toMutableList()
                                    next.removeAt(index); next.add(index + 1, route)
                                    ai.save(task, plan.copy(routes = next))
                                }
                            }, enabled = index < plan.routes.lastIndex && !busy) { Text("Down") }
                            TextButton(onClick = { remove = RouteAction(task, route) }, enabled = !busy) { Text("Remove") }
                        }
                    }
                }
                OutlinedButton(onClick = { edit = RouteEditor(task, null) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth()) { Text("Add provider / model") }
                if (task == AiTask.MOMENT) {
                    var prompt by remember(revision) { mutableStateOf(plan.customPrompt) }
                    OutlinedTextField(prompt, { prompt = it.take(2000) }, label = { Text("Custom editorial prompt (optional)") },
                        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 4, enabled = !busy)
                    TextButton(onClick = { change { ai.save(task, plan.copy(customPrompt = prompt)) } },
                        enabled = !busy && prompt != plan.customPrompt) { Text("Save prompt") }
                }
            }
        }
        message?.let { Text(it, color = ConcatColors.fg, style = ConcatType.body) }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = { testJob?.cancel() }) { Text("Cancel test") }
        }
    }

    enable?.let { task ->
        AlertDialog(onDismissRequest = { enable = null },
            title = { Text("Enable remote processing?") },
            text = { Text("The selected providers may receive " + (if (task == AiTask.TRANSCRIPT) "audio from the selected clip" else "transcript text") +
                ". Requests may use paid quota. Only configured routes are tried, including enabled fallbacks. Local processing remains available.") },
            confirmButton = { TextButton(onClick = {
                change { ai.save(task, ai.plan(task).copy(remote = true)) }; enable = null
            }) { Text("Enable") } },
            dismissButton = { TextButton(onClick = { enable = null }) { Text("Cancel") } })
    }
    edit?.let { request ->
        ProviderRouteDialog(request, onClose = { edit = null }, onSave = { route, key ->
            ai.upsert(request.task, route, key); revision++; edit = null
        })
    }
    limits?.let { route ->
        RateLimitsDialog(route, onClose = { limits = null }, onSave = { budget, used ->
            AiRequests.save(route, budget, used); revision++; limits = null
        })
    }
    remove?.let { action ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("Remove provider?") },
            text = { Text("This removes the saved route and its encrypted credential, not any project.") },
            confirmButton = { TextButton(onClick = {
                change { ai.remove(action.task, action.route) }; remove = null
            }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("Cancel") } })
    }
    testing?.let { action ->
        AlertDialog(onDismissRequest = { testing = null }, title = { Text("Test ${action.route.label}?") },
            text = { Text("Send a short synthetic speech sample or example transcript to this provider. It uses the same request budget; no project media will be sent.") },
            confirmButton = { TextButton(onClick = {
                testing = null
                testJob = scope.launch {
                    try {
                        val route = action.route.validate(action.task)
                        val key = ai.key(route)
                        message = "Testing ${route.label}…"
                        withContext(AiWaitContext { message = it }) {
                            if (action.task == AiTask.MOMENT) {
                                val result = AiEngine.chat(route, key, "Return only JSON: {\"ok\":true}", "Example transcript: Hello from Concat.")
                                check(org.json.JSONObject(result.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()).optBoolean("ok")) {
                                    "Provider did not return the requested JSON."
                                }
                            } else {
                                val dir = withContext(Dispatchers.IO) { File(context.cacheDir, "ai-test").apply { mkdirs() } }
                                val pcm = withContext(Dispatchers.IO) {
                                    File.createTempFile("speech-", ".pcm", dir).also { file ->
                                        context.assets.open("ai/provider-test.f32le").use { input -> file.outputStream().use { input.copyTo(it) } }
                                    }
                                }
                                try { check(AiEngine.transcribe(route, key, pcm, "en", dir) {}.isNotEmpty()) { "No timed speech returned." } }
                                finally { withContext(Dispatchers.IO) { pcm.delete() } }
                            }
                        }
                        message = "Test passed: ${route.label} · ${route.model}"
                    } catch (e: CancellationException) { message = "Test cancelled."; throw e }
                    catch (e: Exception) { message = AiDiagnostics.describe(e) }
                    finally { testJob = null; revision++ }
                }
            }) { Text("Run test") } },
            dismissButton = { TextButton(onClick = { testing = null }) { Text("Cancel") } })
    }
}

@Composable
private fun ProviderRouteDialog(request: RouteEditor, onClose: () -> Unit, onSave: (AiRoute, String?) -> Unit) {
    val old = request.route
    val supported = if (request.task == AiTask.TRANSCRIPT) listOf(AiProtocol.OPENAI, AiProtocol.GEMINI) else AiProtocol.entries
    var protocol by remember { mutableStateOf(old?.protocol ?: AiProtocol.OPENAI) }
    var label by remember { mutableStateOf(old?.label.orEmpty()) }
    var base by remember { mutableStateOf(old?.baseUrl ?: protocol.defaultUrl) }
    var model by remember { mutableStateOf(old?.model.orEmpty()) }
    var alterKey by remember { mutableStateOf(old == null) }
    var localHttp by remember { mutableStateOf(old?.localHttpOptIn == true) }
    var key by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onClose, title = { Text(if (old == null) "Add provider" else "Edit provider") },
        text = { Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                supported.forEach { option ->
                    FilterChip(protocol == option, { protocol = option; base = option.defaultUrl; alterKey = true; key = ""; localHttp = false },
                        label = { Text(option.name) })
                }
            }
            OutlinedTextField(label, { label = it.take(80) }, label = { Text("Name") }, singleLine = true)
            OutlinedTextField(base, { base = it.take(2048); localHttp = false }, label = { Text("Base URL") }, singleLine = true)
            OutlinedTextField(model, { model = it.take(200) }, label = { Text("Model ID") }, singleLine = true)
            if (old != null) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(alterKey, { alterKey = it; key = "" }); Text("Replace or clear saved key")
            }
            if (alterKey) OutlinedTextField(key, { key = it.take(4096) }, label = { Text("API key (blank clears)") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true)
            Text("HTTPS recommended. HTTP is allowed only for literal private LAN/Tailscale IPs or localhost.", color = ConcatColors.fgMuted, style = ConcatType.label)
            if (base.trim().startsWith("http://", ignoreCase = true)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(localHttp, { localHttp = it })
                    Text("I trust this local network. HTTP sends audio, transcript, and credentials without encryption.", color = ConcatColors.warn)
                }
            }
            error?.let { Text(it, color = ConcatColors.warn) }
        } },
        confirmButton = { TextButton(onClick = {
            try {
                val route = (old ?: AiRoute(label = label, protocol = protocol, baseUrl = base, model = model))
                    .copy(label = label, protocol = protocol, baseUrl = base, model = model,
                        localHttpOptIn = localHttp && base.trim().startsWith("http://")).validate(request.task)
                onSave(route, if (alterKey) key else null)
            } catch (e: Exception) { error = if (e is IllegalArgumentException) e.message else AiDiagnostics.describe(e) }
        }) { Text("Save") } }, dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}

@Composable
private fun RateLimitsDialog(route: AiRoute, onClose: () -> Unit, onSave: (AiRateLimits, Int?) -> Unit) {
    val budget = remember { AiRequests.snapshot(route) }
    var rpm by remember { mutableStateOf(budget.limits.rpm.toString()) }
    var tpm by remember { mutableStateOf(budget.limits.tpm.toString()) }
    var rpd by remember { mutableStateOf(budget.limits.rpd.toString()) }
    var used by remember { mutableStateOf(budget.dailyUsed.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onClose, title = { Text("Request budget") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("0 = no local limit. Provider-side limits still apply. Model aliases share a conservative budget.")
            OutlinedTextField(rpm, { rpm = it.filter(Char::isDigit).take(8) }, label = { Text("RPM") })
            OutlinedTextField(tpm, { tpm = it.filter(Char::isDigit).take(9) }, label = { Text("Estimated input TPM") })
            OutlinedTextField(rpd, { rpd = it.filter(Char::isDigit).take(8) }, label = { Text("RPD") })
            OutlinedTextField(used, { used = it.filter(Char::isDigit).take(8) }, label = { Text("Requests used today (may only increase)") })
            error?.let { Text(it, color = ConcatColors.warn) }
        } },
        confirmButton = { TextButton(onClick = {
            try { onSave(AiRateLimits(rpm.toInt(), tpm.toInt(), rpd.toInt()), used.toIntOrNull()) }
            catch (e: Exception) { error = AiDiagnostics.describe(e) }
        }) { Text("Save") } }, dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}
