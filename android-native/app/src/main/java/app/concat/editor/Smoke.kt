// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor

import android.util.Log
import app.concat.editor.api.Commands
import app.concat.editor.api.ClipKind
import app.concat.editor.api.CaptionSegment
import app.concat.editor.ui.editor.SpeechLine
import app.concat.editor.ui.editor.TimedSpeechWord
import app.concat.editor.ui.editor.captionWindow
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
                // Deliberately supplied test words (not an ASR accuracy claim).
                val window = captionWindow(listOf(SpeechLine(0.6, 1.4, "Smoke test", listOf(
                    TimedSpeechWord(0.6, 0.9, "Smoke"), TimedSpeechWord(0.95, 1.4, "test")))), 0.5, 1.0)
                val segments = window.map { line -> CaptionSegment(line.start, line.end, line.text,
                    JSONArray().apply { line.words.forEach { word ->
                        put(JSONObject().put("start", word.start).put("end", word.end).put("text", word.text))
                    } }) }
                output = app.api.captionsPlace(target, cut.id, segments, "bottom", "medium", "concat.highlight", null)
                check(output.tracks.any { it.captions != null }) { "Native caption lane missing." }
                output = app.api.apply(target, Commands.batch(listOf(
                    Commands.setClipKey(cut.id, "scale", 0.0, 1.0),
                    Commands.setClipKey(cut.id, "scale", 1.0, 1.08))))
                check(output.clip(cut.id)?.keys?.get("scale")?.size == 2)
                app.api.save(target)
                app.api.close(target, save = false)
                val restored = app.api.open(target)
                check(restored.clip(cut.id)?.keys?.get("scale")?.size == 2)
                check(restored.tracks.any { it.captions != null })
                check(app.api.get(path).clip(sourceClip.id) == original.clip(sourceClip.id)) { "Source changed." }
                Log.i(TAG, "smoke: add-ons native source decode, separate range, native caption, keyframe and reopen passed")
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
