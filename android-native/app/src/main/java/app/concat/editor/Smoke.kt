// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor

import android.util.Log
import app.concat.editor.api.Commands
import app.concat.editor.ai.jobs.ClipJobStatus
import app.concat.editor.ai.jobs.ClipJobStep
import app.concat.editor.ai.jobs.projectClipJob
import app.concat.editor.media.ProjectArchive
import app.concat.editor.media.sourceVideoFormat
import app.concat.editor.media.smokeMuxDownloadedTracks
import app.concat.editor.api.ClipKind
import app.concat.editor.api.CaptionSegment
import app.concat.editor.ui.editor.SpeechLine
import app.concat.editor.ui.editor.TimedSpeechWord
import app.concat.editor.ui.editor.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONArray
import app.concat.editor.export.ExportChoice
import app.concat.editor.export.ExportQuality
import app.concat.editor.export.ExportState
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The export CI's emulators drive (scripts/ci/smoke-android.sh --export):
 * only in a build made with `-Psmoke=true`, and only when a clip named
 * `smoke-export.*` waits in the app's files folder or its media folder.
 * It makes a project, imports the clip, puts it on the timeline and exports
 * it through the same calls the screens make, then says how it ended in
 * the log under the tag the script reads.
 */
object Smoke {
    private const val TAG = "concat"
    private var ran = false

