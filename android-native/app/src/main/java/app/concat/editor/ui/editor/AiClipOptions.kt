// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import app.concat.editor.R
import app.concat.editor.media.PixabayCredentials
import app.concat.editor.concat
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType

internal fun defaultClipOptions() = plainClipOptions()

@Composable
internal fun PlanPicker(label: String, default: AiPlan, selected: AiPlan, enabled: Boolean, onSelect: (AiPlan) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(label, style = ConcatType.heading)
    Box {
        OutlinedButton(enabled = enabled, onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(if (!selected.remote) "Local (offline)" else selected.routes.filter { it.enabled }.joinToString { it.label }.ifBlank { "No active provider" })
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.phoneAiClip_settingsDefault)) }, onClick = { open = false; onSelect(default) })
            DropdownMenuItem(text = { Text(stringResource(R.string.phoneAiClip_localOffline)) }, onClick = { open = false; onSelect(AiPlan()) })
            if (default.remote) default.routes.filter { it.enabled }.forEach { route ->
                DropdownMenuItem(text = { Text(route.label + " · " + route.model) }, onClick = {
                    open = false; onSelect(default.copy(routes = listOf(route)))
                })
            }
        }
    }
    if (selected.remote) Text(stringResource(R.string.phoneAiClip_usesYourConfiguredProviderSource),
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
internal fun OptionToggle(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change, enabled = enabled)
        Text(label, color = ConcatColors.fg)
    }
}

@Composable
internal fun ContentPresetControls(options: BatchOptions, enabled: Boolean, change: (BatchOptions)->Unit) {
    ClipOptionChoices("Content type", ContentPreset.entries.map { it.name to it.label }, options.contentPreset.name, enabled) {
        val selected = ContentPreset.valueOf(it)
        change(options.copy(contentPreset=selected,localSpeakers=selected.dialogue || options.localSpeakers))
    }
    Text(if(options.contentPreset == ContentPreset.AUTO) "Auto recommends a ranking focus from the transcript; it does not classify unseen footage."
        else options.contentPreset.guidance.ifEmpty { "Your own moment strategy and production settings." }, color=ConcatColors.fgMuted)
    OptionToggle("Speaker detection (offline · experimental)", options.localSpeakers, enabled) {
        change(options.copy(localSpeakers=it,speakerCaptions=options.speakerCaptions && it))
    }
    if(options.localSpeakers) {
        Text("Downloads about 46 MB of speaker models once. Unknown or overlapping voices may remain unlabeled.", color=ConcatColors.fgMuted)
        ClipOptionChoices("Maximum speaker identities",listOf(2,3,4,6,8,16,32).map { it.toString() to if(it==16) "Auto (up to 16)" else it.toString() },
            options.maxSpeakers.toString(),enabled) { change(options.copy(maxSpeakers=it.toInt())) }
        OptionToggle("Label speakers in captions (when captions enabled)",options.speakerCaptions,enabled) {
            change(options.copy(speakerCaptions=it))
        }
    }
    if(options.contentPreset.dialogue && options.podcast == null) {
        OptionToggle("Follow active speaker (experimental)",options.reframe=="dominant",enabled) {
            change(options.copy(reframe=if(it) "dominant" else "fit"))
        }
    }
}

