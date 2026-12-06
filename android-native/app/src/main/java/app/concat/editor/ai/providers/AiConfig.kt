// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the user's Android AI provider implementation.
package app.concat.editor.ai.providers

import java.net.URI
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

enum class AiTask(val title: String) { TRANSCRIPT("Transkripsi / Whisper"), MOMENT("Pencarian momen") }
enum class AiProtocol(val title: String, val defaultUrl: String) {
    OPENAI("OpenAI-compatible", "https://api.openai.com/v1"),
    GEMINI("Google AI Studio / Gemini", "https://generativelanguage.googleapis.com/v1beta"),
    ANTHROPIC("Anthropic API", "https://api.anthropic.com/v1")
}

data class AiRoute(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val protocol: AiProtocol,
    val baseUrl: String,
    val model: String,
    val enabled: Boolean = true,
    val localHttpOptIn: Boolean = false
) {
    fun validate(task: AiTask): AiRoute {
        require(label.isNotBlank() && label.length <= 80) { "Nama AI wajib diisi (maks. 80 karakter)." }
        require(model.isNotBlank() && model.length <= 200 && model.none { it.isISOControl() }) { "Model wajib diisi." }
        require(task != AiTask.TRANSCRIPT || protocol in listOf(AiProtocol.OPENAI, AiProtocol.GEMINI)) {
            "Transkripsi membutuhkan API audio OpenAI-compatible atau Google AI Studio / Gemini."
        }
        val base = baseUrl.trim().trimEnd('/')
        val uri = runCatching { URI(base) }.getOrElse { throw IllegalArgumentException("URL endpoint tidak valid.") }
        require(uri.host != null && uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.scheme in listOf("https", "http")) { "Gunakan base URL HTTP(S) tanpa userinfo, query, atau fragmen." }
        require(uri.scheme == "https" || isPrivateAiHost(uri.host)) {
            "HTTP hanya untuk localhost/IP LAN atau Tailscale. Gunakan HTTPS untuk server publik."
        }
        require(uri.scheme == "https" || localHttpOptIn) {
            "Setujui risiko HTTP tanpa enkripsi untuk endpoint lokal."
        }
        val modelId = model.trim().removePrefix("models/")
        require(modelId !in setOf(GEMINI_TRANSCRIBE_MODEL, GEMINI_LIVE_TRANSCRIBE_MODEL) || protocol == AiProtocol.GEMINI) { "Model Gemini Transcribe membutuhkan protokol Google AI Studio / Gemini, bukan OpenAI-compatible." }
        if(uri.host.equals("generativelanguage.googleapis.com",true) && protocol==AiProtocol.GEMINI) {
            require(uri.path.trimEnd('/') in listOf("/v1beta","/v1")) { "Endpoint Gemini harus base URL https://generativelanguage.googleapis.com/v1beta (tanpa /interactions atau /models)." }
            if(task==AiTask.TRANSCRIPT)require(uri.path.trimEnd('/')=="/v1beta") { "Endpoint Gemini harus /v1beta untuk transkripsi." }
        }
        require(protocol != AiProtocol.GEMINI || modelId.matches(Regex("[A-Za-z0-9._-]+"))) { "ID model Gemini tidak valid." }
        if (protocol == AiProtocol.GEMINI) {
            if (isGeminiLiveTranscribe) {
                require(task == AiTask.TRANSCRIPT) { "Gemini Transcribe hanya untuk transkripsi, bukan pencarian momen." }
                require(base == AiProtocol.GEMINI.defaultUrl) { "Endpoint Gemini harus https://generativelanguage.googleapis.com/v1beta untuk Live." }
            } else require(!modelId.contains("-live")) { "Model Live membutuhkan adapter WebSocket khusus." }
            require(task != AiTask.MOMENT || !isGeminiTranscribe) { "Gemini Transcribe hanya untuk transkripsi, bukan pencarian momen." }
        }
        return copy(label = label.trim(), model = model.trim(), baseUrl = base)
    }

    val isGeminiTranscribe: Boolean
        get() = protocol == AiProtocol.GEMINI && model.trim().removePrefix("models/") == GEMINI_TRANSCRIBE_MODEL
    val isGeminiLiveTranscribe: Boolean
        get() = protocol == AiProtocol.GEMINI && model.trim().removePrefix("models/") == GEMINI_LIVE_TRANSCRIBE_MODEL
    val isGeminiEstimatedTiming: Boolean
        get() = protocol == AiProtocol.GEMINI && !isGeminiTranscribe && !isGeminiLiveTranscribe

    fun endpoint(path: String): String = baseUrl.trimEnd('/') + "/" + path.trimStart('/')
    fun json() = JSONObject().put("id", id).put("label", label).put("protocol", protocol.name)
        .put("baseUrl", baseUrl).put("model", model).put("enabled", enabled)
        .apply { if (localHttpOptIn) put("localHttpOptIn", true) }
    companion object {
        const val GEMINI_TRANSCRIBE_MODEL = "gemini-3.5-transcribe"
        const val GEMINI_LIVE_TRANSCRIBE_MODEL = "gemini-3.5-transcribe-live"
        fun fromJson(o: JSONObject) = AiRoute(o.getString("id"), o.getString("label"), AiProtocol.valueOf(o.getString("protocol")),
            o.getString("baseUrl"), o.getString("model"), o.optBoolean("enabled", true), o.optBoolean("localHttpOptIn", false))
    }
}

