// SPDX-License-Identifier: GPL-3.0-only
package app.concat.editor.ai.providers

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

private fun utterance(text:String,start:String,end:String) = JSONObject().put("serverContent",JSONObject()
    .put("inputTranscription",JSONObject().put("text",text).put("startOffset",start).put("endOffset",end)))
private fun preview(text:String,end:String) = JSONObject().put("serverContent",JSONObject()
    .put("interimInputTranscription",JSONObject().put("text",text).put("endOffset",end)))
private fun complete()=JSONObject("""{"serverContent":{"turnComplete":true,"interactionStatus":"IDLE"}}""")

/** Minimal loopback peer that checks the byte-level WebSocket upgrade and masked frames.
 * The client is the real OkHttp transport, not a mocked WebSocket listener. */
private class WsPeer(private val input:DataInputStream,private val output:DataOutputStream) {
    fun read(): Pair<Int,ByteArray> {
        val first=input.readUnsignedByte()
        val header=input.readUnsignedByte()
        check(first and 128 != 0 && header and 128 != 0)
        val length=when(val n=header and 127){126->input.readUnsignedShort();127->input.readLong().toInt();else->n}
        check(length in 0..(1024*1024))
        val mask=ByteArray(4).also{input.readFully(it)}
        val payload=ByteArray(length).also{input.readFully(it)}
        for(i in payload.indices)payload[i]=(payload[i].toInt() xor mask[i%4].toInt()).toByte()
        return (first and 15) to payload
    }
    fun json():JSONObject {
        val (code,bytes)=read()
        check(code==1)
        return JSONObject(bytes.toString(Charsets.UTF_8))
    }
    fun write(code:Int,bytes:ByteArray) {
        output.writeByte(128 or code)
        if(bytes.size<126)output.writeByte(bytes.size)
        else {check(bytes.size<65536);output.writeByte(126);output.writeShort(bytes.size)}
        output.write(bytes)
        output.flush()
    }
    fun send(json:JSONObject,binary:Boolean=false)=write(if(binary)2 else 1,json.toString().toByteArray())
}

