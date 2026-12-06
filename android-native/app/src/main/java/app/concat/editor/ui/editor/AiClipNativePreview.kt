// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import app.concat.editor.ConcatApplication
import app.concat.editor.api.ApiException
import app.concat.editor.api.CaptionSegment
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.export.ExportState
import app.concat.editor.media.sourceVideoFormat
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Render a real source-frame *style sample*, through the same native picture and
 * caption renderer as the output project. The sample caption has illustrative
 * timing; camera tracking and B-roll selection require the complete analysis and
 * are deliberately not simulated here. No network requests, exports, or recents
 * are created. The source file and any user's existing edit are never changed.
 */
internal suspend fun renderAiClipNativePreview(
    app: ConcatApplication, source: String, offset: Double, options: BatchOptions, title: String, caption: String,
): Bitmap {
    val file = File(source)
    require(file.isAbsolute && file.isFile && file.canRead()) { "Native sample needs a local video." }
    require(offset.isFinite() && offset >= 0.0)
    require(options.nativeTemplate == null) { "Native library layout is previewed in its editable output project." }
    val api = app.api
    check(!api.engine.isFake) { "Native renderer unavailable." }
    check(app.exports.state.value !is ExportState.Running) { "Export is busy." }
    val owner = "preview-" + UUID.randomUUID()
    val caller = currentCoroutineContext()[Job] ?: error("Preview has no lifecycle.")
    check(app.analysis.beginPreview(owner) { caller.cancel() }) { "Auto Clip is busy." }
    try {
        return withContext(Dispatchers.IO) {
            val base = Files.createTempDirectory(app.cacheDir.toPath(), "ai-clip-preview-").toFile()
            // Known before a blocking native call, so cancellation cannot lose the
            // cleanup path after creation and before obtaining the response.
            val project = File(base, "Preview").absolutePath
            try {
                fun checkIdle() {
                    check(app.exports.state.value !is ExportState.Running) { "Export is busy." }
                }
                checkIdle()
                val probe = api.request(JSONObject().put("method","media.probe").put("path",file.absolutePath)) as JSONObject
                val format = sourceVideoFormat(probe)
                val fps = if (options.fps > 0) options.fps.toDouble() else format.rateNum.toDouble()/format.rateDen
                val (width,height) = when (options.aspect) {
                    "portrait" -> 1080 to 1920
                    "landscape" -> 1920 to 1080
                    "square" -> 1080 to 1080
                    else -> format.width to format.height
                }
                val rateNum = if (options.fps > 0) options.fps.toLong() else format.rateNum
                val rateDen = if (options.fps > 0) 1L else format.rateDen
                check(api.createTemporaryProject(base,"Preview",width,height,rateNum,rateDen) == project)
                val imported = api.import(project,file.absolutePath)
                val media = imported.media.firstOrNull { it.id == imported.createdId }
                    ?: imported.media.firstOrNull { it.path == file.absolutePath }
                    ?: error("Source video not imported.")
                val total = requireNotNull(media.duration) { "Source video has no readable duration." }
                require(total.isFinite() && total >= 1.0/fps)
                val start = floor(offset.coerceAtMost((total-1.0/fps).coerceAtLeast(0.0))*fps)/fps
                val span = floor(minOf(3.0,total-start)*fps + 1e-8)/fps
                require(span >= 1.0/fps-1e-8)
                val lane = imported.tracks.firstOrNull()?.id ?: error("No preview picture lane.")
                val view = api.apply(project,JSONObject().put("op","addMomentRanges").put("mediaId",media.id)
                    .put("trackId",lane).put("start",0.0)
                    .put("ranges",JSONArray().put(JSONArray().put(start).put(span))))
                val clip = view.clips.firstOrNull { it.mediaId == media.id && it.kind == ClipKind.Video }
                    ?: error("No preview video clip.")
                options.podcast?.let { applyPodcastSplit(api, project, view, listOf(clip), it) }
                val length = clip.duration
                val at = minOf(.65,length*.5)
                if (options.background != "none") {
                    val background = JSONObject().put("kind", options.background)
                    if (options.background == "color") background.put("color", options.backgroundColor) else background.put("amount", 0.5)
                    api.apply(project, Commands.setTimelineBackground(view.timelineId, background))
                }
                val words = caption.ifBlank { "This is your caption" }.trim().split(Regex("\\s+"))
                    .filter { it.isNotEmpty() }.take(8)
                // Only this private sample uses illustrative times, never real ASR
                // checkpoints, edited captions or output project receipts.
                val sampleWords = words.mapIndexed { i, text ->
                    TimedSpeechWord(i * length/words.size,(i+1)*length/words.size,text,options.keywordHighlight && isClipKeyword(text))
                }
                val sample = SpeechLine(0.0,length,words.joinToString(" "),sampleWords)
                val cues = clipCues(listOf(sample),length)
                if (options.captions && sampleWords.isNotEmpty()) {
                    val segment = CaptionSegment(0.0,length,sample.text,JSONArray().apply {
                        sampleWords.forEach { word -> put(JSONObject().put("start",word.start).put("end",word.end)
                            .put("text",word.text).put("keyword",word.keyword)) }
                    })
                    api.captionsPlace(project,clip.id,listOf(segment),options.placement,"medium",options.style,
                        captionLayout(options.captionLayout))
                }
                currentCoroutineContext().ensureActive()
                if (options.title) applyOpeningTitle(api,project,length,options.style,title)
                val edits = mutableListOf<JSONObject>()
                val w = width.toDouble()/format.width
                val h = height.toDouble()/format.height
                val baseScale = if (options.reframe == "fit") 1.0 else (maxOf(w,h)/minOf(w,h)).coerceAtMost(8.0)
                val zoom = hookZoomAt(at,length,cues,options.zoom,options.hookZoom)
                if (options.podcast == null) edits += Commands.setClipTransform(clip.id,(baseScale*zoom).coerceAtMost(8.0),0.0,0.0,0.0)
                if (options.fade && length >= 1.0) {
                    val fraction = minOf(.3/length,.25)
                    listOf(0.0 to 0.0,fraction to 1.0,1-fraction to 1.0,1.0 to 0.0).forEach { (t,v) ->
                        edits += Commands.setClipKey(clip.id,"opacity",t,v)
                    }
                }
                if (options.watermark.isNotBlank()) edits += Commands.addTextClip(0.0,
                    Commands.textStyle(options.watermark.take(60),.035,"#FFFFFF").put("opacity",.75).put("maxWidth",.85),
                    duration = length).put("offsetY",-.42)
                if (options.emoji.isNotBlank()) edits += Commands.addTextClip(0.0,
                    Commands.textStyle(options.emoji.take(20),.09,"#FFFFFF"),duration=length).put("offsetY",-.12)
                if (options.autoEmoji) for (cue in cues) edits += Commands.addTextClip(cue.at,
                    Commands.textStyle(cue.emoji,.085,"#FFFFFF"),duration=cue.end-cue.at).put("offsetY",-.12)
                if (edits.isNotEmpty()) api.apply(project,Commands.batch(edits))
                if (options.progress) {
                    val shape = JSONObject().put("kind","square").put("width",width.toDouble()/height*.09)
                        .put("height",.009).put("fill","#C6F43C").put("stroke","")
                    val bar = api.apply(project,Commands.addShapeClip(0.0,shape,"Progress",length))
                    val id = bar.createdId ?: error("No preview progress shape.")
                    api.apply(project,Commands.batch(listOf(
                        Commands.setClipTransform(id,1.0,-.4455,.46,0.0),
                        Commands.setClipKey(id,"stretchX",0.0,.1),Commands.setClipKey(id,"stretchX",1.0,10.0),
                        Commands.setClipKey(id,"offsetX",0.0,-.4455),Commands.setClipKey(id,"offsetX",1.0,0.0))))
                }
                currentCoroutineContext().ensureActive()
                checkIdle()
                val factor = minOf(1.0,640.0/maxOf(width,height))
                val output = File(base,"frame.png")
                api.previewFrameTo(project,at,output.absolutePath,(width*factor).roundToInt().coerceAtLeast(8),
                    (height*factor).roundToInt().coerceAtLeast(8))
                requireNotNull(BitmapFactory.decodeFile(output.absolutePath)) { "Native preview has no image." }
            } finally {
                // The renderer call is synchronous but its coroutine can be cancelled.
                // NonCancellable close finishes before deleting our private folder.
                withContext(NonCancellable + Dispatchers.IO) {
                    val closed = try {
                        api.close(project,save=false)
                        true
                    } catch (e: ApiException) {
                        if (e.code != "notOpen") Log.w("AiClipPreview","Scratch close failed",e)
                        e.code == "notOpen"
                    } catch (e: Exception) {
                        Log.w("AiClipPreview","Scratch close failed",e)
                        false
                    }
                    // If closing failed in an unexpected way, keep rather than delete
                    // a potentially open session. It is unlisted private cache only.
                    if (closed) base.deleteRecursively()
                }
            }
        }
    } finally {
        app.analysis.finish(owner)
    }
}