/** No public cleartext, DNS names, noncanonical addresses or credentials in URLs. */
internal fun isPrivateAiHost(host: String): Boolean {
    val h = host.lowercase().removePrefix("[").removeSuffix("]")
    if (h == "localhost" || h == "::1") return true
    val parts = h.split('.')
    if (parts.size != 4 || parts.any { !it.matches(Regex("0|[1-9][0-9]{0,2}")) }) return false
    val p = parts.map { it.toInt() }
    if (p.any { it !in 0..255 }) return false
    return p[0] == 127 || p[0] == 10 || p[0] == 192 && p[1] == 168 ||
        p[0] == 172 && p[1] in 16..31 || p[0] == 100 && p[1] in 64..127
}
/** Versioned editorial policy, copied into every immutable job plan. Zero duration
 * bounds retain legacy target tolerance. Scoring is an estimate, not a viral forecast. */
data class MomentStrategy(
    val name: String = "Balanced", val preset: String = "balanced", val version: Int = 1,
    val minSeconds: Int = 0, val maxSeconds: Int = 0, val minScore: Int = 0,
    val weights: List<Int> = listOf(25, 20, 15, 15, 10, 10, 5),
    val audience: String = "", val niche: String = "", val style: String = "",
    val platform: String = "", val skip: String = "", val language: String = "",
    val editSuggestions: Boolean = true,
) {
    init {
        require(name.isNotBlank() && name.length <= 80 && preset in PRESETS.keys && version in 1..1000000)
        require(minSeconds in 0..90 && maxSeconds in 0..90 && (maxSeconds == 0 || minSeconds <= maxSeconds))
        require(minScore in 0..99 && weights.size == 7 && weights.all { it in 0..100 } && weights.take(6).sum() > 0)
        require(listOf(audience, niche, style, platform, skip, language).all { it.length <= 300 })
    }
    val active get() = this != MomentStrategy()
    fun json() = JSONObject().put("name", name).put("preset", preset).put("version", version)
        .put("minSeconds", minSeconds).put("maxSeconds", maxSeconds).put("minScore", minScore)
        .put("weights", JSONArray(weights)).put("audience", audience).put("niche", niche)
        .put("style", style).put("platform", platform).put("skip", skip).put("language", language)
        .put("editSuggestions", editSuggestions)
    fun editorial(): String = """Strategy: $name (v$version); ${PRESETS.getValue(preset)}.
Audience: $audience; niche: $niche; style: $style; platform: $platform; language: $language.
Skip preferences: $skip. Score with relative weights: hook ${weights[0]}, retention ${weights[1]}, topic ${weights[2]}, emotion ${weights[3]}, interaction ${weights[4]}, standalone context ${weights[5]}, AV evidence ${weights[6]}. If evidence is unavailable, exclude that component and renormalize; never invent AV measurements. Minimum score $minScore.
Use a standalone opening, coherent content and payoff. Avoid slow introductions, sponsor segments and dependent context. Suggest a title of at most six words, a post caption and exactly three relevant hashtags. Keep actual speech unchanged. ${if (editSuggestions) "Provide actionable pacing, zoom, sound and B-roll recommendations. Optional cut_middle and hook_reorder must be indexed inside the selected interval." else "Do not propose editing cuts or hook reordering."}"""
    companion object {
        val PRESETS = linkedMapOf(
            "balanced" to "Balanced editorial ranking",
            "viral" to "Viral Retention: strong hook in first 3 seconds, curiosity/conflict, standalone micro-story, payoff and hard-cut end",
            "comedy" to "Comedy: setup, escalation, punchline, reaction; do not detach the setup",
            "education" to "Education: a clear problem, useful explanation or actionable takeaway",
            "story" to "Storytelling: context, tension, reveal, resolution",
            "debate" to "Debate: clear claim, contrasting viewpoint, evidence, conclusion",
            "custom" to "Follow the user's editorial prompt within the grounded result schema")
        fun preset(id: String): MomentStrategy = MomentStrategy(name = when (id) {
            "viral" -> "Viral Retention"; "comedy" -> "Comedy"; "education" -> "Education"
            "story" -> "Storytelling"; "debate" -> "Debate"; "custom" -> "Custom"; else -> "Balanced"
        }, preset = id, minSeconds = if (id == "viral") 30 else 0, maxSeconds = if (id == "viral") 90 else 0)
        fun fromJson(o: JSONObject?): MomentStrategy {
            if (o == null) return MomentStrategy()
            val weights = o.optJSONArray("weights")?.let { a -> List(a.length()) { a.getInt(it) } }
                ?: MomentStrategy().weights
            return MomentStrategy(o.optString("name", "Balanced"), o.optString("preset", "balanced"),
                o.optInt("version", 1), o.optInt("minSeconds"), o.optInt("maxSeconds"), o.optInt("minScore"), weights,
                o.optString("audience"), o.optString("niche"), o.optString("style"), o.optString("platform"),
                o.optString("skip"), o.optString("language"), o.optBoolean("editSuggestions", true))
        }
    }
}

data class AiPlan(val remote: Boolean = false, val fallbackLocal: Boolean = false, val routes: List<AiRoute> = emptyList(), val customPrompt: String = "",
    val strategy: MomentStrategy = MomentStrategy()) {
    fun json() = JSONObject().put("remote", remote).put("fallbackLocal", fallbackLocal)
        .put("routes", JSONArray().apply { routes.forEach { put(it.json()) } }).put("customPrompt", customPrompt)
        .apply { if (strategy.active) put("strategy", strategy.json()) }
    companion object {
        fun fromJson(value: String?): AiPlan {
            if (value == null) return AiPlan()
            val o = JSONObject(value)
            val a = o.optJSONArray("routes") ?: JSONArray()
            return AiPlan(o.optBoolean("remote"), o.optBoolean("fallbackLocal"), (0 until a.length()).map { AiRoute.fromJson(a.getJSONObject(it)) },
                o.optString("customPrompt").take(2000), MomentStrategy.fromJson(o.optJSONObject("strategy")))
        }
    }
}