    /** Once a process, from the activity's first start. */
    fun run(app: ConcatApplication) {
        if (!BuildConfig.SMOKE || ran) return
        ran = true
        // Asking for the files folder makes it, which the script waits for.
        val files = app.getExternalFilesDir(null)
        val folders = listOfNotNull(files, app.externalMediaDirs.firstOrNull())
        val clip = folders.firstNotNullOfOrNull { folder ->
            folder.listFiles()?.firstOrNull { it.isFile && it.nameWithoutExtension == "smoke-export" }
        }
        if (clip == null) {
            Log.i(TAG, "smoke: no smoke-export clip in ${folders.joinToString()}; an ordinary launch")
            return
        }
        app.scope.launch {
            try {
                // Exercise the bundled resolver executable offline, without a media request.
                val downloader = com.yausername.youtubedl_android.YoutubeDL.getInstance()
                downloader.init(app)
                val version = downloader.execute(com.yausername.youtubedl_android.YoutubeDLRequest("https://www.youtube.com/").apply {
                    addOption("--no-config")
                    addOption("--no-plugin-dirs")
                    addOption("--no-remote-components")
                    addOption("--version")
                }).out.trim()
                check(Regex("""[0-9]{4}\.[0-9]{2}\.[0-9]{2}.*""").matches(version)) { "Bundled media resolver failed." }
                Log.i(TAG, "smoke: bundled offline media resolver ready ($version)")
                val transcribers = app.api.models().transcribers
                mapOf("tiny-q5_1" to 32152673L, "base-q5_1" to 59707625L, "small-q5_1" to 190085487L).forEach { (id, size) ->
                    check(transcribers.any { it.id == id && !it.englishOnly && it.sizeBytes == size }) { "Missing multilingual Q5_1 speech model: $id" }
                }
                check(transcribers.any { it.id == "tiny.en" && it.englishOnly })
                check(transcribers.size >= 33 && transcribers.map { it.id }.distinct().size == transcribers.size)
                mapOf("medium-q5_0" to 539212467L, "large-v3-turbo-q5_0" to 574041195L,
                    "large-v3-q5_0" to 1081140203L, "large-v1" to 3094623691L).forEach { (id,size) ->
                    check(transcribers.any { it.id==id && it.sizeBytes==size && !it.englishOnly }) { "Missing Whisper model $id" }
                }
                check(transcribers.any { it.id=="medium.en-q5_0" && it.englishOnly })
                Log.i(TAG, "smoke: shared native multilingual Q5_1 model registry passed")
                Log.i(TAG, "smoke: exporting ${clip.absolutePath}")
                File(app.projectsDir, "smoke").deleteRecursively()
                val path = app.api.createProject(app.projectsDir.absolutePath, "smoke", 1080, 1920, 30)
                val imported = app.api.import(path, clip.absolutePath)
                val media = imported.media.firstOrNull { it.path == clip.absolutePath } ?: imported.media.first()
                val original = app.api.apply(path, Commands.addClipsInSequence(listOf(media.id), 0.0))
                app.api.save(path)
                val sourceClip = original.clips.first { it.kind == ClipKind.Video }
                // Verify the actual native selected-source decode (not an HTTP mock).
                val pcm = File.createTempFile("smoke-audio-", ".pcm", app.cacheDir)
                try {
                    app.api.captionsAudioChunk(path, sourceClip.id, 0.0, 0.5, pcm.absolutePath)
                    check(pcm.length() == 8000L * 4L) { "Native decode sample count mismatch." }
                } finally { pcm.delete() }
                val outputName = "smoke-moment-${System.currentTimeMillis()}"
                val target = app.api.createProject(app.projectsDir.absolutePath, outputName, 1080, 1920, 30)
                check(target != path)
                val outputMedia = app.api.import(target, clip.absolutePath)
                val mediaId = outputMedia.createdId ?: outputMedia.media.first().id
                val lane = outputMedia.tracks.first().id
                var output = app.api.apply(target, JSONObject().put("op", "addMomentRanges").put("mediaId", mediaId)
                    .put("trackId", lane).put("start", 0.0)
                    .put("ranges", JSONArray().put(JSONArray().put(0.5).put(1.0))))
                val cut = output.clips.first { it.kind == ClipKind.Video }
                check(kotlin.math.abs(cut.sourceStart - 0.5) < 0.001 && kotlin.math.abs(cut.duration - 1.0) < 0.001)
                // Native muted, bounded B-roll on its own lane.
                val overlayLane = app.api.apply(target, Commands.addTrack(bottom = false))
                val overlayId = overlayLane.createdId ?: overlayLane.tracks.last().id
                val overlayView = app.api.apply(target, Commands.addClip(mediaId, overlayId, 0.3, ripple = false))
                val overlay = overlayView.clip(overlayView.createdId) ?: error("Smoke B-roll clip missing.")
                output = app.api.apply(target, Commands.batch(listOf(
                    Commands.updateClip(overlay.id, JSONObject().put("muted", true).put("volume", 0.0)),
                    Commands.trimClip(overlay.id, "end", 0.3 - overlay.duration, ripple = false))))
                check(output.clip(overlay.id)?.muted == true && output.duration <= 1.001)
                // Deliberately supplied test words (not an ASR accuracy claim).
                val window = captionWindow(listOf(SpeechLine(0.6, 1.4, "Smoke test", listOf(
                    TimedSpeechWord(0.6, 0.9, "Smoke"), TimedSpeechWord(0.95, 1.4, "test")))), 0.5, 1.0)
                val segments = window.map { line -> CaptionSegment(line.start, line.end, line.text,
                    JSONArray().apply { line.words.forEach { word ->
                        put(JSONObject().put("start", word.start).put("end", word.end).put("text", word.text))
                    } }) }
                output = app.api.captionsPlace(target, cut.id, segments, "bottom", "medium", "concat.citrus", null)
                check(output.tracks.any { it.captions != null }) { "Native caption lane missing." }
                output = app.api.apply(target, Commands.batch(listOf(
                    Commands.setClipKey(cut.id, "scale", 0.0, 1.0),
                    Commands.setClipKey(cut.id, "scale", 1.0, 1.08))))
                check(output.clip(cut.id)?.keys?.get("scale")?.size == 2)
                val withBar = app.api.apply(target, Commands.addShapeClip(0.0,
                    JSONObject().put("kind", "square").put("width", 0.050625).put("height", 0.009)
                        .put("fill", "#C6F43C").put("stroke", ""), "Progress", 1.0))
                val bar = withBar.createdId ?: error("Smoke progress bar missing.")
                output = app.api.apply(target, Commands.batch(listOf(
                    Commands.setClipTransform(bar, 1.0, -0.4455, 0.46, 0.0),
                    Commands.setClipKey(bar, "stretchX", 0.0, 0.1),
                    Commands.setClipKey(bar, "stretchX", 1.0, 10.0),
                    Commands.setClipKey(bar, "offsetX", 0.0, -0.4455),
                    Commands.setClipKey(bar, "offsetX", 1.0, 0.0))))
                check(output.clip(bar)?.kind == ClipKind.Shape)
                applyBrollRibbon(app.api, target, .3, .3, output.fps, output.width.toDouble() / output.height)
                val styled = applyOpeningTitle(app.api, target, 1.0, "concat.paper", "Native title")
                check(styled.clips.any { it.kind == ClipKind.Text && it.text?.optString("content") == "Native title" &&
                    it.keys["rotation"].orEmpty().size >= 2 && it.keys["opacity"].orEmpty().size >= 3 })
                app.api.save(target)
                app.api.close(target, save = false)
                val restored = app.api.open(target)
                check(restored.clip(cut.id)?.keys?.get("scale")?.size == 2)
                check(restored.tracks.any { it.captions != null })
                check(restored.clip(bar)?.kind == ClipKind.Shape && restored.clip(overlay.id)?.muted == true)
                check(app.api.get(path).clip(sourceClip.id) == original.clip(sourceClip.id)) { "Source changed." }
                Log.i(TAG, "smoke: add-ons native source decode, separate range, B-roll, captions, progress shape, keyframes and reopen passed")
                // Exercise the same headless native batch controller used by the persisted queue.
                // Seed real-shaped timed ASR data, not an external AI model or credentials.
                withContext(Dispatchers.Main) {
                    val source = checkNotNull(AutoClipSource.capture(original, sourceClip.id))
                    val candidate = MomentCandidate(.5, 1.5, "Tips penting", 90, "Original title", hookReorder = .9 to 1.3)
                    val timed = listOf(SpeechLine(.6, 1.3, "Tips penting",
                        listOf(TimedSpeechWord(.6, .85, "Tips"), TimedSpeechWord(.9, 1.3, "penting"))))
                    val opts = defaultClipOptions().copy(export = false, captions = true, aspect = "portrait", title = true, progress = true, hookZoom = true,
                        autoEmoji = true, resolution = 720, fps = 30, style = "concat.electric")
                    val recentsBefore = app.api.listProjects().map { it.path }
                    val previewAt = maxOf(0.0, (media.duration ?: 2.0) - .9)
                    val sample = renderAiClipNativePreview(app, clip.absolutePath, previewAt, opts, "Native sample", "Smoke test")
                    try {
                        val control = renderAiClipNativePreview(app, clip.absolutePath, previewAt,
                            opts.copy(captions = false, title = false, progress = false, autoEmoji = false), "", "")
                        try {
                            check(sample.width == control.width && sample.height == control.height)
                            val pixels = sample.width * sample.height
                            val a = IntArray(pixels); val b = IntArray(pixels)
                            sample.getPixels(a, 0, sample.width, 0, 0, sample.width, sample.height)
                            control.getPixels(b, 0, control.width, 0, 0, control.width, control.height)
                            val affected = a.indices.count { k ->
                                listOf(0, 8, 16).sumOf { shift ->
                                    kotlin.math.abs((a[k] ushr shift and 255) - (b[k] ushr shift and 255))
                                } > 48
                            }
                            check(affected > 100) { "Native styled preview did not change enough pixels." }
                        } finally { control.recycle() }
                    } finally { sample.recycle() }
                    check(app.api.listProjects().map { it.path } == recentsBefore) { "Native style preview polluted project history." }
                    Log.i(TAG, "smoke: transient native style preview preserves original project history")
                    val draft = MomentDraft("Corrected title", mapOf(CaptionEditKey(0, 0) to "Info"),
                        opts.copy(background = "color", backgroundColor = "#102438", sourceVolume = 50).forTemplate(), "hook")
                    val checkpoint = AutoClipReviewStore.forProject(app.filesDir, path)
                    withContext(Dispatchers.IO) {
                        checkpoint.save(AutoClipState(source = source, lines = timed, candidates = listOf(candidate),
                            selected = setOf(candidate.id), drafts = mapOf(candidate.id to draft), jobOptions = opts))
                    }
                    val owner = "smoke-headless"
                    check(app.analysis.begin(owner) {})
                    val controller = AutoClipViewModel(app, path, owner)
                    try {
                        val loaded = withTimeout(30_000) { controller.state.first { !it.running } }
                        check(loaded.drafts[candidate.id] == draft)
                        controller.separateOutputs(null, listOf(candidate), false, opts.captions, opts.style, opts.placement,
                            opts.title, opts.watermark, opts.zoom, optionsOverride = opts)
                        val finished = withTimeout(60_000) { controller.state.first { !it.running } }
                        check(finished.error == null) { finished.error.orEmpty() }
                        check(finished.batch == null && finished.outputs.size == 1)
                        val batchPath = finished.outputs.single().project
                        val batchView = app.api.open(batchPath)
                        try {
                            check(batchView.clips.any { it.kind == ClipKind.Video && it.keys["scale"].orEmpty().size >= 2 })
                            val sourceSlices = batchView.clips.filter { it.kind == ClipKind.Video }.sortedBy { it.start }
                            check(sourceSlices.size == 3 && kotlin.math.abs(sourceSlices.first().sourceStart - (source.offset + .9)) < .04) { "Native editorial hook reorder failed" }
                            check(sourceSlices.all { kotlin.math.abs(it.volume - 0.5) < 0.001 }) { "Quick Edit volume not applied to native output" }
                            check(batchView.tracks.any { it.captions != null })
                            check(batchView.clips.any { it.kind == ClipKind.Shape })
                            check(batchView.clips.any { it.kind == ClipKind.Text && it.text?.optString("content") == "Corrected title" &&
                                it.keys["scale"].orEmpty().size >= 3 && it.keys["opacity"].orEmpty().size >= 3 })
                        } finally { app.api.close(batchPath, save = false) }
                        check(app.api.get(path).clip(sourceClip.id) == sourceClip)
                        controller.flushReview()
                        check(withContext(Dispatchers.IO) { checkpoint.load().outputs.size } == 1)
                        Log.i(TAG, "smoke: headless AI Clip batch, saved word correction, native keyframes and durable receipt passed")
                    } finally {
                        if (!controller.state.value.running) controller.releaseQueueController()
                        app.analysis.finish(owner)
                    }
                    // P0 regression: remove the original timeline clip, then close its project.
                    // The analysis and source asset must still create a standalone native project.
                    val detachedPath = app.api.createProject(app.projectsDir.absolutePath, "smoke-detached-${System.nanoTime()}", 1080, 1920, 30)
                    val detachedMedia = app.api.import(detachedPath, clip.absolutePath)
                    val detachedId = checkNotNull(detachedMedia.createdId)
                    val detachedView = app.api.apply(detachedPath, JSONObject().put("op", "addMomentRanges")
                        .put("mediaId", detachedId).put("trackId", detachedMedia.tracks.first().id).put("start", 0.0)
                        .put("ranges", JSONArray().put(JSONArray().put(0.0).put(2.0))))
                    val detachedClip = detachedView.clips.single { it.kind == ClipKind.Video }
                    val detachedSource = checkNotNull(AutoClipSource.capture(detachedView, detachedClip.id))
                    val detachedStore = AutoClipReviewStore.forProject(app.filesDir, detachedPath)
                    val detachedOptions = plainClipOptions()
                    val invalidMoment = MomentCandidate(.1, .101, "Subframe", 65)
                    val overlappingMoment = MomentCandidate(.8, 1.8, "Overlapping", 75)
                    withContext(Dispatchers.IO) {
                        detachedStore.save(AutoClipState(source = detachedSource, candidates = listOf(candidate, invalidMoment, overlappingMoment), lines = timed,
                            sourceIdentity = SourceAssetIdentity.read(clip), selected = setOf(candidate.id)))
                    }
                    app.api.apply(detachedPath, Commands.removeClips(listOf(detachedClip.id)))
                    app.api.save(detachedPath)
                    check(app.api.get(detachedPath).clips.none { it.id == detachedClip.id })
                    app.api.close(detachedPath, save = false)
                    val detachedOwner = "smoke-detached"
                    check(app.analysis.begin(detachedOwner) {})
                    val detachedController = AutoClipViewModel(app, detachedPath, detachedOwner)
                    try {
                        val loaded = withTimeout(30_000) { detachedController.state.first { !it.running } }
                        check(loaded.candidates.first() == candidate && loaded.analysisId.isNotBlank())
                        val advancedReady = CompletableDeferred<String>()
                        detachedController.separateOutputs(null, listOf(candidate), false, false, detachedOptions.style,
                            detachedOptions.placement, false, "", false, optionsOverride = detachedOptions,
                            onEditableReady = { advancedReady.complete(it) })
                        val finished = withTimeout(60_000) { detachedController.state.first { !it.running } }
                        check(finished.error == null && finished.batch == null) { finished.error.orEmpty() }
                        val readyPath = withTimeout(5_000) { advancedReady.await() }
                        check(readyPath == finished.outputs.single().project && readyPath != detachedPath)
                        val detachedOutput = app.api.open(readyPath)
                        try {
                            val cut = detachedOutput.clips.single { it.kind == ClipKind.Video }
                            check(kotlin.math.abs(cut.sourceStart - .5) < .04 && kotlin.math.abs(cut.duration - 1.0) < .04)
                            check(detachedOutput.clips.all { it.kind == ClipKind.Video }) { "Plain output must not add decoration clips" }
                            check(detachedOutput.tracks.none { it.captions != null }) { "Plain output must not add captions" }
                            val format = sourceVideoFormat(app.api.request(JSONObject().put("method", "media.probe").put("path", clip.absolutePath)) as JSONObject)
                            check(detachedOutput.width == format.width && detachedOutput.height == format.height)
                            check(kotlin.math.abs(detachedOutput.fps - format.rateNum.toDouble() / format.rateDen) < 1e-6)
                        } finally { app.api.close(finished.outputs.single().project, save = false) }
                        check(withContext(Dispatchers.IO) {
                            AutoClipReviewStore.forAnalysis(app.filesDir, loaded.analysisId).load().outputs.size == 1
                        })
                        detachedController.separateOutputs(null, listOf(invalidMoment, candidate, overlappingMoment),
                            false, false, detachedOptions.style, detachedOptions.placement, false, "", false,
                            optionsOverride = detachedOptions)
                        val partial = withTimeout(60_000) { detachedController.state.first { !it.running } }
                        check(partial.outputs.size == 2 && partial.editableOutput(candidate.id)?.project == readyPath)
                        val partialBatch = requireNotNull(partial.batch)
                        check(partialBatch.completed == setOf(candidate.id, overlappingMoment.id) &&
                            partialBatch.failures.keys == setOf(invalidMoment.id))
                        check(detachedStore.load().batch == partial.batch)
                        detachedController.resumeBatch(null, invalidMoment.id)
                        val retried = withTimeout(60_000) { detachedController.state.first { !it.running } }
                        check(retried.outputs == partial.outputs && retried.batch?.failures?.keys == setOf(invalidMoment.id))
                        Log.i(TAG, "smoke: overlapping separate outputs and durable per-moment batch failure passed")
                        Log.i(TAG, "smoke: P0 review and native separate output survive original timeline deletion and close")
                        Log.i(TAG, "smoke: P2 plain native Advanced Edit handoff preserves source format without captions or overlays")
                    } finally {
                        if (!detachedController.state.value.running) detachedController.releaseQueueController()
                        app.analysis.finish(detachedOwner)
                    }
                    // Real native multi-slot layout and a manually synced second angle.
                    // Keep the original batch receipt isolated for the queue re-export test.
                    val cameraFile = File(app.cacheDir, "smoke-second-angle-${System.nanoTime()}.mp4")
                    clip.copyTo(cameraFile)
                    val layoutName = "smoke-layout-${System.nanoTime()}"
                    val layoutPath = app.api.createProject(app.projectsDir.absolutePath, layoutName, 1080, 1920, 30)
                    val layoutMedia = app.api.import(layoutPath, clip.absolutePath)
                    val layoutId = layoutMedia.createdId ?: layoutMedia.media.first().id
                    val layoutView = app.api.apply(layoutPath, JSONObject().put("op", "addMomentRanges")
                        .put("mediaId", layoutId).put("trackId", layoutMedia.tracks.first().id).put("start", 0.0)
                        .put("ranges", JSONArray().put(JSONArray().put(0.0).put(0.5))))
                    val lead = layoutView.clips.single { it.kind == ClipKind.Video }
                    val splitView = applyPodcastSplit(app.api, layoutPath, layoutView, listOf(lead), PodcastSplit(cameraFile.absolutePath, 0.1))
                    val camera = splitView.clips.single { it.kind == ClipKind.Video && it.id != lead.id }
                    check(camera.trackId != lead.trackId && camera.muted && camera.volume == 0.0)
                    check(kotlin.math.abs(camera.sourceStart - 0.1) < .04 && camera.offsetY > .2 && checkNotNull(splitView.clip(lead.id)).offsetY < -.2)
                    app.api.apply(layoutPath, Commands.batch(listOf(
                        Commands.setMediaPlaceholder(lead.mediaId, true), Commands.setMediaPlaceholder(camera.mediaId, true))))
                    app.api.save(layoutPath)
                    val card = app.api.saveTemplate(layoutPath, layoutName)
                    app.api.close(layoutPath, save = false)
                    check(card.slots.size == 2)
                    val binding = NativeTemplatePlan(card.path, card.name, nativeTemplateDigest(card.path), card.slots.map { slot ->
                        NativeSlotBinding(slot.mediaId, slot.name, slot.kind, slot.seconds,
                            if (slot.mediaId == lead.mediaId) "primary" else "camera",
                            if (slot.mediaId == lead.mediaId) "" else cameraFile.absolutePath,
                            if (slot.mediaId == lead.mediaId) 0.0 else 0.1)
                    })
                    val filled = instantiateMomentTemplate(app.api, app.projectsDir.absolutePath, layoutName + "-filled",
                        binding, clip.absolutePath, PlannedMoment(candidate.id, 0.5, 1.0, 0.0), 50) {}
                    try {
                        val primary = filled.primary.single()
                        val secondAngle = filled.view.clips.single { it.kind == ClipKind.Video && it.id != primary.id }
                        check(kotlin.math.abs(primary.sourceStart - .5) < .04 && kotlin.math.abs(primary.volume - .5) < .001)
                        check(kotlin.math.abs(secondAngle.sourceStart - .6) < .04 && secondAngle.muted && secondAngle.volume == 0.0)
                        check(primary.trackId != secondAngle.trackId && primary.offsetY < -.2 && secondAngle.offsetY > .2)
                        check(kotlin.math.abs(primary.duration - .5) < .001 && kotlin.math.abs(secondAngle.duration - .5) < .001)
                        app.api.save(filled.path)
                    } finally { app.api.close(filled.path, save = false) }
                    val reopenedLayout = app.api.open(filled.path)
                    try { check(reopenedLayout.clips.count { it.kind == ClipKind.Video } == 2) }
                    finally { app.api.close(filled.path, save = false) }
                    check(app.api.get(path).clip(sourceClip.id) == sourceClip)
                    Log.i(TAG, "smoke: native multi-slot layout, exact source bindings, two-camera split and reopen passed")
                    // Unlike the controller-only smoke, this exercises the persisted queue claim,
                    // native project recovery, MediaStore publication, and edited-project re-export.
                    val queue = app.clipQueue
                    val jobId = queue.smokeEnqueueReview(path, clip, opts)
                    suspend fun awaitJob() {
                        val job = withTimeout(90_000) { queue.jobs.first { jobs -> jobs.any { it.id == jobId &&
                            it.status in setOf(ClipJobStatus.COMPLETE, ClipJobStatus.FAILED, ClipJobStatus.PAUSED) } }.first { it.id == jobId } }
                        check(job.status == ClipJobStatus.COMPLETE) { "Queue ${job.id}: ${job.status} / ${job.stage} / ${job.error.ifBlank { "(no error recorded)" }}" }
                        withTimeout(10_000) { queue.running.first { !it } }
                    }
                    awaitJob()
                    val first = withContext(Dispatchers.IO) { checkpoint.load().outputs.single() }
                    check(first.published.isNotBlank() && first.matchesPublishedRevision(projectRevision(File(first.project))))
                    val edited = app.api.open(first.project)
                    app.api.apply(first.project, Commands.addTextClip(0.0,
                        Commands.textStyle("Updated after export", 0.05, "#FFFFFF"), duration = .5))
                    app.api.save(first.project)
                    app.api.close(first.project, save = false)
                    check(!first.matchesPublishedRevision(projectRevision(File(first.project))))
                    withContext(Dispatchers.IO) {
                        val saved = checkpoint.load()
                        checkpoint.save(saved.copy(jobOptions = opts.copy(resolution = 480, quality = "Smaller")))
                    }
                    queue.exportSelected(jobId)
                    awaitJob()
                    val latest = withContext(Dispatchers.IO) { checkpoint.load().outputs.single() }
                    check(latest.project == first.project && latest.published != first.published)
                    check(latest.matchesPublishedRevision(projectRevision(File(latest.project))))
                    check(latest.publishedSettings == "480:${opts.fps}:Smaller")
                    check(app.contentResolver.openFileDescriptor(android.net.Uri.parse(latest.published), "r")?.use { it.statSize > 0 } == true)
                    val metadata = android.media.MediaMetadataRetriever()
                    try {
                        metadata.setDataSource(app, android.net.Uri.parse(latest.published))
                        val width = requireNotNull(metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)).toInt()
                        val height = requireNotNull(metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)).toInt()
                        check(minOf(width, height) == 480) { "Re-export ignored the requested resolution." }
                    } finally { metadata.release() }
                    Log.i(TAG, "smoke: persistent queue MP4 publication and revision-aware re-export passed")
                    // Round-trip a real native project and ensure the media points to the restored folder.
                    val zip = java.io.ByteArrayOutputStream()
                    ProjectArchive.backup(app.api, latest.project, zip)
                    val restoredPath = ProjectArchive.restore(app.api, app.projectsDir, zip.toByteArray().inputStream())
                    val restoredProject = app.api.open(restoredPath)
                    try {
                        check(restoredProject.clips.size > edited.clips.size)
                        check(restoredProject.media.all { it.path.isBlank() || (it.path.startsWith(restoredPath + "/") && File(it.path).isFile) })
                    } finally { app.api.close(restoredPath, save = false) }
                    Log.i(TAG, "smoke: native project archive restore and media relink passed")
                    val speechFixture = folders.firstNotNullOfOrNull { folder ->
                        folder.listFiles()?.firstOrNull { it.isFile && it.nameWithoutExtension == "smoke-asr" }
                    }
                    if (speechFixture != null) {
                        smokeMuxDownloadedTracks(speechFixture, app.cacheDir)
                        Log.i(TAG, "smoke: Android H264/AAC split-track mux and sample preservation passed")
                        val speechJobId = queue.smokeEnqueueSource(speechFixture)
                        val result = withTimeout(420_000) {
                            queue.jobs.first { jobs -> jobs.any { it.id == speechJobId &&
                                it.status in setOf(ClipJobStatus.COMPLETE, ClipJobStatus.FAILED, ClipJobStatus.PAUSED) } }
                                .first { it.id == speechJobId }
                        }
                        check(result.status == ClipJobStatus.COMPLETE) { "Speech queue: ${result.status} / ${result.stage} / ${result.error.ifBlank { "(no error recorded)" }}" }
                        withTimeout(10_000) { queue.running.first { !it } }
                        val review = withContext(Dispatchers.IO) { AutoClipReviewStore.forProject(app.filesDir, result.project).load() }
                        check(review.language == "id" && review.speechModel == "tiny-q5_1")
                        check(review.lines.any { it.text.isNotBlank() } && review.candidates.isNotEmpty())
                        check(review.speakersAnalyzed) { "Real speaker-analysis checkpoint was not saved" }
                        check(review.speechMetrics?.model == "tiny-q5_1") { "Real ASR metrics were not saved" }
                        // Synthesized single-voice speech is an execution fixture, not a diarization accuracy benchmark.
                        Log.i(TAG, "smoke: real local speaker inference and ASR metrics persisted")
                        check(app.api.models().transcribers.any { it.id == "tiny-q5_1" && it.downloaded })
                        check(review.outputs.any { output ->
                            output.published.isNotBlank() && app.contentResolver.openFileDescriptor(android.net.Uri.parse(output.published), "r")
                                ?.use { it.statSize > 0 } == true
                        })
                        Log.i(TAG, "smoke: real multilingual Whisper model download, Indonesian ASR, ranking and queue export passed")
                        // Submit a real native-editor source, not a gallery/link
                        // import. Select the SECOND clip with a nonzero source
                        // offset and edit a different native project while
                        // the process-owned analysis is running.
                        val sourceView = app.api.open(result.project)
                        val original = requireNotNull(review.source)
                        val frame = 1.0 / sourceView.fps
                        val beforeIds = sourceView.clips.map { it.id }.toSet()
                        val changed = app.api.apply(result.project, JSONObject().put("op", "addMomentRanges")
                            .put("mediaId", original.media).put("trackId", original.track).put("start", sourceView.duration)
                            .put("ranges", JSONArray().put(JSONArray().put(original.offset + frame).put(original.length - 2 * frame))))
                        val selectedClip = changed.clips.single { it.id !in beforeIds }
                        val exact = requireNotNull(AutoClipSource.capture(changed, selectedClip.id))
                        check(exact.offset > original.offset && exact.clip != original.clip)
                        app.api.save(result.project)
                        app.api.close(result.project, save = false)
                        // Reset queues an asynchronous review write. Drain that
                        // write before handing the project to a different owner.
                        val handoff = AutoClipViewModel(app, result.project, "smoke-editor-handoff")
                        withTimeout(10_000) { handoff.state.first { !it.running } }
                        check(handoff.state.value.analysisId == result.reviewId)
                        handoff.reset()
                        handoff.flushReview()
                        check(handoff.state.value.source == null)
                        handoff.releaseQueueController()
                        check(AutoClipReviewStore.forProject(app.filesDir, result.project).load().source == null)
                        check(queue.review(result)?.source == original)
                        val editorJob = projectClipJob(result.project, "Editor background source", exact,
                            requireNotNull(review.assetFile()).absolutePath,
                            result.config.copy(automatic = false, render = defaultClipOptions()))
                        val backgroundId = requireNotNull(queue.submitProject(editorJob))
                        val transcribing = withTimeout(90_000) {
                            queue.jobs.first { records -> records.any { it.id == backgroundId &&
                                (it.step.ordinal >= ClipJobStep.TRANSCRIPT.ordinal || it.status in
                                    setOf(ClipJobStatus.FAILED, ClipJobStatus.PAUSED, ClipJobStatus.REVIEW)) } }
                                .first { it.id == backgroundId }
                        }
                        check(transcribing.status == ClipJobStatus.RUNNING && transcribing.step == ClipJobStep.TRANSCRIPT) {
                            "Background job did not enter transcription: ${transcribing.status} / ${transcribing.stage}"
                        }
                        check(queue.running.value && queue.isLocked(result.project))
                        check(!queue.isLocked(first.project))
                        val other = app.api.open(first.project)
                        try {
                            val otherEdit = app.api.apply(first.project, Commands.addTextClip(0.0,
                                Commands.textStyle("Edited during background analysis", 0.05, "#FFFFFF"), duration = .5))
                            check(otherEdit.clips.size == other.clips.size + 1)
                            app.api.save(first.project)
                        } finally { app.api.close(first.project, save = false) }
                        val backgroundResult = withTimeout(420_000) {
                            queue.jobs.first { records -> records.any { it.id == backgroundId &&
                                it.status in setOf(ClipJobStatus.REVIEW, ClipJobStatus.FAILED, ClipJobStatus.PAUSED) } }
                                .first { it.id == backgroundId }
                        }
                        check(backgroundResult.status == ClipJobStatus.REVIEW) { "Background editor queue: ${backgroundResult.status}: ${backgroundResult.error}" }
                        withTimeout(10_000) { queue.running.first { !it } }
                        val backgroundReview = requireNotNull(queue.review(backgroundResult))
                        check(backgroundReview.source == exact && backgroundReview.analysisId == editorJob.reviewId)
                        check(backgroundReview.lines.isNotEmpty() && backgroundReview.candidates.isNotEmpty() && backgroundReview.outputs.isEmpty())
                        check(queue.review(result)?.source == original)
                        val unchanged = app.api.open(result.project)
                        try { check(exact.matches(unchanged) && unchanged.clip(original.clip) == changed.clip(original.clip)) }
                        finally { app.api.close(result.project, save = false) }
                        Log.i(TAG, "smoke: editor background queue preserves selected source and concurrent native project edits")

                        // Capture a fresh window, remove it before the queue claims
                        // it and force a Whisper cache miss with a distinct offset.
                        val beforeDetach = app.api.open(result.project)
                        val staged = app.api.apply(result.project, JSONObject().put("op", "addMomentRanges")
                            .put("mediaId", original.media).put("trackId", original.track).put("start", beforeDetach.duration)
                            .put("ranges", JSONArray().put(JSONArray().put(original.offset + 2 * frame).put(original.length - 3 * frame))))
                        val stagedId = requireNotNull(staged.createdId)
                        val detachedWindow = requireNotNull(AutoClipSource.capture(staged, stagedId))
                        app.api.apply(result.project, Commands.removeClips(listOf(stagedId)))
                        app.api.save(result.project)
                        app.api.close(result.project, save = false)
                        val detachedJob = projectClipJob(result.project, "Detached speech source", detachedWindow,
                            requireNotNull(review.assetFile()).absolutePath,
                            result.config.copy(automatic = false, render = defaultClipOptions()))
                        val detachedJobId = requireNotNull(queue.submitProject(detachedJob))
                        val detachedResult = withTimeout(420_000) {
                            queue.jobs.first { records -> records.any { it.id == detachedJobId &&
                                it.status in setOf(ClipJobStatus.REVIEW, ClipJobStatus.FAILED, ClipJobStatus.PAUSED) } }
                                .first { it.id == detachedJobId }
                        }
                        check(detachedResult.status == ClipJobStatus.REVIEW) { "Detached ASR: ${detachedResult.error}" }
                        withTimeout(10_000) { queue.running.first { !it } }
                        val restoredSpeech = requireNotNull(queue.review(detachedResult))
                        check(restoredSpeech.source == detachedWindow && restoredSpeech.lines.isNotEmpty() &&
                            restoredSpeech.speechMetrics?.model == "tiny-q5_1")
                        Log.i(TAG, "smoke: Whisper transcribed a saved source window without its original timeline item")

                    }
                }
                app.exports.dismiss()
                app.exports.start(target, outputName, 1080, 1920, ExportChoice(720, null, ExportQuality.Smaller)).getOrThrow()
                when (val end = app.exports.state.first { it is ExportState.Done || it is ExportState.Failed }) {
                    is ExportState.Done -> Log.i(TAG, "smoke: export finished: ${end.file} (${end.file.length()} bytes)")
                    is ExportState.Failed -> Log.e(TAG, "smoke: the export run failed: ${end.message}")
                    else -> Unit
                }
            } catch (error: Exception) {
                Log.e(TAG, "smoke: the export run failed: ${error.message}", error)
            }
        }
    }
}
