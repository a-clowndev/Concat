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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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

private open class LiveConnectionProblem(message: String): AiProblem(message)
// Unlike an ambiguous transcription/protocol failure, a closed transport
// cannot invalidate earlier activities whose final results were accepted.
private class LiveTransportProblem(message: String): LiveConnectionProblem(message)

/** A missing final is not an empty transcription. Keep the exact retry range. */
internal class LiveActivityTimeout(val offset:Long,val samples:Int, interim:Boolean): AiProblem(
    "Gemini Live timeout menunggu hasil final aktivitas %.2f–%.2f detik (%s)."
        .format(java.util.Locale.ROOT,offset/16000.0,(offset+samples)/16000.0,
            if(interim) "ada transkripsi sementara" else "tidak ada transkripsi sementara")
)

/** The shared Live response type makes offsets optional. Only a finalized
 * manual activity can be mapped to a known source interval without offsets. */
private fun liveContent(message: JSONObject): JSONObject? {
    message.optJSONObject("error")?.let {
        val status = it.optInt("code", 400).coerceIn(400,599)
        throw AiDiagnostics.http(status,message.toString())
    }
    val content = message.optJSONObject("serverContent") ?: return null
    if (content.optBoolean("interrupted")) throw LiveConnectionProblem("Sesi Gemini Live terinterupsi sebelum selesai.")
    return content
}

/** One explicitly delimited VAD activity. VERBATIM inputTranscription is the
 * final event; turnComplete/generationComplete are not acknowledgements of it.
 * Un-timed text gets only the actual transmitted turn's range, never per-word
 * interpolations or network arrival timestamps. */
internal class LiveTurn(private val origin: Double, private val duration: Double, private val streamStart: Double) {
    @Volatile private var interimPending = false
    fun hasInterim():Boolean = interimPending
    private var finished = false

    private fun seconds(final:JSONObject,field:String):Double? {
        if (!final.has(field) || final.isNull(field)) return null
        val value = (final.opt(field) as? String)?.takeIf { it.matches(Regex("[0-9]+(\\.[0-9]{1,9})?s")) }
            ?.dropLast(1)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        return value ?: throw AiProblem("Timestamp ucapan Gemini Live tidak valid ($field).")
    }

    fun accept(message: JSONObject, afterEnd: Boolean): List<Kata>? {
        val content = liveContent(message) ?: return null
        if ((content.optJSONObject("interimInputTranscription")?.opt("text") as? String).orEmpty().isNotBlank())
            interimPending = true
        val final = content.optJSONObject("inputTranscription") ?: return null
        if (!afterEnd || finished)
            throw LiveConnectionProblem("Gemini Live mengirim hasil final di luar batas aktivitas; potongan tidak disimpan.")
        val text = (final.opt("text") as? String)?.trim()
            ?: throw AiProblem("Gemini Live tidak mengembalikan teks final yang valid.")
        if (text.isEmpty()) {
            if (interimPending) throw AiProblem("Gemini Live tidak mengonfirmasi teks ucapan sementara.")
            finished = true
            return emptyList()
        }
        val a = seconds(final,"startOffset")
        val b = seconds(final,"endOffset")
        val streamEnd=streamStart+duration
        if ((a != null && !(a < duration || a >= streamStart-1e-9 && a < streamEnd)) ||
            (b != null && !(b > 0 && b <= duration+1e-9 || b > streamStart && b <= streamEnd+1e-9)) ||
            (a != null && b != null && b <= a))
            throw AiProblem("Timestamp ucapan Gemini Live berada di luar batas aktivitas atau terbalik.")
        var start=origin
        var end=origin+duration
        if (a != null && b != null) {
            val relative = a >= 0 && b <= duration+1e-9
            val session = a >= streamStart-1e-9 && b <= streamEnd+1e-9
            if (!relative && !session)
                throw AiProblem("Timestamp ucapan Gemini Live berada di luar batas aktivitas.")
            // The service's offsets may be relative to its audio stream or
            // current activity. Narrow only when the mapping is unambiguous.
            if (relative && !session) { start=origin+a;end=origin+minOf(b,duration) }
            else if (session && (!relative || streamStart==0.0)) {
                start=origin+maxOf(0.0,a-streamStart);end=origin+minOf(duration,b-streamStart)
            }
        }
        finished = true
        return listOf(Kata(text,start,end))
    }
}

