// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import androidx.compose.foundation.background
import app.concat.editor.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.api.ModelInfo
import app.concat.editor.models.ModelDownload
import app.concat.editor.models.sizeLabel
import app.concat.editor.ui.Palette

@Composable
fun SheetTitle(text: String) = Text(text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)

@Composable
fun SectionLabel(text: String) = Text(text, color = Palette.muted, fontSize = 12.sp)

/** One choice of a few, as chips in a row that scrolls when it must. */
@Composable
fun <T> ChoiceChips(options: List<T>, selected: T, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (option in options) {
            FilterChip(selected = option == selected, onClick = { onSelect(option) }, label = { Text(label(option)) })
        }
    }
}

/**
 * The models of one kind, one row each: picked when downloaded, a
 * Download button (and its progress) when not.
 */
/**
 * What a model row says under the model's name: what it is for, then its
 * size and whether it hears English alone, each on a line of its own.
 */
@Composable
fun ModelFacts(model: ModelInfo) {
    model.blurb.ifBlank { null }?.let { Text(it, color = Palette.muted, fontSize = 11.sp) }
    Text(sizeLabel(model.sizeBytes).replaceFirstChar { it.uppercase() }, color = Palette.muted, fontSize = 11.sp)
    if (model.englishOnly) Text(stringResource(R.string.phoneSheetParts_englishOnly), color = Palette.muted, fontSize = 11.sp)
}

@Composable
fun ModelPicker(
    models: List<ModelInfo>,
    selected: String?,
    downloads: Map<String, ModelDownload>,
    onSelect: (ModelInfo) -> Unit,
    onDownload: (ModelInfo) -> Unit,
    enabled: Boolean = true,
    canSelect: (ModelInfo) -> Boolean = { true },
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (models.isEmpty()) SectionLabel(stringResource(R.string.phoneSheetParts_noModels))
        for (model in models) {
            val picked = model.id == selected && canSelect(model)
            val downloading = downloads[model.id]
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .background(if (picked) Palette.raised else Palette.surface)
                    .border(if (picked) 1.5.dp else 0.dp, if (picked) Palette.accent else Palette.surface, RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled && model.downloaded && downloading == null && canSelect(model)) { onSelect(model) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(model.label, color = Palette.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        ModelFacts(model)
                    }
                    Spacer(Modifier.width(8.dp))
                    when {
                        downloading != null -> Text(
                            if (downloading.unpacking) stringResource(R.string.phoneSheetParts_unpacking) else "${(downloading.fraction * 100).toInt()}%",
                            color = Palette.accent,
                            fontSize = 12.sp,
                        )
                        !model.downloaded -> OutlinedButton(onClick = { onDownload(model) }, enabled = enabled) { Text(stringResource(R.string.settings_download)) }
                        picked -> app.concat.editor.ui.components.ConcatIcon(app.concat.editor.ui.icons.ConcatIcons.Check, tint = Palette.accent, size = 20.dp)
                        model.downloaded -> Text(stringResource(R.string.phoneSettings_ready), color = Palette.muted, fontSize = 12.sp)
                    }
                }
                if (downloading != null) {
                    ModelTransferProgress(downloading)
                }
            }
        }
    }
}

@Composable
fun SpeechLanguagePicker(options: List<Pair<String?, Int>>, selected: String?, enabled: Boolean = true, onSelect: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected } ?: options.first()
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(selectedLabel.second))
            Spacer(Modifier.width(8.dp))
            Text("▾")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (code, label) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { onSelect(code); expanded = false })
            }
        }
    }
}

/** Same byte progress and indeterminate state in Settings, Captions and Auto Clip. */
@Composable
fun ModelTransferProgress(download: ModelDownload) {
    Spacer(Modifier.height(6.dp))
    if (download.total > 0 && !download.unpacking) {
        LinearProgressIndicator(progress = { download.fraction }, modifier = Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    val received = "%.1f MB".format(download.received / 1e6)
    val size = if (download.total > 0) " / " + sizeLabel(download.total) else ""
    Text(received + size, color = Palette.muted, fontSize = 11.sp)
}

/** A job's progress: what it is doing and how far. */
@Composable
fun JobProgress(stage: String, fraction: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (fraction > 0f) {
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        SectionLabel(if (fraction > 0f) "${stage.replaceFirstChar { it.uppercase() }} ${(fraction * 100).toInt()}%" else stage.replaceFirstChar { it.uppercase() })
    }
}
