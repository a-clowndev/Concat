// SPDX-License-Identifier: GPL-3.0-only
package app.concat.editor.ai.providers

import java.io.File
import java.io.RandomAccessFile
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

private class LiveConnectionProblem(message: String): AiProblem(message)

/** Actual utterance offsets, not estimated word timing or network arrival times. */
internal class LiveUtterances(private val origin: Double, private val duration: Double) {
    private val finals = linkedSetOf<Kata>()
    private var textSize = 0
    private var sawFinal = false
    private var interimPending = false
    private var interimEnd: Double? = null
    var ended = false
        private set

    private fun seconds(value: Any?): Double? =
        (value as? String)?.takeIf { it.matches(Regex("[0-9]+(\\.[0-9]{1,9})?s")) }
            ?.dropLast(1)?.toDoubleOrNull()?.takeIf { it.isFinite() }

    fun accept(message: JSONObject, afterEnd: Boolean) {
        message.optJSONObject("error")?.let {
            val status = it.optInt("code", 400).coerceIn(400,599)
            throw AiDiagnostics.http(status,message.toString())
        }
        if (message.has("goAway")) throw LiveConnectionProblem("Gemini Live meminta sesi ditutup; potongan ini belum selesai.")
        val content = message.optJSONObject("serverContent") ?: return
        if (content.optBoolean("interrupted")) throw LiveConnectionProblem("Sesi Gemini Live terinterupsi sebelum selesai.")
        content.optJSONObject("interimInputTranscription")?.let { interim ->
            if ((interim.opt("text") as? String).orEmpty().isNotBlank()) {
                val end = seconds(interim.opt("endOffset"))
                // A late speculative duplicate fully covered by a final is not pending.
                if (end == null || finals.none { it.b >= origin+end-1e-9 }) {
                    interimPending = true
                    interimEnd = end
                }
            }
        }
        content.optJSONObject("inputTranscription")?.let { final ->
            val text = (final.opt("text") as? String)?.trim()
                ?: throw AiProblem("Gemini Live tidak mengembalikan teks final yang valid.")
            sawFinal = true
            if (text.isNotEmpty()) {
                val a = seconds(final.opt("startOffset"))
                val b = seconds(final.opt("endOffset"))
                if (a == null || b == null)
                    throw AiProblem("Gemini Live tidak mengirim startOffset/endOffset. Potongan tidak disimpan; gunakan Transcribe biasa untuk timestamp kata.")
                if (a < 0 || b <= a || b > duration+1e-9)
                    throw AiProblem("Timestamp ucapan Gemini Live berada di luar batas sesi atau terbalik. Potongan tidak disimpan.")
                val phrase = Kata(text,origin+a,origin+b)
                if (finals.add(phrase)) textSize += text.length
                if (finals.size > 5000 || textSize > 512*1024) throw AiProblem("Transkrip Gemini Live terlalu besar.")
                if (interimEnd == null || b >= interimEnd!!-1e-9) {
                    interimPending = false
                    interimEnd = null
                }
            }
        }
        // Earlier VAD turns are not proof that the audio stream itself ended.
        if (afterEnd && content.optBoolean("turnComplete") &&
            content.optString("interactionStatus") in setOf("", "IDLE", "INTERACTION_STATUS_UNSPECIFIED")) ended = true
    }

    fun finish(): List<Kata> {
        if (!ended || !sawFinal || finals.isEmpty() || interimPending)
            throw AiProblem("Gemini Live belum mengonfirmasi transkripsi final lengkap. Potongan tidak disimpan.")
        val sorted=finals.sortedWith(compareBy<Kata>{it.a}.thenBy{it.b})
        if (sorted.zipWithNext().any { (a,b) -> b.a < a.b-1e-9 })
            throw AiProblem("Timestamp ucapan Gemini Live bertumpang tindih; potongan tidak disimpan untuk menghindari duplikasi.")
        return sorted
    }
}

