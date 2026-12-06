// SPDX-License-Identifier: GPL-3.0-only
package app.concat.editor.ai.providers

import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

fun main():Unit=runBlocking {
    val dir=Files.createTempDirectory("klip-rate").toFile()
    val file=dir.resolve("rate.json")
    val native=AiRoute(label="gemini",protocol=AiProtocol.GEMINI,baseUrl="https://generativelanguage.googleapis.com/v1beta",model="gemini-3.5-transcribe")
    val alias=native.copy(id="other",label="other key",baseUrl="https://generativelanguage.googleapis.com/v1beta/",model="models/gemini-3.5-transcribe")
    var clock=Instant.parse("2026-12-05T08:00:00Z").toEpochMilli()
    val times=mutableListOf<Long>()
    val waitMessages=mutableListOf<String>()
    fun gate()=AiRateGate(file,{clock},{clock+=it})
    var limiter=gate()
    try {
        check(limiter.limits(native)==AiRateLimits(3,10000,25))
        for(i in 0..4)limiter.request(if(i%2==0)native else alias,1000,{waitMessages+=it}){times+=clock}
        check(times.zipWithNext().all{(a,b)->b-a>=21000} && times.indices.all{i->times.count{it<=times[i] && it>times[i]-60000}<=3})
        check(waitMessages.any{it.contains("tunggu")})
        println("PASS shared alias/model RPM, paced FIFO dispatch and countdown")
        limiter=gate()
        check(limiter.snapshot(native).dailyUsed==5)
        limiter.save(native,AiRateLimits(3,10000,6))
        limiter.request(alias,1000){times+=clock}
        val quota=runCatching{limiter.request(native,1000){error("must not dispatch")}}.exceptionOrNull()
        check(quota is AiQuotaPaused && limiter.snapshot(alias).dailyUsed==6)
        limiter=gate()
        check(limiter.snapshot(alias).dailyUsed==6)
        clock=Instant.parse("2026-12-06T08:00:00Z").toEpochMilli()
        check(limiter.snapshot(native).dailyUsed==0)
        limiter.request(alias,1000){times+=clock}
        println("PASS durable RPD pause, restart and midnight Pacific reset")
        limiter.save(native,AiRateLimits(3,10000,25),usedToday=11)
        limiter.save(alias,AiRateLimits(3,10000,25),usedToday=3)
        check(limiter.snapshot(native).dailyUsed==11)
        val before=clock
        limiter.request(native,6000){times+=clock}
        val first=clock
        limiter.request(alias,6000){times+=clock}
        check(clock-first>=61000 && clock>=before)
        check(runCatching{limiter.request(native,11000){error("must not send")}}.exceptionOrNull() is AiProblem)
        println("PASS seeded daily usage never decreases; conservative TPM window and oversized request guard")
        val before429=clock;var calls=0
        limiter.request(native,1000) {
            calls++
            if(calls==1)throw AiDiagnostics.http(429,"""{"error":{"details":[{"retryDelay":"75s"}]}}""","70")
            clock
        }
        check(calls==2 && clock-before429>=75000)
        val daily=AiDiagnostics.http(429,"""{"error":{"details":[{"violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel"}]}]}}""")
        check(daily.dailyQuota)
        val held=runCatching{limiter.request(native,1000){throw daily}}.exceptionOrNull()
        check(held is AiQuotaPaused)
        check(runCatching{limiter.request(alias,1000){error("must not send during cooldown")}}.exceptionOrNull() is AiQuotaPaused)
        println("PASS retry-after, one 429 retry and daily cooldown across aliases")
        // The same model is serialized; another model has an independent lane.
        val free=AiRateGate(dir.resolve("fifo.json"))
        val other=native.copy(model="gemini-chat")
        free.save(native,AiRateLimits())
        val entered=Channel<Int>(Channel.UNLIMITED);val release=CompletableDeferred<Unit>()
        val firstJob=launch { free.request(native,1){entered.send(1);release.await()} }
        check(entered.receive()==1)
        val second=launch { free.request(alias,1){entered.send(2)} }
        yield()
        val unrelated=launch { free.request(other,1){entered.send(3)} }
        check(entered.receive()==3)
        second.cancelAndJoin();release.complete(Unit);firstJob.join();unrelated.join()
        check(entered.tryReceive().isFailure)
        check(free.snapshot(alias).dailyUsed==1)
        println("PASS model FIFO, separate model lane, cancellation before send does not consume budget")
        val fails=runCatching{
            runAiPlan(AiPlan(true,true,listOf(native,other)),"local",{error("must not silently bypass quota")},{}){throw AiQuotaPaused("wait")}
        }.exceptionOrNull()
        check(fails is AiQuotaPaused)
        println("PASS quota pause propagates without switching model/local")
        println("6/6 rate gate tests passed")
    } finally { dir.deleteRecursively() }
}