@Composable
internal fun ClipRenderOptions(options: BatchOptions, enabled: Boolean, change: (BatchOptions) -> Unit, onGallery: () -> Unit, onStock: () -> Unit, previewSource: String? = null,
    previewTitle: String = "", previewCaption: String = "", previewOffset: Double = 0.0) {
    val app = LocalContext.current.applicationContext.concat
    val locale = LocalContext.current.resources.configuration.locales[0].language
    var styles by remember { mutableStateOf(emptyList<CaptionStyleCard>()) }
    LaunchedEffect(locale) { styles = runCatching { app.api.captionStyles(locale) }.getOrDefault(emptyList()) }
    val context = LocalContext.current
    val stockCredentials = remember { PixabayCredentials(context) }
    var stockSetup by remember { mutableStateOf(false) }
    var stockKeySaved by remember { mutableStateOf(stockCredentials.hasKey()) }
    var stockError by remember { mutableStateOf(false) }
    if (stockSetup) {
        var key by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { stockSetup = false }, title = { Text(stringResource(R.string.phoneAiClip_autoStock)) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.phoneAiClip_autoStockConsent), color = ConcatColors.fg)
                TextButton(onClick = {
                    runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://pixabay.com/service/license-summary/"))) }
                }) { Text(stringResource(R.string.phoneAiClip_contentLicense)) }
                OutlinedTextField(key, { key = it.take(200) }, label = { Text(stringResource(R.string.phoneAiClip_yourPixabayApiKey)) },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), singleLine = true)
                if (stockError) Text(stringResource(R.string.phoneAiClip_stockKeyError), color = ConcatColors.warn)
                if (stockKeySaved) Text(stringResource(R.string.phoneAiClip_stockKeySaved), color = ConcatColors.fgMuted)
            } }, confirmButton = {
                TextButton(enabled = key.isNotBlank() || stockKeySaved, onClick = {
                    runCatching {
                        if (key.isNotBlank()) stockCredentials.save(key)
                        check(stockCredentials.get().isNotBlank())
                        stockKeySaved = true; stockError = false; stockSetup = false
                        change(options.copy(stockBroll = true))
                    }.onFailure { stockError = true }
                }) { Text(stringResource(R.string.phoneAiClip_enableAutoStock)) }
            }, dismissButton = {
                TextButton(onClick = { stockSetup = false }) { Text(stringResource(R.string.phoneAiClip_cancel)) }
            })
    }
    ClipTemplateControls(options, enabled, change)
    NativeLayoutControls(options, enabled, change)
    if (options.nativeTemplate != null) {
        Text("Native template owns canvas, layout, effects and overlays. Only source volume, generated subtitles and export settings are applied here.", color = ConcatColors.fgMuted)
        OptionToggle(stringResource(R.string.phoneAiClip_transcriptCaptions), options.captions, enabled) { change(options.copy(captions = it)) }
        if (options.captions) {
            if (styles.isNotEmpty() && enabled) CaptionStyleCards(styles, options.style) { change(options.copy(style = it)) }
            else ClipOptionChoices("Caption style", listOf("classic", "highlight", "karaoke", "pop", "box", "editorial").map { "concat." + it to it }, options.style, enabled) { change(options.copy(style = it)) }
            ClipOptionChoices("Position", listOf("bottom", "middle", "top").map { it to it }, options.placement, enabled) { change(options.copy(placement = it)) }
        }
        if (options.captions) {
            ClipOptionChoices(stringResource(R.string.phoneAiClip_wordsOnScreen), CAPTION_LAYOUTS.map { it.first to stringResource(it.second) }, options.captionLayout, enabled) { change(options.copy(captionLayout = it)) }
            OptionToggle(stringResource(R.string.phoneAiClip_highlightSpokenKeywords), options.keywordHighlight, enabled) { change(options.copy(keywordHighlight = it)) }
        }
        Text("Primary source volume: ${options.sourceVolume}%")
        Slider(options.sourceVolume.toFloat(), { change(options.copy(sourceVolume = it.toInt())) }, valueRange = 0f..100f, enabled = enabled)
        ClipOptionChoices("MP4 resolution", listOf(480,720,1080,1440,2160).map { it.toString() to "${it}p" }, options.resolution.toString(), enabled) { change(options.copy(resolution = it.toInt())) }
        ClipOptionChoices("MP4 quality", listOf("Smaller","Recommended","Higher").map { it to it }, options.quality, enabled) { change(options.copy(quality = it)) }
        return
    }
    ClipCompositionPreview(options, previewSource, previewTitle, previewCaption, previewOffset, enabled)
    BackgroundAndAudioOptions(options, enabled, change)
    ClipOptionChoices(stringResource(R.string.phoneAiClip_canvas), listOf("portrait" to "9:16", "landscape" to "16:9", "square" to "1:1", "source" to stringResource(R.string.phoneAiClip_original)), options.aspect, enabled) { change(options.copy(aspect = it)) }
    if (options.podcast == null) ClipOptionChoices(stringResource(R.string.phoneAiClip_reframe), listOf("fit" to stringResource(R.string.phoneAiClip_fullFrame), "cover" to stringResource(R.string.phoneAiClip_centerFill), "face" to stringResource(R.string.phoneAiClip_followFace), "dominant" to stringResource(R.string.phoneAiClip_activeSpeaker)), options.reframe, enabled) { change(options.copy(reframe = it)) }
    OptionToggle(stringResource(R.string.phoneAiClip_transcriptCaptions), options.captions, enabled) { change(options.copy(captions = it)) }
    if (options.captions) {
        if (styles.isNotEmpty() && enabled) CaptionStyleCards(styles, options.style) { change(options.copy(style = it)) }
        else ClipOptionChoices(stringResource(R.string.phoneAiClip_captionStyle), listOf("classic", "highlight", "karaoke", "pop", "flash", "box", "subtle", "citrus", "electric", "editorial", "paper").map { "concat." + it to it },
            options.style, enabled) { change(options.copy(style = it)) }
        ClipOptionChoices(stringResource(R.string.phoneAiClip_position), listOf("bottom", "middle", "top").map { it to it }, options.placement, enabled) { change(options.copy(placement = it)) }
        ClipOptionChoices(stringResource(R.string.phoneAiClip_wordsOnScreen), CAPTION_LAYOUTS.map { it.first to stringResource(it.second) }, options.captionLayout, enabled) { change(options.copy(captionLayout = it)) }
        OptionToggle(stringResource(R.string.phoneAiClip_highlightSpokenKeywords), options.keywordHighlight, enabled) { change(options.copy(keywordHighlight = it)) }
    }
    OptionToggle(stringResource(R.string.phoneAiClip_openingTitle), options.title, enabled) { change(options.copy(title = it)) }
    OptionToggle(stringResource(R.string.phoneAiClip_timedEmojiCues), options.autoEmoji, enabled) { change(options.copy(autoEmoji = it)) }
    if (options.podcast == null) OptionToggle(stringResource(R.string.phoneAiClip_hookZoom), options.hookZoom, enabled) { change(options.copy(hookZoom = it)) }
    if (options.podcast == null) OptionToggle(stringResource(R.string.phoneAiClip_gentleZoom), options.zoom, enabled) { change(options.copy(zoom = it)) }
    OptionToggle(stringResource(R.string.phoneAiClip_animatedProgressBar), options.progress, enabled) { change(options.copy(progress = it)) }
    OptionToggle(stringResource(R.string.phoneAiClip_introOutroFade), options.fade, enabled) { change(options.copy(fade = it)) }
    OutlinedTextField(options.watermark, { change(options.copy(watermark = it.take(60))) }, label = { Text(stringResource(R.string.phoneAiClip_watermark)) }, enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(options.emoji, { change(options.copy(emoji = it.take(20))) }, label = { Text(stringResource(R.string.phoneAiClip_customEmojiText)) }, enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth())
    Text("B-roll · " + options.assets.size + "/10", style = ConcatType.heading)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onGallery, enabled = enabled && options.assets.size < 10) { Text(stringResource(R.string.phoneAiClip_gallery)) }
        OutlinedButton(onClick = onStock, enabled = enabled && options.assets.size < 10) { Text(stringResource(R.string.phoneAiClip_pixabay)) }
    }
    options.assets.forEach { path ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(java.io.File(path).name, modifier = Modifier.weight(1f), color = ConcatColors.fgMuted)
            TextButton(enabled = enabled, onClick = { change(options.copy(broll = "", brollPaths = options.assets - path)) }) { Text(stringResource(R.string.phoneAiClip_remove)) }
        }
    }
    OptionToggle(stringResource(R.string.phoneAiClip_automaticSpokenKeywordIntervalPlacements), options.autoBroll, enabled) { change(options.copy(autoBroll = it)) }
    OptionToggle(stringResource(R.string.phoneAiClip_autoStock), options.stockBroll, enabled) {
        if (it) { stockKeySaved = stockCredentials.hasKey(); stockError = false; stockSetup = true } else change(options.copy(stockBroll = false))
    }
    if (options.stockBroll) {
        Text(stringResource(R.string.phoneAiClip_autoStockSummary), style = ConcatType.label, color = ConcatColors.fgMuted)
        TextButton(enabled = enabled, onClick = { stockKeySaved = stockCredentials.hasKey(); stockError = false; stockSetup = true }) { Text(stringResource(R.string.phoneAiClip_saveStockKey)) }
    }
    OptionToggle(stringResource(R.string.phoneAiClip_bRollSweepTransition), options.brollTransition, enabled) { change(options.copy(brollTransition = it)) }
    ClipOptionChoices(stringResource(R.string.phoneAiClip_mp4Resolution), listOf(480, 720, 1080, 1440, 2160).map { it.toString() to "${it}p" }, options.resolution.toString(), enabled) { change(options.copy(resolution = it.toInt())) }
    ClipOptionChoices(stringResource(R.string.phoneAiClip_frameRate), listOf(0, 24, 25, 30, 50, 60).map { it.toString() to if (it == 0) stringResource(R.string.phoneAiClip_original) else "${it} fps" }, options.fps.toString(), enabled) { change(options.copy(fps = it.toInt())) }
    ClipOptionChoices(stringResource(R.string.phoneAiClip_quality), listOf("Smaller" to stringResource(R.string.phoneAiClip_smaller), "Recommended" to stringResource(R.string.phoneAiClip_recommended), "Higher" to stringResource(R.string.phoneAiClip_higher)), options.quality, enabled) { change(options.copy(quality = it)) }
}

