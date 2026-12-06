// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.media

import org.json.JSONObject

/** Use the native engine's displayed size and exact rational rate, not Android metadata guesses. */
internal data class SourceVideoFormat(val width: Int, val height: Int, val rateNum: Long, val rateDen: Long)

internal fun sourceVideoFormat(probe: JSONObject): SourceVideoFormat {
    val video = requireNotNull(probe.optJSONObject("video")) { "Source has no readable video track." }
    val w = video.getInt("width")
    val h = video.getInt("height")
    val rate = video.getString("frameRateFraction").split('/')
    require(rate.size == 2)
    val numerator = rate[0].toLong()
    val denominator = rate[1].toLong()
    require(w > 0 && h > 0 && numerator > 0 && denominator > 0)
    // Native encoders use even dimensions. Round an odd source canvas up by one.
    return SourceVideoFormat(w + w % 2, h + h % 2, numerator, denominator)
}
