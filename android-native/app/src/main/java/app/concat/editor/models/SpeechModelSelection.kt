// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import app.concat.editor.api.ModelInfo

/** Auto means detect the spoken language, not force English. */
internal fun ModelInfo.supportsAutoClipLanguage(language: String?): Boolean =
    !englishOnly || language == "en"

/** Conservative preflight for optional heavyweight GGML weights. Not a guarantee
 * of successful allocation; the smaller models keep their existing behavior. */
internal fun whisperMemoryPreflight(model: ModelInfo, availableBytes: Long): Boolean {
    if (model.sizeBytes < 500_000_000L || availableBytes <= 0) return true
    return availableBytes >= model.sizeBytes + maxOf(400_000_000L, model.sizeBytes / 2)
}

internal fun chooseAutoClipModel(models: List<ModelInfo>, selected: String?, language: String?): String? {
    val available = models.filter { it.downloaded && it.supportsAutoClipLanguage(language) }
    if (available.any { it.id == selected }) return selected
    // Prefer a practical phone-sized multilingual model if it is installed.
    return listOf("base-q5_1", "tiny-q5_1", "small-q5_1", "base", "tiny", "small")
        .firstOrNull { id -> available.any { it.id == id } } ?: available.firstOrNull()?.id
}
