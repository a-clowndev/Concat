// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.unit.dp
import app.concat.editor.concat
import app.concat.editor.media.DirectMediaDownload
import app.concat.editor.media.YoutubeMediaLink
import app.concat.editor.media.YoutubeMediaDownload
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun LinkImportPanel(editor: EditorViewModel, initialUrl: String, close: () -> Unit) {
    val app = LocalContext.current.applicationContext.concat
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var url by remember(initialUrl) { mutableStateOf(initialUrl) }
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var fraction by remember { mutableFloatStateOf(0f) }
    var progressText by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var permissionConfirmed by remember(url) { mutableStateOf(false) }
    val provider = YoutubeMediaLink.providerName(url)
    val hostedVideo = provider != null
    ToolPanel("Import link", onClose = { job?.cancel(); close() }) {
        Text("Import a direct HTTPS video, audio or image file, or a single YouTube, Vimeo or Dailymotion video you have permission to download. Max 1 GB. No playlists or restricted videos.", color = ConcatColors.fgMuted)
        OutlinedTextField(url, { url = it.take(8192); error = null }, label = { Text("Media URL") },
            modifier = Modifier.fillMaxWidth(), enabled = !running, maxLines = 3)
        TextButton(enabled = !running, onClick = {
            clipboard.getText()?.text?.trim()?.take(8192)?.let { url = it; error = null }
        }) { Text("Paste link") }
        if (hostedVideo) {
            Row {
                Checkbox(checked = permissionConfirmed, onCheckedChange = { permissionConfirmed = it }, enabled = !running)
                Text("I have permission from $provider and the rights holder to download this video.", color = ConcatColors.fgMuted, modifier = Modifier.weight(1f).padding(top = 12.dp))
            }
            Text("Available MP4 quality depends on the source. No sign-in or restricted content.", color = ConcatColors.fgMuted)
        }
        if (running) {
            Text(progressText)
            if (fraction > 0f) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = { job?.cancel() }) { Text("Cancel download") }
        }
        error?.let { Text(it, color = ConcatColors.warn) }
        Button(enabled = url.isNotBlank() && !running && (!hostedVideo || permissionConfirmed), modifier = Modifier.fillMaxWidth(), onClick = {
            running = true; error = null; fraction = 0f; progressText = "Connecting"
            job = scope.launch {
                try {
                    val file = if (hostedVideo) YoutubeMediaDownload.download(app, url, app.mediaDir) { progress ->
                        fraction = progress
                        progressText = "Downloading video: ${(progress * 100).toInt()}%"
                    } else DirectMediaDownload.download(url, app.mediaDir) { copied, total ->
                        fraction = if (total > 0) (copied.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
                        progressText = "${copied / 1024 / 1024} MB downloaded"
                    }
                    editor.importDownloaded(file)
                    close()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    // Do not leak signed URL query strings or raw endpoint errors.
                    error = if (e is IllegalArgumentException || e is IllegalStateException) e.message ?: "Download failed." else
                        "Could not download this media. Check the link, connection and available space."
                } finally { running = false }
            }
        }) { Text("Download and import") }
        Spacer(Modifier.height(4.dp))
    }
}