private fun handshake(input:DataInputStream,output:DataOutputStream):WsPeer {
    fun line():String {
        val b=StringBuilder()
        while(true){val c=input.readUnsignedByte();if(c==10)return b.toString().trimEnd('\r');b.append(c.toChar());check(b.length<8192)}
    }
    check(line().startsWith("GET /live "))
    val headers=mutableMapOf<String,String>()
    while(true){val l=line();if(l.isEmpty())break;headers[l.substringBefore(':').lowercase()]=l.substringAfter(':').trim()}
    check(headers["upgrade"]?.lowercase()=="websocket")
    val key=checkNotNull(headers["sec-websocket-key"])
    val accept=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
        .digest((key+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
    output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
    output.flush()
    return WsPeer(input,output)
}

fun main():Unit=runBlocking {
    var tests=0
    fun pass(name:String){tests++;println("PASS $name")}
    fun rejected(f:()->Unit){check(runCatching(f).exceptionOrNull() is AiProblem)}
    val collector=LiveUtterances(540.0,20.0)
    collector.accept(preview("wrong interim","5.1s"),false)
    collector.accept(complete(),false)
    check(!collector.ended);rejected{collector.finish()}
    collector.accept(utterance("Halo dunia","2.3s","5.1s"),false)
    collector.accept(complete(),true)
    collector.accept(utterance("Kalimat kedua","6s","7s"),true)
    collector.accept(utterance("Kalimat kedua","6s","7s"),true)
    check(collector.finish()==listOf(Kata("Halo dunia",542.3,545.1),Kata("Kalimat kedua",546.0,547.0)))
    pass("source-relative utterance offsets, speculative text ignored, prior turn not completion, late final, exact duplicate")
    for(bad in listOf(
        JSONObject("""{"serverContent":{"inputTranscription":{"text":"missing"}}}"""),
        utterance("invalid","19s","12.5s"),utterance("past end","1s","21s"),
        utterance("zero","2s","2s"),utterance("bad syntax","1m","2s"))) {
        rejected{LiveUtterances(0.0,20.0).accept(bad,true)}
    }
    val pending=LiveUtterances(0.0,20.0)
    pending.accept(utterance("first","1s","2s"),false)
    pending.accept(preview("unconfirmed","4s"),true)
    pending.accept(complete(),true)
    rejected{pending.finish()}
    val overlap=LiveUtterances(0.0,20.0)
    overlap.accept(utterance("first","1s","3s"),false)
    overlap.accept(utterance("second","2s","4s"),true)
    overlap.accept(complete(),true)
    rejected{overlap.finish()}
    val empty=LiveUtterances(0.0,20.0);empty.accept(complete(),true);rejected{empty.finish()}
    pass("missing, inverted, zero, out-of-range, unconfirmed, overlapping and empty results fail closed")
    val raw=ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putFloat(1f).putFloat(-1f).putFloat(.5f).putFloat(Float.NaN).array()
    val samples=ByteBuffer.wrap(GeminiLive.pcm16(raw,raw.size)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    check(List(4){samples.get().toInt()}==listOf(32767,-32767,16383,0))
    pass("PCM float to 16-bit little endian sample conversion")
    val dir=Files.createTempDirectory("live-tests").toFile()
    val pool=Executors.newSingleThreadExecutor()
    val client=OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
    try {
        val pcm=dir.resolve("tiny.pcm")
        RandomAccessFile(pcm,"rw").use{f->f.setLength(4000L*4);f.write(raw)}
        val server=ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))
        server.use {
            val peer=pool.submit {
                server.accept().use { socket ->
                    socket.soTimeout=8000
                    val ws=handshake(DataInputStream(BufferedInputStream(socket.getInputStream())),
                        DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                    val setup=ws.json().getJSONObject("setup")
                    check(setup.getString("model")=="models/gemini-3.5-transcribe-live")
                    check(setup.getJSONObject("inputAudioTranscription").getString("mode")=="VERBATIM")
                    check(setup.getJSONObject("inputAudioTranscription").getJSONArray("languageCodes").getString(0)=="id-ID")
                    ws.send(JSONObject("""{"setupComplete":{}}"""),binary=true)
                    var frames=0
                    for(size in listOf(3200,3200,1600)) {
                        val audio=ws.json().getJSONObject("realtimeInput").getJSONObject("audio")
                        check(audio.getString("mimeType")=="audio/pcm;rate=16000")
                        val pcmBytes=Base64.getDecoder().decode(audio.getString("data"))
                        check(pcmBytes.size==size)
                        if(frames==0){
                            check(ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).short==32767.toShort())
                            ws.send(preview("not final","0.1s"))
                            ws.send(complete()) // earlier turn does not finalize the session
                            ws.send(utterance("first","0.01s","0.1s"))
                        }
                        frames++
                    }
                    check(ws.json().getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
                    ws.send(preview("second tentative","0.22s"))
                    ws.send(complete())
                    Thread.sleep(100)
                    ws.send(utterance("second final","0.15s","0.22s"),binary=true)
                    val (code,bytes)=ws.read();check(code==8);ws.write(8,bytes)
                }
            }
            val sent=mutableListOf<Int>()
            val words=GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                pcm,0,4000,"id",client,{sent+=it},pace={delay(5)})
            peer.get(10,TimeUnit.SECONDS)
            check(sent==listOf(1600,3200,4000))
            check(words==listOf(Kata("first",0.01,0.1),Kata("second final",0.15,0.22)))
        }
        pass("actual loopback WebSocket setup, 100ms chunks, exact PCM, binary/text events, EOS and delayed final")
        val route=AiRoute(label="Live",protocol=AiProtocol.GEMINI,baseUrl=AiProtocol.GEMINI.defaultUrl,model=AiRoute.GEMINI_LIVE_TRANSCRIBE_MODEL)
        check(AiRateLimits.defaults(route)==AiRateLimits(0,20000,0))
        val disconnected=ServerSocket(0,2,InetAddress.getByName("127.0.0.1"))
        disconnected.use {
            val peer=pool.submit {
                repeat(2){attempt->
                    disconnected.accept().use { socket ->
                        socket.soTimeout=8000
                        val ws=handshake(DataInputStream(BufferedInputStream(socket.getInputStream())),
                            DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                        check(ws.json().has("setup"));ws.send(JSONObject("""{"setupComplete":{}}"""))
                        if(attempt==0){
                            check(ws.json().getJSONObject("realtimeInput").has("audio"))
                            ws.write(8,ByteBuffer.allocate(2).putShort(1011.toShort()).array())
                        } else {
                            repeat(3){check(ws.json().getJSONObject("realtimeInput").has("audio"))}
                            check(ws.json().getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
                            ws.send(utterance("recovered","0.01s","0.2s"));ws.send(complete())
                            val (code,bytes)=ws.read();check(code==8);ws.write(8,bytes)
                        }
                    }
                }
            }
            var attempts=0
            val recovered=GeminiLive.windows(route,pcm,"id",dir.resolve("disconnect"),{}){offset,count,sent->
                attempts++
                GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${disconnected.localPort}/live").build(),
                    pcm,offset,count,"id",client,sent,pace={delay(30)})
            }
            check(attempts==2 && recovered==listOf(Kata("recovered",.01,.2)))
            peer.get(10,TimeUnit.SECONDS)
        }
        pass("actual WebSocket disconnect retries same uncommitted session once; successful transcript not duplicated")
        val cancelServer=ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))
        cancelServer.use {
            val ready=CompletableDeferred<Unit>()
            val peer=pool.submit<Boolean> {
                cancelServer.accept().use { socket ->
                    socket.soTimeout=5000
                    val input=DataInputStream(BufferedInputStream(socket.getInputStream()))
                    val ws=handshake(input,DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                    check(ws.json().has("setup"))
                    ready.complete(Unit)
                    // Do not acknowledge setup; cancellation must close the socket.
                    input.read()==-1
                }
            }
            val blocked=async {
                GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${cancelServer.localPort}/live").build(),
                    pcm,0,4000,"id",client,{})
            }
            withTimeout(5000L){ready.await()}
            blocked.cancel()
            val cancelled=runCatching{blocked.await()}.exceptionOrNull()
            check(cancelled is CancellationException && peer.get(6,TimeUnit.SECONDS))
        }
        pass("caller cancellation actually closes blocked WebSocket setup; no timeout swallowed")
        check(AiRequests.audioTokens(GeminiLive.MAX_SAMPLES.toLong())==17792)
        val large=dir.resolve("long.pcm")
        val max=GeminiLive.MAX_SAMPLES
        RandomAccessFile(large,"rw").use{it.setLength((2L*max+7*16000)*4)}
        val windows=mutableListOf<Pair<Long,Int>>()
        val resumeDir=dir.resolve("resume")
        fun phrase(offset:Long,count:Int):List<Kata> {
            val a=offset/16000.0
            return listOf(Kata("session $a",a+.1,a+minOf(.5,count/16000.0)))
        }
        val pause=runCatching {
            GeminiLive.windows(route,large,"id",resumeDir,{}) { offset,count,sent ->
                windows+=offset to count
                if(offset==max.toLong())throw AiQuotaPaused("simulated pause")
                sent(count);phrase(offset,count)
            }
        }.exceptionOrNull()
        check(pause is AiQuotaPaused)
        check(JSONObject(resumeDir.listFiles()!!.single().readText()).getLong("offset")==max.toLong())
        val result=GeminiLive.windows(route,large,"id",resumeDir,{}) { offset,count,sent ->
            windows+=offset to count;sent(count);phrase(offset,count)
        }
        check(windows==listOf(0L to max,max.toLong() to max,max.toLong() to max,2L*max to 7*16000))
        check(result.map{it.a}==listOf(.1,540.1,1080.1))
        pass("9-minute cap, second-session pause, durable checkpoint, exact 540/1080-second offsets")
        val boundary=dir.resolve("boundary.pcm")
        RandomAccessFile(boundary,"rw").use{f->
            f.setLength(10L*16000*4);f.seek(7L*16000*4)
            val loud=ByteBuffer.allocate(2*16000*4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(2*16000){loud.putFloat(.2f)}
            f.write(loud.array())
        }
        check(GeminiLive.sessionSamples(boundary,0,9*16000,10L*16000)==7*16000)
        pass("energy boundary selects quiet point without losing or overlapping audio")
    } finally {
        client.dispatcher.executorService.shutdownNow();client.connectionPool.evictAll()
        pool.shutdownNow();dir.deleteRecursively()
    }
    check(tests==8)
    println("$tests/8 Gemini Live tests passed")
}
