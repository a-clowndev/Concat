// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the user's Android AI provider implementation.
package app.concat.editor.ai.providers

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject

/** No redirects: credentials and media must only reach the explicitly selected endpoint. */
object AiHttp {
    private val executor = Executors.newCachedThreadPool()
    suspend fun post(url: String, headers: Map<String, String>, type: String, length: Long, write: (OutputStream) -> Unit): JSONObject =
        suspendCancellableCoroutine { cont ->
            val ref = AtomicReference<HttpURLConnection>()
            val future = executor.submit {
                try {
                    val uri = URI(url)
                    // The manifest permits cleartext for opted-in private AI endpoints only;
                    // recheck at the last outbound transport seam, never proxy private HTTP.
                    require(uri.host != null && uri.userInfo == null && uri.rawFragment == null &&
                        (uri.scheme == "https" || uri.scheme == "http" && isPrivateAiHost(uri.host))) {
                        "Only HTTPS or a private AI endpoint is permitted."
                    }
                    val con = (if (uri.scheme == "http") uri.toURL().openConnection(Proxy.NO_PROXY)
                        else uri.toURL().openConnection()) as HttpURLConnection
                    ref.set(con)
                    if (!cont.isActive) { con.disconnect(); return@submit }
                    try {
                        con.instanceFollowRedirects = false
                        con.requestMethod = "POST"
                        con.connectTimeout = 20_000; con.readTimeout = 180_000
                        con.doOutput = true
                        con.setFixedLengthStreamingMode(length)
                        con.setRequestProperty("Content-Type", type)
                        headers.forEach { (k,v) -> con.setRequestProperty(k,v) }
                        con.outputStream.use(write)
                        val status = con.responseCode
                        if(status !in 200..299) {
                            val response=runCatching {
                                con.errorStream?.use { input ->
                                    val data=ByteArrayOutputStream();val buf=ByteArray(4096)
                                    while(data.size()<65536) {
                                        val n=input.read(buf,0,minOf(buf.size,65536-data.size()));if(n<0)break
                                        data.write(buf,0,n)
                                    }
                                    data.toString("UTF-8")
                                }.orEmpty()
                            }.getOrDefault("")
                            throw AiDiagnostics.http(status,response,con.getHeaderField("Retry-After"))
                        }
                        val data = ByteArrayOutputStream()
                        con.inputStream.use { input ->
                            val buf = ByteArray(8192)
                            while (true) {
                                val n = input.read(buf); if (n < 0) break
                                if(data.size() + n > 8 * 1024 * 1024) throw AiProblem("Jawaban AI terlalu besar.")
                                data.write(buf, 0, n)
                            }
                        }
                        val json=try{JSONObject(data.toString("UTF-8"))}catch(_:Exception){throw AiProblem("Server memberi respons HTTP 2xx yang bukan JSON valid. Periksa endpoint.")}
                        cont.resume(json)
                    } finally { con.disconnect(); ref.set(null) }
                } catch (e: Exception) {
                    // Do not propagate raw server bodies or URLs (could contain private data).
                    if(cont.isActive)cont.resumeWithException(when(e){
                        is AiProblem -> e
                        is java.net.SocketTimeoutException -> AiProblem("Koneksi AI timeout. Periksa jaringan atau coba model cadangan.")
                        is java.net.UnknownHostException -> AiProblem("Host API tidak ditemukan (DNS). Periksa base URL dan jaringan.")
                        is javax.net.ssl.SSLException -> AiProblem("Koneksi TLS/SSL gagal. Periksa sertifikat endpoint dan jaringan.")
                        is java.net.ConnectException -> AiProblem("Koneksi ke server AI ditolak atau tidak tersedia.")
                        else -> AiProblem("Koneksi/format jawaban AI gagal. Periksa endpoint dan jaringan.")
                    })
                }
            }
            cont.invokeOnCancellation { ref.get()?.disconnect(); future.cancel(true) }
        }

    suspend fun json(url: String, headers: Map<String, String>, body: JSONObject): JSONObject {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        return post(url, headers, "application/json", bytes.size.toLong()) { it.write(bytes) }
    }

    fun bearer(key: String): Map<String, String> = if (key.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer $key")
}

