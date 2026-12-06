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
        require(modelId != GEMINI_TRANSCRIBE_MODEL || protocol == AiProtocol.GEMINI) { "Model Gemini Transcribe membutuhkan protokol Google AI Studio / Gemini, bukan OpenAI-compatible." }
        if(uri.host.equals("generativelanguage.googleapis.com",true) && protocol==AiProtocol.GEMINI) {
            require(uri.path.trimEnd('/') in listOf("/v1beta","/v1")) { "Endpoint Gemini harus base URL https://generativelanguage.googleapis.com/v1beta (tanpa /interactions atau /models)." }
            if(task==AiTask.TRANSCRIPT)require(uri.path.trimEnd('/')=="/v1beta") { "Endpoint Gemini harus /v1beta untuk transkripsi." }
        }
        require(protocol != AiProtocol.GEMINI || modelId.matches(Regex("[A-Za-z0-9._-]+"))) { "ID model Gemini tidak valid." }
        if (protocol == AiProtocol.GEMINI) {
            require(!modelId.endsWith("-transcribe-live")) { "Model Live membutuhkan WebSocket. Pilih gemini-3.5-transcribe untuk file audio." }
            require(task != AiTask.MOMENT || !isGeminiTranscribe) { "Gemini Transcribe hanya untuk transkripsi, bukan pencarian momen." }
        }
        return copy(label = label.trim(), model = model.trim(), baseUrl = base)
    }

    val isGeminiTranscribe: Boolean
        get() = protocol == AiProtocol.GEMINI && model.trim().removePrefix("models/") == GEMINI_TRANSCRIBE_MODEL
    val isGeminiEstimatedTiming: Boolean
        get() = protocol == AiProtocol.GEMINI && !isGeminiTranscribe

    fun endpoint(path: String): String = baseUrl.trimEnd('/') + "/" + path.trimStart('/')
    fun json() = JSONObject().put("id", id).put("label", label).put("protocol", protocol.name)
        .put("baseUrl", baseUrl).put("model", model).put("enabled", enabled)
        .apply { if (localHttpOptIn) put("localHttpOptIn", true) }
    companion object {
        const val GEMINI_TRANSCRIBE_MODEL = "gemini-3.5-transcribe"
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
data class AiPlan(val remote: Boolean = false, val fallbackLocal: Boolean = false, val routes: List<AiRoute> = emptyList(), val customPrompt: String = "") {
    fun json() = JSONObject().put("remote", remote).put("fallbackLocal", fallbackLocal).put("routes", JSONArray().apply { routes.forEach { put(it.json()) } }).put("customPrompt", customPrompt)
    companion object {
        fun fromJson(value: String?): AiPlan {
            if (value == null) return AiPlan()
            val o = JSONObject(value)
            val a = o.optJSONArray("routes") ?: JSONArray()
            return AiPlan(o.optBoolean("remote"), o.optBoolean("fallbackLocal"), (0 until a.length()).map { AiRoute.fromJson(a.getJSONObject(it)) }, o.optString("customPrompt").take(2000))
        }
    }
}