/** A composition estimate over a real media frame, not a substitute for native render. */
@Composable
internal fun ClipCompositionPreview(options: BatchOptions, source: String?, title: String, caption: String, offset: Double, enabled: Boolean) {
    if (options.nativeTemplate != null) {
        Text("Native library template: review its real output in the original editor.", color = ConcatColors.fgMuted)
        return
    }
    val context = LocalContext.current
    val app = context.applicationContext.concat
    var request by remember(source, offset, options, title, caption) { mutableIntStateOf(0) }
    var nativeFrame by remember(source, offset, options, title, caption) { mutableStateOf<Bitmap?>(null) }
    var nativeRunning by remember(source, offset, options, title, caption) { mutableStateOf(false) }
    var nativeError by remember(source, offset, options, title, caption) { mutableStateOf(false) }
    LaunchedEffect(request, source, offset, options, title, caption) {
        if (request == 0 || source == null) return@LaunchedEffect
        nativeRunning = true; nativeError = false
        try {
            nativeFrame = renderAiClipNativePreview(app, source, offset, options, title, caption)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { nativeError = true }
        finally { nativeRunning = false }
    }
    val bitmap by produceState<Bitmap?>(null, source, offset) {
        value = null
        if (source != null) value = withContext(Dispatchers.IO) {
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    if (source.startsWith("content://")) retriever.setDataSource(context, Uri.parse(source))
                    else retriever.setDataSource(source)
                    if (android.os.Build.VERSION.SDK_INT >= 27)
                        retriever.getScaledFrameAtTime((offset * 1_000_000).toLong() + 500_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640)
                    else retriever.getFrameAtTime((offset * 1_000_000).toLong() + 500_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { original ->
                        val scale = minOf(1f, 640f / maxOf(original.width, original.height))
                        val small = Bitmap.createScaledBitmap(original, (original.width * scale).toInt().coerceAtLeast(1),
                            (original.height * scale).toInt().coerceAtLeast(1), true)
                        if (small !== original) original.recycle()
                        small
                    }
                } finally { retriever.release() }
            }.getOrNull()
        }
    }
    val ratio = when (options.aspect) {
        "landscape" -> 16f / 9f
        "square" -> 1f
        "source" -> bitmap?.let { it.width.toFloat() / it.height }?.coerceIn(.45f, 2.5f) ?: 9f / 16f
        else -> 9f / 16f
    }
    Text(stringResource(R.string.phoneAiClip_compositionPreviewApproximate), style = ConcatType.heading, color = ConcatColors.fg)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.height(200.dp).aspectRatio(ratio).clip(RoundedCornerShape(8.dp)).background(Color.Black)) {
            bitmap?.let {
                Image(it.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize(),
                    contentScale = if (options.reframe == "fit" && !options.zoom && !options.hookZoom) ContentScale.Fit else ContentScale.Crop)
            }
            if (bitmap == null) Text(stringResource(R.string.phoneAiClip_sampleLayout), color = Color.White, modifier = Modifier.align(Alignment.Center))
            if (options.title) {
                val treatment = openingTitleTreatment(options.style)
                val shownTitle = title.ifBlank { "Opening title" }.take(48).let { if (treatment.uppercase) it.uppercase() else it }
                Text(shownTitle, fontSize = 13.sp,
                    color = Color(android.graphics.Color.parseColor(treatment.textColor)), fontWeight = FontWeight.Bold,
                    fontFamily = if (treatment.font.contains("Serif")) androidx.compose.ui.text.font.FontFamily.Serif else androidx.compose.ui.text.font.FontFamily.Default,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 34.dp, start = 8.dp, end = 8.dp)
                        .background(treatment.plate?.let { Color(android.graphics.Color.parseColor(it)) } ?: Color.Black.copy(alpha = .65f)).padding(4.dp))
            }
            if (options.watermark.isNotBlank()) Text(options.watermark.take(24), color = Color.White,
                fontSize = 10.sp, modifier = Modifier.align(Alignment.TopEnd).padding(top = 36.dp, end = 5.dp)
                    .background(Color.Black.copy(alpha = .65f)).padding(3.dp))
            if (options.captions) {
                val words = caption.ifBlank { "This is your caption" }.split(Regex("\\s+"))
                val sample = when (options.captionLayout) { "oneWord" -> words.first(); "short" -> words.take(3).joinToString(" "); else -> words.take(7).joinToString(" ") }
                val position = when (options.placement) {
                    "top" -> Alignment.TopCenter; "middle" -> Alignment.Center; else -> Alignment.BottomCenter
                }
                Text(sample, color = if (options.keywordHighlight || options.style.contains("highlight")) ConcatColors.accent else Color.White,
                    fontWeight = FontWeight.Bold, fontSize = 14.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.align(position).padding(top = 55.dp, bottom = 15.dp, start = 6.dp, end = 6.dp)
                        .background(Color.Black.copy(alpha = .8f)).padding(5.dp))
            }
            if (options.autoEmoji || options.emoji.isNotBlank())
                Text(options.emoji.ifBlank { "💡" }, modifier = Modifier.align(Alignment.Center).padding(bottom = 45.dp), fontSize = 20.sp)
            if (options.progress) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(.65f).height(4.dp).background(ConcatColors.accent))
        }
    }
    Text(if (options.podcast != null) "Main-camera frame; tap Native sample for the actual two-camera layout." else if (bitmap != null) stringResource(R.string.phoneAiClip_sourceFrameWithEstimatedOverlays) else stringResource(R.string.phoneAiClip_sourcePreviewIsAvailableAfter), color = ConcatColors.fgMuted)
    if (source != null && !source.startsWith("content://") && java.io.File(source).isFile) {
        OutlinedButton(enabled = enabled && !nativeRunning, onClick = { request++ }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.phoneAiClip_nativeSample))
        }
        if (nativeRunning) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (nativeError) Text(stringResource(R.string.phoneAiClip_nativeSampleError), color = ConcatColors.warn)
        nativeFrame?.let {
            Text(stringResource(R.string.phoneAiClip_nativeSampleExplanation), color = ConcatColors.fgMuted)
            Image(it.asImageBitmap(), contentDescription = stringResource(R.string.phoneAiClip_nativeSample),
                modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp), contentScale = ContentScale.Fit)
        }
    }
}

