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
private fun untimed(text:String) = JSONObject().put("serverContent",JSONObject()
    .put("inputTranscription",JSONObject().put("text",text)))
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
    val collector=LiveTurn(540.0,12.0,0.0)
    check(collector.accept(preview("wrong interim","5.1s"),false)==null)
    check(collector.accept(complete(),false)==null)
    check(collector.accept(complete(),true)==null)
    check(collector.accept(untimed("Halo dunia"),true)==listOf(Kata("Halo dunia",540.0,552.0)))
    rejected{collector.accept(untimed("unexpected duplicate"),true)}
    check(LiveTurn(552.0,12.0,12.0).accept(utterance("native","13s","15.1s"),true)==
        listOf(Kata("native",553.0,555.1)))
    check(LiveTurn(552.0,12.0,12.0).accept(utterance("relative","1s","3.1s"),true)==
        listOf(Kata("relative",553.0,555.1)))
    check(LiveTurn(542.0,12.0,2.0).accept(utterance("ambiguous","3s","5s"),true)==
        listOf(Kata("ambiguous",542.0,554.0)))
    val missingStart=JSONObject().put("serverContent",JSONObject().put("inputTranscription",
        JSONObject().put("text","start optional").put("endOffset","3s")))
    check(LiveTurn(0.0,12.0,0.0).accept(missingStart,true)==listOf(Kata("start optional",0.0,12.0)))
    pass("reported missing offsets use bounded source activity; unambiguous native offsets retained; no interim or turnComplete commit")
    for(bad in listOf(
        utterance("invalid","19s","12.5s"),utterance("past end","1s","21s"),
        utterance("zero","2s","2s"),utterance("bad syntax","1m","2s"))) {
        rejected{LiveTurn(0.0,20.0,0.0).accept(bad,true)}
    }
    rejected{LiveTurn(0.0,12.0,0.0).accept(untimed("premature"),false)}
    rejected{LiveTurn(0.0,12.0,0.0).accept(JSONObject("""{"serverContent":{"inputTranscription":{}}}"""),true)}
    rejected{LiveTurn(36.0,12.0,36.0).accept(JSONObject().put("serverContent",JSONObject().put("inputTranscription",JSONObject().put("text","stale").put("endOffset","20s"))),true)}
    val pending=LiveTurn(0.0,12.0,0.0)
    check(pending.accept(preview("unconfirmed","4s"),true)==null)
    check(pending.accept(complete(),true)==null)
    rejected{pending.accept(untimed(""),true)}
    check(LiveTurn(0.0,12.0,0.0).accept(untimed(""),true)==emptyList<Kata>())
    pass("invalid, premature, unconfirmed text fails closed; empty finalized activity represents no speech")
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
                    check(setup.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection").getBoolean("disabled"))
                    ws.send(JSONObject("""{"setupComplete":{}}"""),binary=true)
                    check(ws.json().getJSONObject("realtimeInput").has("activityStart"))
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
                        }
                        frames++
                    }
                    check(ws.json().getJSONObject("realtimeInput").has("activityEnd"))
                    ws.send(preview("second tentative","0.22s"))
                    ws.send(complete()) // irrelevant; actual final text is the acknowledgement
                    Thread.sleep(100)
                    ws.send(untimed("real Google-style final"),binary=true)
                    val (code,bytes)=ws.read();check(code==8);ws.write(8,bytes)
                }
            }
            val sent=mutableListOf<Int>()
            val words=GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                pcm,0,4000,"id",client,{sent+=it},pace={delay(5)})
            peer.get(10,TimeUnit.SECONDS)
            check(sent==listOf(1600,3200,4000))
            check(words==LiveSession(4000,listOf(Kata("real Google-style final",0.0,.25))))
        }
        pass("actual loopback WebSocket: manual activity, 100ms exact PCM, binary/text events, missing offsets and delayed final")
        val multiple=dir.resolve("multiple.pcm")
        val turn=GeminiLive.TURN_SAMPLES
        RandomAccessFile(multiple,"rw").use { out ->
            out.setLength((2L*turn+32000)*4)
            val loud=ByteBuffer.allocate(turn*4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(turn){loud.putFloat(.1f)}
            out.write(loud.array())
            out.seek(2L*turn*4)
            out.write(loud.array(),0,32000*4)
        }
        ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { server ->
            val peer=pool.submit {
                server.accept().use { socket ->
                    socket.soTimeout=8000
                    val ws=handshake(DataInputStream(BufferedInputStream(socket.getInputStream())),
                        DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                    check(ws.json().has("setup"));ws.send(JSONObject("""{"setupComplete":{}}"""))
                    for((i,frames) in listOf(turn/1600,20).withIndex()) {
                        check(ws.json().getJSONObject("realtimeInput").has("activityStart"))
                        repeat(frames) { check(ws.json().getJSONObject("realtimeInput").has("audio")) }
                        check(ws.json().getJSONObject("realtimeInput").has("activityEnd"))
                        ws.send(untimed("turn ${i+1}"))  // no turnComplete, no offsets
                    }
                    val (code,bytes)=ws.read();check(code==8);ws.write(8,bytes)
                }
            }
            val words=GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                multiple,0,2*turn+32000,"id",client,{},pace={delay(1)})
            peer.get(10,TimeUnit.SECONDS)
            check(words==LiveSession(2*turn+32000,listOf(Kata("turn 1",0.0,12.0),Kata("turn 2",24.0,26.0)))) { words }
        }
        pass("two explicitly finalized turns share one WebSocket; digital silence preserves source offsets")
        ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { server ->
            val peer=pool.submit {
                server.accept().use { socket ->
                    socket.soTimeout=8000
                    val ws=handshake(DataInputStream(BufferedInputStream(socket.getInputStream())),
                        DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                    check(ws.json().has("setup"));ws.send(JSONObject("""{"setupComplete":{}}"""))
                    check(ws.json().getJSONObject("realtimeInput").has("activityStart"))
                    repeat(turn/1600) { check(ws.json().getJSONObject("realtimeInput").has("audio")) }
                    check(ws.json().getJSONObject("realtimeInput").has("activityEnd"))
                    ws.send(untimed("confirmed before rollover"))
                    val (code,bytes)=ws.read();check(code==8);ws.write(8,bytes)
                }
            }
            val session=GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                multiple,0,2*turn+32000,"id",client,{},pace={delay(1)},wallBudgetMs=25_000)
            peer.get(10,TimeUnit.SECONDS)
            check(session==LiveSession(turn,listOf(Kata("confirmed before rollover",0.0,12.0))))
        }
        pass("actual WebSocket wall clock budget closes only after confirmed activity, no phantom progress")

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
                        check(ws.json().getJSONObject("realtimeInput").has("activityStart"))
                        if(attempt==0){
                            check(ws.json().getJSONObject("realtimeInput").has("audio"))
                            ws.write(8,ByteBuffer.allocate(2).putShort(1011.toShort()).array())
                        } else {
                            repeat(3){check(ws.json().getJSONObject("realtimeInput").has("audio"))}
                            check(ws.json().getJSONObject("realtimeInput").has("activityEnd"))
                            ws.send(utterance("recovered","0.01s","0.2s"))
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

        // Exercise Google-style GoAway over real WebSockets, not a synthetic
        // LiveSession result. The same 26s file contains 12s speech, 12s
        // exact digital silence, and 2s speech.
        fun goAway(time:String?)=JSONObject().put("goAway",JSONObject().apply {
            if(time!=null)put("timeLeft",time)
        })
        fun WsPeer.activity(frames:Int) {
            check(json().getJSONObject("realtimeInput").has("activityStart"))
            repeat(frames) { check(json().getJSONObject("realtimeInput").has("audio")) }
            check(json().getJSONObject("realtimeInput").has("activityEnd"))
        }
        fun WsPeer.ackClose() {
            val (code,bytes)=read();check(code==8);write(8,bytes)
        }
        val noticeDir=dir.resolve("goaway-final")
        ServerSocket(0,2,InetAddress.getByName("127.0.0.1")).use { server ->
            val peer=pool.submit {
                repeat(2) { attempt ->
                    server.accept().use { socket ->
                        socket.soTimeout=8000
                        val ws=handshake(DataInputStream(BufferedInputStream(socket.getInputStream())),
                            DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                        check(ws.json().has("setup"));ws.send(JSONObject("""{"setupComplete":{}}"""))
                        if(attempt==0) {
                            ws.activity(turn/1600)
                            // Advance notice before the authoritative final.
                            ws.send(goAway("3.5s"))
                            Thread.sleep(80)
                            ws.send(untimed("final after notice"))
                        } else {
                            ws.activity(20)
                            ws.send(untimed("next connection"))
                        }
                        ws.ackClose() // no new activity on the warned socket
                    }
                }
            }
            val attempted=mutableListOf<Pair<Long,Int>>()
            val words=GeminiLive.windows(route,multiple,"id",noticeDir,{}){offset,count,sent->
                attempted+=offset to count
                if(attempted.size==2) {
                    val saved=JSONObject(noticeDir.listFiles()!!.single().readText())
                    check(saved.getLong("offset")==turn.toLong())
                    check(decodeWords(saved.getJSONArray("words"))==listOf(Kata("final after notice",0.0,12.0)))
                }
                GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                    multiple,offset,count,"id",client,sent,pace={delay(1)})
            }
            peer.get(10,TimeUnit.SECONDS)
            check(attempted==listOf(0L to (2*turn+32000),turn.toLong() to (turn+32000))) { attempted }
            check(words==listOf(Kata("final after notice",0.0,12.0),Kata("next connection",24.0,26.0))) { words }
        }
        pass("real WebSocket GoAway with timeLeft: drain current final, close normally, checkpoint and continue")

        for(disconnect in listOf(false,true)) {
            val rolloverDir=dir.resolve(if(disconnect) "abrupt-close-prefix" else "goaway-expired")
            ServerSocket(0,2,InetAddress.getByName("127.0.0.1")).use { server ->
                val peer=pool.submit {
                    repeat(2) { attempt ->
                        server.accept().use { socket ->
                            socket.soTimeout=8000
                            val input=DataInputStream(BufferedInputStream(socket.getInputStream()))
                            val ws=handshake(input,DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                            check(ws.json().has("setup"));ws.send(JSONObject("""{"setupComplete":{}}"""))
                            if(attempt==0) {
                                ws.activity(turn/1600)
                                ws.send(untimed("first finalized"))
                                ws.activity(20)
                                ws.send(preview("not authoritative","2s"))
                                if(disconnect) {
                                    ws.write(8,ByteBuffer.allocate(2).putShort(1011.toShort()).array())
                                } else {
                                    ws.send(goAway("0.45s"))
                                    check(input.read()==-1) // no late-final reuse
                                }
                            } else {
                                ws.activity(20)
                                ws.send(untimed("retried exactly"))
                                ws.ackClose()
                            }
                        }
                    }
                }
                val attempted=mutableListOf<Pair<Long,Int>>()
                val words=GeminiLive.windows(route,multiple,"id",rolloverDir,{}){offset,count,sent->
                    attempted+=offset to count
                    if(attempted.size==2) {
                        val saved=JSONObject(rolloverDir.listFiles()!!.single().readText())
                        check(saved.getLong("offset")==2L*turn)
                        check(decodeWords(saved.getJSONArray("words"))==listOf(Kata("first finalized",0.0,12.0)))
                    }
                    GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                        multiple,offset,count,"id",client,sent,pace={delay(1)},finalWaitMs=2000)
                }
                peer.get(10,TimeUnit.SECONDS)
                check(attempted==listOf(0L to (2*turn+32000),2L*turn to 32000)) { attempted }
                check(words==listOf(Kata("first finalized",0.0,12.0),Kata("retried exactly",24.0,26.0))) { words }
            }
            pass(if(disconnect) "real WebSocket abrupt close retains confirmed prefix and replays only unfinished activity"
                else "real WebSocket GoAway deadline expires: no interim salvation, exact prefix checkpoint and fresh connection")
        }

        val noProgress=dir.resolve("goaway-before-setup")
        ServerSocket(0,2,InetAddress.getByName("127.0.0.1")).use { server ->
            val peer=pool.submit {
                repeat(2) {
                    server.accept().use { socket ->
                        socket.soTimeout=8000
                        val input=DataInputStream(BufferedInputStream(socket.getInputStream()))
                        val ws=handshake(input,DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                        check(ws.json().has("setup"))
                        ws.send(goAway(null)) // unknown deadline: close conservatively
                        check(input.read()==-1)
                    }
                }
            }
            var attempts=0
            val error=runCatching {
                GeminiLive.windows(route,pcm,"id",noProgress,{}){offset,count,sent->
                    attempts++
                    check(offset==0L && count==4000)
                    GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                        pcm,offset,count,"id",client,sent,pace={delay(5)})
                }
            }.exceptionOrNull()
            peer.get(10,TimeUnit.SECONDS)
            check(attempts==2 && error is AiProblem && noProgress.listFiles().isNullOrEmpty())
        }
        pass("GoAway before setup with no progress: bounded reconnect, no fake checkpoint or infinite loop")

        // First turn is final, a silent gap is skipped, then the live server
        // sends only an interim and a generic completion signal. The stalled
        // connection must close and the retry must start at the failed span.
        val timeoutDir=dir.resolve("timeout-recovery")
        ServerSocket(0,2,InetAddress.getByName("127.0.0.1")).use { server ->
            val peer=pool.submit {
                repeat(2) { attempt ->
                    server.accept().use { socket ->
                        socket.soTimeout=8000
                        val input=DataInputStream(BufferedInputStream(socket.getInputStream()))
                        val ws=handshake(input,DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                        check(ws.json().has("setup"));ws.send(JSONObject("""{"setupComplete":{}}"""))
                        fun readTurn(frames:Int) {
                            check(ws.json().getJSONObject("realtimeInput").has("activityStart"))
                            repeat(frames) { check(ws.json().getJSONObject("realtimeInput").has("audio")) }
                            check(ws.json().getJSONObject("realtimeInput").has("activityEnd"))
                        }
                        if(attempt==0) {
                            readTurn(turn/1600)
                            ws.send(untimed("confirmed before timeout"))
                            readTurn(20)
                            ws.send(preview("must not be saved","2s"))
                            ws.send(complete())
                            check(input.read()==-1) // abort, not reuse with possible late final
                        } else {
                            readTurn(20)
                            ws.send(untimed("recovered final"))
                            val (code,bytes)=ws.read();check(code==8);ws.write(8,bytes)
                        }
                    }
                }
            }
            val attempts=mutableListOf<Pair<Long,Int>>()
            val result=GeminiLive.windows(route,multiple,"id",timeoutDir,{}){offset,count,sent->
                attempts+=offset to count
                if(attempts.size==2) {
                    val saved=JSONObject(timeoutDir.listFiles()!!.single().readText())
                    check(saved.getLong("offset")==2L*turn)
                    check(decodeWords(saved.getJSONArray("words"))==listOf(Kata("confirmed before timeout",0.0,12.0)))
                }
                GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                    multiple,offset,count,"id",client,sent,pace={delay(1)},finalWaitMs=700)
            }
            peer.get(10,TimeUnit.SECONDS)
            check(attempts==listOf(0L to (2*turn+32000),2L*turn to 32000)) { attempts }
            check(result==listOf(Kata("confirmed before timeout",0.0,12.0),Kata("recovered final",24.0,26.0))) { result }
        }
        pass("real WebSocket missing final: close stalled socket, persist confirmed prefix, retry only failed two seconds")
        val firstTimeout=dir.resolve("timeout-first-activity")
        ServerSocket(0,2,InetAddress.getByName("127.0.0.1")).use { server ->
            val peer=pool.submit {
                repeat(2) { attempt ->
                    server.accept().use { socket ->
                        socket.soTimeout=8000
                        val input=DataInputStream(BufferedInputStream(socket.getInputStream()))
                        val ws=handshake(input,DataOutputStream(BufferedOutputStream(socket.getOutputStream())))
                        check(ws.json().has("setup"));ws.send(JSONObject("""{"setupComplete":{}}"""))
                        check(ws.json().getJSONObject("realtimeInput").has("activityStart"))
                        repeat(3) { check(ws.json().getJSONObject("realtimeInput").has("audio")) }
                        check(ws.json().getJSONObject("realtimeInput").has("activityEnd"))
                        if(attempt==0) {
                            ws.send(complete()) // no interim or authoritative final
                            check(input.read()==-1)
                        } else {
                            ws.send(untimed("confirmed after retry"))
                            val (code,bytes)=ws.read();check(code==8);ws.write(8,bytes)
                        }
                    }
                }
            }
            val attempts=mutableListOf<Pair<Long,Int>>()
            val result=GeminiLive.windows(route,pcm,"id",firstTimeout,{}){offset,count,sent->
                attempts+=offset to count
                check(firstTimeout.listFiles().isNullOrEmpty()) // no committed audio before a final
                GeminiLive.exchange(Request.Builder().url("http://127.0.0.1:${server.localPort}/live").build(),
                    pcm,offset,count,"id",client,sent,pace={delay(5)},finalWaitMs=700)
            }
            peer.get(10,TimeUnit.SECONDS)
            check(attempts==listOf(0L to 4000,0L to 4000))
            check(result==listOf(Kata("confirmed after retry",0.0,.25)))
        }
        pass("real WebSocket missing first final: no false silence, no checkpoint, reconnect exact beginning")

        val repair=dir.resolve("repair")
        val repairCalls=mutableListOf<Pair<Long,Int>>()
        val repaired=GeminiLive.windows(route,multiple,"id",repair,{}) { offset,count,_ ->
            repairCalls+=offset to count
            when(repairCalls.size) {
                1 -> LiveSession(turn,listOf(Kata("prefix",0.0,12.0)),LiveActivityTimeout(turn.toLong(),turn,false))
                2 -> throw LiveActivityTimeout(offset,count,true)
                3 -> LiveSession(count,listOf(Kata("repaired one",12.0,18.0)))
                4 -> LiveSession(count,listOf(Kata("repaired two",18.0,24.0)))
                else -> LiveSession(count,listOf(Kata("suffix",24.0,26.0)))
            }
        }
        check(repairCalls==listOf(0L to (2*turn+32000),turn.toLong() to turn,turn.toLong() to turn/2,
            3L*turn/2 to turn/2,2L*turn to 32000)) { repairCalls }
        check(repaired.map{it.w}==listOf("prefix","repaired one","repaired two","suffix"))
        pass("repeated final timeout shrinks only failed interval; normal session size resumes after repair")

        val stopped=dir.resolve("persistent-timeout")
        val stoppedCalls=mutableListOf<Pair<Long,Int>>()
        val unresolved=runCatching {
            GeminiLive.windows(route,multiple,"id",stopped,{}){offset,count,_->
                stoppedCalls+=offset to count
                if(offset==0L) LiveSession(turn,listOf(Kata("saved prefix",0.0,12.0)),LiveActivityTimeout(turn.toLong(),turn,true))
                else throw LiveActivityTimeout(offset,count,true)
            }
        }.exceptionOrNull()
        check(unresolved is AiProblem && unresolved.message.orEmpty().contains("12.00–18.00"))
        check(stoppedCalls==listOf(0L to (2*turn+32000),turn.toLong() to turn,turn.toLong() to turn/2))
        val saved=JSONObject(stopped.listFiles()!!.single().readText())
        check(saved.getLong("offset")==turn.toLong())
        check(decodeWords(saved.getJSONArray("words"))==listOf(Kata("saved prefix",0.0,12.0)))
        val resumed=GeminiLive.windows(route,multiple,"id",stopped,{}) { offset,count,_ ->
            check(offset==turn.toLong() && count==turn+32000)
            LiveSession(count,listOf(Kata("after resume",24.0,26.0)))
        }
        check(resumed==listOf(Kata("saved prefix",0.0,12.0),Kata("after resume",24.0,26.0)))
        pass("persistent timeout stops after bounded retries; checkpoint cannot silently skip pending speech; retry resumes exact offset")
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
                sent(count);LiveSession(count,phrase(offset,count))
            }
        }.exceptionOrNull()
        check(pause is AiQuotaPaused)
        check(JSONObject(resumeDir.listFiles()!!.single().readText()).getLong("offset")==max.toLong())
        val result=GeminiLive.windows(route,large,"id",resumeDir,{}) { offset,count,sent ->
            windows+=offset to count;sent(count);LiveSession(count,phrase(offset,count))
        }
        check(windows==listOf(0L to max,max.toLong() to max,max.toLong() to max,2L*max to 7*16000))
        check(result.map{it.a}==listOf(.1,540.1,1080.1))
        pass("9-minute cap, second-session pause, durable checkpoint, exact 540/1080-second offsets")
        val partialDir=dir.resolve("partial")
        val partialOffsets=mutableListOf<Long>()
        val partialPause=runCatching {
            GeminiLive.windows(route,multiple,"id",partialDir,{}) { offset,count,_ ->
                partialOffsets+=offset
                if(offset!=0L) throw AiQuotaPaused("pause after early rollover")
                check(count==2*turn+32000)
                LiveSession(turn,listOf(Kata("first chunk",0.0,12.0)))
            }
        }
        check(partialPause.exceptionOrNull() is AiQuotaPaused)
        val partialResult=GeminiLive.windows(route,multiple,"id",partialDir,{}) { offset,count,_ ->
            partialOffsets+=offset
            check(offset==turn.toLong() && count==turn+32000)
            LiveSession(count,listOf(Kata("remaining speech",24.0,26.0)))
        }
        check(partialOffsets==listOf(0L,turn.toLong(),turn.toLong()))
        check(partialResult==listOf(Kata("first chunk",0.0,12.0),Kata("remaining speech",24.0,26.0)))
        pass("early rollover checkpoints only consumed samples, quota pause resumes exact remaining source")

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
    check(tests==19)
    println("$tests/19 Gemini Live tests passed")
}