internal data class LiveSession(val consumed: Int, val words: List<Kata>, val timeout:LiveActivityTimeout?=null)

internal object GeminiLive {
    private const val RATE = 16000
    internal const val MAX_SAMPLES = RATE * 9 * 60
    private const val FRAME = RATE / 10
    private const val SESSION_WALL_MS = 575_000L
    private const val FINAL_WAIT_MS = 35_000L
    private const val GO_AWAY_MARGIN_MS = 250L
    private const val CLOSE_WAIT_MS = 1000L
    private const val MAX_FINAL_RETRIES = 2
    private const val MIN_REPAIR_SAMPLES = RATE * 3
    internal const val TURN_SAMPLES = RATE * 12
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

    // Only confirmed source prefixes are committed. On a missing final within
    // a session, keep the preceding confirmed activities and retry the failed
    // range on a fresh socket; never count the timeout as silence.
    internal suspend fun windows(route:AiRoute,pcm:File,language:String,resumeDir:File?,progress:(Int)->Unit,
        send:suspend (Long,Int,(Int)->Unit)->LiveSession):List<Kata> {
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
        var repairEnd=0L
        var repairChunk=0
        var timeoutsAtOffset=0
        suspend fun retryFinal(timeout:LiveActivityTimeout) {
            require(timeout.offset==offset && timeout.samples in 1..TURN_SAMPLES &&
                offset+timeout.samples<=total) { "Rentang aktivitas Gemini Live tidak valid." }
            if(timeoutsAtOffset>=MAX_FINAL_RETRIES) {
                val saved=if(checkpoint!=null && offset>0) " Checkpoint sampai %.2f detik disimpan."
                    .format(java.util.Locale.ROOT,offset.toDouble()/RATE) else ""
                throw AiProblem("${timeout.message}$saved Aktivitas ini belum terkonfirmasi setelah $MAX_FINAL_RETRIES percobaan ulang.")
            }
            timeoutsAtOffset++
            repairEnd=maxOf(repairEnd,offset+timeout.samples)
            // First reconnect at the same boundary. A second timeout retries
            // smaller activities; only the failed source interval is affected.
            repairChunk=if(timeoutsAtOffset==1) timeout.samples
                else minOf(timeout.samples,maxOf(MIN_REPAIR_SAMPLES,timeout.samples/2))
            report(offset)
            currentCoroutineContext()[AiWaitContext]?.update?.invoke(
                "Gemini Live · coba ulang aktivitas ${offset/RATE}–${(offset+repairChunk)/RATE}s ($timeoutsAtOffset/$MAX_FINAL_RETRIES)")
            delay(1000)
        }
        report(offset)
        while(offset<total) {
            currentCoroutineContext().ensureActive()
            if(offset>=repairEnd) { repairEnd=0; repairChunk=0 }
            val max=minOf(MAX_SAMPLES,AiRequests.audioChunk(route,MAX_SAMPLES),(total-offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                if(repairEnd>offset) minOf(repairChunk.toLong(),repairEnd-offset).toInt() else MAX_SAMPLES)
            val count=withContext(Dispatchers.IO){sessionSamples(pcm,offset,max,total)}
            val begin=offset
            suspend fun once():LiveSession = AiRequests.request(route,AiRequests.audioTokens(count.toLong())) {
                currentCoroutineContext()[AiWaitContext]?.update?.invoke("Gemini Live · ${begin/RATE}–${(begin+count)/RATE}s")
                send(begin,count) { n -> report(begin+n.coerceIn(0,count-1)) }
            }
            val session=try {
                try { once() } catch (e:LiveConnectionProblem) {
                    report(begin)
                    delay(1000)
                    once() // one bounded reconnect; quota reservations also cover this attempt
                }
            } catch(e:CancellationException){throw e}
            catch(e:AiQuotaPaused){throw e}
            catch(e:LiveActivityTimeout) {
                retryFinal(e)
                continue
            }
            catch(e:Exception){throw AiProblem("Sesi audio ${begin/RATE}–${(begin+count)/RATE} detik: ${AiDiagnostics.describe(e)}")}
            val unconfirmed=session.timeout
            if(session.consumed !in 1..count ||
                !valid(session.words,begin.toDouble()/RATE,(begin+session.consumed).toDouble()/RATE) ||
                unconfirmed!=null && (unconfirmed.offset!=begin+session.consumed ||
                    unconfirmed.samples !in 1..minOf(TURN_SAMPLES,count-session.consumed)))
                throw AiProblem("Timestamp/rentang ucapan Gemini Live tidak valid pada sesi ${begin/RATE}–${(begin+count)/RATE} detik.")
            result+=session.words
            offset+=session.consumed
            if(checkpoint!=null)withContext(Dispatchers.IO){
                atomicText(checkpoint,JSONObject().put("version",1).put("offset",offset).put("words",encodeWords(result)).toString())
            }
            report(offset)
            timeoutsAtOffset=0
            if(unconfirmed!=null) retryFinal(unconfirmed)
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
            .put("realtimeInputConfig",JSONObject().put("automaticActivityDetection",JSONObject().put("disabled",true)))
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

    private data class Event(val json:JSONObject?,val turn:Int,val afterEnd:Boolean,val closeCode:Int?=null)

    /** Real WebSocket transport; only the internal loopback test supplies another URL/client. */
    internal suspend fun exchange(request:Request,pcm:File,offset:Long,count:Int,language:String,transport:OkHttpClient,
        sent:(Int)->Unit,pace:suspend (Long)->Unit={delay(it)},wallBudgetMs:Long=SESSION_WALL_MS,
        finalWaitMs:Long=FINAL_WAIT_MS):LiveSession {
        require(count in 1..MAX_SAMPLES && offset>=0 && (offset+count)*4<=pcm.length())
        require(wallBudgetMs in 1..SESSION_WALL_MS && finalWaitMs in 1..FINAL_WAIT_MS)
        val openedAt=System.nanoTime()
        fun elapsedMs()=(System.nanoTime()-openedAt)/1_000_000L
        val eos=AtomicBoolean(false)
        val activeTurn=AtomicInteger(0)
        val events=Channel<Event>(128)
        val closed=CompletableDeferred<Unit>()
        // GoAway is an advance notice, not an error or transcript. Record
        // it on the listener thread so no new turn starts after we see it.
        val goAwayDeadline=AtomicLong(Long.MAX_VALUE)
        fun noticeReceived()=goAwayDeadline.get()!=Long.MAX_VALUE
        fun timeLeftMs()=goAwayDeadline.get()-elapsedMs()
        fun goAwayProblem()=LiveTransportProblem("Gemini Live meminta sesi ditutup sebelum aktivitas terkonfirmasi.")
        fun recordGoAway(json:JSONObject) {
            if(!json.has("goAway")) return
            val duration=(json.optJSONObject("goAway")?.opt("timeLeft") as? String)
                ?.takeIf { it.matches(Regex("[0-9]+(\\.[0-9]{1,9})?s")) }
                ?.dropLast(1)?.toDoubleOrNull()?.takeIf { it.isFinite() }
            val ms=duration?.let { (it*1000).coerceIn(0.0,SESSION_WALL_MS.toDouble()).toLong() } ?: 0L
            val deadline=elapsedMs()+(ms-GO_AWAY_MARGIN_MS).coerceAtLeast(0L)
            goAwayDeadline.accumulateAndGet(deadline,::minOf)
        }
        suspend fun receiveEvent():Event {
            if(!noticeReceived()) return events.receive()
            val remaining=timeLeftMs()
            if(remaining<=0)throw goAwayProblem()
            return withTimeoutOrNull(remaining){events.receive()} ?: throw goAwayProblem()
        }
        fun fail(e:AiProblem) { events.close(e) }
        val socket=transport.newWebSocket(request,object:WebSocketListener(){
            override fun onOpen(webSocket:WebSocket,response:Response) {
                if(!webSocket.send(setup(language))) fail(LiveTransportProblem("Gemini Live gagal mengirim konfigurasi."))
            }
            private fun message(webSocket:WebSocket,text:String) {
                if(text.length>256*1024) { fail(AiProblem("Respons Gemini Live terlalu besar."));webSocket.cancel();return }
                val json=try{JSONObject(text)}catch(_:Exception){fail(AiProblem("Respons Gemini Live bukan JSON valid."));webSocket.cancel();return}
                recordGoAway(json)
                if(!events.trySend(Event(json,activeTurn.get(),eos.get())).isSuccess) { fail(AiProblem("Antrean respons Gemini Live penuh."));webSocket.cancel() }
            }
            override fun onMessage(webSocket:WebSocket,text:String)=message(webSocket,text)
            override fun onMessage(webSocket:WebSocket,bytes:ByteString) {
                if(bytes.size>256*1024) { fail(AiProblem("Respons Gemini Live terlalu besar."));webSocket.cancel() }
                else message(webSocket,bytes.utf8())
            }
            override fun onClosing(webSocket:WebSocket,code:Int,reason:String) {
                if(!events.trySend(Event(null,activeTurn.get(),eos.get(),code)).isSuccess) fail(LiveTransportProblem("Koneksi Gemini Live ditutup."))
                webSocket.close(if(code==1005)1000 else code,null)
            }
            override fun onClosed(webSocket:WebSocket,code:Int,reason:String) {
                closed.complete(Unit)
            }
            override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?) {
                fail(if(response!=null) AiDiagnostics.http(response.code,"",response.header("Retry-After"))
                    else LiveTransportProblem("Koneksi Gemini Live gagal atau terputus."))
                response?.body?.close()
                closed.complete(Unit)
            }
        })
        var success=false
        val words=mutableListOf<Kata>()
        var sourceSent=0
        try {
            fun send(json:JSONObject) {
                if(!socket.send(json.toString())) throw LiveTransportProblem("Sesi Gemini Live terputus saat mengirim audio.")
            }
            val result=withTimeoutOrNull(wallBudgetMs) { coroutineScope {
                val connected=withTimeoutOrNull(15_000L) {
                    var ready=false
                    while(!ready) {
                        val event=receiveEvent()
                        if(event.closeCode!=null) throw LiveTransportProblem("Gemini Live menutup koneksi sebelum setup.")
                        val json=checkNotNull(event.json)
                        if(liveContent(json)?.has("inputTranscription")==true)
                            throw LiveConnectionProblem("Gemini Live mengirim hasil sebelum aktivitas audio.")
                        ready=json.has("setupComplete")
                        if(!ready && noticeReceived())throw goAwayProblem()
                    }
                    true
                }
                if(connected!=true)throw LiveTransportProblem("Gemini Live setup timeout.")
                var audioSent=0
                var textSize=0
                while(sourceSent<count) {
                    currentCoroutineContext().ensureActive()
                    if(noticeReceived()) {
                        if(sourceSent==0)throw goAwayProblem()
                        break
                    }
                    val len=withContext(Dispatchers.IO) {
                        sessionSamples(pcm,offset+sourceSent,minOf(TURN_SAMPLES,count-sourceSent),offset+count)
                    }
                    // VAD finalization costs additional wall time. Close at a
                    // confirmed turn boundary instead of entering an activity
                    // that cannot safely finish within the connection limit.
                    val elapsed=elapsedMs()
                    val needed=(len.toLong()*1000+RATE-1)/RATE+finalWaitMs+1000
                    if(sourceSent>0 && elapsed+needed>=wallBudgetMs) break
                    val audio=withContext(Dispatchers.IO) {
                        val raw=ByteArray(len*4)
                        RandomAccessFile(pcm,"r").use { input -> input.seek((offset+sourceSent)*4);input.readFully(raw) }
                        pcm16(raw,raw.size)
                    }
                    // Only skip digital silence (all samples sent to Google would be zero).
                    // Source offsets are not compressed; the provider audio clock is tracked separately.
                    if(audio.all { it==0.toByte() }) {
                        sourceSent+=len
                        sent(sourceSent)
                        continue
                    }
                    // The notice may have arrived while loading PCM. Close
                    // at the last confirmed boundary, without starting audio.
                    if(noticeReceived()) {
                        if(sourceSent==0)throw goAwayProblem()
                        break
                    }
                    eos.set(false)
                    val turn=activeTurn.incrementAndGet()
                    val collector=LiveTurn((offset+sourceSent).toDouble()/RATE,len.toDouble()/RATE,audioSent.toDouble()/RATE)
                    val final=coroutineScope {
                        val receiver=async {
                            var answer:List<Kata>?=null
                            while(answer==null) {
                                val event=receiveEvent()
                                if(event.closeCode!=null)
                                    throw LiveTransportProblem("Gemini Live menutup sesi sebelum aktivitas selesai (kode ${event.closeCode}).")
                                val json=checkNotNull(event.json)
                                val content=liveContent(json)
                                if(event.turn!=turn) {
                                    if(content?.has("inputTranscription")==true)
                                        throw LiveConnectionProblem("Gemini Live mengirim hasil final terlambat di luar aktivitas.")
                                } else answer=collector.accept(json,event.afterEnd)
                            }
                            answer
                        }
                        send(JSONObject().put("realtimeInput",JSONObject().put("activityStart",JSONObject())))
                        var n=0
                        val streamStart=System.nanoTime()
                        while(n<len) {
                            currentCoroutineContext().ensureActive()
                            // If the remaining notice time cannot even carry
                            // the remaining PCM, replay only this activity.
                            if(noticeReceived() && timeLeftMs()<(len-n).toLong()*1000/RATE)
                                throw goAwayProblem()
                            val frame=minOf(FRAME,len-n)
                            val packet=JSONObject().put("mimeType","audio/pcm;rate=16000")
                                .put("data",Base64.getEncoder().encodeToString(audio.copyOfRange(n*2,(n+frame)*2)))
                            send(JSONObject().put("realtimeInput",JSONObject().put("audio",packet)))
                            n+=frame
                            sent(sourceSent+n)
                            if(socket.queueSize()>256*1024L) throw LiveTransportProblem("Jaringan Gemini Live tidak dapat mengikuti streaming audio.")
                            val target=streamStart+n.toLong()*1_000_000_000L/RATE
                            val remaining=(target-System.nanoTime()+999_999L)/1_000_000L
                            pace(remaining.coerceIn(0L,100L))
                        }
                        if(noticeReceived() && timeLeftMs()<=0)throw goAwayProblem()
                        eos.set(true)
                        send(JSONObject().put("realtimeInput",JSONObject().put("activityEnd",JSONObject())))
                        // Google documents the final inputTranscription event for manual
                        // VERBATIM activities. Waiting for turnComplete is incorrect.
                        withTimeoutOrNull(finalWaitMs){receiver.await()}
                            ?: throw LiveActivityTimeout(offset+sourceSent,len,collector.hasInterim())
                    }
                    words+=final
                    textSize+=final.sumOf { it.w.length }
                    if(words.size>5000 || textSize>512*1024) throw AiProblem("Transkrip Gemini Live terlalu besar.")
                    audioSent+=len
                    sourceSent+=len
                }
                LiveSession(sourceSent,words)
            } } ?: throw LiveTransportProblem("Sesi Gemini Live melewati batas waktu aman.")
            success=true
            return result
        } catch (timeout:LiveActivityTimeout) {
            // Don't keep the stalled socket open: late finals could be assigned
            // to another activity. Only the already finalized prefix is usable.
            if(sourceSent==0) throw timeout
            return LiveSession(sourceSent,words.toList(),timeout)
        } catch (transport:LiveTransportProblem) {
            // Rollover/abrupt close: retain only final-confirmed samples and
            // exact digital silence. The next socket resumes at this offset.
            // A failure before any progress still uses the bounded reconnect.
            if(sourceSent==0)throw transport
            return LiveSession(sourceSent,words.toList())
        } finally {
            events.cancel()
            // Don't overlap old/new provider sessions. Allow a bounded close
            // handshake on normal rollover; force-close a stalled connection.
            try {
                if(success && socket.close(1000,null)) {
                    val wait=if(noticeReceived())minOf(CLOSE_WAIT_MS,timeLeftMs().coerceAtLeast(1L)) else CLOSE_WAIT_MS
                    withTimeoutOrNull(wait){closed.await()}
                }
            } finally { socket.cancel() }
        }
    }
}