@Composable
internal fun MomentCorrectionDialog(moment: MomentCandidate, actual: MomentCandidate, lines: List<SpeechLine>, saved: MomentDraft?, position: Double,
    onSeek: (Double) -> Unit, onPlay: () -> Unit, onClose: () -> Unit, onSave: (MomentDraft) -> Unit) {
    var title by remember(moment.id) { mutableStateOf(saved?.title ?: moment.title) }
    var corrections by remember(moment.id) { mutableStateOf(saved?.corrections.orEmpty()) }
    val draft = MomentDraft(title, corrections, saved?.renderOverride, saved?.editChoice ?: "none")
    val items = remember(lines, actual, draft) { captionEditItems(lines, actual.start, actual.end, draft) }
    var picked by remember { mutableStateOf<CaptionEditKey?>(null) }
    var text by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onClose, title = { Text(stringResource(R.string.phoneAiClip_editMoment)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title, { title = it.take(100) }, label = { Text(stringResource(R.string.phoneAiClip_openingTitle)) }, modifier = Modifier.fillMaxWidth())
            TextButton(onClick = onPlay) { Text(stringResource(R.string.phoneAiClip_loopMoment)) }
            Text(stringResource(R.string.phoneAiClip_tapAWordOrSegment), color = ConcatColors.fgMuted)
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 210.dp)) {
                items(items.size) { i ->
                    val item = items[i]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { picked = item.key; text = item.text.take(200); onSeek(item.start) }, modifier = Modifier.weight(1f)) {
                            Text("%.2fs · %s".format(item.start, item.text.ifBlank { "[removed]" }),
                                color = if (position >= item.start && position < item.end) ConcatColors.accent else ConcatColors.fg)
                        }
                        if (item.key in corrections) TextButton(onClick = { corrections = corrections - item.key; picked = null }) { Text(stringResource(R.string.phoneAiClip_reset)) }
                    }
                }
            }
            if (picked != null) {
                OutlinedTextField(text, { text = it.take(200) }, label = { Text(stringResource(R.string.phoneAiClip_correctText)) }, modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.phoneAiClip_correctedWordTiming), color = ConcatColors.fgMuted, style = ConcatType.label)
                Row {
                    TextButton(onClick = { picked?.let { corrections = corrections + (it to text) }; picked = null }) { Text(stringResource(R.string.phoneAiClip_apply)) }
                    TextButton(onClick = { picked?.let { corrections = corrections + (it to "") }; picked = null }) { Text(stringResource(R.string.phoneAiClip_removeWord)) }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { onSave(MomentDraft(title, picked?.let { corrections + (it to text) } ?: corrections, saved?.renderOverride, saved?.editChoice ?: "none")) }) { Text(stringResource(R.string.phoneAiClip_save)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.phoneAiClip_cancel)) } })
}
