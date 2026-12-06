// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.concat.editor.R
import app.concat.editor.concat
import app.concat.editor.media.PixabayCredentials
import app.concat.editor.media.PixabayStock
import app.concat.editor.media.StockVideo
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun PixabayPickerDialog(onClose: () -> Unit, onPicked: (File) -> Unit, initialQuery: String = "") {
    val context = LocalContext.current
    val app = context.applicationContext.concat
    val scope = rememberCoroutineScope()
    val credentials = remember { PixabayCredentials(context) }
    var key by remember { mutableStateOf(runCatching { credentials.get() }.getOrDefault("")) }
    var savedKey by remember { mutableStateOf(credentials.hasKey()) }
    var query by remember { mutableStateOf(initialQuery.take(100)) }
    var results by remember { mutableStateOf<List<StockVideo>>(emptyList()) }
    var running by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    fun open(url: String) { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
    AlertDialog(onDismissRequest = { if (!running) onClose() },
        title = { Text(stringResource(R.string.phoneAiClip_pixabayBRoll)) },
        text = { Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.phoneAiClip_sourcePixabayChooseASingle), color = ConcatColors.fgMuted)
            TextButton(onClick = { open("https://pixabay.com/service/license-summary/") }) { Text(stringResource(R.string.phoneAiClip_contentLicense)) }
            OutlinedTextField(key, { key = it.take(200) }, label = { Text(stringResource(R.string.phoneAiClip_yourPixabayApiKey)) },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !running)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = key.isNotBlank() && !running, onClick = {
                    status = runCatching { credentials.save(key); savedKey = true; context.getString(R.string.phoneAiClip_stockKeySaved) }
                        .getOrElse { context.getString(R.string.phoneAiClip_stockKeyError) }
                }) { Text(stringResource(R.string.phoneAiClip_saveStockKey)) }
                TextButton(enabled = savedKey && !running, onClick = {
                    status = runCatching { credentials.save(""); key = ""; savedKey = false; context.getString(R.string.phoneAiClip_stockKeyRemoved) }
                        .getOrElse { context.getString(R.string.phoneAiClip_stockKeyError) }
                }) { Text(stringResource(R.string.phoneAiClip_removeStockKey)) }
            }
            OutlinedTextField(query, { query = it.take(100) }, label = { Text(stringResource(R.string.phoneAiClip_searchVideos)) }, singleLine = true, enabled = !running)
            Button(enabled = key.isNotBlank() && query.isNotBlank() && !running, onClick = {
                running = true; status = "Searching Pixabay…"
                scope.launch {
                    try {
                        results = PixabayStock.search(key, query, File(app.cacheDir, "pixabay-queries"))
                        status = if (results.isEmpty()) "No matching videos." else "${results.size} results"
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { status = "Search failed. Check your key, connection and quota." }
                    finally { running = false }
                }
            }) { Text(stringResource(R.string.phoneAiClip_search)) }
            if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotBlank()) Text(status, color = ConcatColors.fgMuted)
            results.forEach { stock ->
                HorizontalDivider()
                Text("${stock.tags} · ${stock.duration}s")
                Text("Pixabay · ${stock.author}", color = ConcatColors.fgMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { open(stock.page) }, enabled = !running) { Text(stringResource(R.string.phoneAiClip_source)) }
                    TextButton(onClick = {
                        running = true; status = "Downloading selected video…"
                        scope.launch {
                            try {
                                val file = PixabayStock.downloadAsset(stock, app.mediaDir, File(app.cacheDir, "pixabay-queries"))
                                onPicked(file)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { status = "Could not download selected stock video." }
                            finally { running = false }
                        }
                    }, enabled = !running) { Text(stringResource(R.string.phoneAiClip_useVideo)) }
                }
            }
        } },
        confirmButton = { TextButton(onClick = onClose, enabled = !running) { Text(stringResource(R.string.phoneAiClip_close)) } })
}
