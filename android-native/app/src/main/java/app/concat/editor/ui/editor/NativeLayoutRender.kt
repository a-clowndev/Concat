// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.ConcatApi
import app.concat.editor.api.ProjectView
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The snapshot covers the actual native document and bundled assets, not the
 * poster. An overwritten/deleted library entry is rejected instead of silently
 * changing a queued job. */
internal suspend fun nativeTemplateDigest(path: String): String = withContext(Dispatchers.IO) {
    val root = File(path).canonicalFile
    require(root.isDirectory)
    val documents = listOf(File(root, "template.json"), File(root, "template.concat"))
    require(documents.all { it.isFile }) { "Native template bundle is incomplete." }
    val files = documents + File(root, "assets").walkTopDown().filter { it.isFile }.toList()
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    for (file in files.sortedBy { it.relativeTo(root).path }) {
        val actual = file.canonicalFile
        require(actual.path.startsWith(root.path + File.separator)) { "Template asset is outside its bundle." }
        digest.update((file.relativeTo(root).path + "\u0000" + file.length() + "\u0000").toByteArray(Charsets.UTF_8))
        file.inputStream().buffered().use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
    }
    digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

private suspend fun probeLayoutAsset(api: ConcatApi, path: String, kind: String): JSONObject {
    require(File(path).isAbsolute && File(path).isFile) { "A layout slot is missing its media. Rebind the slot." }
    val info = api.request(JSONObject().put("method", "media.probe").put("path", path)) as JSONObject
    require(info.optString("kind") == kind) { "The selected file must be $kind." }
    return info
}

internal data class NativeLayoutOutput(val path: String, val view: ProjectView, val primary: List<Clip>)

/** Instantiate a native library template and bind the actual source window.
 * The native project's tracks, timing, effects and slot placements stay intact.
 * Fixed layouts deliberately use a prefix of the selected moment rather than
 * stretching or inventing source footage. */
internal suspend fun instantiateMomentTemplate(api: ConcatApi, location: String, name: String,
    plan: NativeTemplatePlan, source: String, range: PlannedMoment, volume: Int,
    onCreated: (String) -> Unit): NativeLayoutOutput {
    require(plan.ready) { "Fill every native template slot." }
    val card = api.templates().firstOrNull { it.path == plan.path } ?: error("Saved native template is missing. Select it again.")
    require(card.slots.map { it.mediaId }.toSet() == plan.slots.map { it.id }.toSet()) { "Native template slots changed. Select it again." }
    require(nativeTemplateDigest(plan.path) == plan.digest) { "Native template changed since selection. Rebind it." }
    val sourceInfo = probeLayoutAsset(api, source, "video")
    val files = plan.slots.associate { slot -> slot.id to if (slot.role in setOf("primary", "moment")) source else slot.asset }
    val probes = mutableMapOf(source to sourceInfo)
    for (slot in plan.slots) {
        val file = files.getValue(slot.id)
        val info = probes[file] ?: probeLayoutAsset(api, file, slot.kind).also { probes[file] = it }
        require(info.optString("kind") == slot.kind) { "Slot ${slot.name} requires ${slot.kind}." }
    }
    val path = api.useTemplate(plan.path, location, name, plan.slots.map { it.id to files.getValue(it.id) })
    // Check identity before exposing a path to the batch's owner, so an odd
    // recents response cannot modify a different project.
    var view = api.get(path)
    check(view.name == name && File(path).canonicalFile.parentFile == File(location).canonicalFile) { "Could not identify the new native template project." }
    onCreated(path)
    val slots = plan.slots.associateBy { it.id }
    val original = view.clips.filter { it.mediaId in slots }
    val primary = original.filter { slots.getValue(it.mediaId).role == "primary" }
    require(primary.isNotEmpty() && primary.all { it.kind == ClipKind.Video }) { "Native template needs a primary video slot on its active timeline." }
    val origin = primary.minOf { it.start }
    val edits = mutableListOf<JSONObject>()
    // Validate all timed windows before modifying any clips.
    val starts = mutableMapOf<String, Double>()
    for (clip in original) {
        val slot = slots.getValue(clip.mediaId)
        val file = files.getValue(slot.id)
        val info = probes.getValue(file)
        if (slot.role in setOf("primary", "moment", "camera")) {
            require(clip.kind == ClipKind.Video && kotlin.math.abs(clip.speed - 1.0) < .001) {
                "Primary/camera slots need normal-speed video clips."
            }
            starts[clip.id] = templateSourceStart(range.sourceStart, range.duration, clip.start, origin,
                clip.duration, if (slot.role == "camera") slot.offset else 0.0,
                info.optDouble("duration", Double.NaN), view.fps)
            edits += Commands.updateClip(clip.id, JSONObject().put("volume",
                if (slot.role == "primary") volume / 100.0 else 0.0)
                .put("muted", slot.role != "primary" || volume == 0))
        } else if (slot.kind != "image") {
            val duration = info.optDouble("duration", Double.NaN)
            require(duration.isFinite() && clip.sourceStart + clip.duration * clip.speed <= duration + .001) {
                "Asset for ${slot.name} is too short for its template slot."
            }
        }
    }
    for (clip in original) {
        val start = starts[clip.id] ?: continue
        currentCoroutineContext().ensureActive()
        view = api.clipsReplace(path, clip.id, files.getValue(clip.mediaId), sourceStart = start)
        val bound = view.clip(clip.id) ?: error("Native slot disappeared.")
        check(kotlin.math.abs(bound.sourceStart - start) < 1.0 / view.fps &&
            kotlin.math.abs(bound.duration - clip.duration) < .001 && kotlin.math.abs(bound.start - clip.start) < .001) {
            "Native template source binding could not preserve the timeline."
        }
    }
    if (edits.isNotEmpty()) view = api.apply(path, Commands.batch(edits))
    return NativeLayoutOutput(path, view, primary.map { view.clip(it.id) ?: error("Primary slot disappeared") }.sortedBy { it.start })
}

/** Add a synchronized, independently editable second camera. The original
 * audio remains on the top camera; no audio or frame offset is guessed. */
internal suspend fun applyPodcastSplit(api: ConcatApi, path: String, view: ProjectView,
    primary: List<Clip>, split: PodcastSplit): ProjectView {
    require(split.ready && primary.isNotEmpty())
    val info = probeLayoutAsset(api, split.cameraPath, "video")
    val cameraDuration = info.optDouble("duration", Double.NaN)
    require(cameraDuration.isFinite() && cameraDuration > 0)
    val ranges = primary.sortedBy { it.start }.map { clip ->
        val start = clip.sourceStart + split.offset
        require(start >= 0 && start + clip.duration <= cameraDuration + .001) { "Camera 2 does not cover this moment; adjust its sync offset." }
        start to clip.duration
    }
    val imported = api.import(path, split.cameraPath)
    val camera = imported.createdId?.let { id -> imported.media.firstOrNull { it.id == id } }
        ?: imported.media.firstOrNull { it.path == split.cameraPath } ?: error("Second camera was not imported.")
    val stacked = api.apply(path, Commands.addTrack(bottom = false))
    val lane = stacked.createdId ?: stacked.tracks.lastOrNull()?.id ?: error("Cannot create a camera lane.")
    val output = api.apply(path, JSONObject().put("op", "addMomentRanges").put("mediaId", camera.id)
        .put("trackId", lane).put("start", primary.minOf { it.start }).put("ranges", JSONArray().apply {
            ranges.forEach { (start, length) -> put(JSONArray().put(start).put(length)) }
        }))
    val secondary = output.clips.filter { it.trackId == lane && it.kind == ClipKind.Video }.sortedBy { it.start }
    check(secondary.size == primary.size && secondary.zip(primary.sortedBy { it.start }).all { (b,a) ->
        kotlin.math.abs(b.start - a.start) < .001 && kotlin.math.abs(b.duration - a.duration) < .001
    } && secondary.zip(ranges).all { (clip, range) ->
        kotlin.math.abs(clip.sourceStart - range.first) < 1.0 / output.fps
    }) { "The cameras did not stay synchronized." }
    val edits = mutableListOf<JSONObject>()
    for (clip in primary + secondary) {
        val media = output.mediaOf(clip) ?: error("Camera media missing.")
        val scale = stackedCameraScale(media.width, media.height, view.width, view.height)
        val second = secondary.any { it.id == clip.id }
        edits += Commands.setClipTransform(clip.id, scale, 0.0, if (second) .25 else -.25, 0.0)
        if (second) edits += Commands.updateClip(clip.id, JSONObject().put("muted", true).put("volume", 0.0))
    }
    return api.apply(path, Commands.batch(edits))
}
