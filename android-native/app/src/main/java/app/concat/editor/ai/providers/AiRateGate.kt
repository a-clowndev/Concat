// SPDX-License-Identifier: GPL-3.0-only
// Adapted from the user's Android AI provider implementation.
package app.concat.editor.ai.providers

import java.io.File
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Local provider/model budget. Zero disables that dimension, not the shared FIFO. */
data class AiRateLimits(val rpm:Int=0,val tpm:Int=0,val rpd:Int=0) {
    init { require(rpm in 0..60000 && tpm in 0..100000000 && rpd in 0..1000000) {"Batas AI di luar rentang."} }
    fun json()=JSONObject().put("rpm",rpm).put("tpm",tpm).put("rpd",rpd)
    companion object {
        fun defaults(route:AiRoute)=when {
            route.isGeminiTranscribe -> AiRateLimits(3,10000,25)
            route.isGeminiLiveTranscribe -> AiRateLimits(0,20000,0)
            else -> AiRateLimits()
        }
        fun read(o:JSONObject)=AiRateLimits(o.getInt("rpm"),o.getInt("tpm"),o.getInt("rpd"))
    }
    fun summary()="${if(rpm==0) "∞" else rpm} RPM · ${if(tpm==0) "∞" else tpm} TPM · ${if(rpd==0) "∞" else rpd} RPD"
}

class AiQuotaPaused(message:String):AiProblem(message)

/** Same provider/model shares requests even when saved under multiple route IDs or keys.
 *  Google budgets are per project; without project identity, sharing conservatively never
 *  sidesteps limits. No key or request content is persisted. */
fun aiRateBucket(route:AiRoute):String {
    val uri=URI(route.baseUrl)
    val port=if(uri.port<0 || uri.scheme=="https" && uri.port==443 || uri.scheme=="http" && uri.port==80) "" else ":${uri.port}"
    val model=if(route.protocol==AiProtocol.GEMINI) route.model.trim().removePrefix("models/") else route.model.trim()
    return "${route.protocol.name}|${uri.host.lowercase()}$port|$model"
}
private fun rateZone(route:AiRoute)=if(route.protocol==AiProtocol.GEMINI) ZoneId.of("America/Los_Angeles") else ZoneId.of("UTC")
private fun day(route:AiRoute,now:Long)=Instant.ofEpochMilli(now).atZone(rateZone(route)).toLocalDate().toString()
private fun resetAt(route:AiRoute,now:Long)=Instant.ofEpochMilli(now).atZone(rateZone(route)).toLocalDate().plusDays(1).atStartOfDay(rateZone(route)).toInstant().toEpochMilli()
private fun resumeLabel(at:Long)=Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd/MM HH:mm"))

data class AiRateSnapshot(val limits:AiRateLimits,val dailyUsed:Int,val minuteRequests:Int,val minuteTokens:Long,val cooldownUntil:Long)

