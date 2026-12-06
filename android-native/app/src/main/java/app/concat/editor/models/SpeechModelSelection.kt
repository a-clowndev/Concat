// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import app.concat.editor.api.ModelInfo

/** Auto means detect the spoken language, not force English. */
internal fun ModelInfo.supportsAutoClipLanguage(language: String?): Boolean =
    !englishOnly || language == "en"

internal fun chooseAutoClipModel(models: List<ModelInfo>, selected: String?, language: String?): String? {
    val available = models.filter { it.downloaded && it.supportsAutoClipLanguage(language) }
    if (available.any { it.id == selected }) return selected
    // Prefer a practical phone-sized multilingual model if it is installed.
    return listOf("base-q5_1", "tiny-q5_1", "small-q5_1", "base", "tiny", "small")
        .firstOrNull { id -> available.any { it.id == id } } ?: available.firstOrNull()?.id
}