internal object GeminiLive {
    private const val RATE = 16000
    internal const val MAX_SAMPLES = RATE * 9 * 60
    private const val FRAME = RATE / 10
    private const val ENDPOINT = "https://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).proxy(Proxy.NO_PROXY)
            .connectTimeout(15,TimeUnit.SECONDS).build()
    }

    suspend fun transcribe(route:AiRoute,key:String,pcm:File,language:String,resumeDir:File?,progress:(Int)->Unit):List<Kata> {
        require(key.isNotBlank()) { "Masukkan API key dari Google AI Studio." }
        val url=ENDPOINT.toHttpUrl().newBuilder().addQueryParameter("key",key).build()
        val request=Request.Builder().url(url).build()
        return windows(route,pcm,language,resumeDir,progress) { offset,count,sent ->
            exchange(request,pcm,offset,count,language,client,sent)
        }
    }

    /** A bounded PCM-energy search near a session boundary, not a speech classifier.
     * Prefer an actual quiet quarter-second; if no quiet boundary exists, use the hard cap. */
    internal fun sessionSamples(pcm:File,offset:Long,available:Int,total:Long):Int {
        if (offset+available>=total || available<3*RATE) return available
        val block=RATE/4
        RandomAccessFile(pcm,"r").use { input ->
            val data=ByteArray(block*4)
            for (cut in available downTo available-2*RATE step block) {
                input.seek((offset+cut-block)*4)
                input.readFully(data)
                val floats=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                var energy=0.0
                var valid=true
                while (floats.hasRemaining()) {
                    val f=floats.get()
                    if (!f.isFinite()) { valid=false;break }
                    energy+=f.toDouble()*f
                }
                if (valid && energy/block<=0.003*0.003) return cut
            }
        }
        return available
    }

    // Each session is an atomic checkpoint. A disconnected session may be retried,
    // but a committed session never gets sent again.
    internal suspend fun windows(route:AiRoute,pcm:File,language:String,resumeDir:File?,progress:(Int)->Unit,
        send:suspend (Long,Int,(Int)->Unit)->List<Kata>):List<Kata> {
        require(route.validate(AiTask.TRANSCRIPT).isGeminiLiveTranscribe)
        require(pcm.length()>0 && pcm.length()%4L==0L) { "Audio kosong/rusak." }
        val total=pcm.length()/4
        val checkpoint=if(resumeDir!=null) withContext(Dispatchers.IO) {
            val identity=listOf(route.id,route.protocol.name,route.baseUrl,route.model,language,AiEngine.videoDigest(pcm)).joinToString("|")
            val hash=MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString(""){"%02x".format(it)}
            File(resumeDir,"live-$hash.json")
        } else null
        val result=mutableListOf<Kata>()
        var offset=0L
        if(checkpoint?.isFile==true) withContext(Dispatchers.IO) {
            val saved=JSONObject(checkpoint.readText())
            offset=saved.getLong("offset")
            require(saved.getInt("version")==1 && offset in 0..total) { "Checkpoint transkripsi tidak valid." }
            val words=decodeWords(saved.getJSONArray("words"))
            require(valid(words,0.0,offset.toDouble()/RATE)) { "Checkpoint timestamp tidak valid." }
            result+=words
        }
        var displayed=-1
        fun report(samples:Long) {
            val percent=(samples*100/total).toInt()
            if(percent!=displayed) { displayed=percent;progress(percent) }
        }
        report(offset)
        while(offset<total) {
            currentCoroutineContext().ensureActive()
            val max=minOf(MAX_SAMPLES,AiRequests.audioChunk(route,MAX_SAMPLES),(total-offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            val count=withContext(Dispatchers.IO){sessionSamples(pcm,offset,max,total)}
            val duration=count.toDouble()/RATE
            suspend fun once():List<Kata> = AiRequests.request(route,AiRequests.audioTokens(count.toLong())) {
                currentCoroutineContext()[AiWaitContext]?.update?.invoke("Gemini Live · ${offset/RATE}–${(offset+count)/RATE}s")
                // Report streaming progress, but do not reach the next committed
                // offset until the server has finalized and timestamp validation passes.
                send(offset,count) { n -> report(offset+n.coerceIn(0,count-1)) }
            }
            val words=try {
                try { once() } catch (e:LiveConnectionProblem) {
                    report(offset)
                    delay(1000)
                    once() // one bounded reconnect; quota reservations also cover this attempt
                }
            } catch(e:CancellationException){throw e}
            catch(e:AiQuotaPaused){throw e}
            catch(e:Exception){throw AiProblem("Sesi audio ${offset/RATE}–${(offset+count)/RATE} detik: ${AiDiagnostics.describe(e)}")}
            if(!valid(words,offset.toDouble()/RATE,offset.toDouble()/RATE+duration))
                throw AiProblem("Timestamp ucapan Gemini Live tidak valid pada sesi ${offset/RATE}–${(offset+count)/RATE} detik.")
            result+=words
            offset+=count
            if(checkpoint!=null)withContext(Dispatchers.IO){
                atomicText(checkpoint,JSONObject().put("version",1).put("offset",offset).put("words",encodeWords(result)).toString())
            }
            report(offset)
        }
        if(result.isEmpty()) throw AiProblem("Gemini Live tidak mengembalikan ucapan bertimestamp.")
        return result
    }

    private fun valid(words:List<Kata>,start:Double,end:Double):Boolean =
        words.all { it.w.isNotBlank() && it.a.isFinite() && it.b.isFinite() && it.a>=start-1e-9 && it.b>it.a && it.b<=end+1e-9 } &&
            words.zipWithNext().all { (a,b)->b.a>=a.b-1e-9 }

    private fun setup(language:String):String {
        val codes=JSONArray()
        when(language) { "id"->codes.put("id-ID"); "en"->codes.put("en-US") }
        return JSONObject().put("setup",JSONObject()
            .put("model","models/"+AiRoute.GEMINI_LIVE_TRANSCRIBE_MODEL)
            .put("generationConfig",JSONObject().put("responseModalities",JSONArray().put("TEXT")))
            .put("inputAudioTranscription",JSONObject().put("mode","VERBATIM").put("languageCodes",codes))).toString()
    }

    internal fun pcm16(raw:ByteArray,size:Int):ByteArray {
        val input=ByteBuffer.wrap(raw,0,size).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val output=ByteBuffer.allocate(size/2).order(ByteOrder.LITTLE_ENDIAN)
        while(input.hasRemaining()) {
            val f=input.get()
            output.putShort(if(f.isFinite())(f.coerceIn(-1f,1f)*32767f).toInt().toShort() else 0)
        }
        return output.array()
    }

    private data class Event(val json:JSONObject?,val afterEnd:Boolean,val closeCode:Int?=null)

    /** Real WebSocket transport; only the internal loopback test supplies another URL/client. */
    internal suspend fun exchange(request:Request,pcm:File,offset:Long,count:Int,language:String,transport:OkHttpClient,
        sent:(Int)->Unit,pace:suspend (Long)->Unit={delay(it)}):List<Kata> {
        require(count in 1..MAX_SAMPLES && offset>=0 && (offset+count)*4<=pcm.length())
        val eos=AtomicBoolean(false)
        val events=Channel<Event>(128)
        fun fail(e:AiProblem) { events.close(e) }
        val socket=transport.newWebSocket(request,object:WebSocketListener(){
            override fun onOpen(webSocket:WebSocket,response:Response) {
                if(!webSocket.send(setup(language))) fail(LiveConnectionProblem("Gemini Live gagal mengirim konfigurasi."))
            }
            private fun message(webSocket:WebSocket,text:String) {
                if(text.length>256*1024) { fail(AiProblem("Respons Gemini Live terlalu besar."));webSocket.cancel();return }
                val json=try{JSONObject(text)}catch(_:Exception){fail(AiProblem("Respons Gemini Live bukan JSON valid."));webSocket.cancel();return}
                if(!events.trySend(Event(json,eos.get())).isSuccess) { fail(AiProblem("Antrean respons Gemini Live penuh."));webSocket.cancel() }
            }
            override fun onMessage(webSocket:WebSocket,text:String)=message(webSocket,text)
            override fun onMessage(webSocket:WebSocket,bytes:ByteString) {
                if(bytes.size>256*1024) { fail(AiProblem("Respons Gemini Live terlalu besar."));webSocket.cancel() }
                else message(webSocket,bytes.utf8())
            }
            override fun onClosing(webSocket:WebSocket,code:Int,reason:String) {
                if(!events.trySend(Event(null,eos.get(),code)).isSuccess) fail(LiveConnectionProblem("Koneksi Gemini Live ditutup."))
                webSocket.close(if(code==1005)1000 else code,null)
            }
            override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) {
                fail(if(response!=null) AiDiagnostics.http(response.code,"",response.header("Retry-After"))
                    else LiveConnectionProblem("Koneksi Gemini Live gagal atau terputus."))
                response?.body?.close()
            }
        })
        var success=false
        try {
            fun send(json:JSONObject) {
                if(!socket.send(json.toString())) throw LiveConnectionProblem("Sesi Gemini Live terputus saat mengirim audio.")
            }
            val collector=LiveUtterances(offset.toDouble()/RATE,count.toDouble()/RATE)
            val result=withTimeoutOrNull(575_000L) { coroutineScope {
                val connected=withTimeoutOrNull(15_000L) {
                    var ready=false
                    while(!ready) {
                        val event=events.receive()
                        if(event.closeCode!=null) throw LiveConnectionProblem("Gemini Live menutup koneksi sebelum setup.")
                        val json=checkNotNull(event.json)
                        collector.accept(json,false)
                        ready=json.has("setupComplete")
                    }
                    true
                }
                if(connected!=true)throw LiveConnectionProblem("Gemini Live setup timeout.")
                // Receive continuously while sending PCM. Never append interim hypotheses.
                val receiver=async {
                    while(true) {
                        val event=if(collector.ended) withTimeoutOrNull(2000L){events.receive()} else events.receive()
                        if(event==null) break // allow delayed independent inputTranscription events after turnComplete
                        if(event.closeCode!=null) {
                            if(event.closeCode==1000 && collector.ended) break
                            throw LiveConnectionProblem("Gemini Live menutup sesi sebelum selesai (kode ${event.closeCode}).")
                        }
                        collector.accept(checkNotNull(event.json),event.afterEnd)
                    }
                    collector.finish()
                }
                withContext(Dispatchers.IO) {
                    RandomAccessFile(pcm,"r").use { input ->
                        input.seek(offset*4)
                        val raw=ByteArray(FRAME*4)
                        var n=0
                        val streamStart=System.nanoTime()
                        while(n<count) {
                            currentCoroutineContext().ensureActive()
                            val len=minOf(FRAME,count-n)
                            input.readFully(raw,0,len*4)
                            val audio=JSONObject().put("mimeType","audio/pcm;rate=16000")
                                .put("data",Base64.getEncoder().encodeToString(pcm16(raw,len*4)))
                            send(JSONObject().put("realtimeInput",JSONObject().put("audio",audio)))
                            n+=len
                            sent(n)
                            // Pace by the monotonic audio clock rather than accumulating a delay
                            // for every encoding operation. Abort if the transport stops draining.
                            if(socket.queueSize()>256*1024L) throw LiveConnectionProblem("Jaringan Gemini Live tidak dapat mengikuti streaming audio.")
                            val target=streamStart+n.toLong()*1_000_000_000L/RATE
                            val remaining=(target-System.nanoTime()+999_999L)/1_000_000L
                            pace(remaining.coerceIn(0L,100L))
                        }
                    }
                }
                eos.set(true)
                send(JSONObject().put("realtimeInput",JSONObject().put("audioStreamEnd",true)))
                withTimeoutOrNull(20_000L){receiver.await()} ?: throw LiveConnectionProblem("Gemini Live timeout menunggu hasil final.")
            } } ?: throw LiveConnectionProblem("Sesi Gemini Live melewati batas waktu aman.")
            success=true
            return result
        } finally {
            events.cancel()
            if(success) { if(!socket.close(1000,null))socket.cancel() } else socket.cancel()
        }
    }
}