class AiRateGate(private val file:File,private val now:()->Long={System.currentTimeMillis()},
                 private val sleep:suspend (Long)->Unit={delay(it)}) {
    private val state=if(file.isFile) JSONObject(file.readText()) else JSONObject()
    private val locks=ConcurrentHashMap<String,Mutex>()
    private fun record(route:AiRoute):JSONObject {
        val key=aiRateBucket(route)
        return state.optJSONObject(key) ?: JSONObject().also{state.put(key,it)}
    }
    private fun limits(route:AiRoute,record:JSONObject)=record.optJSONObject("limits")?.let(AiRateLimits::read) ?: AiRateLimits.defaults(route)
    private fun persist()=atomicText(file,state.toString())
    @Synchronized fun limits(route:AiRoute)=limits(route,record(route))
    @Synchronized fun save(route:AiRoute,limits:AiRateLimits,usedToday:Int?=null) {
        require(usedToday==null || usedToday in 0..1000000){"Pemakaian hari ini tidak valid."}
        val r=record(route);val t=now();roll(route,r,t)
        r.put("limits",limits.json())
        if(usedToday!=null)r.put("used",maxOf(r.optInt("used"),usedToday))
        persist()
    }
    private fun roll(route:AiRoute,r:JSONObject,t:Long) {
        val d=day(route,t)
        if(r.optString("day")!=d && (r.optString("day").isBlank() || d>r.optString("day"))) {
            r.put("day",d).put("used",0)
        }
        // 61-second rolling margin; retain future timestamps after a backward clock change.
        val recent=r.optJSONArray("minute") ?: JSONArray()
        val live=JSONArray()
        for(i in 0 until recent.length()) {
            val e=recent.getJSONObject(i)
            if(e.getLong("at")+61000L>t)live.put(e)
        }
        r.put("minute",live)
    }
    @Synchronized fun snapshot(route:AiRoute):AiRateSnapshot {
        val r=record(route);roll(route,r,now())
        val e=r.getJSONArray("minute")
        return AiRateSnapshot(limits(route,r),r.optInt("used"),e.length(),(0 until e.length()).sumOf{e.getJSONObject(it).getLong("tokens")},r.optLong("cooldown"))
    }
    /** Calculate a safe dispatch time while holding the model FIFO lock. Reserve before send. */
    @Synchronized private fun reserve(route:AiRoute,tokens:Int):Long {
        val t=now();val r=record(route);roll(route,r,t);val l=limits(route,r)
        if(l.rpd>0 && r.optInt("used")>=l.rpd)
            throw AiQuotaPaused("Kuota harian AI ${r.optInt("used")}/${l.rpd}. Dijeda; lanjut setelah ${resumeLabel(resetAt(route,t))}.")
        if(l.tpm>0 && tokens>l.tpm)throw AiProblem("Estimasi input $tokens token melebihi batas ${l.tpm} TPM. Naikkan batas sesuai provider atau kurangi input.")
        val events=r.getJSONArray("minute").objects().sortedBy{it.getLong("at")}
        var target=maxOf(t,r.optLong("cooldown"))
        if(l.rpm>0 && events.isNotEmpty()) {
            val spacing=(60000L+l.rpm-1)/l.rpm+1000L
            target=maxOf(target,events.last().getLong("at")+spacing)
            if(events.size>=l.rpm)target=maxOf(target,events[events.size-l.rpm].getLong("at")+61000L)
        }
        if(l.tpm>0) {
            var sum=events.sumOf{it.getLong("tokens")}+tokens
            for(e in events) {
                if(sum<=l.tpm)break
                sum-=e.getLong("tokens");target=maxOf(target,e.getLong("at")+61000L)
            }
        }
        if(target>t) {
            if(target-t>120000L)throw AiQuotaPaused("AI sedang cooldown. Dijeda; lanjut setelah ${resumeLabel(target)}.")
            return target-t
        }
        r.getJSONArray("minute").put(JSONObject().put("at",t).put("tokens",tokens))
        r.put("used",r.optInt("used")+1)
        persist() // reservation survives process death; failed HTTP requests also count conservatively
        return 0
    }
    @Synchronized private fun cooldown(route:AiRoute,e:AiProblem):Long {
        val t=now();val r=record(route);roll(route,r,t)
        val target=if(e.dailyQuota)resetAt(route,t) else t+maxOf(61000L,e.retryAfterMillis ?: 0L)
        r.put("cooldown",maxOf(target,r.optLong("cooldown")))
        persist()
        return r.getLong("cooldown")
    }
    suspend fun <T> request(route:AiRoute,tokens:Int,onWait:suspend (String)->Unit={},send:suspend ()->T):T {
        require(tokens>=0)
        val lock=locks.getOrPut(aiRateBucket(route)){Mutex()}
        if(lock.isLocked)onWait("Antrean API · menunggu giliran ${route.model}")
        return lock.withLock {
            var retried=false
            while(true) {
                currentCoroutineContext().ensureActive()
                val wait=withContext(Dispatchers.IO){reserve(route,tokens)}
                if(wait>0) {
                    onWait("Antrean API · tunggu ${(wait+999)/1000} detik (${route.model})")
                    sleep(minOf(wait,1000L));continue
                }
                onWait("Request AI · ${route.model}")
                try { return@withLock send() }
                catch(e:AiProblem) {
                    if(e.httpStatus!=429)throw e
                    val until=withContext(Dispatchers.IO){cooldown(route,e)}
                    if(e.dailyQuota || retried || until-now()>120000L)
                        throw AiQuotaPaused("HTTP 429 · Kuota AI. Dijeda; lanjut setelah ${resumeLabel(until)}.")
                    retried=true
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }
}

class AiWaitContext(val update:suspend (String)->Unit):AbstractCoroutineContextElement(Key) {
    companion object Key:CoroutineContext.Key<AiWaitContext>
}

/** Installed by AiSettings on app startup; all task routes, including diagnostics, use this gate. */
object AiRequests {
    @Volatile private var gate:AiRateGate?=null
    @Synchronized fun initialize(file:File) { if(gate==null)gate=AiRateGate(file) }
    fun limits(route:AiRoute)=gate?.limits(route) ?: AiRateLimits.defaults(route)
    fun snapshot(route:AiRoute)=gate?.snapshot(route) ?: AiRateSnapshot(limits(route),0,0,0,0)
    fun save(route:AiRoute,limits:AiRateLimits,usedToday:Int?)=checkNotNull(gate).save(route,limits,usedToday)
    fun audioTokens(samples:Long)=((samples*32+15999)/16000+512).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    fun audioChunk(route:AiRoute,preferred:Int):Int {
        val cap=gate?.limits(route)?.tpm ?: 0
        if(cap==0)return preferred
        val overhead=if(route.isGeminiEstimatedTiming)1024L else 512L
        val samples=(cap-overhead)*16000/32
        if(samples<=0)throw AiProblem("Batas TPM terlalu rendah untuk input audio (overhead request).")
        return minOf(preferred.toLong(),samples).toInt()
    }
    suspend fun <T> request(route:AiRoute,tokens:Int,send:suspend ()->T):T {
        val observer=currentCoroutineContext()[AiWaitContext]?.update ?: {}
        val active=gate ?: return send()
        return active.request(route,tokens,observer,send)
    }
}

