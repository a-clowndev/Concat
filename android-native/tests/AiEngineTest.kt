// SPDX-License-Identifier: GPL-3.0-only
package app.concat.editor.ai.providers

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import org.json.JSONObject

fun main(): Unit = runBlocking {
    var tests = 0
    fun pass(name: String) { tests++; println("PASS $name") }
    fun rejected(f: () -> Unit) { check(runCatching(f).isFailure) }
    val r = AiRoute(label="first", protocol=AiProtocol.OPENAI, baseUrl="http://100.80.1.2:11434/v1/", model="whisper-1", localHttpOptIn=true).validate(AiTask.TRANSCRIPT)
    check(r.endpoint("audio/transcriptions") == "http://100.80.1.2:11434/v1/audio/transcriptions")
    rejected { r.copy(baseUrl="http://evil.example/v1").validate(AiTask.TRANSCRIPT) }
    rejected { r.copy(localHttpOptIn=false).validate(AiTask.TRANSCRIPT) }
    rejected { r.copy(baseUrl="http://192.168.001.2/v1").validate(AiTask.TRANSCRIPT) }
    rejected { r.copy(baseUrl="http://169.254.169.254/v1").validate(AiTask.TRANSCRIPT) }
    check(r.copy(baseUrl="http://[::1]:8080/v1").validate(AiTask.TRANSCRIPT).localHttpOptIn)
    rejected { r.copy(baseUrl="https://evil.example/?api_key=secret").validate(AiTask.TRANSCRIPT) }
    val native = r.copy(protocol=AiProtocol.GEMINI, model=AiRoute.GEMINI_TRANSCRIBE_MODEL).validate(AiTask.TRANSCRIPT)
    check(native.isGeminiTranscribe && !native.isGeminiEstimatedTiming)
    val estimated = native.copy(model="gemini-flash-test").validate(AiTask.TRANSCRIPT)
    check(estimated.isGeminiEstimatedTiming && !estimated.isGeminiTranscribe)
    check(native.copy(model="models/gemini-3.5-transcribe").validate(AiTask.TRANSCRIPT).isGeminiTranscribe)
    rejected { native.validate(AiTask.MOMENT) }
    rejected { native.copy(model="gemini-3.5-transcribe-live").validate(AiTask.TRANSCRIPT) }
    val live = native.copy(baseUrl=AiProtocol.GEMINI.defaultUrl,model="models/gemini-3.5-transcribe-live").validate(AiTask.TRANSCRIPT)
    check(live.isGeminiLiveTranscribe && !live.isGeminiTranscribe && !live.isGeminiEstimatedTiming)
    check(AiRateLimits.defaults(live)==AiRateLimits(0,20000,0))
    rejected { live.validate(AiTask.MOMENT) }
    rejected { live.copy(protocol=AiProtocol.OPENAI).validate(AiTask.TRANSCRIPT) }
    rejected { live.copy(baseUrl="https://example.com/v1beta").validate(AiTask.TRANSCRIPT) }
    rejected { live.copy(model="gemini-3.8-live").validate(AiTask.TRANSCRIPT) }
    check(estimated.validate(AiTask.MOMENT) == estimated)
    check(AiPlan.fromJson(AiPlan(true,true,listOf(native,estimated,r)).json().toString()) == AiPlan(true,true,listOf(native,estimated,r)))
    rejected { r.copy(protocol=AiProtocol.ANTHROPIC).validate(AiTask.TRANSCRIPT) }
    check(AiPlan.fromJson(AiPlan(true,true,listOf(r)).json().toString()) == AiPlan(true,true,listOf(r)))
    rejected { native.copy(protocol=AiProtocol.OPENAI).validate(AiTask.TRANSCRIPT) }
    rejected { native.copy(baseUrl="https://generativelanguage.googleapis.com/v1beta/interactions").validate(AiTask.TRANSCRIPT) }
    pass("route validation/Linux LAN/Tailscale, task capability, round-trip")
    val failed = r.copy(label="broken")
    val disabled = r.copy(label="disabled",enabled=false)
    val attempts = mutableListOf<String>()
    val result = runAiPlan(AiPlan(true,false,listOf(disabled,failed,r)), "local", { error("unexpected local") }, { attempts += it }) {
        if (it.label == "broken") error("unavailable")
        42
    }
    check(result.value == 42 && result.remote && attempts.size == 2 && result.source.startsWith("first") && result.route == r)
    check(runAiPlan(AiPlan(), "local", { 1 }, {}) { error("remote called") }.value == 1)
    check(runAiPlan(AiPlan(true,true,listOf(failed)), "local", { 2 }, {}) { error("bad") }.value == 2)
    check(runCatching { runAiPlan(AiPlan(true,false,listOf(failed)), "local", { 2 }, {}) { error("bad") } }.isFailure)
    val cancel = runCatching { runAiPlan(AiPlan(true,true,listOf(failed)), "local", { error("cancel fell back") }, {}) { throw CancellationException("cancel") } }
    check(cancel.exceptionOrNull() is CancellationException)
    pass("ordered failover, disabled route, explicit local fallback, no silent fallback, cancellation")
    val words = AiEngine.parseWords(JSONObject("""{"text":"hello world","words":[{"word":"hello","start":0.2,"end":0.7},{"word":"world","start":0.8,"end":1.4}]}"""),300.0,2.0)
    check(words == listOf(Kata("hello",300.2,300.7),Kata("world",300.8,301.4)))
    rejected { AiEngine.parseWords(JSONObject("""{"text":"text only"}"""),0.0,2.0) }
    rejected { AiEngine.parseWords(JSONObject("""{"words":[{"word":"hello","start":3,"end":4}]}"""),0.0,2.0) }
    check(AiEngine.parseWords(JSONObject("""{"text":""}"""),0.0,2.0).isEmpty())
    pass("absolute ASR timestamps, silent chunk, rejection of fake or invalid timing")
    fun interaction(text: String, annotations: String? = null): JSONObject {
        val block = JSONObject().put("type","text").put("text",text)
        if (annotations != null) block.put("annotations",org.json.JSONArray(annotations))
        return JSONObject().put("status","completed").put("steps",org.json.JSONArray().put(
            JSONObject().put("type","model_output").put("content",org.json.JSONArray().put(block))))
    }
    val annotated = """[{"type":"word_info","text":"Halo","start_offset":"0.100s","end_offset":"0.400s"},{"type":"word_info","text":"dunia","start_offset":"0.500s","end_offset":"0.800s"}]"""
    val nativeResponse = interaction("Halo dunia",annotated)
    val punctuated=interaction("Halo dunia.",annotated.dropLast(1)+""",{"type":"word_info","text":".","start_offset":"0.800s","end_offset":"0.800s"}]""")
    check(AiEngine.parseGeminiAnnotations(punctuated,0.0,2.0).last().w=="dunia.")
    check(AiEngine.parseGeminiAnnotations(nativeResponse,180.0,2.0) == listOf(Kata("Halo",180.1,180.4),Kata("dunia",180.5,180.8)))
    check(AiEngine.parseGeminiAnnotations(interaction("","[]"),0.0,2.0).isEmpty())
    rejected { AiEngine.parseGeminiAnnotations(interaction("no timestamp"),0.0,2.0) }
    rejected { AiEngine.parseGeminiAnnotations(interaction("Halo dunia",annotated.replace("0.100s","1m")),0.0,2.0) }
    rejected { AiEngine.parseGeminiAnnotations(interaction("Halo dunia",annotated.replace("0.800s","4s")),0.0,2.0) }
    // Prior regression: a legitimate zero-duration word caused a full failed job.
    check(AiEngine.parseGeminiAnnotations(interaction("Halo dunia",annotated.replace("0.800s","0.500s")),0.0,2.0)==listOf(Kata("Halo dunia",0.1,0.5)))
    check(AiEngine.parseGeminiAnnotations(interaction("Halo dunia",annotated.replace("0.800s","0.400s")),0.0,2.0)==listOf(Kata("Halo",0.1,0.4),Kata("dunia",0.4,0.5)))
    val severeInversion=annotated.replace("0.500s","1.2s").replace("0.800s","0.4s")
    rejected { AiEngine.parseGeminiAnnotations(interaction("Halo dunia",severeInversion),0.0,2.0) }
    rejected { AiEngine.parseGeminiAnnotations(interaction("Halo dunia",annotated).put("status","in_progress"),0.0,2.0) }
    pass("Gemini native word annotations, silence, status, bounds and malformed timestamp rejection")
    val zeros="""[{"type":"word_info","text":"awal","start_offset":"0s","end_offset":"0s"},{"type":"word_info","text":"kata","start_offset":"0.100s","end_offset":"0.400s"},{"type":"word_info","text":"akhir","start_offset":"0.400s","end_offset":"0.400s"}]"""
    check(AiEngine.parseGeminiAnnotations(interaction("awal kata akhir",zeros),180.0,2.0)==listOf(Kata("awal kata akhir",180.0,180.4)))
    rejected { AiEngine.parseGeminiAnnotations(interaction("kata", """[{"type":"word_info","text":"kata","start_offset":"0s","end_offset":"0s"}]"""),0.0,2.0) }
    rejected { AiEngine.parseGeminiAnnotations(interaction("Halo dunia",annotated.replace("0.500s","1.5s").replace("0.800s","1.5s")),0.0,2.0) }
    check(AiEngine.parseGeminiAnnotations(interaction("Halo dunia",annotated.replace("0.500s","0.050s")),0.0,2.0)==listOf(Kata("Halo dunia",0.05,0.8)))
    rejected { AiEngine.parseGeminiAnnotations(interaction("Halo dunia",annotated.replace("0.100s","3.0s").replace("0.400s","3.1s")),0.0,5.0) }
    // Actual user-reported interval at word #17 in chunk 100–120s.
    val incidentAnnotations=org.json.JSONArray()
    val incidentWords=(1..18).map { "kata$it" }
    for(i in 0..15) {
        val a=i*0.18; val b=a+0.15
        incidentAnnotations.put(JSONObject().put("type","word_info").put("text",incidentWords[i])
            .put("start_offset",String.format(java.util.Locale.US,"%.3fs",a)).put("end_offset",String.format(java.util.Locale.US,"%.3fs",b)))
    }
    incidentAnnotations.put(JSONObject("""{"type":"word_info","text":"kata17","start_offset":"3.1s","end_offset":"3.0s"}"""))
    incidentAnnotations.put(JSONObject("""{"type":"word_info","text":"kata18","start_offset":"3.2s","end_offset":"3.4s"}"""))
    val incidentResponse=interaction(incidentWords.joinToString(" "),incidentAnnotations.toString())
    val incidentParsed=AiEngine.parseGeminiAnnotations(incidentResponse,100.0,20.0)
    check(incidentParsed.map{it.w}==incidentWords && incidentParsed[16]==Kata("kata17",103.0,103.1))
    // Slightly out-of-order third span: combine two neighbours without reordering text.
    val jittered="""[{"type":"word_info","text":"a","start_offset":"0.1s","end_offset":"0.3s"},{"type":"word_info","text":"b","start_offset":"0.4s","end_offset":"0.6s"},{"type":"word_info","text":"c","start_offset":"0.2s","end_offset":"0.25s"}]"""
    check(AiEngine.parseGeminiAnnotations(interaction("a b c",jittered),0.0,2.0)==listOf(Kata("a",0.1,0.3),Kata("b c",0.2,0.6)))
    val previousOutlier=JSONObject(incidentResponse.toString())
    val outlierAnnotations=previousOutlier.getJSONArray("steps").getJSONObject(0).getJSONArray("content").getJSONObject(0).getJSONArray("annotations")
    outlierAnnotations.getJSONObject(15).put("start_offset","4.5s").put("end_offset","4.7s")
    val repairedOutlier=AiEngine.parseGeminiAnnotations(previousOutlier,100.0,20.0)
    check(repairedOutlier.flatMap{it.w.split(" ")}==incidentWords && repairedOutlier[15]==Kata("kata16 kata17",103.0,104.7))
    pass("reported #17 3.1s to 3.0s and 4.5s to 3.0s, bounded interval and phrase repair preserve full text")
    pass("zero-width words coalesce without text loss; detached or materially invalid timing rejected")
    val generateResponse=JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"audioTranscription":{"words":[{"word":"Halo","startOffset":"0s","endOffset":"0.0002s"}]}}]}}]}""")
    check(AiEngine.parseGeminiGenerateAnnotations(generateResponse,180.0,2.0)==listOf(Kata("Halo",180.0,180.0002)))
    rejected { AiEngine.parseGeminiGenerateAnnotations(JSONObject(generateResponse.toString().replace("STOP","MAX_TOKENS")),0.0,2.0) }
    rejected { AiEngine.parseGeminiGenerateAnnotations(JSONObject(generateResponse.toString().replace("0.0002s","3s")),0.0,2.0) }
    rejected { AiEngine.parseGeminiGenerateAnnotations(JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"audioTranscription":{"text":"Halo"}}]}}]}"""),0.0,2.0) }
    val incidentGenerateWords=org.json.JSONArray()
    for(i in 0 until incidentAnnotations.length()) {
        val w=incidentAnnotations.getJSONObject(i)
        incidentGenerateWords.put(JSONObject().put("word",w.getString("text")).put("startOffset",w.getString("start_offset")).put("endOffset",w.getString("end_offset")))
    }
    val incidentGenerate=JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"audioTranscription":{}}]}}]}""")
    incidentGenerate.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getJSONObject("audioTranscription").put("words",incidentGenerateWords)
    check(AiEngine.parseGeminiGenerateAnnotations(incidentGenerate,100.0,20.0)==incidentParsed)
    val generateZero=JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"audioTranscription":{"words":[{"word":"Halo","startOffset":"0s","endOffset":"0.1s"},{"word":"dunia","startOffset":"0.1s","endOffset":"0.1s"}]}}]}}]}""")
    check(AiEngine.parseGeminiGenerateAnnotations(generateZero,0.0,2.0)==listOf(Kata("Halo dunia",0.0,0.1)))
    pass("GenerateContent native timestamp response, rejection of text-only and incomplete response")
    // Recreate the exact reported #57 start regression on both response envelopes:
    // word #56 starts at 19.0s; word #57 starts at 12.5s, within the same 20s window.
    val incident57Annotations = org.json.JSONArray()
    for(i in 1..57) {
        val a = when(i) { 56 -> 19.0; 57 -> 12.5; else -> (i-1)*0.2 }
        incident57Annotations.put(JSONObject().put("type","word_info").put("text","kata$i")
            .put("start_offset",String.format(java.util.Locale.US,"%.3fs",a))
            .put("end_offset",String.format(java.util.Locale.US,"%.3fs",a+0.1)))
    }
    val incident57 = interaction((1..57).joinToString(" "){"kata$it"},incident57Annotations.toString())
    fun alternateEnvelope(annotations:org.json.JSONArray):JSONObject {
        val words = org.json.JSONArray()
        for(i in 0 until annotations.length()) {
            val a = annotations.getJSONObject(i)
            words.put(JSONObject().put("word",a.getString("text"))
                .put("startOffset",a.getString("start_offset")).put("endOffset",a.getString("end_offset")))
        }
        return JSONObject().put("candidates",org.json.JSONArray().put(JSONObject().put("finishReason","STOP")
            .put("content",JSONObject().put("parts",org.json.JSONArray().put(JSONObject().put("audioTranscription",
                JSONObject().put("words",words)))))))
    }
    val incident57Alt = alternateEnvelope(incident57Annotations)
    for(error in listOf(runCatching{AiEngine.parseGeminiAnnotations(incident57,140.0,20.0)}.exceptionOrNull(),
        runCatching{AiEngine.parseGeminiGenerateAnnotations(incident57Alt,140.0,20.0)}.exceptionOrNull())) {
        check(error is GeminiTimingProblem && error.message!!.contains("#57 (19.0s > 12.5s)"))
    }
    pass("reported #57 19.0s > 12.5s reproduced exactly in both native envelopes; no fabricated repair")
    val promptResponse = interaction("""{"text":"Halo","words":[{"word":"Halo","start":0.1,"end":0.4}]}""")
    check(AiEngine.parseGeminiEstimated(promptResponse,60.0,2.0) == listOf(Kata("Halo",60.1,60.4)))
    rejected { AiEngine.parseGeminiEstimated(interaction("""{"text":"Halo"}"""),0.0,2.0) }
    rejected { AiEngine.parseGeminiEstimated(interaction("""{"text":"Halo","words":[{"word":"Halo","start":0.5,"end":0.5}]}"""),0.0,2.0) }
    pass("audio-capable Gemini structured estimated timing, no text-only or zero-duration words")
    val timeline = (0..119).map { Kata("word$it", it.toDouble(), it + 0.8) }
    val json = """{"moments":[{"start_word":5,"end_word":35,"score":91,"title":"Good","reason":"Hook"},{"start_word":-1,"end_word":30,"score":90},{"start_word":0,"end_word":100,"score":95},{"start_word":0,"end_word":32,"score":101}]}"""
    val m = AiEngine.parseMoments(json,timeline,0,timeline.size,30.0)
    check(m.size == 1 && m[0].a == 5.0 && m[0].b == 35.8 && m[0].teks.startsWith("word5") && m[0].teks.endsWith("word35"))
    rejected { AiEngine.parseMoments("not json",timeline,0,timeline.size,30.0) }
    pass("grounded AI moment indices and duration/score bounds")
    fun geminiEnvelope(text: String, finish: String = "STOP") = JSONObject()
        .put("candidates", org.json.JSONArray().put(JSONObject().put("finishReason", finish)
            .put("content", JSONObject().put("parts", org.json.JSONArray()
                .put(JSONObject().put("thought",true).put("text","PRIVATE_THOUGHT"))
                .put(JSONObject().put("text",text.take(4)))
                .put(JSONObject().put("text",text.drop(4)))))))
    check(AiEngine.geminiChatText(geminiEnvelope(json)) == json)
    fun diagnostic(response: JSONObject, fragment:String) {
        val failure = runCatching { AiEngine.geminiChatText(response) }.exceptionOrNull()
        check(failure is AiProblem)
        val safe = AiDiagnostics.describe(failure)
        check(fragment in safe && "PRIVATE_THOUGHT" !in safe && "PRIVATE_CODE" !in safe)
    }
    diagnostic(JSONObject("""{"promptFeedback":{"blockReason":"SAFETY","blockReasonMessage":"PRIVATE_CODE"}}"""), "memblokir input")
    diagnostic(JSONObject("""{"candidates":[]}"""), "kandidat")
    diagnostic(geminiEnvelope(json,"MAX_TOKENS"),"MAX_TOKENS")
    diagnostic(geminiEnvelope(json,"SAFETY"),"kebijakan konten")
    diagnostic(geminiEnvelope(json,"PRIVATE_CODE"),"sebelum respons selesai")
    diagnostic(geminiEnvelope(""),"teks final")
    for (bad in listOf("not json", "{", """{"moments":{}}""", json+" trailing", "[]")) {
        val error = runCatching { AiEngine.parseMoments(bad,timeline,0,timeline.size,30.0) }.exceptionOrNull()
        check(error is AiProblem)
    }
    check(AiEngine.parseMoments("```json\n"+json+"\n```",timeline,0,timeline.size,30.0)==m)
    pass("Gemini chat envelope, multi-part text, thought filtering, completion diagnostics and malformed JSON rejection")
    val strategy = MomentStrategy.preset("viral").copy(name = "Indonesia", minScore = 80, maxSeconds = 45, language = "id")
    val snapshot = AiPlan(customPrompt = "Focus on grounded claims", strategy = strategy)
    check(AiPlan.fromJson(snapshot.json().toString()) == snapshot)
    check(AiPlan.fromJson("{}") == AiPlan())
    val richMoments = """{"moments":[{"start_word":5,"end_word":35,"score":91,"title":"one two three four five six seven","post_caption":"Useful","hashtags":["#one","dua","bad tag"],"cut_middle":{"start_word":10,"end_word":13},"hook_reorder":{"start_word":36,"end_word":38}}]}"""
    val ranked = AiEngine.parseMoments(richMoments,timeline,0,timeline.size,30.0,strategy).single()
    check(ranked.judul == "one two three four five six" && ranked.postCaption == "Useful" && ranked.hashtags == "#one #dua")
    check("Cut middle" in ranked.editAdvice && "Move hook" !in ranked.editAdvice && ranked.cutMiddle == (10.0 to 13.8) && ranked.hookReorder == null)
    check(AiEngine.parseMoments(richMoments,timeline,0,timeline.size,30.0,strategy.copy(minScore = 95)).isEmpty())
    pass("custom strategy snapshot and transcript-grounded editorial suggestions")
    val dir = Files.createTempDirectory("klip-tests").toFile()
    val pcm = dir.resolve("audio.f32")
    pcm.writeBytes(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putFloat(0f).putFloat(1f).putFloat(-1f).putFloat(.5f).array())
    val wav = dir.resolve("part.wav")
    AiEngine.writeWav(pcm,wav,1,2)
    val data = wav.readBytes()
    check(data.size == 48 && String(data.copyOfRange(0,4)) == "RIFF" && String(data.copyOfRange(8,12)) == "WAVE")
    val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN); check(b.getInt(24) == 16000 && b.getInt(40)==4 && b.getShort(44)==32767.toShort() && b.getShort(46)==(-32767).toShort())
    pass("PCM to streamed WAV encoding and chunk offsets")
    val pool = Executors.newCachedThreadPool()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
    server.executor=pool
    val received = mutableListOf<String>()
    val repairRequests = mutableListOf<Triple<String,Int,Int>>()
    val moment = """{"moments":[{"start_word":5,"end_word":35,"score":91,"title":"Good","reason":"Hook"}]}"""
    server.createContext("/") { exchange ->
        val path = exchange.requestURI.path; val body = exchange.requestBody.readBytes()
        synchronized(received) { received.add(path) }
        val response = when(path) {
            "/v1/audio/transcriptions" -> {
                check(exchange.requestHeaders.getFirst("Authorization")=="Bearer asr-key")
                check(String(body).contains("timestamp_granularities[]") && String(body).contains("whisper-1") && String(body).contains("RIFF"))
                """{"text":"hello","words":[{"word":"hello","start":0,"end":0.0002}]}"""
            }
            "/v1beta/interactions" -> {
                check(exchange.requestMethod == "POST")
                check(exchange.requestHeaders.getFirst("x-goog-api-key") == "gemini-asr-key")
                check(exchange.requestHeaders.getFirst("Authorization") == null)
                val req = JSONObject(String(body))
                check(!req.getBoolean("store"))
                val input = req.getJSONArray("input")
                val isNative = req.getString("model") == "models/gemini-3.5-transcribe"
                check(exchange.requestHeaders.getFirst("Api-Revision") == if(isNative) null else "2026-05-20")
                val audio = input.getJSONObject(if (isNative) 0 else 1)
                check(audio.getString("type") == "audio" && audio.getString("mime_type") == "audio/wav")
                val wavBytes = java.util.Base64.getDecoder().decode(audio.getString("data"))
                check(String(wavBytes.copyOfRange(0,4)) == "RIFF" && String(wavBytes.copyOfRange(8,12)) == "WAVE")
                val frames = (wavBytes.size-44)/2
                check(frames > 0 && frames <= (if (isNative) 180 else 60)*16000)
                if (isNative) {
                    val config = req.getJSONObject("generation_config").getJSONObject("transcription_config")
                    check(config.getJSONArray("language_codes").getString(0) == "id-ID")
                    val mode = config.getJSONObject("mode")
                    check(mode.getString("type") == "verbatim" && mode.getJSONArray("timestamp_granularities").getString(0) == "word")
                    check(!req.has("response_format"))
                    interaction("Halo","""[{"type":"word_info","text":"Halo","start_offset":"0s","end_offset":"0.0002s"}]""").toString()
                } else {
                    check(req.getString("model") == "gemini-flash-test")
                    check(input.getJSONObject(0).getString("text").contains("estimated start/end offsets"))
                    val format = req.getJSONObject("response_format")
                    check(format.getString("mime_type") == "application/json" && format.getJSONObject("schema").getJSONObject("properties").has("words"))
                    interaction("""{"text":"Halo","words":[{"word":"Halo","start":0,"end":0.0002}]}""").toString()
                }
            }
            "/v1/chat/completions" -> {
                check(exchange.requestHeaders.getFirst("Authorization")=="Bearer chat-key")
                val req = JSONObject(String(body))
                check(req.getString("model")=="custom-chat")
                val first = req.getJSONArray("messages").getJSONObject(1).getString("content").substringBefore(" ").toInt()
                val reply = moment.replace("\"start_word\":5","\"start_word\":${first+5}").replace("\"end_word\":35","\"end_word\":${first+35}")
                JSONObject().put("choices",org.json.JSONArray().put(JSONObject().put("message",JSONObject().put("content",reply)))).toString()
            }
            "/v1beta/models/gemini-test:generateContent" -> {
                check(exchange.requestHeaders.getFirst("x-goog-api-key")=="gemini-key")
                val config = JSONObject(String(body)).getJSONObject("generationConfig")
                check(config.getString("responseMimeType")=="application/json" && !config.has("responseFormat"))
                """{"candidates":[{"content":{"parts":[{"text":${JSONObject.quote(moment)}}]}}]}"""
            }
            "/v1beta/models/gemini-3.8-flash:generateContent", "/flash-fail/models/gemini-3.8-flash:generateContent" -> {
                check(exchange.requestHeaders.getFirst("x-goog-api-key")=="gemini-key")
                check(exchange.requestHeaders.getFirst("Authorization")==null)
                val req = JSONObject(String(body))
                val config = req.getJSONObject("generationConfig")
                check(!config.has("responseMimeType"))
                val format = config.getJSONObject("responseFormat").getJSONObject("text")
                check(format.getString("mimeType")=="APPLICATION_JSON")
                val properties = format.getJSONObject("schema").getJSONObject("properties")
                if (properties.has("ok")) {
                    check(properties.getJSONObject("ok").getString("type")=="boolean")
                    val answer = if(path.startsWith("/flash-fail")) """{"ok":"true"}""" else """{"ok":true}"""
                    geminiEnvelope(answer).toString()
                } else {
                    val fields = properties.getJSONObject("moments").getJSONObject("items").getJSONObject("properties")
                    check(fields.has("start_word") && fields.has("end_word") && fields.has("cut_middle") && fields.has("hook_reorder"))
                    geminiEnvelope(moment).toString()
                }
            }
            "/v1/messages" -> {
                check(exchange.requestHeaders.getFirst("x-api-key")=="anthropic-key")
                check(JSONObject(String(body)).getString("model")=="claude-test")
                """{"content":[{"type":"text","text":${JSONObject.quote(moment)}}]}"""
            }
            "/incident/interactions" -> incidentResponse.toString()
            "/repair/interactions", "/repair/models/gemini-3.5-transcribe:generateContent",
            "/repair-persistent/interactions", "/repair-persistent/models/gemini-3.5-transcribe:generateContent" -> {
                val req=JSONObject(String(body))
                val isAlternate=path.endsWith(":generateContent")
                val data=if(isAlternate) req.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
                    .getJSONObject(0).getJSONObject("inlineData").getString("data")
                    else req.getJSONArray("input").getJSONObject(0).getString("data")
                val bytes=java.util.Base64.getDecoder().decode(data)
                val seconds=(bytes.size-44)/2/16000
                val marker=ByteBuffer.wrap(bytes,44,2).order(ByteOrder.LITTLE_ENDIAN).short
                val start=kotlin.math.round(marker.toDouble()/32767*1000).toInt()
                synchronized(repairRequests) { repairRequests.add(Triple(path,start,seconds)) }
                if(path.startsWith("/repair-persistent/") || start==140 && seconds>=10) {
                    if(seconds==20) (if(isAlternate) incident57Alt else incident57).toString()
                    else (if(isAlternate) alternateEnvelope(org.json.JSONArray(severeInversion))
                        else interaction("Halo dunia",severeInversion)).toString()
                } else (if(isAlternate) alternateEnvelope(org.json.JSONArray(annotated)) else nativeResponse).toString()
            }
            "/adaptive/interactions", "/adaptive-fail/interactions" -> {
                val request=JSONObject(String(body))
                val bytes=java.util.Base64.getDecoder().decode(request.getJSONArray("input").getJSONObject(0).getString("data"))
                val seconds=(bytes.size-44)/2.0/16000
                if(seconds>60 || path=="/adaptive-fail/interactions")
                    interaction("Halo dunia",severeInversion).toString()
                else nativeResponse.toString()
            }
            "/adaptive-fail/models/gemini-3.5-transcribe:generateContent" -> generateResponse.toString()
            "/compat/interactions", "/both-fail/interactions" -> {
                check(exchange.requestHeaders.getFirst("x-goog-api-key")=="gemini-asr-key")
                check(exchange.requestHeaders.getFirst("Api-Revision")==null)
                val error="""{"error":{"code":"invalid_request","message":"Request rejected (transcription_config). DO_NOT_LEAK_SECRET"}}""".toByteArray()
                exchange.sendResponseHeaders(400,error.size.toLong());exchange.responseBody.use{it.write(error)};return@createContext
            }
            "/compat/models/gemini-3.5-transcribe:generateContent" -> {
                check(exchange.requestHeaders.getFirst("x-goog-api-key")=="gemini-asr-key")
                check(exchange.requestHeaders.getFirst("Authorization")==null)
                val req=JSONObject(String(body))
                val config=req.getJSONObject("generationConfig").getJSONObject("audioTranscriptionConfig")
                check(config.getString("mode")=="VERBATIM" && config.getBoolean("wordTimestamp"))
                check(config.getJSONArray("languageCodes").getString(0)=="id-ID")
                val inline=req.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData")
                val wavBytes=java.util.Base64.getDecoder().decode(inline.getString("data"))
                check(inline.getString("mimeType")=="audio/wav" && String(wavBytes.copyOfRange(0,4))=="RIFF")
                generateResponse.toString()
            }
            "/both-fail/models/gemini-3.5-transcribe:generateContent" -> {
                val bytes="""{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"Unsupported field wordTimestamp TEST_SECRET"}}""".toByteArray()
                exchange.sendResponseHeaders(400,bytes.size.toLong());exchange.responseBody.use{it.write(bytes)};return@createContext
            }
            "/gemini-error/interactions" -> {
                val error="""{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"API key not valid: DO_NOT_LEAK_SECRET","details":[{"reason":"API_KEY_INVALID"}]}}""".toByteArray()
                exchange.sendResponseHeaders(400,error.size.toLong());exchange.responseBody.use{it.write(error)};return@createContext
            }
            "/bad-format" -> {
                val bytes="not json SECRET_TOKEN".toByteArray()
                exchange.sendResponseHeaders(200,bytes.size.toLong());exchange.responseBody.use{it.write(bytes)};return@createContext
            }
            "/redirect" -> {
                exchange.responseHeaders.add("Location","http://127.0.0.1:${server.address.port}/never")
                exchange.sendResponseHeaders(302,-1); exchange.close(); return@createContext
            }
            "/slow" -> { Thread.sleep(3000); "{}" }
            else -> { exchange.sendResponseHeaders(429,-1); exchange.close(); return@createContext }
        }
        val bytes=response.toByteArray(); exchange.sendResponseHeaders(200,bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
        val base="http://127.0.0.1:${server.address.port}"
        val asr = r.copy(baseUrl="$base/v1")
        val output = AiEngine.transcribe(asr,"asr-key",pcm,"id",dir) {}
        check(output.size == 1 && output[0].w == "hello")
        pass("mock ASR HTTP multipart, response and secret routing")
        val geminiNative = native.copy(baseUrl="$base/v1beta")
        val geminiEstimated = estimated.copy(baseUrl="$base/v1beta")
        for (route in listOf(geminiNative,geminiEstimated)) {
            val out = AiEngine.transcribe(route,"gemini-asr-key",pcm,"id",dir) {}
            check(out == listOf(Kata("Halo",0.0,0.0002)))
        }
        pass("mock Google AI Studio Interactions: auth, WAV, native mode, schema, both responses")
        for ((route, seconds) in listOf(geminiNative to 180,geminiEstimated to 60)) {
            val geminiPcm = dir.resolve("gemini-${seconds}.f32")
            java.io.RandomAccessFile(geminiPcm,"rw").use { it.setLength((seconds+1L)*16000*4) }
            val progress = mutableListOf<Int>()
            val out = AiEngine.transcribe(route,"gemini-asr-key",geminiPcm,"id",dir) { progress+=it }
            check(out.size==2 && out[0].a==0.0 && out[1].a==seconds.toDouble() && progress.first()==0 && progress.last()==100)
        }
        pass("Gemini long audio chunk offsets for native and estimated modes")
        val savedPartial=dir.resolve("partials")
        val nativePath="/v1beta/interactions"
        val beforePartial=received.count{it==nativePath}
        val interruption=runCatching { AiEngine.transcribe(geminiNative,"gemini-asr-key",dir.resolve("gemini-180.f32"),"id",dir,savedPartial) {
            if(it in 1..99)throw AiQuotaPaused("simulated daily cap")
        } }.exceptionOrNull()
        check(interruption is AiQuotaPaused && received.count{it==nativePath}==beforePartial+1)
        val resumed=AiEngine.transcribe(geminiNative,"gemini-asr-key",dir.resolve("gemini-180.f32"),"id",dir,savedPartial){}
        check(resumed.size==2 && resumed[1].a==180.0 && received.count{it==nativePath}==beforePartial+2)
        pass("persisted ASR checkpoint resumes first unprocessed chunk without reissuing request")
        val incidentPcm=dir.resolve("incident-20.f32")
        java.io.RandomAccessFile(incidentPcm,"rw").use{it.setLength(20L*16000*4)}
        val recoveredIncident=AiEngine.transcribe(geminiNative.copy(baseUrl="$base/incident"),"gemini-asr-key",incidentPcm,"id",dir){}
        check(recoveredIncident.map{it.w}==incidentWords && recoveredIncident[16]==Kata("kata17",3.0,3.1))
        check(received.count{it=="/incident/interactions"}==1 && received.none{it.startsWith("/incident/models/")})
        pass("reported timing defect recovered in actual HTTP path without extra requests")
        val adaptivePcm=dir.resolve("gemini-180.f32")
        val adaptProgress=mutableListOf<Int>()
        val adapted=AiEngine.transcribe(geminiNative.copy(baseUrl="$base/adaptive"),"gemini-asr-key",adaptivePcm,"id",dir){adaptProgress+=it}
        check(adapted.size==8 && adapted.map{it.a}==listOf(0.1,0.5,60.1,60.5,120.1,120.5,180.1,180.5))
        check(received.count{it=="/adaptive/interactions"}==5 && adaptProgress.first()==0 && adaptProgress.last()==100)
        // At minimum chunk size the alternate native endpoint is used, without losing the original rate or offsets.
        val minRecovered=AiEngine.transcribe(geminiNative.copy(baseUrl="$base/adaptive-fail"),"gemini-asr-key",pcm,"id",dir){}
        check(minRecovered.single().w=="Halo" && received.count{it=="/adaptive-fail/models/gemini-3.5-transcribe:generateContent"}==1)
        pass("native timing repair retries shorter chunks at the same offset, retains valid chunks and bounded alternate endpoint")
        // Legacy on-disk checkpoint at 140s, from the installed release. Encode unique
        // source markers to assert actual uploaded windows, not just parser offsets.
        val repairPcm=dir.resolve("repair-source.f32")
        java.io.RandomAccessFile(repairPcm,"rw").use { f ->
            f.setLength(180L*16000*4)
            for(start in 140..175 step 5) {
                f.seek(start.toLong()*16000*4)
                f.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(start/1000f).array())
            }
        }
        fun seedLegacy(route:AiRoute, saveDir:java.io.File):java.io.File {
            val selected=route.validate(AiTask.TRANSCRIPT)
            val identity=listOf(selected.id,selected.protocol.name,selected.baseUrl,selected.model,"id",AiEngine.videoDigest(repairPcm)).joinToString("|")
            val name=java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString(""){"%02x".format(it)}
            return saveDir.resolve("$name.json").also {
                atomicText(it, JSONObject().put("version",1).put("offset",140L*16000).put("chunk",20*16000)
                    .put("alternate",false).put("words",encodeWords(listOf(Kata("prefix",139.0,139.5)))).toString())
            }
        }
        val repairRoute=geminiNative.copy(baseUrl="$base/repair")
        val repairDir=dir.resolve("repair-checkpoint")
        val checkFile=seedLegacy(repairRoute,repairDir)
        val repairPause=runCatching { AiEngine.transcribe(repairRoute,"gemini-asr-key",repairPcm,"id",dir,repairDir) {
            if(it>=145*100/180) throw AiQuotaPaused("simulated interruption")
        } }.exceptionOrNull()
        check(repairPause is AiQuotaPaused)
        val paused=JSONObject(checkFile.readText())
        check(paused.getLong("offset")==145L*16000 && paused.getLong("repairEnd")==160L*16000 &&
            paused.getInt("repairChunk")==5*16000 && paused.getInt("chunk")==20*16000)
        check(repairRequests.map{it.second to it.third}==listOf(140 to 20,140 to 20,140 to 10,140 to 10,140 to 5))
        val repaired=AiEngine.transcribe(repairRoute,"gemini-asr-key",repairPcm,"id",dir,repairDir){}
        check(repairRequests.map{it.second to it.third}==listOf(140 to 20,140 to 20,140 to 10,140 to 10,
            140 to 5,145 to 5,150 to 5,155 to 5,160 to 20))
        check(repaired.first()==Kata("prefix",139.0,139.5))
        check(repaired.drop(1).map{it.a}==listOf(140.1,140.5,145.1,145.5,150.1,150.5,155.1,155.5,160.1,160.5))
        val completed=JSONObject(checkFile.readText())
        check(completed.getLong("offset")==180L*16000 && completed.getLong("repairEnd")==0L && completed.getInt("chunk")==20*16000)
        pass("legacy checkpoint 140s: exact failed 20s and 10s windows, resume at 145s, restore 20s at 160s")
        val persistentRoute=geminiNative.copy(baseUrl="$base/repair-persistent")
        val persistentDir=dir.resolve("repair-persistent-checkpoint")
        val persistentFile=seedLegacy(persistentRoute,persistentDir)
        val beforePersistent=repairRequests.size
        val persistentError=runCatching{AiEngine.transcribe(persistentRoute,"gemini-asr-key",repairPcm,"id",dir,persistentDir){}}.exceptionOrNull()
        check(persistentError is AiProblem && persistentError.message!!.contains("140–145 detik") &&
            persistentError.message!!.contains("Interactions:") && persistentError.message!!.contains("GenerateContent:"))
        check(repairRequests.drop(beforePersistent).map{it.second to it.third}==listOf(140 to 20,140 to 20,
            140 to 10,140 to 10,140 to 5,140 to 5))
        val failedSaved=JSONObject(persistentFile.readText())
        check(failedSaved.getLong("offset")==140L*16000 && decodeWords(failedSaved.getJSONArray("words"))==listOf(Kata("prefix",139.0,139.5)))
        pass("persistent dual-endpoint timing failure stops at 5s with exact range and keeps valid prior transcript")
        val compatRoute=geminiNative.copy(baseUrl="$base/compat")
        val compatPcm=dir.resolve("gemini-180.f32")
        val compatWords=AiEngine.transcribe(compatRoute,"gemini-asr-key",compatPcm,"id",dir){}
        check(compatWords.size==2 && compatWords[1].a==180.0)
        check(received.count{it=="/compat/interactions"}==1 && received.count{it=="/compat/models/gemini-3.5-transcribe:generateContent"}==2)
        val doubleFail=runCatching{AiEngine.transcribe(geminiNative.copy(baseUrl="$base/both-fail"),"gemini-asr-key",pcm,"id",dir){}}.exceptionOrNull()!!
        val doubleDiag=AiDiagnostics.describe(doubleFail)
        check(listOf("Interactions:","GenerateContent:","INVALID_REQUEST","wordTimestamp","transcription_config").all{it in doubleDiag})
        check("DO_NOT_LEAK_SECRET" !in doubleDiag && "TEST_SECRET" !in doubleDiag)
        check(!AiDiagnostics.http(400,"""{"error":{"code":"invalid_api_key","message":"bad"}}""").tryGeminiCompatibility)
        check(!AiDiagnostics.http(429,"{}").tryGeminiCompatibility)
        pass("HTTP 400 native fallback on same endpoint/key, sticky route, both-error detail, no auth/quota retry")
        val fallback = runAiPlan(AiPlan(true,false,listOf(geminiNative.copy(baseUrl="$base/bad"),asr)), "local", { error("unexpected local") }, {}) {
            AiEngine.transcribe(it,if (it.protocol==AiProtocol.GEMINI) "gemini-asr-key" else "asr-key",pcm,"id",dir) {}
        }
        check(fallback.route==asr && fallback.value.single().w=="hello")
        pass("Gemini 429 to OpenAI transcription fallback with correct winning provider")
        for ((protocol, endpoint, model, key) in listOf(
            listOf(AiProtocol.OPENAI,"$base/v1","custom-chat","chat-key"),
            listOf(AiProtocol.GEMINI,"$base/v1beta","gemini-test","gemini-key"),
            listOf(AiProtocol.ANTHROPIC,"$base/v1","claude-test","anthropic-key")
        )) {
            val route = r.copy(protocol=protocol as AiProtocol,baseUrl=endpoint as String,model=model as String)
            val ms = AiEngine.moments(route,key as String,timeline,30.0) {}
            check(ms.single().judul=="Good")
        }
        pass("mock chat APIs: OpenAI-compatible, Gemini, Anthropic")
        val flash = native.copy(baseUrl="$base/v1beta",model="models/gemini-3.8-flash")
        AiEngine.testMoment(flash,"gemini-key")
        check(AiEngine.moments(flash,"gemini-key",timeline,30.0) {}.single().judul=="Good")
        val wrongType = runCatching { AiEngine.testMoment(flash.copy(baseUrl="$base/flash-fail"),"gemini-key") }.exceptionOrNull()
        check(wrongType is AiProblem && "boolean ok=true" in AiDiagnostics.describe(wrongType))
        pass("Gemini 3.8 Flash structured test and real ranking HTTP contract; string boolean rejected")
        val longPcm = dir.resolve("long.f32")
        java.io.RandomAccessFile(longPcm, "rw").use { it.setLength((300 * 16000 + 16000L) * 4) }
        val chunked = AiEngine.transcribe(asr,"asr-key",longPcm,"id",dir) {}
        check(chunked.size == 2 && chunked[0].a == 0.0 && chunked[1].a == 300.0)
        val lengthy = (0..1999).map { Kata("word$it",it.toDouble(),it + 0.8) }
        val chat = asr.copy(model="custom-chat")
        val allMoments = AiEngine.moments(chat,"chat-key",lengthy,30.0) {}
        check(allMoments.size == 2 && allMoments.any { it.a == 1355.0 })
        pass("long audio chunk offsets, overlapping transcript windows and global selection")
        check(runCatching { AiHttp.json("$base/redirect",mapOf("Authorization" to "Bearer key"),JSONObject()) }.exceptionOrNull()?.message?.contains("Pengalihan ditolak")==true)
        check("/never" !in received)
        check(runCatching { AiHttp.json("$base/429",emptyMap(),JSONObject()) }.exceptionOrNull()?.message?.contains("429")==true)
        val start = System.nanoTime()
        check(runCatching { withTimeout(150) { AiHttp.json("$base/slow",emptyMap(),JSONObject()) } }.exceptionOrNull() is TimeoutCancellationException)
        check((System.nanoTime()-start)/1_000_000 < 1500)
        pass("HTTP redirect rejected, 429 handled, cancel disconnects")
        val error=runCatching {
            runAiPlan(AiPlan(true,false,listOf(geminiNative.copy(baseUrl="$base/gemini-error"))),"local",{error("unexpected")},{}) {
                AiEngine.transcribe(it,"gemini-asr-key",pcm,"id",dir){}
            }
        }.exceptionOrNull()!!
        val diag=AiDiagnostics.describe(error)
        check(error is AiProblem && diag.contains("HTTP 400") && diag.contains("API_KEY_INVALID") && diag.contains("Bagian audio") && !diag.contains("DO_NOT_LEAK_SECRET") && !diag.contains("gemini-asr-key"))
        check(AiDiagnostics.describe(runCatching{AiHttp.json("$base/bad-format",emptyMap(),JSONObject())}.exceptionOrNull()!!).contains("bukan JSON valid"))
        check(AiDiagnostics.http(401,"""{"error":{"status":"UNAUTHENTICATED","details":[{"reason":"ACCESS_TOKEN_TYPE_UNSUPPORTED"}],"message":"secret"}}""").message!!.contains("Jenis key/token ditolak"))
        check(received.none{it.startsWith("/gemini-error/models/")})
        pass("typed AI diagnostics retain HTTP/reason/route/chunk, never raw credentials or response bodies")
        // Installed app gate, actual loopback requests: daily exhaustion pauses and saves chunks.
        AiRequests.initialize(dir.resolve("global-rate.json"))
        AiRequests.save(geminiNative,AiRateLimits(0,0,1),null)
        val beforeBudget=received.count{it==nativePath}
        val durablePartial=dir.resolve("quota-partial")
        val dailyPause=runCatching{AiEngine.transcribe(geminiNative,"gemini-asr-key",dir.resolve("gemini-180.f32"),"id",dir,durablePartial){}}.exceptionOrNull()
        check(dailyPause is AiQuotaPaused && received.count{it==nativePath}==beforeBudget+1)
        AiRequests.save(geminiNative,AiRateLimits(0,0,2),null)
        val quotaResumed=AiEngine.transcribe(geminiNative,"gemini-asr-key",dir.resolve("gemini-180.f32"),"id",dir,durablePartial){}
        check(quotaResumed.size==2 && quotaResumed[1].a==180.0 && received.count{it==nativePath}==beforeBudget+2)
        AiRequests.save(geminiNative,AiRateLimits(0,0,3),null)
        val compatBefore=received.count{it=="/compat/interactions"}
        val altBefore=received.count{it=="/compat/models/gemini-3.5-transcribe:generateContent"}
        val blockedAlt=runCatching{AiEngine.transcribe(geminiNative.copy(baseUrl="$base/compat"),"gemini-asr-key",pcm,"id",dir){}}.exceptionOrNull()
        check(blockedAlt is AiQuotaPaused && received.count{it=="/compat/interactions"}==compatBefore+1 && received.count{it=="/compat/models/gemini-3.5-transcribe:generateContent"}==altBefore)
        check(AiRequests.snapshot(geminiNative).dailyUsed==3)
        // Moment requests use a separate model budget and count all requests.
        AiRequests.save(chat,AiRateLimits(0,0,1),null)
        val chatBefore=received.count{it=="/v1/chat/completions"}
        val momentPause=runCatching{AiEngine.moments(chat,"chat-key",lengthy,30.0){}}.exceptionOrNull()
        check(momentPause is AiQuotaPaused && received.count{it=="/v1/chat/completions"}==chatBefore+1)
        pass("installed request gate enforces daily limit for real ASR, alternate endpoint, resume, and moment requests")
        // Same actual rate gate, now pause immediately after both 20s requests
        // failed, before any 10s request. No retry may exceed the daily budget.
        val budgetRepairDir=dir.resolve("repair-budget-checkpoint")
        val budgetRepairFile=seedLegacy(repairRoute,budgetRepairDir)
        AiRequests.save(geminiNative,AiRateLimits(0,0,5),null)
        val beforeRepairBudget=repairRequests.size
        val budgetRepairPause=runCatching{AiEngine.transcribe(repairRoute,"gemini-asr-key",repairPcm,"id",dir,budgetRepairDir){}}.exceptionOrNull()
        check(budgetRepairPause is AiQuotaPaused && AiRequests.snapshot(geminiNative).dailyUsed==5)
        check(repairRequests.drop(beforeRepairBudget).map{it.second to it.third}==listOf(140 to 20,140 to 20))
        val budgetCheckpoint=JSONObject(budgetRepairFile.readText())
        check(budgetCheckpoint.getLong("offset")==140L*16000 && budgetCheckpoint.getLong("repairEnd")==160L*16000 &&
            budgetCheckpoint.getInt("repairChunk")==10*16000)
        AiRequests.save(geminiNative,AiRateLimits(0,0,12),null)
        val budgetRepaired=AiEngine.transcribe(repairRoute,"gemini-asr-key",repairPcm,"id",dir,budgetRepairDir){}
        check(budgetRepaired==repaired && AiRequests.snapshot(geminiNative).dailyUsed==12)
        check(repairRequests.drop(beforeRepairBudget).map{it.second to it.third}==listOf(140 to 20,140 to 20,140 to 10,140 to 10,
            140 to 5,145 to 5,150 to 5,155 to 5,160 to 20))
        pass("actual daily quota pause persists planned subwindow before first retry; resumes without repeating rejected requests")
    } finally { server.stop(0); pool.shutdownNow(); dir.deleteRecursively() }
    check(tests == 30)
    println("$tests/30 tests passed")
    // Executor has idle worker threads; terminate standalone harness deterministically.
    kotlin.system.exitProcess(0)
}

