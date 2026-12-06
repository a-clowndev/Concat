package app.concat.editor.models

import app.concat.editor.api.ModelInfo
import org.json.JSONObject

fun main() {
    fun item(id: String, downloaded: Boolean, englishOnly: Boolean = false) = ModelInfo.from(JSONObject()
        .put("id", id).put("downloaded", downloaded).put("englishOnly", englishOnly).put("sizeBytes", 32152673))
    val tinyEn = item("tiny.en", true, true)
    val tiny = item("tiny", true)
    val baseQ = item("base-q5_1", true)
    val smallQ = item("small-q5_1", false)
    check(chooseAutoClipModel(listOf(tinyEn), null, "id") == null)
    check(chooseAutoClipModel(listOf(tinyEn), null, null) == null)
    check(chooseAutoClipModel(listOf(tinyEn), null, "en") == "tiny.en")
    check(chooseAutoClipModel(listOf(tinyEn, tiny), "tiny.en", "id") == "tiny")
    check(chooseAutoClipModel(listOf(tinyEn, tiny), "tiny.en", null) == "tiny")
    check(chooseAutoClipModel(listOf(tinyEn, tiny, baseQ, smallQ), null, "id") == "base-q5_1")
    check(chooseAutoClipModel(listOf(tinyEn, tiny, baseQ, smallQ), "tiny", "id") == "tiny")
    check(chooseAutoClipModel(listOf(tinyEn, baseQ, smallQ), "small-q5_1", "id") == "base-q5_1")
    check(chooseAutoClipModel(listOf(tinyEn, tiny, baseQ), "tiny.en", "en") == "tiny.en")
    check(chooseAutoClipModel(listOf(smallQ), null, "id") == null)
    check(!tinyEn.supportsAutoClipLanguage("id") && !tinyEn.supportsAutoClipLanguage(null))
    check(baseQ.supportsAutoClipLanguage("id") && baseQ.supportsAutoClipLanguage(null))
    println("Speech model selection: 12 checks passed (Indonesian, auto, English-only, Q5_1, installed/selected compatibility)")
}
