// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the user's Android AI provider implementation.
package app.concat.editor.ai.providers

import org.json.JSONObject

/** A diagnostic constructed locally from bounded, classified information. Never includes a raw server body. */
open class AiProblem(message:String, val httpStatus:Int?=null, val tryGeminiCompatibility:Boolean=false, val retryAfterMillis:Long?=null, val dailyQuota:Boolean=false):IllegalStateException(message)

/** Recoverable native ASR timing defect; messages are app-authored, never raw transcript. */
class GeminiTimingProblem(message:String):AiProblem(message)

object AiDiagnostics {
    fun http(status:Int,body:String,retryHeader:String?=null):AiProblem {
        // Inspect response codes/reasons but never display provider-supplied text (could echo credentials/audio).
        val error=runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
        val code=error?.optString("status").orEmpty().ifBlank { error?.optString("code").orEmpty() }
        val normalized=code.uppercase()
        val detail=error?.optJSONArray("details")
        val reasons=(0 until (detail?.length() ?: 0)).mapNotNull { detail?.optJSONObject(it)?.optString("reason") }
        val msg=(error?.optString("message") ?: "").lowercase()
        val hint=when {
            "ACCESS_TOKEN_TYPE_UNSUPPORTED" in reasons || "access_token_type_unsupported" in msg ->
                "Jenis key/token ditolak. Buat authorization API key baru di Google AI Studio; pastikan project punya akses Gemini."
            normalized in setOf("INVALID_API_KEY","API_KEY_INVALID","API_KEY_EXPIRED") || "API_KEY_INVALID" in reasons || "API_KEY_EXPIRED" in reasons || "api key not valid" in msg ||
                "api key expired" in msg -> "API key tidak valid atau sudah dicabut. Masukkan key aktif."
            "API_KEY_SERVICE_BLOCKED" in reasons || "API_KEY_HTTP_REFERRER_BLOCKED" in reasons || "API_KEY_IP_ADDRESS_BLOCKED" in reasons ||
                "API_KEY_ANDROID_APP_BLOCKED" in reasons -> "Pembatasan API key menolak endpoint/perangkat. Periksa API restrictions."
            "SERVICE_DISABLED" in reasons -> "Gemini API belum aktif untuk project key ini."
            "BILLING_DISABLED" in reasons || "billing" in msg && status in setOf(400,402,403) ->
                "Project tidak memiliki akses billing/kuota yang dibutuhkan model."
            status==429 || normalized in setOf("RESOURCE_EXHAUSTED","RATE_LIMIT_EXCEEDED","QUOTA_EXCEEDED") -> "Kuota atau rate limit habis. Periksa penggunaan dan batas model."
            status==401 || normalized in setOf("UNAUTHENTICATED","AUTHENTICATION_ERROR") -> "Autentikasi API gagal. Periksa jenis dan nilai key."
            status==403 || normalized=="PERMISSION_DENIED" -> "Akses ditolak. Periksa project, batasan key, wilayah, dan akses model."
            status==404 || normalized=="NOT_FOUND" -> "Endpoint/model tidak ditemukan. Periksa base URL, protokol, dan ID model."
            status==400 && ("thinking is not enabled" in msg || "thinking" in msg && "not supported" in msg) ->
                "Model menolak pengaturan thinking. Periksa versi API/model."
            status==400 && ("timestamp" in msg || "transcription_config" in msg || "transcriptionconfig" in msg) ->
                "Model/API menolak konfigurasi transkripsi atau timestamp."
            status==400 && ("audio" in msg || "mime" in msg || "file" in msg) ->
                "Server menolak format atau input audio."
            status==400 && ("model" in msg || "revision" in msg) ->
                "Server menolak ID model atau revisi API. Periksa model yang tersedia di project."
            status==400 || normalized in setOf("INVALID_ARGUMENT","INVALID_REQUEST") -> "Request tidak diterima oleh API. Periksa protokol, model, dan base URL."
            status==413 -> "Ukuran request terlalu besar."
            status in 300..399 -> "Pengalihan ditolak; gunakan endpoint final."
            status in 500..599 -> "Server AI mengalami gangguan; coba lagi."
            else -> "Server AI gagal memproses permintaan."
        }
        // Strict enumeration, not arbitrary reason from response.
        val known=setOf("ACCESS_TOKEN_TYPE_UNSUPPORTED","API_KEY_INVALID","API_KEY_EXPIRED","API_KEY_SERVICE_BLOCKED",
            "API_KEY_HTTP_REFERRER_BLOCKED","API_KEY_IP_ADDRESS_BLOCKED","API_KEY_ANDROID_APP_BLOCKED","SERVICE_DISABLED","BILLING_DISABLED")
        val reason=reasons.firstOrNull{it in known}
        val statusName=normalized.takeIf { it in setOf("INVALID_ARGUMENT","INVALID_REQUEST","UNAUTHENTICATED","NOT_FOUND","PERMISSION_DENIED","RESOURCE_EXHAUSTED","UNAVAILABLE","INTERNAL","FAILED_PRECONDITION","INVALID_API_KEY","API_KEY_INVALID","API_KEY_EXPIRED","AUTHENTICATION_ERROR","RATE_LIMIT_EXCEEDED","QUOTA_EXCEEDED") }
        // Only app-defined field names may be exposed, including from structured BadRequest details.
        val fields=listOf("generation_config","transcription_config","timestamp_granularities","language_codes","audio_transcription_config","word_timestamp","audioTranscriptionConfig","wordTimestamp","mime_type","inline_data","input","store","model","api-revision")
        val violations=(0 until (detail?.length() ?: 0)).flatMap { i ->
            val v=detail?.optJSONObject(i)?.optJSONArray("fieldViolations")
            (0 until (v?.length() ?: 0)).map { j -> v?.optJSONObject(j)?.optString("field").orEmpty() }
        }.joinToString(" ").lowercase()
        val fieldHints=fields.filter { field -> Regex("(?<![a-z0-9_])"+Regex.escape(field.lowercase())+"(?![a-z0-9_])").containsMatchIn(msg+" "+violations) }.take(4)
        val blocked=reason!=null || normalized in setOf("INVALID_API_KEY","API_KEY_INVALID","API_KEY_EXPIRED","UNAUTHENTICATED","AUTHENTICATION_ERROR","PERMISSION_DENIED","RESOURCE_EXHAUSTED","RATE_LIMIT_EXCEEDED","QUOTA_EXCEEDED") ||
            listOf("api key","credential","billing","quota","rate limit","authentication","permission","region").any { it in msg }
        val retrySeconds=(0 until (detail?.length() ?: 0)).mapNotNull { i ->
            detail?.optJSONObject(i)?.optString("retryDelay")?.removeSuffix("s")?.toDoubleOrNull()?.takeIf{it.isFinite() && it>=0}
        }.maxOrNull()
        val headerDelay=retryHeader?.toLongOrNull()?.coerceIn(0,86400)?.times(1000)
            ?: runCatching { java.time.ZonedDateTime.parse(retryHeader,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()-System.currentTimeMillis() }.getOrNull()?.coerceIn(0,86400000)
        val retry=maxOf(headerDelay ?: 0,(retrySeconds?.coerceAtMost(86400.0)?.times(1000)?.toLong() ?: 0))
        val quotaDetails=(0 until (detail?.length() ?: 0)).map { detail?.optJSONObject(it)?.optJSONArray("violations") }.filterNotNull()
            .flatMap{ v -> (0 until v.length()).map{j -> v.optJSONObject(j)?.let{it.optString("quotaId")+" "+it.optString("quotaMetric")}.orEmpty()} }.joinToString(" ").lowercase()
        val daily=status==429 && listOf("perday","per_day","per day","daily","requests/day").any { it in msg || it in quotaDetails }
        return AiProblem(listOfNotNull("HTTP $status",statusName,reason).joinToString(" / ")+": $hint"+(if(fieldHints.isEmpty()) "" else " Field: "+fieldHints.joinToString(", ")),status,status==400 && !blocked,retry.takeIf{it>0},daily)
    }
    fun describe(e:Throwable):String {
        if(e is AiProblem)return e.message ?: "AI gagal."
        // These are fixed app-authored validation messages; anything else stays generic.
        val message=e.message.orEmpty()
        val prefixes=listOf("Masukkan API key dari Google AI Studio.","Kunci AI tidak dapat dibaca.","AI tidak mengembalikan ucapan bertimestamp.",
            "Respons transkripsi Gemini tidak selesai.","Gemini tidak mengembalikan hasil transkripsi.","Gemini Transcribe mengembalikan teks tanpa",
            "Gemini memberi timestamp","Format timestamp Gemini","Timestamp Gemini","Anotasi kata Gemini","Timestamp audio tidak valid.",
            "Urutan timestamp audio","Model ASR harus mendukung","Gemini tidak mengembalikan struktur","Timestamp estimasi Gemini",
            "Audio kosong/rusak.","ID model Gemini tidak valid.","Endpoint Gemini harus","Model Gemini Transcribe membutuhkan",
            "Nama AI wajib diisi","Model wajib diisi","URL endpoint tidak valid","Gunakan base URL HTTP(S)","HTTP hanya untuk",
            "Transkripsi membutuhkan","Gemini Transcribe hanya","Model Live membutuhkan","Tidak ada AI aktif")
        return if(prefixes.any{message.startsWith(it)}) message.take(200)
        else "Format respons AI tidak sesuai atau pemrosesan gagal. Coba Tes AI di Pengaturan."
    }
}

