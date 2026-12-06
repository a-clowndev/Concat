// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Commands
import app.concat.editor.api.ConcatApi
import app.concat.editor.api.ProjectView
import org.json.JSONObject

/** Adds editable native text and motion, not pre-rendered donor assets. */
internal suspend fun applyOpeningTitle(api: ConcatApi, project: String, duration: Double, style: String, title: String): ProjectView {
    val length = minOf(duration, 3.0)
    val treatment = openingTitleTreatment(style)
    val look = Commands.textStyle(title.ifBlank { "Moment" }.take(100), .06, treatment.textColor, fontWeight = treatment.weight)
        .put("maxWidth", .85).put("strokeWidth", treatment.stroke).put("fontFamily", treatment.font)
        .put("shadow", true).put("case", if (treatment.uppercase) "upper" else "original")
    treatment.plate?.let { look.put("plate", it).put("platePaddingX", .02).put("platePaddingY", .012)
        .put("plateRadius", if (treatment.enter == "paper") .001 else .009) }
    val added = api.apply(project, Commands.addTextClip(0.0, look, duration = length).put("offsetY", -.25))
    val id = added.createdId ?: error("Could not identify opening title.")
    return api.apply(project, Commands.batch(openingTitleKeys(treatment, length).map {
        Commands.setClipKey(id, it.property, it.time, it.value)
    }))
}

/** Ribbon sweeps over the muted B-roll boundary; it never alters original audio. */
internal suspend fun applyBrollRibbon(api: ConcatApi, project: String, start: Double, length: Double, fps: Double,
    frameAspect: Double) {
    val duration = (kotlin.math.floor(minOf(.22, length * .4) * fps) / fps)
    if (duration < 2.0 / fps) return
    val shape = JSONObject().put("kind", "square").put("width", (frameAspect * .26).coerceIn(.05, 1.0))
        .put("height", 1.0).put("fill", "#C6F43C").put("stroke", "")
    for (at in listOf(start, start + length - duration).distinct()) {
        val ribbon = api.apply(project, Commands.addShapeClip(at, shape, "B-roll sweep", duration))
        val id = ribbon.createdId ?: error("Could not identify B-roll sweep.")
        api.apply(project, Commands.batch(listOf(
            Commands.setClipTransform(id, 1.0, -.85, 0.0, 0.0),
            Commands.setClipKey(id, "offsetX", 0.0, -.85), Commands.setClipKey(id, "offsetX", 1.0, .85),
            Commands.setClipKey(id, "opacity", 0.0, 0.0), Commands.setClipKey(id, "opacity", .25, .9),
            Commands.setClipKey(id, "opacity", .75, .9), Commands.setClipKey(id, "opacity", 1.0, 0.0))))
    }
}
